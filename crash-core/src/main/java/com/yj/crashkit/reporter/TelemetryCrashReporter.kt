package com.yj.crashkit.reporter

import com.yj.crashkit.CrashRecord
import com.yj.crashkit.CrashTelemetry
import com.yj.crashkit.CrashTelemetryAckSink
import com.yj.crashkit.CrashTelemetrySink
import com.yj.crashkit.ReportStage
import com.yj.crashkit.util.KitLog

/**
 * 把三阶段 [CrashReporter] 收成一次 [CrashTelemetrySink] 回调。
 *
 * META：把 [CrashTelemetry.of] 交给宿主；DUMP / LOGS：立刻 [CrashReporter.ReportCallback.onResult]，不传文件。
 *
 * 去重只认**宿主确认成功**的 crashId：
 * - 已成功：直接回调成功，不再发；
 * - 正在发：回调失败，pending 留着等下次重投（不能冒充成功，否则 pending 被删、真实结果还没出来）；
 * - 发送失败 / 抛异常：释放发送中状态，下次重投会真正再发。
 *
 * `1.4.8` 之前在发送**前**就记下 id，首次失败后同进程重投会被当成重复直接回调成功，
 * pipeline 随即删掉 pending，这条记录就丢了。
 */
class TelemetryCrashReporter(
    private val sink: CrashTelemetrySink,
) : CrashReporter {
    private val lock = Any()
    private val inFlight = HashSet<String>()

    /** 最近确认成功的 id，按插入顺序淘汰，避免进程长跑时无限增长。 */
    private val succeeded = object : LinkedHashMap<String, Boolean>(16, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean {
            return size > MAX_SUCCEEDED
        }
    }

    override fun report(record: CrashRecord, stage: ReportStage, callback: CrashReporter.ReportCallback) {
        if (stage != ReportStage.META) {
            callback.onResult(true)
            return
        }
        val id = record.crashId
        synchronized(lock) {
            if (succeeded.containsKey(id)) {
                KitLog.i(TAG, "skip duplicate telemetry id=$id (already delivered)")
                callback.onResult(true)
                return
            }
            if (!inFlight.add(id)) {
                KitLog.i(TAG, "telemetry id=$id in flight, keep pending")
                callback.onResult(false)
                return
            }
        }
        var ok = false
        try {
            val payload = CrashTelemetry.of(record)
            // 成功路径也要留一行：否则宿主没法从日志区分「sink 收到了」和「什么都没发生」
            KitLog.i(
                TAG,
                "-> sink id=$id type=${record.type} chars=${payload.wireText.length}" +
                    " truncated=${payload.truncated} dumps=${record.dumpFiles.size} logs=${record.logFiles.size}",
            )
            // 只实现 CrashTelemetrySink 的宿主给不出投递结果，只能按成功记；
            // 实现 CrashTelemetryAckSink 的可以返回 false 让记录留在 pending 等下次重投。
            ok = if (sink is CrashTelemetryAckSink) {
                sink.onTelemetryAck(payload, record)
            } else {
                sink.onTelemetry(payload, record)
                true
            }
            KitLog.i(TAG, "sink returned id=$id ok=$ok ackable=${sink is CrashTelemetryAckSink}")
        } catch (t: Throwable) {
            KitLog.e(TAG, "telemetry sink", t)
            ok = false
        } finally {
            synchronized(lock) {
                inFlight.remove(id)
                if (ok) {
                    succeeded[id] = true
                }
            }
        }
        callback.onResult(ok)
    }

    companion object {
        private const val TAG = "TelemetryCrashReporter"
        private const val MAX_SUCCEEDED = 64
    }
}
