package com.quietledger.app.feature.capture

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.BankCardLookup
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Channel
import com.quietledger.app.core.engine.ledger.AccountRefundRules
import com.quietledger.app.core.engine.fusion.CaptureRole
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.engine.wechat.WeChatBillRow
import com.quietledger.app.core.engine.wechat.WeChatPaymentDetail
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TimeWindows
import com.quietledger.app.core.model.TxType

/** 两个方向都在入账事务内运行。金额和分钟只限范围，渠道、商户、方向及一对一关系决定身份。 */
internal object WeChatCmbMatcher {
    const val BALANCE = "WECHAT_BALANCE"
    const val CALIBRATED = "WECHAT_CALIBRATED"
    const val CARD_REVIEW = "招行微信支付"
    const val BILL_REVIEW = "微信账单待核对"
    private const val MINUTE = 60_000L

    // 仅有校名的微信消费不代表充值，带有明确充值用途的记录仍按原规则处理。
    fun isCampusSale(name: String) = "东北大学" in name &&
        listOf("充值", "圈存", "圈款", "缴费服务大厅", "统一支付平台", "校园卡", "一卡通").none(name::contains)

    fun sameShop(a: String, b: String): Boolean {
        val name = MerchantNormalizer.normalize(a)
        return !AlipayCmbCrossMerger.isPlaceholderMerchant(name) && name == MerchantNormalizer.normalize(b)
    }

    // 短信和推送使用各自的送达时间，可能恰好跨过整分。原始账单仍按交易分钟精确配对。
    private fun noticeWindow(at: Long) =
        (at - TimeWindows.TRANSFER_WINDOW_MS)..(at + TimeWindows.TRANSFER_WINDOW_MS)

    private suspend fun near(db: AppDatabase, cents: Long, window: LongRange): List<TransactionEntity> {
        return db.transactionDao().findByAmountWithin(cents, window.first, window.last).filter {
            it.reviewStatus != ReviewStatus.IGNORED && it.refundOfTxId == null && it.alipayBillKey == null
        }
    }

    private fun possibleMatch(tx: TransactionEntity, review: SyncReviewEntity, notice: Boolean): Boolean {
        if (!notice && tx.occurredAt / MINUTE != review.occurredAt / MINUTE) return false
        if (sameShop(tx.merchantRaw, review.merchantRaw)) return true
        // 缺商户只能作为待核对候选，不能据此自动迁移零钱或绑定订单。
        return notice && (AlipayCmbCrossMerger.isPlaceholderMerchant(MerchantNormalizer.normalize(tx.merchantRaw)) ||
            AlipayCmbCrossMerger.isPlaceholderMerchant(MerchantNormalizer.normalize(review.merchantRaw)))
    }

    suspend fun bankMatches(
        db: AppDatabase, review: SyncReviewEntity, forBill: Boolean = true,
    ): List<TransactionEntity> {
        val cards = BankCardLookup.allCmbIds(db.accountDao().getEnabled())
        if (cards.isEmpty()) return emptyList()
        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")?.id
        return near(db, review.amountCents, noticeWindow(review.occurredAt)).filter {
            val query = it.cmbBillKey != null || it.dedupHash.startsWith("cmbq:")
            it.accountId in cards && (it.type == TxType.EXPENSE ||
                it.type == TxType.TRANSFER && campus != null && it.targetAccountId == campus) &&
                (!forBill || it.wechatBillKey == null) &&
                (query || it.paymentChannel == Channel.WECHAT.name || it.paymentChannel == Channel.TENPAY.name) &&
                it.paymentChannel in setOf("", Channel.UNKNOWN.name, Channel.TENPAY.name, Channel.WECHAT.name) &&
                possibleMatch(it, review, notice = !query)
        }
    }

    suspend fun walletMatches(db: AppDatabase, review: SyncReviewEntity): List<TransactionEntity> {
        val account = db.accountDao().findByAccountKey(PayChannel.WECHAT.accountKey)?.takeIf { it.isEnabled }
            ?: return emptyList()
        val mask = CaptureRole.PAYMENT_PAGE.bit or CaptureRole.PAYMENT_NOTIFY.bit
        val notice = !review.dedupHash.startsWith("cmbq:")
        val start = review.occurredAt / MINUTE * MINUTE
        val window = if (notice) noticeWindow(review.occurredAt) else start until (start + MINUTE)
        val confirmed = db.transactionDao().bankReviewsAt(account.id, review.amountCents, false, window.first, window.last)
            .filter { it.resolved && it.fundingHint == "微信零钱" }.mapTo(mutableSetOf()) { it.originTxId }
        return near(db, review.amountCents, window).filter {
            it.accountId == account.id && it.type == TxType.EXPENSE && it.id !in confirmed &&
                it.paymentChannel != BALANCE && it.cmbBillKey == null &&
                it.mergedRolesMask and mask != 0 &&
                (it.mergedRolesMask and CaptureRole.BANK_NOTIFY.bit == 0 || it.wechatBillKey != null) &&
                it.categoryId != PaymentIntent.SOCIAL_TRANSFER && possibleMatch(it, review, notice)
        }
    }

    /** 同一商户在钱包、银行卡均有消费时不能猜退款账户。仅对已关联招行的原单接管退款。 */
    suspend fun cardRefund(
        db: AppDatabase, rows: List<TransactionEntity>, request: AccountRefundLedger.Request,
    ): AccountRefundLedger.Result? {
        val merchant = AccountRefundRules.stripRefundWords(request.merchantHint)
        val possible = rows.filter {
            it.type == TxType.EXPENSE && it.reviewStatus != ReviewStatus.IGNORED &&
                it.amountCents >= request.amountCents && sameShop(it.merchantRaw, merchant)
        }
        if (possible.none { it.wechatBillKey != null && it.paymentChannel == Channel.WECHAT.name &&
                it.accountId != request.accountId }) return null
        val original = possible.singleOrNull()
        if (original == null || db.accountDao().findById(original.accountId)?.let { BankCardLookup.isCmbBankCard(it) } != true) {
            if (request.reportUnmatched) AccountRefundLedger.holdRefund(db, request.accountId, request.amountCents,
                request.occurredAt, request.title, request.dedupHash)
            return AccountRefundLedger.Result.Unmatched("微信退款原单待核对")
        }
        // 已有退款时仍用原有同额、时间和剩余可退额保护，避免两端重报再次加钱。
        val first = db.transactionDao().findRefundsOf(original.id).isEmpty()
        return AccountRefundLedger.recordInTx(db, request.copy(accountId = original.accountId,
            merchantHint = merchant, anchorOriginId = original.id.takeIf { first }))
    }

    /** 只新增关联，尤其不能覆盖用户已编辑的银行卡交易。 */
    suspend fun bindBill(db: AppDatabase, original: TransactionEntity, key: String) {
        check(db.transactionDao().linkPayment(original.id, Channel.WECHAT.name, wechatKey = key) == 1)
    }

    /** null 表示继续走钱包逻辑，0 表示已暂存核对或用户明确忽略。 */
    suspend fun incomingBill(
        db: AppDatabase, wallet: Long, row: WeChatBillRow, unique: Boolean,
    ): Long? {
        val dao = db.transactionDao()
        val review = WalletNotificationGuard.candidate(wallet, row.toIntent(), row.dedupHash)
            .copy(fundingHint = BILL_REVIEW)
        val prior = dao.review(review.dedupHash)
        if (prior?.resolved == true) return prior.originTxId
        val matches = bankMatches(db, review)
        if (matches.isEmpty()) return if (prior == null) null else 0L
        val original = matches.singleOrNull()
        // 曾经在整屏看到多笔，滚动后只剩一笔可见不代表冲突消失。
        if (!unique || original == null || original.paymentChannel != Channel.WECHAT.name ||
            !sameShop(original.merchantRaw, review.merchantRaw) ||
            original.occurredAt / MINUTE != review.occurredAt / MINUTE ||
            prior != null && prior.originTxId != original.id) {
            dao.addReview(review.copy(originTxId = original?.id?.takeIf { unique } ?: 0L))
            return 0L
        }
        bindBill(db, original, row.dedupHash)
        if (prior != null) dao.resolveReview(review.dedupHash, original.id)
        return original.id
    }

    suspend fun rememberBank(db: AppDatabase, tx: TransactionEntity, bankKey: String, channel: Channel) {
        if (channel == Channel.UNKNOWN || tx.cmbBillKey != null && tx.cmbBillKey != bankKey) return
        if (tx.alipayBillKey != null || tx.paymentChannel == BALANCE) return
        val source = if (tx.wechatBillKey != null || tx.paymentChannel == Channel.WECHAT.name && channel == Channel.TENPAY)
            Channel.WECHAT.name else channel.name
        if (tx.cmbBillKey != bankKey || tx.paymentChannel != source) {
            check(db.transactionDao().linkPayment(tx.id, source, bankKey = bankKey) == 1)
        }
    }

    /** null 表示没有微信候选，0 表示暂存，正数为保留的原账单。 */
    suspend fun incomingCard(
        db: AppDatabase, review: SyncReviewEntity, channel: Channel, unique: Boolean, campus: Long?,
    ): Long? {
        val candidates = walletMatches(db, review)
        if (candidates.isEmpty()) return null
        val only = candidates.singleOrNull()
        if (channel == Channel.WECHAT && unique && only != null && sameShop(only.merchantRaw, review.merchantRaw) &&
            (only.wechatBillKey == null || only.occurredAt / MINUTE == review.occurredAt / MINUTE) &&
            moveToCard(db, only, review, campus)) return only.id
        db.transactionDao().addReview(review.copy(originTxId = only?.id ?: 0L))
        return 0L
    }

    suspend fun canMove(db: AppDatabase, tx: TransactionEntity, manual: Boolean = false) =
        tx.balanceApplied && tx.aaReceivableId == null && tx.effectiveAmountCents == tx.amountCents &&
            (manual || tx.reviewStatus != ReviewStatus.USER_CONFIRMED) && db.transactionDao().findRefundsOf(tx.id).isEmpty()

    private fun billToken(row: WeChatBillRow) = WalletNotificationGuard.reviewHash(row.kind, row.dedupHash)

    /** 仅从已经挂起的双端冲突选择明细。微信先同步、银行尚无数据时，不会打开任何订单。 */
    suspend fun pendingRows(db: AppDatabase, rows: List<WeChatBillRow>): List<WeChatBillRow> {
        val dao = db.transactionDao()
        val pending = dao.reviews().filter { it.fundingHint == BILL_REVIEW || it.fundingHint == CARD_REVIEW }
        if (pending.isEmpty()) return emptyList()
        val bills = pending.filter { it.fundingHint == BILL_REVIEW }.mapTo(mutableSetOf()) { it.dedupHash }
        val cards = pending.filter { it.fundingHint == CARD_REVIEW }
        return rows.filter { row ->
            if (row.kind != PaymentKind.PAYMENT) return@filter false
            if (billToken(row) in bills) return@filter true
            val candidates = cards.filter { it.amountCents == row.amountCents && it.occurredAt / MINUTE == row.occurredAt / MINUTE &&
                sameShop(it.merchantRaw, row.title) }
            if (candidates.isEmpty()) return@filter false
            val tx = dao.findByWechatBill(row.dedupHash) ?: return@filter false
            canMove(db, tx) && walletMatches(db, candidates.first()).any { it.id == tx.id }
        }
    }

    /** 返回本次新增的零钱消费笔数。读详情时不持有写锁，回来后在同一事务内重新核对尾号和秒数。 */
    suspend fun confirmDetail(db: AppDatabase, row: WeChatBillRow, proof: WeChatPaymentDetail): Int {
        val token = billToken(row)
        val dao = db.transactionDao()
        if (proof.cardLast4 == null && dao.review(token)?.fundingHint == BILL_REVIEW) {
            return if (WalletNotificationGuard.resolve(db, token, null)) 1 else 0
        }
        UnifiedLedgerWriter.withIngestLock(db) {
            val review = dao.review(token)?.takeIf { !it.resolved && it.fundingHint == BILL_REVIEW }
            if (review != null) {
                val candidate = bankMatches(db, review).singleOrNull {
                    it.occurredAt / 1000 == proof.paidAt / 1000 &&
                        db.accountDao().findById(it.accountId)?.cardLast4 == proof.cardLast4
                } ?: return@withIngestLock
                bindBill(db, candidate, row.dedupHash)
                dao.resolveReview(token, candidate.id)
            } else {
                val tx = dao.findByWechatBill(row.dedupHash) ?: return@withIngestLock
                if (!canMove(db, tx)) return@withIngestLock
                val pending = dao.reviews().filter { it.fundingHint == CARD_REVIEW &&
                    it.amountCents == row.amountCents && it.occurredAt / MINUTE == row.occurredAt / MINUTE &&
                    walletMatches(db, it).any { candidate -> candidate.id == tx.id } }
                if (pending.isEmpty()) return@withIngestLock
                if (proof.cardLast4 == null) {
                    dao.linkPayment(tx.id, BALANCE)
                    return@withIngestLock
                }
                val bank = pending.singleOrNull {
                    it.occurredAt / 1000 == proof.paidAt / 1000 &&
                        db.accountDao().findById(it.accountId)?.takeIf { card -> card.isEnabled }?.cardLast4 == proof.cardLast4
                } ?: return@withIngestLock
                val campus = if (isCampusSale(bank.merchantRaw)) null else CmbCaptureCoordinator.campusTarget(db, bank.merchantRaw)?.id
                if (moveToCard(db, tx, bank, campus)) dao.resolveReview(bank.dedupHash, tx.id)
            }
        }
        return 0
    }

    /** 已入账的原单只迁移账户，保留原 id、指纹、分类、分摊及预算选项。 */
    suspend fun moveToCard(
        db: AppDatabase, tx: TransactionEntity, review: SyncReviewEntity, campus: Long?, manual: Boolean = false,
    ): Boolean {
        val dao = db.transactionDao()
        if (!canMove(db, tx, manual)) return false
        val accounts = db.accountDao()
        val time = review.occurredAt
        if (tx.paymentChannel != CALIBRATED) accounts.applyBalanceDelta(tx.accountId, tx.amountCents, time)
        accounts.applyBalanceDelta(review.accountId, -tx.amountCents, time)
        if (campus != null) accounts.applyBalanceDelta(campus, tx.amountCents, time)
        dao.updateCrossSourceMerge(tx.id, if (campus == null) TxType.EXPENSE else TxType.TRANSFER,
            if (campus == null) tx.effectiveAmountCents else 0L, review.accountId, campus, tx.merchantRaw,
            tx.merchantNormalized, tx.itemTitle, tx.orderId, EnrichmentState.ENRICHED,
            tx.mergedRolesMask or CaptureRole.BANK_NOTIFY.bit)
        if (campus != null) dao.updateClassification(tx.id, PaymentIntent.SOCIAL_TRANSFER, tx.classifyTier,
            tx.reviewStatus, tx.isFirstSeen)
        // 银行通知的事件令牌不能占用随后交易查询的正式指纹。
        val bankKey = review.dedupHash.takeIf { it.startsWith("cmbq:") }
        check(dao.linkPayment(tx.id, Channel.WECHAT.name, bankKey = bankKey) == 1)
        if (bankKey == null) dao.addReview(review.copy(originTxId = tx.id, resolved = true))
        if (!manual && tx.occurredAt != time) dao.updateOccurredAt(tx.id, time)
        return true
    }
}
