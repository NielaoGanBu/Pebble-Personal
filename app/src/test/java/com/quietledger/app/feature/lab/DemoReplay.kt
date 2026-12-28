package com.quietledger.app.feature.lab
import androidx.room.withTransaction
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.BankCardLookup
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.campus.CampusBillParser; import com.quietledger.app.core.engine.campus.CampusBillRecord
import com.quietledger.app.core.engine.campus.LegacyCampusTransfers
import com.quietledger.app.core.engine.classify.Classification; import com.quietledger.app.core.engine.classify.Classifier
import com.quietledger.app.core.engine.classify.MerchantNormalizer; import com.quietledger.app.core.engine.classify.RuleLoader
import com.quietledger.app.core.engine.notify.CmbParser; import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.CaptureDecision; import com.quietledger.app.core.engine.payment.PaymentRouter
import com.quietledger.app.core.model.DedupHash; import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.model.TimeWindows; import com.quietledger.app.feature.capture.SingleSourceLedger
/**
 * 回放结果：逐来源条数与总入库数，供设置页 toast 与后续阶段核对（真实解析、真实入库）。
 * `campus` 是**实际入库**的校园笔数，`campusTotal` 是夹具解析出的总笔数（解析全丢时不再误报「34 笔已入库」）。
 * `cmb` 是招行侧**真实入库**的笔数（3 笔样本）；充值对端只是内存候选，不落库，见 [DemoReplay.replay] KDoc。
 * `rechargePending` 是「充值/圈款」找不到对端而按 SPEC §4.2 拒收的笔数（对齐阶段 11 `UnionPayOutcome.Skipped`）。
 */
data class ReplayResult(
    val campus: Int, val campusTotal: Int, val cmb: Int, val wechat: Int, val inserted: Int,
    val rechargePending: Int = 0,
) {
    val summary: String
        get() = buildString {
            append("回放完成：校园卡解析 $campusTotal / 入库 $campus 笔 · 招行 $cmb 笔 · 微信 $wechat 笔，")
            append("新增入库 $inserted 笔")
            if (rechargePending > 0) append("；充值待人工确认 $rechargePending 笔")
        }
}
/**
 * 测试专用回放。仅使用合成交易，随单元测试编译，不参与 APK 打包。
 * 交给真实 [CampusBillParser] / [CmbParser] / [PaymentRouter] 解析后按线上路径入库；
 * `dedup_hash` 唯一索引兜底，重复回放不翻倍。夹具只读，运行时不改盘上文件。
 */
object DemoReplay {
    /** 每项 `商户|支付时间|带符号金额`。四笔充值，另配不同日期的日常消费。 */
    private val CAMPUS = List(34) { index ->
        val day = java.time.LocalDate.of(2024, 1, 1).plusDays(index.toLong())
        if (index % 10 == 0) "测试校园卡充值|$day 09:00:00|+100.00元"
        else "示例食堂窗口|$day 12:00:00|-6.00元"
    }
    private val CMB = listOf(
        "招商银行 您尾号0000的账户扣款人民币10.01元，交易商户：拼多多平台商户",
        "招商银行 您尾号0000的账户扣款人民币238.00元，交易商户：京东商城",
        "招商银行 您尾号0000的账户扣款人民币12.50元，交易商户：瑞幸咖啡",
    )
    private val WECHAT = listOf(
        "支付成功 ¥18.00 商户名称：瑞幸咖啡 支付方式：零钱",
        "支付成功 ¥6.50 商户名称：蜜雪冰城 支付方式：零钱通",
    )
    val campusCount: Int get() = CAMPUS.size
    val cmbCount: Int get() = CMB.size
    /** 夹具 → 页面同构文本流（商户 / 双时间字段 / 金额），交给真实解析器。 */
    fun campusTexts(fixture: List<String> = CAMPUS): List<String> = fixture.flatMap { line ->
        val parts = line.split('|')
        require(parts.size == 3) { "夹具行格式非法：$line" }
        listOf(parts[0], "创建时间: ${parts[1]}\n支付时间: ${parts[1]}", parts[2])
    }
    /**
     * 回放：招行样本 + 校园卡（解析 → 分类 → 入库 → 记账）+ 微信三路，全部走线上同一套代码。
     *
     * **段序是语义**：招行样本必须先落库，后面的校园段才有真实候选可查；反过来则对端恒缺失。
     *
     * **充值对端口径（S18R-7）**：演示没有真实的银行卡扣款推送，因此按夹具充值时刻构造**内存虚拟候选**
     * （`occurredAt + 30s`，账户为招行）并入 [rechargeCounterpartAccount] 的匹配池 —— **绝不落库**。
     * 落一笔 `EXPENSE` 会让同一笔钱在招行侧被扣两次，且把内部转账错记成支出、虚增净支出
     * （违背 SPEC §4.2「内部转账不计净支出」与 §3.1「同金额充值自动合并去重」）。
     * 招行侧对每笔充值只由那条 `TRANSFER` 记一次 −金额。
     * 演示回放的 `rechargePending` 恒为 0；线上真实数据缺对端时仍按「不猜」计入 `pending` 不落库。
     */
    suspend fun replay(db: AppDatabase, rulesJson: String, nowMillis: Long = System.currentTimeMillis()): ReplayResult {
        val classifier = Classifier(RuleLoader.parse(rulesJson), memories(db))
        val allAccounts = db.accountDao().getAll()
        val campus = allAccounts.firstOrNull { it.accountKey == NEU_CAMPUS }
        val cmb = BankCardLookup.findDefaultCmb(allAccounts)
        var campusIn = 0; var cmbIn = 0; var pending = 0
        val parsed = CampusBillParser.parseNodes(campusTexts())
        val recharges = parsed.filter { it.type == TxType.TRANSFER }
        // 演示用的「银行卡扣款」内存候选（S18R-7）：只在匹配池里存在，**不写库**。
        // 已有真实对端时不再造虚拟候选，避免出现双候选 → singleOrNull() 为 null → 误判 pending。
        val virtualDebits = if (cmb != null && campus != null) recharges.mapIndexedNotNull { index, record ->
            if (rechargeCounterpartAccount(db, campus.id, record) != null) null
            else VirtualDebit(VIRTUAL_DEBIT_BASE_ID - index, record.occurredAt + RECHARGE_OFFSET_MS,
                record.amountCents, cmb.id)
        } else emptyList()
        db.withTransaction {
            if (cmb != null) CMB.forEachIndexed { index, sample ->
                val event = CmbParser.parse(NotificationPayload(PackageWhitelist.CMB, text = sample,
                    postTime = nowMillis - (index + 1) * HOUR_MS)).firstOrNull() ?: return@forEachIndexed
                val verdict = classifier.classify(event.merchantRaw, event.amountCents, event.occurredAt)
                val hash = DedupHash.txHash(event.occurredAt, event.amountCents, event.merchantRaw)
                if (insert(db, cmb.id, TxType.EXPENSE, event.amountCents, event.merchantRaw, verdict,
                        hash, event.occurredAt, nowMillis)) cmbIn++
            }
            if (campus != null) parsed.forEach { record ->
                val verdict = classifier.classify(record.merchant, record.amountCents, record.occurredAt)
                // 充值/圈款是「银行卡 → 校园卡」的内部转账：必须先找到出账对端，否则会落成无对端 TRANSFER
                // （balanceMoves 返回空 → 静默漏账，阶段 11 仲裁 S11-1 已定性为高危）。找不到就计入待确认。
                val counterpart = if (record.type == TxType.TRANSFER)
                    rechargeCounterpartAccount(db, campus.id, record, virtualDebits) else null
                if (record.type == TxType.TRANSFER && counterpart == null) { pending++; return@forEach }
                // SPEC §4.2 方向：`accountId` 是转出侧、`targetAccountId` 是转入侧。
                // 充值真实资金流是「银行卡出 → 校园卡进」，故 TRANSFER 行必须挂在对端（银行卡）名下。
                val from = if (record.type == TxType.TRANSFER) requireNotNull(counterpart) else campus.id
                val to = if (record.type == TxType.TRANSFER) campus.id else null
                if (insert(db, from, record.type, record.amountCents, record.merchant, verdict,
                        record.dedupHash, record.occurredAt, nowMillis, to)) campusIn++
            }
        }
        var wechat = 0
        WECHAT.forEachIndexed { index, sample ->
            val payload = NotificationPayload(PackageWhitelist.WECHAT, text = sample,
                postTime = nowMillis - (index + 1) * HALF_HOUR_MS)
            PaymentRouter.routeAll(payload).filterIsInstance<CaptureDecision.DirectRecord>().forEach { decision ->
                if (SingleSourceLedger.recordIntent(db, decision.intent) != null) wechat++
            }
        }
        return ReplayResult(campusIn, parsed.size, cmbIn, wechat, campusIn + cmbIn + wechat, pending)
    }
    /**
     * 找「同金额、±120s、不同账户」的出账对端账户 id（[LegacyCampusTransfers.matchRechargeCounterparts] 的窗口与金额规则），
     * 多候选/无候选一律返回 null（不猜，交由人工确认）。
     *
     * 候选 = 已入库的真实出账（白名单 `tx.type == EXPENSE`，S18R-9：`INCOME` 不是出账对端）
     * + [virtual] 里演示用的内存虚拟扣款。虚拟候选不落库，只在本次匹配池里参与配对（S18R-7）。
     */
    private suspend fun rechargeCounterpartAccount(
        db: AppDatabase, campusAccountId: Long, record: CampusBillRecord,
        virtual: List<VirtualDebit> = emptyList(),
    ): Long? {
        val stored = db.transactionDao()
            .findByAmountWithin(record.amountCents, record.occurredAt - WINDOW_MS, record.occurredAt + WINDOW_MS)
            .filter { it.accountId != campusAccountId && it.type == TxType.EXPENSE }
            .map { StoredDebit(LegacyCampusTransfers.DebitCandidate(it.id, it.occurredAt, it.amountCents), it.accountId) }
        val ghosts = virtual
            .filter { it.occurredAt in (record.occurredAt - WINDOW_MS)..(record.occurredAt + WINDOW_MS) }
            .map { StoredDebit(LegacyCampusTransfers.DebitCandidate(it.txId, it.occurredAt, it.amountCents), it.accountId) }
        val byId = (stored + ghosts).associateBy { it.candidate.txId }
        val match = LegacyCampusTransfers.matchRechargeCounterparts(
            RECHARGE_SELF_ID, record.occurredAt, record.amountCents,
            byId.values.map { it.candidate }).singleOrNull() ?: return null
        return byId[match.debitTxId]?.accountId
    }
    /** 候选对端：`candidate` 的 id 在真实库里是交易主键，虚拟扣款用负值占位（不可能与真实行冲突）。 */
    private data class StoredDebit(val candidate: LegacyCampusTransfers.DebitCandidate, val accountId: Long)
    /** 演示用虚拟扣款（不落库）：金额/时间/所属账户，用于给充值行配一个「银行卡出账」对端。 */
    private data class VirtualDebit(
        val txId: Long, val occurredAt: Long, val amountCents: Long, val accountId: Long,
    )
    /** 一键清空演示流水（含 AA 关联），余额回到未校准；只动交易侧，不碰账户与分类种子。 */
    suspend fun clear(db: AppDatabase) = db.withTransaction {
        // 先解引用再删：`refund_of_tx_id` 是 RESTRICT 自引用外键，有退款行时直接删会被外键打断。
        db.openHelper.writableDatabase.execSQL("UPDATE transactions SET refund_of_tx_id = NULL, aa_receivable_id = NULL")
        db.openHelper.writableDatabase.execSQL("DELETE FROM aa_receivables")
        db.openHelper.writableDatabase.execSQL("DELETE FROM transactions")
        db.openHelper.writableDatabase.execSQL("UPDATE accounts SET balance_cents = NULL")
    }
    /** 落库并记账；`TRANSFER` 必须有转入侧，否则拒绝静默自转（净额 0 会掩盖丢账）。 */
    private suspend fun insert(
        db: AppDatabase, accountId: Long, type: TxType, cents: Long, merchant: String,
        verdict: Classification, dedupHash: String, occurredAt: Long, nowMillis: Long,
        targetAccountId: Long? = null,
    ): Boolean {
        // `targetAccountId ?: accountId` 会让 TRANSFER 两侧同账户、净额恒 0 —— 宁可抛也不静默丢账。
        val target = if (type == TxType.TRANSFER) requireNotNull(targetAccountId) { "TRANSFER 缺少转入账户" }
        else targetAccountId
        if (db.transactionDao().findByDedupHash(dedupHash) != null) return false
        val entity = TransactionEntity(
            type = type, amountCents = cents, effectiveAmountCents = cents, accountId = accountId,
            targetAccountId = target,
            merchantRaw = merchant, merchantNormalized = MerchantNormalizer.normalize(merchant),
            itemTitle = merchant, categoryId = verdict.categoryId, classifyTier = verdict.tier,
            isFirstSeen = verdict.isFirstSeen, reviewStatus = verdict.reviewStatus,
            enrichmentState = EnrichmentState.RAW, dedupHash = dedupHash,
            occurredAt = occurredAt, createdAt = occurredAt.coerceAtMost(nowMillis))
        val id = runCatching { db.transactionDao().insert(entity) }.getOrNull() ?: return false
        // TRANSFER 双向记账（SPEC §4.2）：转出侧 -cents、转入侧 +cents，只记一侧会静默漏账。
        // 统一遵守「未校准账户（balance_cents IS NULL）不参与加减」口径。
        val moves = if (type == TxType.TRANSFER) listOf(accountId to -cents, (targetAccountId ?: accountId) to cents)
        else listOf(accountId to if (type == TxType.EXPENSE) -cents else cents)
        moves.forEach { (account, delta) ->
            db.accountDao().applyBalanceDelta(account, delta, nowMillis)
        }
        return id > 0L
    }
    private suspend fun memories(db: AppDatabase): Map<String, String> =
        db.openHelper.readableDatabase.query("SELECT merchant_normalized, category_id FROM merchant_memory")
            .use { c -> buildMap { while (c.moveToNext()) put(c.getString(0), c.getString(1)) } }
    private const val NEU_CAMPUS = "NEU_CAMPUS"
    private const val HOUR_MS = 3_600_000L; private const val HALF_HOUR_MS = 1_800_000L
    /** 充值对端匹配窗口（SPEC §3.1 的 ±120s）。 */
    private const val WINDOW_MS = TimeWindows.TRANSFER_WINDOW_MS
    /** 充值行尚未入库，自身 id 用不可能被占用的负值占位。 */
    private const val RECHARGE_SELF_ID = -1L
    /** 虚拟扣款相对充值行的偏移：30s（落在 ±120s 窗口内，且与 3 笔模拟样本时间区分开）。 */
    private const val RECHARGE_OFFSET_MS = 30_000L
    /** 虚拟扣款候选的 id 基址（负值，保证与真实主键及 [RECHARGE_SELF_ID] 都不冲突）。 */
    private const val VIRTUAL_DEBIT_BASE_ID = -1_000_000L
}
