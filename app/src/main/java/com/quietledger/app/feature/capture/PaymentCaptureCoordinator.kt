package com.quietledger.app.feature.capture

import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.payment.CaptureDecision
import com.quietledger.app.core.engine.payment.PaymentRouter

/**
 * 阶段 10 的采集编排：微信/支付宝通知 → 第 1 层裁决 → 单源直录。缺金额只产
 * [CaptureDecision.NeedsAccessibilityFallback]，**绝不入库**，留给阶段 13 的第 2/3 层消费。
 */
object PaymentCaptureCoordinator {
    data class Outcome(
        val recordedTxIds: List<Long> = emptyList(), val fallbacks: List<CaptureDecision.NeedsAccessibilityFallback> = emptyList()
    ) {
        val isEmpty: Boolean get() = recordedTxIds.isEmpty() && fallbacks.isEmpty()
    }

    fun decide(payload: NotificationPayload): List<CaptureDecision> = PaymentRouter.routeAll(payload)

    /** 落库入口：降级标记原样回传，直录事件逐条走单源事务。 */
    suspend fun handle(payload: NotificationPayload): Outcome = record(decide(payload))

    /** 消费**已算好的**裁决：监听器只解析一次，避免主线程为同一份 payload 重复跑正则与关键词闸门。 */
    suspend fun record(decisions: List<CaptureDecision>, identity: String? = null): Outcome = Outcome(
        decisions.filterIsInstance<CaptureDecision.DirectRecord>().mapIndexedNotNull { index, decision ->
            val intent = decision.intent
            try {
                LedgerCaptureBridge.persistPayment(intent, identity?.let { "$it/$index" }).takeIf { it > 0L }
            } catch (error: android.database.SQLException) {
                val channel = if (intent.accountKey == "WECHAT_BALANCE") "微信通知" else "支付宝通知"
                IngestFailures.record(IngestFailures.Item(channel, intent.capturedAt, intent.amountCents), error)
                null
            }
        },
        decisions.filterIsInstance<CaptureDecision.NeedsAccessibilityFallback>()
    )
}
