package com.quietledger.app.feature.widget

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.database.entity.BudgetConfigEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.budget.BudgetCalculator
import com.quietledger.app.core.engine.budget.BudgetPeriod
import com.quietledger.app.core.engine.budget.NetWorth
import com.quietledger.app.core.model.Account
import com.quietledger.app.core.model.BudgetConfig
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId

data class WidgetSnapshot(
    val hasBudget: Boolean,
    val quotaDisplayCents: Long,
    val overspentCents: Long,
    val usedPercent: Int,
    val remainingDays: Int,
    val netWorthCents: Long,
    val pendingCount: Int,
)

/**
 * 桌面小组件纯本地快照计算：严格复用 [BudgetCalculator]、[NetWorth] 与 [LedgerZone]，不新增任何算账口径。
 */
object LedgerWidgetSnapshot {

    suspend fun load(
        db: AppDatabase,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = LedgerZone.current,
    ): WidgetSnapshot {
        val accounts = db.accountDao().getAll().map { it.toDomain() }
        val budgets = db.ledgerExtrasDao().getAllBudgetConfigs().map { it.toDomain() }
        val month = LedgerZone.yearMonthOf(nowMillis)
        val monthStart = month.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val monthEnd = month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val monthTxs = db.transactionDao().findBetween(monthStart, monthEnd - 1L).map { it.toDomain() }
        val pendingCount = db.transactionDao().findByReviewStatus(ReviewStatus.PENDING).size + db.transactionDao().reviews().size
        return compute(accounts, budgets, monthTxs, pendingCount, nowMillis, zone)
    }

    fun compute(
        accounts: List<Account>,
        budgets: List<BudgetConfig>,
        monthTxs: List<Transaction>,
        pendingCount: Int,
        nowMillis: Long,
        zone: ZoneId = LedgerZone.current,
    ): WidgetSnapshot {
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        val period = BudgetPeriod.of(YearMonth.from(today).toString(), today.dayOfMonth)
        val monthStart = today.withDayOfMonth(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val dayStart = today.atStartOfDay(zone).toInstant().toEpochMilli()
        val dayEnd = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

        val expenses = monthTxs.filter {
            it.type == TxType.EXPENSE && it.reviewStatus != ReviewStatus.IGNORED && !it.excludeFromBudget
        }
        val before = expenses.filter { it.occurredAt in monthStart until dayStart }.sumOf { it.effectiveAmountCents }
        val inDay = expenses.filter { it.occurredAt in dayStart until dayEnd }.sumOf { it.effectiveAmountCents }
        val quota = BudgetCalculator.calculate(period, budgets, before, inDay,
            expenses.filter { it.monthlySpread && it.occurredAt in dayStart until dayEnd }.sumOf { it.effectiveAmountCents })
        val netWorthCents = NetWorth.compute(accounts).netCents

        return when (quota) {
            is BudgetCalculator.Outcome.Ready -> {
                val pool = (quota.config.monthlyLimitCents - quota.config.fixedReserveCents).coerceAtLeast(1L)
                val usedPct = (((quota.spentBeforeTodayCents + quota.spentTodayCents) * 100L) / pool)
                    .toInt().coerceIn(0, 100)
                WidgetSnapshot(
                    hasBudget = true,
                    quotaDisplayCents = quota.displayQuotaCents.coerceAtLeast(0L),
                    overspentCents = quota.overspentCents,
                    usedPercent = usedPct,
                    remainingDays = quota.remainingDays,
                    netWorthCents = netWorthCents,
                    pendingCount = pendingCount,
                )
            }
            BudgetCalculator.Outcome.NotConfigured -> WidgetSnapshot(
                hasBudget = false,
                quotaDisplayCents = 0L,
                overspentCents = 0L,
                usedPercent = 0,
                remainingDays = period.remainingDays,
                netWorthCents = netWorthCents,
                pendingCount = pendingCount,
            )
        }
    }

    private fun AccountEntity.toDomain() = Account(
        id = id, name = name, type = type, kind = kind, accountKey = accountKey,
        bankName = bankName, cardLast4 = cardLast4, balanceCents = balanceCents,
        isIncludedInNetWorth = isIncludedInNetWorth, isEnabled = isEnabled, updatedAt = updatedAt,
    )

    private fun BudgetConfigEntity.toDomain() = BudgetConfig(
        monthKey = monthKey, monthlyLimitCents = monthlyLimitCents,
        fixedReserveCents = fixedReserveCents, updatedAt = updatedAt,
    )

    private fun TransactionEntity.toDomain(): Transaction {
        // 脏数据防御：历史版本可能写入「TRANSFER 但 targetAccountId 为空」的行，会触发 Transaction init 校验崩溃。
        // 这里把无法配对目标账户的 TRANSFER 降级为 EXPENSE，保证小组件加载永不因脏数据崩溃。
        val safeType = if (type == TxType.TRANSFER && targetAccountId == null) TxType.EXPENSE else type
        return Transaction(
            id = id, type = safeType, amountCents = amountCents, effectiveAmountCents = effectiveAmountCents,
            accountId = accountId,
            targetAccountId = if (safeType == TxType.TRANSFER) targetAccountId else null,
            orderId = orderId,
            merchantRaw = merchantRaw, merchantNormalized = merchantNormalized, itemTitle = itemTitle,
            categoryId = categoryId, classifyTier = classifyTier, reviewStatus = reviewStatus,
            enrichmentState = enrichmentState, refundOfTxId = refundOfTxId, aaReceivableId = aaReceivableId,
            dedupHash = dedupHash, occurredAt = occurredAt, createdAt = createdAt,
            excludeFromBudget = excludeFromBudget, excludeFromStats = excludeFromStats, monthlySpread = monthlySpread,
            balanceApplied = balanceApplied,
        )
    }
}
