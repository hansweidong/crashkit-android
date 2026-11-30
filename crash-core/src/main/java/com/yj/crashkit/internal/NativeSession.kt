package com.yj.crashkit.internal

import com.yj.crashkit.util.KitLog
import org.json.JSONObject
import java.io.File
import java.nio.charset.Charset

/**
 * 每次启动记一份「本进程是谁」：版本、启动时间、进程名、SDK 版本。
 *
 * native 崩溃的 signal handler 只能写 `native_crash.dmp`，Java 侧没来得及落 pending 时，
 * 下次启动靠这份文件把记录补回上一次进程的版本（期间 App 可能已经升级）。
 * 读必须先于写：[CrashPipeline.recoverNativeLeftover] 读完上一次的，本次才覆盖。
 */
internal object NativeSession {
    private const val TAG = "NativeSession"
    const val FILE = "session.json"
    private val UTF8: Charset = Charset.forName("UTF-8")

    class Info(
        val appVersion: String,
        val launchTimeMs: Long,
        val processName: String,
        val sdkVersion: String,
    )

    fun read(dir: File): Info? {
        val file = File(dir, FILE)
        if (!file.isFile) {
            return null
        }
        return try {
            val json = JSONObject(file.readText(UTF8))
            Info(
                appVersion = json.optString("app_ver"),
                launchTimeMs = json.optLong("launch_time_ms"),
                processName = json.optString("process"),
                sdkVersion = json.optString("sdk_ver"),
            )
        } catch (t: Throwable) {
            KitLog.w(TAG, "read", t)
            null
        }
    }

    fun write(dir: File, info: Info) {
        try {
            val json = JSONObject()
                .put("app_ver", info.appVersion)
                .put("launch_time_ms", info.launchTimeMs)
                .put("process", info.processName)
                .put("sdk_ver", info.sdkVersion)
            val tmp = File(dir, "$FILE.tmp")
            tmp.writeText(json.toString(), UTF8)
            if (!tmp.renameTo(File(dir, FILE))) {
                tmp.delete()
            }
        } catch (t: Throwable) {
            KitLog.w(TAG, "write", t)
        }
    }
}
