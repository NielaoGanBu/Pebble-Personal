package com.quietledger.app.core.engine.budget

import com.quietledger.app.core.model.Account
import com.quietledger.app.core.model.AccountKind

/**
 * SPEC §4.2 总净资产口径：`SUM(ASSET.balanceCents) - SUM(LIABILITY.balanceCents)`。`balanceCents` 恒非负，负债存正数表示待还；
 * 只有 `isEnabled && isIncludedInNetWorth && balanceCents != null` 参与汇总，未校准与已关闭账户不贡献数值。
 */
object NetWorth {
    data class Snapshot(
        val assetCents: Long, val liabilityCents: Long, val netCents: Long,
        val assetAccountCount: Int, val liabilityAccountCount: Int,
        /** 被口径排除的账户 key（按输入顺序），供 UI 提示「N 个钱包未校准」。 */
        val skippedAccountKeys: List<String>
    ) {
        val isEmpty: Boolean get() = assetAccountCount == 0 && liabilityAccountCount == 0
    }

    fun compute(accounts: Iterable<Account>): Snapshot {
        var assets = 0L
        var liabilities = 0L
        var assetCount = 0
        var liabilityCount = 0
        val skipped = ArrayList<String>()
        accounts.forEach { account ->
            val balance = account.balanceCents
            if (!account.countsInNetWorth || balance == null) { skipped += account.accountKey; return@forEach }
            if (account.kind == AccountKind.LIABILITY) { liabilities += balance; liabilityCount++ }
            else { assets += balance; assetCount++ }
        }
        return Snapshot(assets, liabilities, assets - liabilities, assetCount, liabilityCount, skipped)
    }
}
