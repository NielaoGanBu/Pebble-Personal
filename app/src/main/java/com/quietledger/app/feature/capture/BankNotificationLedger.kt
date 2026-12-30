package com.quietledger.app.feature.capture

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.BankCardLookup
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.database.entity.RawCaptureEventEntity
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.notify.BankApp
import com.quietledger.app.core.engine.notify.NotifyEvent.BankMovement
import com.quietledger.app.core.engine.notify.NotifyEvent.BankMovement.Kind
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TimeWindows
import com.quietledger.app.core.model.TxType

/** 普通银行的推送和短信共用入账事务，统一处理回放、待核对、账单和余额。 */
internal object BankNotificationLedger {
    enum class Outcome { SKIPPED, REPLAY, HELD, INSERTED, MERGED }
    private const val PREFIX = "bank-notice:"
    private const val SMS_SOURCE = "bank.sms"
    const val DEBIT_EVENT = "BANK_DEBIT"

    fun cards(bank: BankApp, accounts: List<AccountEntity>) = accounts.filter {
        BankCardLookup.isEnabledBankCard(it) && !BankCardLookup.isCmbBankCard(it) &&
            BankApp.forName(it.bankName) == bank
    }

    fun owns(key: String) = key.startsWith(PREFIX)

    fun isSms(key: String) = key.substringAfterLast(':').startsWith("sms-")

    private fun BankMovement.review(card: Long, token: String) = SyncReviewEntity(
        "$PREFIX${bank.name}:${kind.name}:$token", card, amountCents, occurredAt, merchantRaw,
        kind != Kind.DEBIT, false, 0L, fundingHint = cardLast4.orEmpty() + "|" + channel?.name.orEmpty()
    )

    fun movement(review: SyncReviewEntity): BankMovement {
        val parts = review.dedupHash.split(':')
        return BankMovement(
            BankApp.valueOf(parts[1]), review.fundingHint.substringBefore('|').ifBlank { null },
            Kind.valueOf(parts[2]), review.amountCents, review.merchantRaw,
            PayChannel.entries.find { it.name == review.fundingHint.substringAfter('|') }, review.occurredAt,
        )
    }

    fun choices(event: BankMovement, accounts: List<AccountEntity>) =
        cards(event.bank, accounts).filter { event.cardLast4 == null || it.cardLast4 == event.cardLast4 }

    suspend fun record(db: AppDatabase, event: BankMovement, token: String, smsDigest: String? = null): Outcome =
        UnifiedLedgerWriter.withIngestLock(db) {
            val accounts = choices(event, db.accountDao().getEnabled())
            if (accounts.isEmpty()) return@withIngestLock Outcome.SKIPPED
            val dao = db.transactionDao()
            val card = accounts.singleOrNull()?.takeIf { event.cardLast4 != null }
            val review = event.review(card?.id ?: 0L, token)
            if (dao.findByDedupHash(token) != null || dao.review(review.dedupHash) != null ||
                AccountRefundLedger.hasReview(db, token)) return@withIngestLock Outcome.REPLAY
            if (card == null) {
                dao.addReview(review)
                return@withIngestLock Outcome.HELD
            }
            if (event.kind == Kind.REFUND) return@withIngestLock refund(db, card.id, event, token).first

            val receipts = recentReceipts(db, review, smsDigest)
            val sameCard = cardMatches(db, review, receipts)
            val wallet = BankWalletMatcher.walletCandidates(db, event, isSms(token))
            // 首条短信也可能尚在核对，暂时没有关联流水。重发不能绕过它重新扣款。
            val heldRepeat = smsDigest != null && receipts.any {
                it.linkedTransactionId == null && " sms=$smsDigest" in it.rawTextSanitized
            }
            if (heldRepeat || sameCard.isNotEmpty() || wallet.size > 1 || wallet.singleOrNull()?.confident == false) {
                val origin = (sameCard + wallet.map { it.tx }).singleOrNull()?.id
                dao.addReview(review.copy(originTxId = origin ?: 0L))
                audit(db, event, token, "held", null, smsDigest)
                return@withIngestLock Outcome.HELD
            }
            val original = wallet.singleOrNull()?.tx
            if (original != null) {
                val channel = BankWalletMatcher.moveToCard(db, original, card.id, event)
                dao.addReview(review.copy(resolved = true, originTxId = original.id))
                audit(db, event.copy(channel = channel), token, "merge", original.id, smsDigest)
                Outcome.MERGED
            } else {
                insert(db, card.id, event, token, smsDigest)
                Outcome.INSERTED
            }
        }

    private fun List<RawCaptureEventEntity>.smsDigestFor(token: String) =
        firstOrNull { it.rawTextSanitized.startsWith("notice=$token ") }?.rawTextSanitized
            ?.substringAfter(" sms=", "")?.substringBefore(' ')?.ifBlank { null }

    private suspend fun recentReceipts(
        db: AppDatabase, review: SyncReviewEntity, smsDigest: String? = null,
    ): List<RawCaptureEventEntity> {
        val at = review.occurredAt
        val window = TimeWindows.TRANSFER_WINDOW_MS
        val sms = isSms(review.dedupHash)
        val kind = if (review.isCredit) "BANK_CREDIT" else DEBIT_EVENT
        // 按回执时间查关联流水，钱包先到时流水时间可能早得多。打开收件箱时从留痕恢复同一摘要。
        val events = db.rawCaptureEventDao().recentNotifications(at - window, at + window, review.amountCents, kind)
        val digest = smsDigest ?: if (sms) events.smsDigestFor(review.dedupHash.substringAfterLast(':')) else null
        // 同正文换时间戳只能提示重发，允许确认为另一笔。不同正文和推送仍沿用同源 5 秒窗口。
        return events.filter {
            sms != (it.packageName == SMS_SOURCE) || TimeWindows.within(it.capturedAt, at, CmbNotificationGuard.WINDOW_MS) ||
                (digest != null && " sms=$digest" in it.rawTextSanitized)
        }
    }

    private suspend fun cardMatches(
        db: AppDatabase, review: SyncReviewEntity, receipts: List<RawCaptureEventEntity>,
    ): List<TransactionEntity> {
        val at = review.occurredAt
        // 短信留痕会定期清理。原单 ID 只补充人工候选，仍须通过下方的金额、卡和方向校验。
        val origin = review.originTxId.takeIf { it > 0 && owns(review.dedupHash) && isSms(review.dedupHash) }
        val ids = (receipts.mapNotNull { it.linkedTransactionId } + listOfNotNull(origin)).distinct()
        val dao = db.transactionDao()
        val rows = dao.findByAmountWithin(review.amountCents, at - CmbNotificationGuard.WINDOW_MS,
            at + CmbNotificationGuard.WINDOW_MS)
        return (rows + if (ids.isEmpty()) emptyList() else dao.findByIds(ids)).distinctBy { it.id }.filter {
            it.amountCents == review.amountCents && it.reviewStatus != ReviewStatus.IGNORED &&
                CmbNotificationGuard.onCard(it, review.accountId, review.isCredit)
        }
    }

    suspend fun matches(db: AppDatabase, review: SyncReviewEntity): List<TransactionEntity> {
        val event = movement(review)
        if (event.kind == Kind.REFUND) return emptyList()
        val ids = choices(event, db.accountDao().getEnabled()).map { it.id }
            .filter { review.accountId == 0L || review.accountId == it }
        if (ids.isEmpty()) return emptyList()
        val receipts = recentReceipts(db, review)
        val same = ids.flatMap { cardMatches(db, review.copy(accountId = it), receipts) }
        if (review.accountId == 0L) return same
        return same + BankWalletMatcher.walletCandidates(db, event, isSms(review.dedupHash)).map { it.tx }
    }

    private suspend fun insert(
        db: AppDatabase, card: Long, event: BankMovement, token: String, smsDigest: String? = null,
    ): Long {
        val target = if (event.kind == Kind.DEBIT) CmbCaptureCoordinator.campusTarget(db, event.merchantRaw) else null
        val credit = event.kind == Kind.CREDIT
        val signal = CaptureSignal(
            source = CaptureSource.BANK_APP_NOTIF, packageName = event.bank.packageName,
            type = when {
                credit -> TxType.INCOME
                target != null -> TxType.TRANSFER
                else -> TxType.EXPENSE
            },
            accountId = card, targetAccountId = target?.id, amountCents = event.amountCents,
            effectiveAmountCents = if (target == null) event.amountCents else 0L,
            fixedCategoryId = if (target == null) null else "social_transfer",
            merchantRaw = event.merchantRaw, itemTitle = event.merchantRaw.ifBlank {
                (event.channel?.label ?: event.bank.label) + if (credit) "入账" else "扣款"
            },
            dedupHash = token, occurredAt = event.occurredAt, applyBalanceDelta = true,
        )
        val result = UnifiedLedgerWriter.ingestInTx(db, signal)
        check(result is UnifiedLedgerWriter.ItemOutcome.Inserted)
        audit(db, event, token, "insert", result.entity.id, smsDigest)
        if (!credit) BankWalletMatcher.linkPendingAlipayOrder(db, event, result.entity.id)
        return result.entity.id
    }

    private suspend fun refund(db: AppDatabase, card: Long, event: BankMovement, token: String): Pair<Outcome, Long> {
        val dao = db.transactionDao()
        val origin = event.channel?.let { channel ->
            val paid = dao.findByAmountWithin(event.amountCents,
                event.occurredAt - TimeWindows.refundWindowMs(), event.occurredAt).filter { it.accountId == card }
            BankWalletMatcher.refundOrigin(db, paid, event.amountCents, event.merchantRaw, channel)
        }
        val result = AccountRefundLedger.recordInTx(db, AccountRefundLedger.Request(
            accountId = card, amountCents = event.amountCents, occurredAt = event.occurredAt,
            title = event.merchantRaw.ifBlank { event.bank.label } + "退款", merchantHint = event.merchantRaw,
            dedupHash = token, captureSource = CaptureSource.BANK_APP_NOTIF, packageName = event.bank.packageName,
            requireBillEvidence = true, anchorOriginId = origin?.id?.takeIf { dao.findRefundsOf(it).isEmpty() },
        ))
        return when (result) {
            is AccountRefundLedger.Result.Linked -> Outcome.INSERTED to result.refundTxId
            is AccountRefundLedger.Result.NeedsReview -> Outcome.HELD to result.refundTxId
            is AccountRefundLedger.Result.Unmatched -> Outcome.HELD to 0L
            is AccountRefundLedger.Result.Duplicate -> Outcome.REPLAY to 0L
        }
    }

    suspend fun ignore(db: AppDatabase, key: String): Boolean = UnifiedLedgerWriter.withIngestLock(db) {
        if (!owns(key) || db.transactionDao().review(key)?.resolved != false) return@withIngestLock false
        db.transactionDao().resolveReview(key, 0L)
        true
    }

    suspend fun resolve(db: AppDatabase, key: String, mergeId: Long?, choice: Long? = null): Boolean =
        UnifiedLedgerWriter.withIngestLock(db) {
            val dao = db.transactionDao()
            val review = dao.review(key)?.takeIf { owns(key) && !it.resolved } ?: return@withIngestLock false
            val event = movement(review)
            val token = key.substringAfterLast(':')
            val cards = choices(event, db.accountDao().getEnabled())
            val id = if (mergeId != null) {
                val tx = matches(db, review).singleOrNull { it.id == mergeId } ?: return@withIngestLock false
                val channel = if (cards.none { it.id == tx.accountId || it.id == tx.targetAccountId }) {
                    val card = cards.singleOrNull { it.id == review.accountId } ?: return@withIngestLock false
                    BankWalletMatcher.moveToCard(db, tx, card.id, event)
                } else event.channel
                audit(db, event.copy(channel = channel), token, "confirmed", tx.id)
                tx.id
            } else {
                val selected = if (review.accountId == 0L) choice else review.accountId
                val card = cards.singleOrNull { it.id == selected } ?: return@withIngestLock false
                if (dao.findByDedupHash(token) != null) return@withIngestLock false
                if (event.kind == Kind.REFUND) refund(db, card.id, event, token).second
                else insert(db, card.id, event, token)
            }
            dao.resolveReview(key, id)
            true
        }

    private suspend fun audit(
        db: AppDatabase, event: BankMovement, token: String, action: String, id: Long?, smsDigest: String? = null,
    ) {
        val kind = "BANK_" + event.kind.name
        val dao = db.rawCaptureEventDao()
        // 人工确认后保留原回执的摘要，用于识别随后到来的重发。
        val digest = smsDigest ?: if (isSms(token)) dao.recentNotifications(
            event.occurredAt, event.occurredAt, event.amountCents, kind,
        ).smsDigestFor(token) else null
        dao.insert(RawCaptureEventEntity(
            eventKind = kind, source = CaptureSource.BANK_APP_NOTIF,
            packageName = if (isSms(token)) SMS_SOURCE else event.bank.packageName,
            parsedAmountCents = event.amountCents,
            rawTextSanitized = "notice=$token channel=${event.channel?.name ?: "-"} decision=$action" +
                digest?.let { " sms=$it" }.orEmpty(),
            linkedTransactionId = id, capturedAt = event.occurredAt,
        ))
    }
}
