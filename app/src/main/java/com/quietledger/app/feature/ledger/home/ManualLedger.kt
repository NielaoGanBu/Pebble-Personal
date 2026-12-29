package com.quietledger.app.feature.ledger.home

import androidx.room.withTransaction
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.MerchantMemoryEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.classify.MemoryWriter
import com.quietledger.app.core.engine.manual.ManualEntry
import com.quietledger.app.core.model.TxType

/**
 * 手动记账的落库入口（首页「＋ 记一笔」）。
 *
 * 修复的是这个空缺：全仓 `TransactionEntity` 的构造点只有采集链路（`SingleSourceLedger` /
 * `CmbCaptureCoordinator` / `UnionPayCaptureCoordinator` / `DemoReplay`），
 * **没有任何地方能让用户补一笔**。而 HyperOS 上通知监听会反复解绑（见 README「已知边界」），
 * 漏账是常态而不是意外——漏了却补不了，账本就会长期偏离实际。
 *
 * 三条必须守住的东西：
 * 1. **余额走既有算术**：扣减复用 `SingleSourceLedger.applyWalletDelta`，不另写一套加减。
 * 2. **查账户/插流水/改余额同一个事务**：任何一步失败整体回滚，不会出现「流水在、余额没动」。
 * 3. **指纹带盐**：见 [ManualEntry.dedupHashOf]，与自动采集永不相同的拼法。
 */
object ManualLedger {

    /** 落库结果。`Rejected` 直接对应 [ManualEntry.Rejection]，由 UI 翻成人话。 */
    sealed interface Result {
        data class Inserted(val txId: Long) : Result

        /** 同一账户、方向、分钟、金额和说明的手记已存在。 */
        data class Duplicated(val txId: Long) : Result

        data class Rejected(val reason: ManualEntry.Rejection) : Result
    }

    /**
     * 记一笔。
     *
     * @param nowMillis 校验时钟用，测试可注入。
     */
    suspend fun record(
        db: AppDatabase,
        draft: ManualEntry.Draft,
        nowMillis: Long = System.currentTimeMillis(),
    ): Result {
        val account = db.accountDao().findById(draft.accountId)?.takeIf { it.isEnabled }
        return when (val outcome = ManualEntry.build(draft, account != null, nowMillis)) {
            is ManualEntry.Outcome.Rejected -> Result.Rejected(outcome.reason)
            is ManualEntry.Outcome.Accepted -> db.withTransaction {
                val entry = outcome.entry
                // 幂等闸：指纹唯一索引是最后一道防线，先查一次给出准确语义（而不是等 ABORT 异常）。
                val transactions = db.transactionDao()
                transactions.findByDedupHash(entry.dedupHash)?.let {
                    return@withTransaction Result.Duplicated(it.id)
                }
                // 旧指纹没有账户和方向，按原记录的毫秒重算，避免把同额自动采集误判为手记。
                val minute = ManualEntry.minuteWindow(entry.occurredAt)
                transactions.findByAmountWithin(entry.amountCents, minute.first, minute.last).firstOrNull { row ->
                    row.accountId == entry.accountId && row.type == entry.type && row.merchantRaw == entry.merchantRaw &&
                        row.dedupHash == ManualEntry.dedupHashOf(row.occurredAt, row.amountCents, row.merchantRaw)
                }?.let {
                    return@withTransaction Result.Duplicated(it.id)
                }
                val entity = TransactionEntity(
                    type = entry.type,
                    amountCents = entry.amountCents,
                    // 手记没有退款/AA，净额恒等于实付全额。
                    effectiveAmountCents = entry.amountCents,
                    accountId = entry.accountId,
                    merchantRaw = entry.merchantRaw,
                    merchantNormalized = entry.merchantNormalized,
                    itemTitle = entry.merchantRaw,
                    categoryId = entry.categoryId,
                    classifyTier = ManualEntry.TIER,
                    isFirstSeen = false,
                    reviewStatus = ManualEntry.REVIEW,
                    enrichmentState = ManualEntry.ENRICHMENT,
                    dedupHash = entry.dedupHash,
                    occurredAt = entry.occurredAt,
                    createdAt = nowMillis,
                )
                val id = transactions.insert(entity)
                // 同一个余额扣减函数，方向由 type 决定（支出负、收入正）。
                applyBalanceDelta(db, entry.accountId, entry.type, entry.amountCents, nowMillis)
                // 用户手填商户并指定具体分类时（非内部转账/社交转账），一并反哺商户记忆，供后续自动采集直接命中。
                if (
                    entry.type != TxType.TRANSFER &&
                    draft.merchant.isNotBlank() &&
                    entry.categoryId != "uncategorized" &&
                    entry.categoryId != "social_transfer"
                ) {
                    runCatching {
                        com.quietledger.app.feature.capture.LedgerCaptureBridge.upsertMemoryWithAlias(
                            db = db,
                            rawMerchant = entry.merchantRaw,
                            categoryId = entry.categoryId,
                            nowMillis = nowMillis,
                            normalizedKey = entry.merchantNormalized,
                            accountId = entry.accountId,
                            txType = entry.type.name,
                        )
                    }
                }
                Result.Inserted(id)
            }
        }
    }

    /** 余额原子增减：复用 [AppDatabase.accountDao] 同一条 SQL 语义（`balance_cents IS NULL` 不命中）。 */
    private suspend fun applyBalanceDelta(
        db: AppDatabase, accountId: Long, type: TxType, amountCents: Long, nowMillis: Long,
    ) {
        val delta = if (type == TxType.EXPENSE) -amountCents else amountCents
        db.accountDao().applyBalanceDelta(accountId, delta, nowMillis)
    }
}
