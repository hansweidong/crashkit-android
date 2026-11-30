package com.yj.crashkit.internal

import com.yj.crashkit.CrashRecord
import com.yj.crashkit.CrashType
import com.yj.crashkit.anr.AnrJavaDump
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 海外复杂机型相关的加固：ANR 误报、目录迁移、native 补捡、致命现场轻量采集。 */
class OverseasHardeningTest {

    private fun tempDir(name: String): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "crashkit-$name-${System.nanoTime()}")
        assertTrue(dir.mkdirs())
        return dir
    }

    private val doFrame = """
        ----- main "main" state=RUNNABLE
          at android.view.Choreographer.doFrame(Choreographer.java:1000)
          at android.view.Choreographer${'$'}FrameDisplayEventReceiver.run(Choreographer.java:1100)
          at android.os.Handler.handleCallback(Handler.java:938)
          at android.os.Looper.loop(Looper.java:223)
    """.trimIndent()

    private val stuckInSleep = """
        ----- main "main" state=TIMED_WAITING
          at java.lang.Thread.sleep(Native Method)
          at com.example.Foo.bar(Foo.kt:12)
          at android.os.Handler.handleCallback(Handler.java:938)
    """.trimIndent()

    private val idle = """
        ----- main "main" state=WAITING
          at android.os.MessageQueue.nativePollOnce(Native Method)
          at android.os.MessageQueue.next(MessageQueue.java:335)
    """.trimIndent()

    @Test
    fun busySignatureNeedsTwoMatchingSnapshots() {
        val first = AnrJavaDump.busySignature(stuckInSleep)
        assertNotNull(first)
        // 单张快照不算
        assertFalse(AnrJavaDump.sameBusySignature(null, first))
        // 同一件事卡住
        assertTrue(AnrJavaDump.sameBusySignature(first, AnrJavaDump.busySignature(stuckInSleep)))
        // 别的 App ANR 时顺带的 SIGQUIT：一帧在 doFrame，下一帧已经回到空转或换了活
        assertFalse(AnrJavaDump.sameBusySignature(AnrJavaDump.busySignature(doFrame), AnrJavaDump.busySignature(idle)))
        assertFalse(AnrJavaDump.sameBusySignature(AnrJavaDump.busySignature(doFrame), first))
        assertNull(AnrJavaDump.busySignature(idle))
    }

    /** 按运行时类名精确匹配帧，混淆后的短类名也不会误中同前缀的类或子包。 */
    @Test
    fun crashAwaitFrameMatchesExactClassOnly() {
        assertTrue(AnrJavaDump.hasFrameOf("  at a.b.c.run(SourceFile:9)", "a.b.c"))
        assertTrue(AnrJavaDump.hasFrameOf("\tat a.b.c.a(Unknown Source)", "a.b.c"))
        assertFalse(AnrJavaDump.hasFrameOf("  at a.b.c.d.run(SourceFile:9)", "a.b.c"))
        assertFalse(AnrJavaDump.hasFrameOf("  at a.b.cd.run(SourceFile:9)", "a.b.c"))
        assertFalse(AnrJavaDump.hasFrameOf("  at x.a.b.c.run(SourceFile:9)", "a.b.c"))
        // 运行时名字：单测里没混淆，就是源码全限定名
        val name = CrashThreadAwait::class.java.name
        assertTrue(AnrJavaDump.inCrashHandler("  at $name.run(SourceFile:9)", null))
        assertFalse(AnrJavaDump.inCrashHandler("  at com.example.Foo.run(Foo.kt:1)", null))
    }

    @Test
    fun anrThrottleUsesCooldownAndCap() {
        val cooldown = CrashKitOnlinePolicy.ANR_REPORT_COOLDOWN_MS
        assertTrue(AnrJavaDump.throttleAllows(1_000L, 0L, 0))
        assertFalse(AnrJavaDump.throttleAllows(1_000L + cooldown - 1, 1_000L, 1))
        assertTrue(AnrJavaDump.throttleAllows(1_000L + cooldown, 1_000L, 1))
        assertFalse(
            AnrJavaDump.throttleAllows(Long.MAX_VALUE / 2, 1_000L, CrashKitOnlinePolicy.ANR_MAX_PER_PROCESS),
        )
    }

    @Test
    fun migrationMovesPendingAndReferencedFilesOnly() {
        val root = tempDir("migrate")
        val old = File(root, "cache-crash").apply { mkdirs() }
        val new = File(root, "no_backup-crashkit")
        val oldPending = File(old, CrashFiles.PENDING_DIR).apply { mkdirs() }
        val dump = File(old, "c1.dmp").apply { writeText("java.lang.IllegalStateException: boom") }
        val delivered = File(old, "old-delivered.dmp").apply { writeText("x") }
        File(old, "anr_marks.txt").writeText("123")
        File(old, CrashFiles.NATIVE_CRASH_DUMP).writeText("*** CrashKit native dump ***")
        val subProcess = File(old, "push").apply { mkdirs() }
        File(subProcess, "keep.txt").writeText("sub")
        JSONObject()
            .put("crashId", "c1")
            .put("type", CrashType.JAVA_CRASH.wireName())
            .put("meta", "{}")
            .put("dumps", JSONArray().put(dump.absolutePath))
            .put("logs", JSONArray())
            .let { File(oldPending, "c1.json").writeText(it.toString()) }

        val moved = DumpDirMigration.migrate(old, new, subDirsAreOtherProcesses = true)

        assertEquals(1, moved)
        assertTrue(File(new, "pending/c1.json").isFile)
        assertTrue(File(new, "c1.dmp").isFile)
        assertTrue(File(new, "anr_marks.txt").isFile)
        assertTrue(File(new, CrashFiles.NATIVE_CRASH_DUMP).isFile)
        assertFalse("已报过的旧 dump 不搬", File(new, delivered.name).exists())
        assertFalse(delivered.exists())
        assertTrue("子进程目录留给子进程自己搬", File(subProcess, "keep.txt").isFile)

        // json 里还是旧绝对路径，读回时要按文件名落到新目录
        val records = PendingStore.loadAll(new)
        assertEquals(1, records.size)
        assertEquals(File(new, "c1.dmp").absolutePath, records[0].dumpFiles.single().absolutePath)
        root.deleteRecursively()
    }

    @Test
    fun migrationOfSubProcessRemovesWholeLegacyDir() {
        val root = tempDir("migrate-sub")
        val old = File(root, "old").apply { mkdirs() }
        File(old, "x.dmp").writeText("x")
        File(old, "nested").mkdirs()
        val new = File(root, "new")
        DumpDirMigration.migrate(old, new, subDirsAreOtherProcesses = false)
        assertFalse(old.exists())
        root.deleteRecursively()
    }

    @Test
    fun nativeSessionRoundTrips() {
        val dir = tempDir("session")
        assertNull(NativeSession.read(dir))
        NativeSession.write(dir, NativeSession.Info("2.3.4", 1_700_000_000_000L, "com.example", "1.4.10"))
        val info = NativeSession.read(dir)
        assertNotNull(info)
        assertEquals("2.3.4", info!!.appVersion)
        assertEquals(1_700_000_000_000L, info.launchTimeMs)
        assertEquals("com.example", info.processName)
        assertFalse(File(dir, NativeSession.FILE + ".tmp").exists())
        dir.deleteRecursively()
    }

    @Test
    fun nativeDumpTimeParsedFromHeader() {
        val head = "*** CrashKit native dump ***\ntime_ms: 1796042659123\npid: 1 tid: 1\n"
        assertEquals(1796042659123L, CrashPipeline.parseNativeDumpTimeMs(head))
        assertNull(CrashPipeline.parseNativeDumpTimeMs("*** CrashKit native dump ***\npid: 1 tid: 1\n"))
        assertNull(CrashPipeline.parseNativeDumpTimeMs("time_ms: 0\n"))
    }

    @Test
    fun fatalSnapshotSkipsPss() {
        val light = MemSnapshot.capture(oom = false, nowMs = 1L, inBg = null, heavy = false)
        assertEquals("", light.pssKb)
        assertEquals("", light.nativeHeapKb)
    }

    /** 新的 native 帧格式（相对 pc + BuildId）在埋点压缩后仍然保留库名和偏移。 */
    @Test
    fun nativeFrameWithBuildIdSurvivesCompaction() {
        val raw = """
            *** CrashKit native dump ***
            signal: 11 code: 1 faultaddr: 0x0
            fault: pc 0x7a1b2c3d4e lr 0x7a1b2c3000 sp 0x7ff0000000
            backtrace:
              #00 pc 000000000004a1b4  libfoo.so (Java_com_foo_Bar_crash+20) (BuildId: 0123456789abcdef0123456789abcdef01234567)
              #01 pc 00000000000d1234  libart.so (art_quick_generic_jni_trampoline+148) (BuildId: aaaa)
            maps:
            70e00000-70f00000 r-xp /system/lib64/libc.so
        """.trimIndent()
        val compact = TelemetryCompact.compactStack(raw, 2000)
        assertTrue(compact, compact.contains("#00 pc 000000000004a1b4  libfoo.so (Java_com_foo_Bar_crash+20)"))
        assertTrue(compact, compact.contains("BuildId: 0123456789abcdef0123456789abcdef01234567"))
        assertFalse(compact.contains("maps:"))
    }

    @Test
    fun pendingRecordKeepsRecoveredType() {
        val dir = tempDir("recovered")
        val dump = File(dir, "n1.dmp").apply { writeText("*** CrashKit native dump ***") }
        PendingStore.save(dir, CrashRecord("n1", CrashType.NATIVE_CRASH, "{\"recovered\":\"1\"}", listOf(dump), emptyList()))
        val back = PendingStore.loadAll(dir).single()
        assertEquals(CrashType.NATIVE_CRASH, back.type)
        assertTrue(back.metaJson.contains("recovered"))
        dir.deleteRecursively()
    }
}
