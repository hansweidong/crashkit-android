package com.yj.crashkit.internal

import android.os.Looper
import com.yj.crashkit.CrashCallback
import com.yj.crashkit.CrashKitLab
import com.yj.crashkit.CrashRecord
import com.yj.crashkit.CrashType
import com.yj.crashkit.ReportStage
import com.yj.crashkit.nativecrash.NativeCrashBridge
import com.yj.crashkit.reporter.CrashReporter
import com.yj.crashkit.resource.RecordInfo
import com.yj.crashkit.util.KitLog
import com.yj.crashkit.util.StackTraceFormatter
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 崩溃主路径：pre → 落盘 → crashCallback → 三阶段 reporter → after → Blocker。
 * 线上致命 Java 崩溃对齐 Crashlytics：后台落盘并可当场上报，崩溃线程最多等 3s/4s。
 */
class CrashPipeline(private val runtime: CrashKitRuntime) {
    private val once = AtomicBoolean(false)
    private val anrCount = AtomicInteger(0)
    private val exitInfoOnce = AtomicBoolean(false)
    private val resendBusy = AtomicBoolean(false)

    fun handleJava(@Suppress("UNUSED_PARAMETER") thread: Thread?, throwable: Throwable?) {
        if (!runtime.gate.isEnabled()) {
            return
        }
        if (!once.compareAndSet(false, true)) {
            return
        }
        NativeCrashBridge.markHandled()
        val awaitMs = CrashKitOnlinePolicy.crashAwaitMs(onMainThread())
        CrashThreadAwait.run(awaitMs) {
            captureJava(throwable, awaitMs)
        }
    }

    private fun captureJava(throwable: Throwable?, awaitMs: Int) {
        val tid = CrashKitRuntime.myTid()
        runtime.setCrashThreadId(tid)
        val crashId = StackTraceFormatter.newCrashId()
        runtime.setCurrentCrashId(crashId)
        val type = if (throwable is OutOfMemoryError) {
            CrashType.JAVA_OOM
        } else {
            CrashType.JAVA_CRASH
        }
        // OOM 现场堆已耗尽，走 [OomLite] 的预分配缓冲，别再申请 StringBuilder / String / ByteArray
        val dump = if (type == CrashType.JAVA_OOM) {
            OomLite.writeStack(runtime.dumpDir, crashId, throwable)
        } else {
            DumpWriter.writeStack(runtime.dumpDir, crashId, throwable)
        }
        val shortMsg = if (throwable == null) {
            "java crash"
        } else {
            throwable.javaClass.name + ": " + throwable.message
        }
        if (type == CrashType.JAVA_OOM || !CrashKitLab.isEnabled()) {
            persistFatal(type, crashId, dump, shortMsg, tid, awaitMs)
            return
        }
        val syslog = captureSyslog(type, crashId)
        runPipeline(type, crashId, dump, null, syslog, shortMsg, tid, false, waitMs = awaitMs)
    }

    fun handleNative(dumpPath: String?) {
        if (!runtime.gate.isEnabled()) {
            NativeCrashBridge.notifyJavaDone()
            return
        }
        if (!once.compareAndSet(false, true)) {
            NativeCrashBridge.notifyJavaDone()
            return
        }
        try {
            val crashId = StackTraceFormatter.newCrashId()
            runtime.setCurrentCrashId(crashId)
            runtime.setCrashThreadId(CrashKitRuntime.myTid())
            val dump = renameDump(dumpPath, "$crashId.dmp")
            if (CrashKitLab.isEnabled()) {
                val syslog = captureSyslog(CrashType.NATIVE_CRASH, crashId)
                runPipeline(
                    CrashType.NATIVE_CRASH, crashId, dump, null, syslog,
                    "native crash", CrashKitRuntime.myTid(), true,
                )
            } else {
                persistFatal(
                    CrashType.NATIVE_CRASH, crashId, dump,
                    "native crash", CrashKitRuntime.myTid(),
                    waitMs = 0,
                )
            }
        } finally {
            NativeCrashBridge.notifyJavaDone()
        }
    }

    /**
     * 捡回上次进程遗留的 `native_crash.dmp`。
     *
     * signal handler 写完 dump 后只等 Java 侧 1s；Java 侧在 ART 内部崩溃时可能 attach 不上、
     * 或者低端机上就是来不及，进程被杀后 pending 没写，旧版本这条 native 崩溃就永久丢了。
     * Java 侧正常走完会把它改名成 `{crashId}.dmp`，所以固定名还在 = 上次没处理完。
     *
     * 必须在 [NativeCrashBridge.install] 之前、[NativeSession.write] 之前调。
     */
    fun recoverNativeLeftover(): Boolean {
        val leftover = File(runtime.dumpDir, CrashFiles.NATIVE_CRASH_DUMP)
        if (!leftover.isFile) {
            return false
        }
        if (leftover.length() <= 0L) {
            leftover.delete()
            return false
        }
        if (!runtime.gate.isEnabled()) {
            return false
        }
        return try {
            val crashTimeMs = nativeDumpTimeMs(leftover)
                ?: leftover.lastModified().takeIf { it > 0L }
                ?: System.currentTimeMillis()
            val session = NativeSession.read(runtime.dumpDir)
            val crashId = StackTraceFormatter.newCrashId()
            val dump = renameDump(leftover.absolutePath, "$crashId.dmp")
            val meta = MetaJson.buildRecovered(
                runtime, CrashType.NATIVE_CRASH, crashId, "native crash (recovered)", crashTimeMs, session,
            )
            val dumps = ArrayList<File>()
            addIfExists(dumps, dump)
            PendingStore.save(runtime.dumpDir, CrashRecord(crashId, CrashType.NATIVE_CRASH, meta, dumps, emptyList()))
            KitLog.i(TAG, "recovered native leftover $crashId time=$crashTimeMs ver=${session?.appVersion}")
            true
        } catch (t: Throwable) {
            KitLog.e(TAG, "recover native leftover", t)
            false
        }
    }

    fun handleCustom(type: CrashType?, throwable: Throwable?) {
        CrashKitExceptionDeduper.mark(throwable)
        handleCustom(type, StackTraceFormatter.fromThrowable(throwable), CrashKitRuntime.myTid())
    }

    fun handleCustom(type: CrashType?, stack: String?, threadId: Int) {
        if (!runtime.gate.isEnabled() || pipelineBusy()) {
            return
        }
        val resolved = type ?: CrashType.JAVA_ERROR
        val crashId = StackTraceFormatter.newCrashId()
        runtime.setCurrentCrashId(crashId)
        runtime.setCrashThreadId(threadId)
        val dump = DumpWriter.writeStack(runtime.dumpDir, crashId, stack)
        val syslog = captureSyslog(resolved, crashId)
        var shortMsg = stack ?: "custom"
        if (shortMsg.length > 180) {
            shortMsg = shortMsg.substring(0, 180)
        }
        runPipeline(resolved, crashId, dump, null, syslog, shortMsg, threadId, false)
    }

    /** [traces] 现场上报时是全线程 Java 栈 [CrashFiles.ANR_THREADS]；历史补报才是系统 traces。 */
    fun handleAnr(shortMsg: String?, mainStack: File?, errorLog: File?, traces: File?, syslog: File?) {
        if (!runtime.gate.isEnabled()) {
            return
        }
        // 节流在 [com.yj.crashkit.anr.AnrDetector] 里做（冷却 + 次数），这里只兜一个硬上限
        if (anrCount.incrementAndGet() > CrashKitOnlinePolicy.ANR_MAX_PER_PROCESS) {
            KitLog.i(TAG, "ANR per-process cap reached, skip")
            return
        }
        val crashId = StackTraceFormatter.newCrashId()
        runtime.setCurrentCrashId(crashId)
        runtime.setCrashThreadId(1)
        runPipeline(
            CrashType.ANR_CRASH, crashId, mainStack, traces, syslog,
            shortMsg ?: "ANR", 1, false, errorLog,
        )
    }

    /**
     * `ApplicationExitInfo(REASON_ANR)` 的历史补报。
     *
     * 和 [handleAnr] 各用一把闸：一次进程生命周期里允许「补报上次的 + 现场这次的」各一条，
     * 但各自都只有一条。
     *
     * **不触发宿主的 [CrashCallback] 三钩子。** 那三个钩子的语义是「此刻正在崩溃」，
     * 宿主实现里可能有收尾、结束页面甚至自杀进程的动作；这里是上一次进程的历史记录，
     * 在冷启动阶段重放会把宿主的启动流程搞坏。历史补报只走 reporter / telemetrySink。
     */
    fun handleHistoricalAnr(shortMsg: String?, traces: File?, errorLog: File?): Boolean {
        if (!runtime.gate.isEnabled()) {
            return false
        }
        if (!exitInfoOnce.compareAndSet(false, true)) {
            KitLog.i(TAG, "historical ANR already reported, skip")
            return false
        }
        val crashId = StackTraceFormatter.newCrashId()
        runtime.setCurrentCrashId(crashId)
        runtime.setCrashThreadId(1)
        runPipeline(
            CrashType.ANR_CRASH, crashId, traces, null, null,
            shortMsg ?: "ANR", 1, false, errorLog,
            invokeHostCallbacks = false,
        )
        return true
    }

    fun handleOom(dump: File?, reason: String?) {
        if (!runtime.gate.isEnabled() || dump == null) {
            return
        }
        val crashId = StackTraceFormatter.newCrashId()
        runtime.setCurrentCrashId(crashId)
        runPipeline(
            CrashType.JAVA_OOM, crashId, dump, null, null,
            reason ?: "JAVA_OOM", CrashKitRuntime.myTid(), false,
        )
    }

    private fun pipelineBusy(): Boolean = false

    private fun runPipeline(
        type: CrashType,
        crashId: String,
        dump: File?,
        symbol: File?,
        syslog: File?,
        shortMsg: String,
        tid: Int,
        nativeCrash: Boolean,
        extraLog: File? = null,
        invokeHostCallbacks: Boolean = true,
        waitMs: Int? = null,
    ) {
        val dumpPath = path(dump)
        val symbolPath = path(symbol)
        val logPath = path(syslog)
        val cb: CrashCallback? = if (invokeHostCallbacks) runtime.getCrashCallback() else null
        try {
            cb?.preCrashCallback(nativeCrash, dumpPath, symbolPath, logPath)
        } catch (t: Throwable) {
            KitLog.e(TAG, "preCrashCallback", t)
        }

        val json = MetaJson.build(runtime, type, crashId, shortMsg, tid)
        val dumps = ArrayList<File>()
        addIfExists(dumps, dump)
        addIfExists(dumps, symbol)
        val logs = ArrayList<File>()
        addIfExists(logs, syslog)
        addIfExists(logs, extraLog)
        if (type != CrashType.ANR_CRASH &&
            (CrashKitLab.isEnabled() || !type.isFatal())
        ) {
            for (extra in RecordInfo.dumpForCrash(runtime.dumpDir, type)) {
                addIfExists(logs, extra)
            }
        }
        for (p in runtime.snapshotUserLogs()) {
            addIfExists(logs, File(p))
        }

        try {
            cb?.crashCallback(crashId, nativeCrash, dumpPath, symbolPath, logPath)
        } catch (t: Throwable) {
            KitLog.e(TAG, "crashCallback", t)
        }
        for (p in runtime.snapshotUserLogs()) {
            addIfExists(logs, File(p))
        }

        val record = CrashRecord(crashId, type, json, dumps, unique(logs, dumps))
        PendingStore.save(runtime.dumpDir, record)

        // 每次现场上报各用一个 blocker：ANR dump 线程和 Java 崩溃线程可能同时在跑，
        // 共用一个会被对方的 preBlock 清零计数、或被对方的 unblock 提前叫醒。
        val blocker = CrashBlocker()
        blocker.preBlock(3)
        emitAll(record, blocker)

        try {
            cb?.afterCrashCallback(crashId, nativeCrash, dumpPath, symbolPath, logPath)
        } catch (t: Throwable) {
            KitLog.e(TAG, "afterCrashCallback", t)
        }

        val blockMs = waitMs ?: CrashKitOnlinePolicy.blockerWaitMs(type, onMainThread())
        blocker.waitForUnblock(blockMs)
    }

    /**
     * 致命崩溃先落盘。Java 未捕获异常在有 reporter 时当场尝试上报，
     * 崩溃线程侧由 [CrashThreadAwait] 把总等待卡在 3s/4s。
     * OOM 只落盘，避免在堆耗尽时再走 sink。
     */
    private fun persistFatal(
        type: CrashType,
        crashId: String,
        dump: File?,
        shortMsg: String,
        tid: Int,
        waitMs: Int,
    ) {
        val json = MetaJson.build(runtime, type, crashId, shortMsg, tid)
        val dumps = ArrayList<File>()
        addIfExists(dumps, dump)
        val record = CrashRecord(crashId, type, json, dumps, emptyList())
        PendingStore.save(runtime.dumpDir, record)
        KitLog.i(TAG, "persist fatal $crashId type=$type")
        if (type == CrashType.JAVA_OOM || waitMs <= 0 || !runtime.hasRealReporter()) {
            return
        }
        val blocker = CrashBlocker()
        blocker.preBlock(3)
        emitAll(record, blocker)
        blocker.waitForUnblock(waitMs)
    }

    private fun captureSyslog(type: CrashType, crashId: String): File? {
        val lines = CrashKitOnlinePolicy.logcatLines(type, CrashKitLab.isEnabled())
        return CrashLogcat.capture(runtime.dumpDir, crashId, lines)
    }

    private fun onMainThread(): Boolean {
        return try {
            Looper.getMainLooper().thread === Thread.currentThread()
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 三阶段投递。**三段全成功才删 pending 记录**；只要有一段失败、或者 reporter 压根
     * 没回调，记录就留在盘上，等宿主 [com.yj.crashkit.CrashKit.retryPending] 再投。
     *
     * `1.4.1` 之前 [PendingStore] 只有写没有删也没有重投，`pending/` 是个只写不读的坟场
     * （设备实测积了 11 条），成功的删不掉、失败的也补不回来。
     */
    private fun emitAll(record: CrashRecord, blocker: CrashBlocker?) {
        // 把生效的 reporter 打出来。宿主排查「没收到通知」时，第一件要确认的就是这里
        // 是不是 NoOpCrashReporter —— 那说明 setTelemetrySink / setReporter 没装上或装晚了。
        KitLog.i(
            TAG,
            "report ${record.crashId} type=${record.type}" +
                " reporter=${runtime.getReporter().javaClass.simpleName} resend=${blocker == null}",
        )
        val remaining = AtomicInteger(3)
        val allOk = AtomicBoolean(true)
        val onStage: (Boolean) -> Unit = { success ->
            if (!success) {
                allOk.set(false)
            }
            if (remaining.decrementAndGet() == 0 && allOk.get()) {
                PendingStore.remove(runtime.dumpDir, record.crashId)
            }
            blocker?.unblock()
        }
        emit(record, ReportStage.META, onStage)
        emit(record, ReportStage.DUMP, onStage)
        emit(record, ReportStage.LOGS, onStage)
    }

    private fun emit(record: CrashRecord, stage: ReportStage, onStage: (Boolean) -> Unit) {
        val reporter: CrashReporter = runtime.getReporter()
        try {
            reporter.report(record, stage) { success ->
                KitLog.i(TAG, "${record.crashId} $stage success=$success")
                onStage(success)
            }
        } catch (t: Throwable) {
            KitLog.e(TAG, "reporter $stage", t)
            onStage(false)
        }
    }

    /**
     * 把没投递成功的记录再投一遍。宿主在具备鉴权后多次调用（例如登录后）。
     *
     * 只走 reporter / telemetrySink：宿主 [CrashCallback] 三钩子的语义是「此刻正在崩溃」，
     * 冷启动阶段重放会干扰启动流程。也不用 [CrashBlocker]——那是崩溃现场用来给上报争取时间的，
     * 重投没有现场要保。
     */
    fun resendPending() {
        if (!runtime.gate.isEnabled()) {
            return
        }
        if (!runtime.hasRealReporter()) {
            KitLog.i(TAG, "resend pending skipped, no reporter")
            return
        }
        if (!resendBusy.compareAndSet(false, true)) {
            KitLog.i(TAG, "resend pending busy, skip")
            return
        }
        try {
            val records = PendingStore.loadAll(runtime.dumpDir)
            if (records.isEmpty()) {
                return
            }
            KitLog.i(TAG, "resend pending count=${records.size}")
            for (r in records) {
                emitAll(r, blocker = null)
            }
        } finally {
            resendBusy.set(false)
        }
    }

    private fun renameDump(dumpPath: String?, newName: String): File {
        if (dumpPath == null) {
            return File(runtime.dumpDir, newName)
        }
        val src = File(dumpPath)
        val dest = File(runtime.dumpDir, newName)
        if (src.exists() && src.absolutePath != dest.absolutePath) {
            if (!src.renameTo(dest)) {
                return src
            }
        }
        return if (dest.exists()) dest else src
    }

    companion object {
        private const val TAG = "CrashPipeline"

        private fun addIfExists(list: MutableList<File>, file: File?) {
            if (file != null && file.exists() && !list.contains(file)) {
                list.add(file)
            }
        }

        private fun unique(logs: List<File>, dumps: List<File>): List<File> {
            val out = ArrayList<File>()
            for (f in logs) {
                if (!dumps.contains(f) && !out.contains(f)) {
                    out.add(f)
                }
            }
            return out
        }

        private fun path(file: File?): String = file?.absolutePath ?: ""

        /** native dump 头里的 `time_ms:`（signal handler 入口的墙钟时间）。 */
        internal fun nativeDumpTimeMs(file: File): Long? {
            return try {
                val head = file.inputStream().use { input ->
                    val buf = ByteArray(256)
                    val n = input.read(buf)
                    if (n <= 0) "" else String(buf, 0, n, Charsets.UTF_8)
                }
                parseNativeDumpTimeMs(head)
            } catch (_: Throwable) {
                null
            }
        }

        internal fun parseNativeDumpTimeMs(head: String): Long? {
            for (line in head.lineSequence().take(4)) {
                if (line.startsWith("time_ms: ")) {
                    return line.substring("time_ms: ".length).trim().toLongOrNull()?.takeIf { it > 0L }
                }
            }
            return null
        }
    }
}
