package com.quietledger.app.feature.capture.accessibility

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.BankCardLookup
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.payment.AlipayBillPageParser.Row
import com.quietledger.app.core.engine.payment.AlipayFunding
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TimeWindows
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.AlipayCmbCrossMerger
import com.quietledger.app.feature.capture.BankWalletMatcher
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import kotlin.math.abs

/** 详情核对只返回可绑定的原单，不重写类别、AA、余额、预算或手动编辑过的字段。 */
internal object AlipayOrderMatcher {
    private const val NOTICE_TOLERANCE = 2_000L

    suspend fun bankOriginal(db: AppDatabase, row: Row): TransactionEntity? {
        val payment = row.payment ?: return null
        val funding = payment.funding
        if (funding.kind != AlipayFunding.Kind.BANK || funding.last4.isEmpty() || funding.bank.isEmpty()) return null
        val card = db.accountDao().getEnabled().singleOrNull {
            AlipayCmbCrossMerger.cardMatches(it, funding)
        } ?: return null
        val at = payment.paidAt
        val window = TimeWindows.TRANSFER_WINDOW_MS
        val candidate = db.transactionDao().findByAmountWithin(row.amountCents, at - window, at + window)
            .singleOrNull { tx ->
                tx.accountId == card.id && tx.reviewStatus != ReviewStatus.IGNORED && tx.refundOfTxId == null &&
                    (tx.type == TxType.EXPENSE || tx.type == TxType.TRANSFER) && tx.alipayBillKey == null
            } ?: return null

        if (!AlipayCmbCrossMerger.acceptsAlipay(candidate)) return null
        val labels = listOf(candidate.merchantRaw, candidate.merchantNormalized, candidate.itemTitle)
        val channel = BankWalletMatcher.bankChannels(db, row.amountCents, at)[candidate.id]
        if (channel == PayChannel.WECHAT) return null
        if (labels.any { label -> listOf("微信", "财付通", "財付通").any { label.trim().startsWith(it) } }) return null
        val sellers = listOf(payment.payee, payment.title, row.merchantRaw).mapNotNull(::seller)
        if (labels.mapNotNull(::seller).any { it in sellers }) return candidate
        if (channel == PayChannel.ALIPAY && abs(candidate.occurredAt - at) <= NOTICE_TOLERANCE) return candidate

        // 只接受同卡实际扣款通知。CSV 时间、手动时间或相近的整分钟均不足以单独证明同一笔。
        if (!BankCardLookup.isCmbBankCard(card) || abs(candidate.occurredAt - at) > NOTICE_TOLERANCE) return null
        val receipts = db.rawCaptureEventDao().recentNotifications(
            at - NOTICE_TOLERANCE, at + NOTICE_TOLERANCE, row.amountCents, LedgerCaptureBridge.EVENT_CMB_DEBIT,
        )
        return candidate.takeIf {
            receipts.any { event ->
                event.source == CaptureSource.CMB_APP_NOTIF && event.linkedTransactionId == candidate.id &&
                    funding.last4 in event.rawTextSanitized
            }
        }
    }

    private fun seller(raw: String): String? {
        val text = raw.trim().removePrefix("支付宝").removePrefix("支付寶").trimStart('-', '－', ' ', '：')
        return MerchantNormalizer.normalize(text).takeUnless(AlipayCmbCrossMerger::isPlaceholderMerchant)
    }
}
