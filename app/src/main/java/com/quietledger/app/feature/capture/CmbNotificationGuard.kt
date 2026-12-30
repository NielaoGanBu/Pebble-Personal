package com.quietledger.app.feature.capture

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.RawCaptureEventEntity
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.cmb.CmbQueryParser
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Channel
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TimeWindows
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.CmbCaptureCoordinator.Outcome

/** 只在统一入账事务中使用。通知身份能证明重放，短时间同额只能证明值得核对。 */
object CmbNotificationGuard {
    const val WINDOW_MS = 5_000L
    private const val PREFIX = "cmb-notice:"
    data class Trace(val id: Long? = null, val identity: String? = null, val smsDigest: String? = null)

    fun isNotice(review: SyncReviewEntity) = review.dedupHash.startsWith(PREFIX)
    fun isSms(review: SyncReviewEntity) = review.dedupHash.startsWith("${PREFIX}sms-")
    fun isRepayment(review: SyncReviewEntity) = review.dedupHash.startsWith("${PREFIX}repay:") ||
        review.dedupHash.startsWith("${PREFIX}sms-repay:")
    fun transactionHash(review: SyncReviewEntity) = review.dedupHash.substringAfterLast(':')

    internal fun onCard(tx: TransactionEntity, card: Long, credit: Boolean): Boolean =
        tx.refundOfTxId == null && when (tx.type) {
            TxType.TRANSFER -> (if (credit) tx.targetAccountId else tx.accountId) == card
            else -> tx.accountId == card && tx.type == (if (credit) TxType.INCOME else TxType.EXPENSE)
        }

    // 跨来源合并会保留另一来源的流水时间，也要回查通知时间和已关联的流水。
    private suspend fun recent(
        db: AppDatabase, review: SyncReviewEntity, smsDigest: String? = null,
    ): List<RawCaptureEventEntity> {
        val at = review.occurredAt
        val kind = if (review.isCredit) LedgerCaptureBridge.EVENT_CMB_CREDIT else LedgerCaptureBridge.EVENT_CMB_DEBIT
        val window = TimeWindows.TRANSFER_WINDOW_MS
        val events = db.rawCaptureEventDao().recentNotifications(at - window, at + window, review.amountCents, kind)
        val sms = isSms(review)
        // 重新打开核对时，从本次通知的脱敏留痕恢复正文摘要。时间戳不同只能提示重发，不能直接丢弃。
        val digest = smsDigest ?: if (sms) {
            val marker = "notice=${transactionHash(review)} "
            events.firstOrNull { marker in it.rawTextSanitized }?.rawTextSanitized
                ?.substringAfter(" sms=", "")?.substringBefore(' ')?.ifBlank { null }
        } else null
        return events.filter {
            val text = it.rawTextSanitized
            // held 时的关联只是候选。人工确认会更新关联并追加 confirmed，原始 decision 仍保留。
            it.linkedTransactionId != null &&
                ("decision=held" !in text || " confirmed=new" in text || " confirmed=merge" in text) &&
                (TimeWindows.within(it.capturedAt, at, WINDOW_MS) || sms != (it.packageName == "bank.sms") ||
                    digest != null && " sms=$digest" in text)
        }
    }

    suspend fun matches(db: AppDatabase, review: SyncReviewEntity) = matches(db, review, recent(db, review))

    // 微信待核对记录只带净商户名，人工确认为独立扣款时仍需保留原回执的弱渠道证据。
    internal suspend fun walletReviewChannel(db: AppDatabase, review: SyncReviewEntity): Channel {
        val events = db.rawCaptureEventDao().recentNotifications(review.occurredAt, review.occurredAt,
            review.amountCents, LedgerCaptureBridge.EVENT_CMB_DEBIT)
        return if (events.any { "notice=${review.dedupHash} " in it.rawTextSanitized && " channel=TENPAY" in it.rawTextSanitized })
            Channel.TENPAY else Channel.WECHAT
    }

    private suspend fun matches(
        db: AppDatabase, review: SyncReviewEntity, events: List<RawCaptureEventEntity>,
    ): List<TransactionEntity> {
        val at = review.occurredAt
        val dao = db.transactionDao()
        val origin = review.originTxId.takeIf { it > 0 && isSms(review) }
        val ids = (events.mapNotNull { it.linkedTransactionId } + listOfNotNull(origin)).distinct()
        val rows = dao.findByAmountWithin(review.amountCents, at - WINDOW_MS, at + WINDOW_MS)
        return (rows + if (ids.isEmpty()) emptyList() else dao.findByIds(ids)).distinctBy { it.id }
            .filter { it.amountCents == review.amountCents && it.reviewStatus != ReviewStatus.IGNORED &&
                onCard(it, review.accountId, review.isCredit) }
    }

    internal suspend fun recordInTx(
        db: AppDatabase, card: Long, cents: Long, at: Long, merchant: String, credit: Boolean,
        repayment: Boolean, trace: Trace, write: suspend (String) -> Outcome,
    ): Outcome {
        val dao = db.transactionDao()
        val audit = db.rawCaptureEventDao()
        val kind = when {
            credit -> "credit"
            repayment -> "repay"
            else -> "debit"
        }
        // 无可靠系统身份时仅对完全相同的事件幂等。卡、方向、折叠行均隔离。
        val token = DedupHash.sha256Hex("cmb", card.toString(), kind, cents.toString(), merchant,
            trace.identity ?: at.toString())
        val origin = if (trace.identity?.startsWith("sms-") == true) "sms-" else ""
        val key = "$PREFIX$origin$kind:$token"
        suspend fun finish(result: Outcome, action: String, linked: Long? = result.transactionId): Outcome {
            val digest = trace.smsDigest?.let { " sms=$it" }.orEmpty()
            trace.id?.let { audit.finishNotification(it, linked, " notice=$token decision=$action$digest") }
            return result
        }
        val oldTitle = when {
            credit -> "$merchant#入账"
            repayment -> merchant.ifBlank { "花呗还款" } + "#还款"
            else -> merchant
        }
        val exact = dao.findByDedupHash(token)
            ?: dao.findByDedupHash(DedupHash.txHash(at, cents, oldTitle))?.takeIf { onCard(it, card, credit) }
        if (exact != null) return finish(Outcome(exact.id, deduplicated = true), "replay")
        val held = dao.review(key) ?: dao.review(token)?.takeIf { it.fundingHint == WeChatCmbMatcher.CARD_REVIEW }
        if (held != null) return finish(Outcome(skippedReason = "已核对或待核对"), "held-replay",
            held.originTxId.takeIf { it > 0 })
        val review = SyncReviewEntity(key, card, cents, at, merchant, credit, false, 0L)
        val events = recent(db, review, trace.smsDigest)
        val nearby = matches(db, review, events).associateBy { it.id }
        for (entry in events) {
            val id = entry.linkedTransactionId ?: continue
            if (id in nearby && "notice=$token " in entry.rawTextSanitized) {
                return finish(Outcome(id, deduplicated = true), "replay")
            }
        }
        if (nearby.isNotEmpty()) {
            val origin = nearby.keys.singleOrNull()
            dao.addReview(review.copy(originTxId = origin ?: 0L))
            return finish(Outcome(skippedReason = "疑似重复，待核对"), "held", origin)
        }
        val result = write(token)
        val action = when {
            result.inserted -> "insert"
            result.transactionId != null -> "merge"
            else -> "held channel=${CmbQueryParser.paymentChannel(merchant).name}"
        }
        return finish(result, action)
    }
}
