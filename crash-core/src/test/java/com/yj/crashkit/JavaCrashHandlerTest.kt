package com.yj.crashkit

import com.yj.crashkit.internal.JavaCrashHandler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class JavaCrashHandlerTest {
    private var original: Thread.UncaughtExceptionHandler? = null

    @Before
    fun setUp() {
        original = Thread.getDefaultUncaughtExceptionHandler()
        JavaCrashHandler.resetForTest()
    }

    @After
    fun tearDown() {
        JavaCrashHandler.resetForTest()
        Thread.setDefaultUncaughtExceptionHandler(original)
    }

    @Test
    fun persistThenForwardsToSystemHandler() {
        val steps = CopyOnWriteArrayList<String>()
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> steps += "system" }
        val kit = JavaCrashHandler.installForTest { _, _ -> steps += "capture" }

        kit.uncaughtException(Thread.currentThread(), RuntimeException("boom"))
        assertEquals(listOf("capture", "system"), steps.toList())
    }

    /**
     * 处理期间（包括交回系统 handler 那一段）线程被标成「在崩溃处理里」，结束后清掉。
     * ANR 判定靠这个状态，不靠栈里的类名——宿主 R8 混淆或内联后类名靠不住。
     */
    @Test
    fun handlingStateCoversCaptureAndSystemHandler() {
        val me = Thread.currentThread()
        val seen = CopyOnWriteArrayList<String>()
        Thread.setDefaultUncaughtExceptionHandler { t, _ ->
            seen += "system=" + JavaCrashHandler.isHandlingOn(t)
        }
        val kit = JavaCrashHandler.installForTest { t, _ ->
            seen += "capture=" + JavaCrashHandler.isHandlingOn(t)
            seen += "anr=" + com.yj.crashkit.anr.AnrJavaDump.inCrashHandler("", t)
        }
        assertTrue(!JavaCrashHandler.isHandlingOn(me))
        kit.uncaughtException(me, RuntimeException("boom"))
        assertEquals(listOf("capture=true", "anr=true", "system=true"), seen.toList())
        assertTrue(!JavaCrashHandler.isHandlingOn(me))
        assertTrue(!JavaCrashHandler.isHandlingOn(Thread()))
    }

    @Test
    fun hostWrapperForwardsWithoutLoop() {
        val reported = AtomicInteger()
        val hostCalls = AtomicInteger()
        val systemCalls = AtomicInteger()
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> systemCalls.incrementAndGet() }
        JavaCrashHandler.installForTest { _, _ -> reported.incrementAndGet() }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        val host = Thread.UncaughtExceptionHandler { thread, error ->
            hostCalls.incrementAndGet()
            previous?.uncaughtException(thread, error)
        }
        Thread.setDefaultUncaughtExceptionHandler(host)

        host.uncaughtException(Thread.currentThread(), RuntimeException("boom"))
        assertEquals(1, hostCalls.get())
        assertEquals(1, reported.get())
        assertEquals(1, systemCalls.get())
        assertTrue(Thread.getDefaultUncaughtExceptionHandler() === host)
    }

    @Test
    fun doesNotStealOuterWhenHostInstallsAfter() {
        val kit = JavaCrashHandler.installForTest { _, _ -> }
        val host = Thread.UncaughtExceptionHandler { _, _ -> }
        Thread.setDefaultUncaughtExceptionHandler(host)
        assertTrue(Thread.getDefaultUncaughtExceptionHandler() === host)
        kit.uncaughtException(Thread.currentThread(), RuntimeException("boom"))
        assertTrue(Thread.getDefaultUncaughtExceptionHandler() === host)
    }

    @Test
    fun skipReentrantWhenHostCallsBackIntoKit() {
        val reported = AtomicInteger()
        val hostCalls = AtomicInteger()
        val kit = JavaCrashHandler.installForTest { _, _ -> reported.incrementAndGet() }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        val host = Thread.UncaughtExceptionHandler { thread, error ->
            hostCalls.incrementAndGet()
            previous?.uncaughtException(thread, error)
        }
        Thread.setDefaultUncaughtExceptionHandler(host)

        kit.uncaughtException(Thread.currentThread(), RuntimeException("boom"))
        assertEquals(1, reported.get())
        assertEquals(0, hostCalls.get())
    }

    @Test
    fun nullDefaultHandlerExitsProcess() {
        val exited = AtomicInteger()
        Thread.setDefaultUncaughtExceptionHandler(null)
        val kit = JavaCrashHandler.installForTest(
            { _, _ -> },
            { exited.incrementAndGet() },
        )
        kit.uncaughtException(Thread.currentThread(), RuntimeException("boom"))
        assertEquals(1, exited.get())
    }

    @Test
    fun hostFilterIgnoresCustomThrowable() {
        val steps = CopyOnWriteArrayList<String>()
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> steps += "system" }
        val kit = JavaCrashHandler.installForTest { _, _ -> steps += "capture" }
        JavaCrashHandler.setFilter { _, error -> error is IllegalStateException }

        kit.uncaughtException(Thread.currentThread(), IllegalStateException("skip"))
        assertEquals(emptyList<String>(), steps.toList())

        kit.uncaughtException(Thread.currentThread(), RuntimeException("boom"))
        assertEquals(listOf("capture", "system"), steps.toList())
    }

    @Test
    fun hostFilterExceptionStillTreatsAsCrash() {
        val steps = CopyOnWriteArrayList<String>()
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> steps += "system" }
        val kit = JavaCrashHandler.installForTest { _, _ -> steps += "capture" }
        JavaCrashHandler.setFilter { _, _ -> throw RuntimeException("filter boom") }

        kit.uncaughtException(Thread.currentThread(), IllegalStateException("x"))
        assertEquals(listOf("capture", "system"), steps.toList())
    }
}
