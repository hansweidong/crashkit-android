package com.yj.crashkit.internal

import com.yj.crashkit.UncaughtExceptionFilter
import com.yj.crashkit.util.KitLog
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 进程默认 UncaughtExceptionHandler，对齐 Firebase Crashlytics
 * `CrashlyticsUncaughtExceptionHandler`。
 *
 * 第一次 [install] 时记下当时的系统 handler。采集限时完成后把线程交回
 * [originalHandler]（ART `KillApplicationHandler`），由 AMS 按正式崩溃收场。
 * 没有上一层 handler 时 [System.exit] `(1)`，与 Java 默认 UEH / Crashlytics 一致。
 * 不 `rewrap` 抢最外层，不 `startActivity`，不 `killProcess`。
 *
 * 宿主若在 [com.yj.crashkit.CrashKit.init] 之后再装自己的 UEH，应包在外层、
 * 做完业务后回调本 handler；本 handler 始终只转给安装时记下的那一层。
 *
 * 无需当成崩溃的自定义 Throwable，用 [setFilter]：返回 true 则不落盘、不转系统 handler。
 */
class JavaCrashHandler private constructor(
    private val onJavaCrash: (Thread, Throwable) -> Unit,
    private val processExit: () -> Unit,
) : Thread.UncaughtExceptionHandler {
    private val handling = AtomicBoolean(false)

    /** 第一次 install 时的系统/上一层 handler。 */
    private val originalHandler: Thread.UncaughtExceptionHandler? =
        Thread.getDefaultUncaughtExceptionHandler()

    init {
        Thread.setDefaultUncaughtExceptionHandler(this)
    }

    override fun uncaughtException(thread: Thread, ex: Throwable) {
        if (ignoredByHost(thread, ex)) {
            KitLog.i(TAG, "ignored by host filter ${ex.javaClass.name}")
            return
        }
        if (!handling.compareAndSet(false, true)) {
            KitLog.i(TAG, "skip reentrant UEH")
            return
        }
        // 从这里到交回上一层 handler 结束，这个线程都在处理致命异常：
        // 包括 CrashThreadAwait 的限时等待，以及之后 KillApplicationHandler 里同步通知 AMS 的那段
        handlingThread = thread
        try {
            try {
                if (!CrashKitExceptionDeduper.wasMarked(ex)) {
                    onJavaCrash(thread, ex)
                }
            } catch (t: Throwable) {
                KitLog.e(TAG, "handleJava", t)
            } finally {
                dispatchOriginal(thread, ex)
            }
        } finally {
            handlingThread = null
        }
    }

    private fun ignoredByHost(thread: Thread, ex: Throwable): Boolean {
        val hostFilter = filter ?: return false
        return try {
            hostFilter.shouldIgnore(thread, ex)
        } catch (t: Throwable) {
            KitLog.e(TAG, "uncaughtExceptionFilter", t)
            false
        }
    }

    private fun dispatchOriginal(thread: Thread, ex: Throwable) {
        val next = originalHandler
        if (next != null && next !== this) {
            try {
                next.uncaughtException(thread, ex)
            } catch (t: Throwable) {
                KitLog.e(TAG, "originalHandler", t)
            }
            return
        }
        KitLog.i(TAG, "no default exception handler, System.exit(1)")
        try {
            processExit()
        } catch (t: Throwable) {
            KitLog.e(TAG, "processExit", t)
        }
    }

    companion object {
        private const val TAG = "JavaCrashHandler"
        private var instance: JavaCrashHandler? = null
        @Volatile
        private var filter: UncaughtExceptionFilter? = null

        @Volatile
        private var handlingThread: Thread? = null

        /**
         * [thread] 此刻是否正在本 handler 里处理未捕获异常。
         *
         * ANR 判定靠它识别「主线程卡在 CrashKit 自己的崩溃处理里」。不能只看栈里有没有
         * `CrashThreadAwait`：宿主开 R8 后类名会被混淆，`run` 还可能被内联进调用方，栈里根本没有这一帧。
         */
        @JvmStatic
        internal fun isHandlingOn(thread: Thread?): Boolean {
            return thread != null && handlingThread === thread
        }

        @JvmStatic
        fun setFilter(hostFilter: UncaughtExceptionFilter?) {
            filter = hostFilter
        }

        @JvmStatic
        @Synchronized
        fun install(pipeline: CrashPipeline) {
            if (instance == null) {
                instance = JavaCrashHandler(
                    onJavaCrash = { thread, ex -> pipeline.handleJava(thread, ex) },
                    processExit = { System.exit(1) },
                )
            }
        }

        @Synchronized
        internal fun installForTest(onJavaCrash: (Thread, Throwable) -> Unit): JavaCrashHandler {
            return installForTest(onJavaCrash, processExit = {})
        }

        @Synchronized
        internal fun installForTest(
            onJavaCrash: (Thread, Throwable) -> Unit,
            processExit: () -> Unit,
        ): JavaCrashHandler {
            resetForTest()
            return JavaCrashHandler(onJavaCrash, processExit).also { instance = it }
        }

        @Synchronized
        internal fun resetForTest() {
            instance = null
            filter = null
        }
    }
}
