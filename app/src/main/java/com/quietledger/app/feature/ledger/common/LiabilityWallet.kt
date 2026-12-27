package com.quietledger.app.feature.ledger.common

import com.quietledger.app.core.model.Account
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.Money

/**
 * SPEC §1.1 / §7 花呗负债卡口径：`isEnabled = false` 时不进钱包网格；启用后作为第 5 张卡，
 * 标签「待还」、数值用 red、`balanceCents` 仍存正数（由 `AccountKind.LIABILITY` 在净资产里做减法）。
 * 本对象只做纯文本映射，不碰 Compose，便于 JVM 单测直接核对。
 */
object LiabilityWallet {

    /** 冻结令牌 `components.walletCard.states.liability`：标签由「余额」改为「待还」。 */
    const val LABEL = "待还"

    /** 未自动采集时的 11sp 副标题（SPEC §1.1 Phase 1–3 手动维护提示）。 */
    const val MANUAL_HINT = "手动维护 · 自动采集 Phase 4"

    /** 可进网格的负债账户：仅已启用的花呗；默认关闭时留空，收进「管理账户」（[HomeScreen] 的 AccountManageSheet）。 */
    fun visible(accounts: Iterable<Account>): List<Account> = accounts
        .filter { it.isEnabled && it.kind == AccountKind.LIABILITY && it.type == AccountType.ALIPAY_HUABEI }
        .sortedBy { it.id }

    /** 金额前缀：负债卡「待还 」，资产卡空串（数值本身仍为正）。 */
    fun amountPrefix(isLiability: Boolean): String = if (isLiability) "$LABEL " else ""

    /** 完整金额文案：`待还 ¥300.00` / `¥300.00`；未校准返回 null。 */
    fun amountText(balanceCents: Long?, isLiability: Boolean): String? =
        balanceCents?.let { amountPrefix(isLiability) + "¥" + Money.format(it) }

    fun subtitle(account: Account): String = if (account.type == AccountType.ALIPAY_HUABEI) MANUAL_HINT else ""
}
