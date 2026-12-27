package com.quietledger.app.feature.capture

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.BankCardLookup
import com.quietledger.app.core.engine.notify.JdFinanceParser
import com.quietledger.app.core.engine.notify.NotifyEvent
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.SignalSource
import com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityCoordinator

/**
 * 京东金融退款通知 → 按支付渠道找账户，再按「京东」商户线索冲销原支出。
 * - 渠道含「微信」→ 微信账户（与微信支付页采集同口径，绑卡支付也记在微信账户上）；
 * - 渠道带 `(1234)` 尾号 → 该尾号的启用账户；
 * - 其它渠道（白条、京东支付余额等）本 App 没有对应账户 → 不冲销。
 */
object JdFinanceRefundCoordinator {

    suspend fun record(db: AppDatabase, event: NotifyEvent.JdFinanceRefund): AccountRefundLedger.Result {
        val account = when {
            JdFinanceParser.isWeChatChannel(event.channel) ->
                db.accountDao().findByAccountKey(WeChatAccessibilityCoordinator.WECHAT_ACCOUNT_KEY)?.takeIf { it.isEnabled }
            event.cardLast4 != null && BankCardLookup.isCmbName(event.channel) ->
                BankCardLookup.resolveCmb(db.accountDao().getAll(), event.cardLast4)
            event.cardLast4 != null ->
                BankCardLookup.findByLast4(db.accountDao().getAll(), event.cardLast4)
            else -> null
        } ?: return AccountRefundLedger.Result.Unmatched("京东金融退款渠道无对应启用账户")
        val title = "京东-退款"
        return UnifiedLedgerWriter.withIngestLock(db) {
            AccountRefundLedger.recordInTx(
                db,
                AccountRefundLedger.Request(
                    accountId = account.id, amountCents = event.amountCents, occurredAt = event.occurredAt,
                    title = title, merchantHint = "京东",
                    dedupHash = DedupHash.txHash(event.occurredAt, event.amountCents, "${title}#京东金融"),
                    captureSource = CaptureSource.JD_NOTIF, packageName = event.packageName,
                    signalSource = SignalSource.JD_NOTIF,
                ),
            )
        }
    }
}
