package com.quietledger.app.core.engine.ledger

import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TimeWindows
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType

/**
 * SPEC §4.2 内部转账：不计净支出/净收入，只同步增减两账户余额。
 * 关键词表逐字来自 SPEC §4.2，顺序即优先级；±120s 一出一入等额匹配用 `TimeWindows.TRANSFER_WINDOW_MS`。
 */
object TransferRules {

    /** SPEC §4.2 基础内部转账关键词（不论收付方向皆判内部转账）。 */
    val transferKeywords: List<String> = listOf(
        "云闪付转账", "信用卡还款", "花呗还款", "花呗自动还款",
        "零钱提现", "零钱充值", "余额宝转入", "校园卡充值",
        "缴费服务大厅", "统一支付平台",
        "朝朝宝转入", "朝朝宝转出", "招银理财", "代销理财快赎",
        "零钱通转入", "零钱通转出", "零钱通提现", "肯特瑞小金库", "网银转款本金",
        "微信零钱充值", "支付宝-还款", "白条及金条", "行内转账", "跨行转账", "财付通-零钱通",
        "余额充值", "余额提现", "东北大学", "一卡通充值", "支付宝充值圈款",
        "朝朝宝购买", "朝朝宝赎回", "银联转账(云闪付)", "网联付款交易", "网联协议支付",
        "转账给自己"
    )

    /** 仅当入账方向（`+¥`）成立时判为「从其他钱包提现/转入银行卡」的内部转账关键词，避免 `-¥ 微信支付-外卖` 或普通收入误判。 */
    val creditTransferKeywords: List<String> = listOf(
        "网银在线钱包", "支付宝支付科技", "支付宝提现", "微信零钱提现", "财付通提现", "零钱提现", "余额宝提现",
        "余额提现", "零钱通提现", "朝朝宝转出"
    )

    /** SPEC §4.2 逐字清单；花呗还款类关键词由 [HuabeiRules] 派生复用，两处都在运行时求值无初始化循环。 */
    fun isTransferMerchant(merchant: String): Boolean =
        merchant.isNotBlank() && (HuabeiRules.isRepayment(merchant) || transferKeywords.any(merchant::contains))

    fun isTransferMerchant(merchant: String, isCredit: Boolean): Boolean =
        isTransferMerchant(merchant) || (isCredit && merchant.isNotBlank() && creditTransferKeywords.any(merchant::contains))

    /**
     * 招行卡内「存钱罐」理财（朝朝宝等）的资金形式转换：转入/转出/购买/赎回只是活期 ↔ 理财的形态切换，
     * **不改变银行卡实际余额**。典型链路：支付宝选招行卡付款 → 招行自动「朝朝宝赎回 +X」补足余额 →
     * 再「商户扣款 -X」，赎回行是内部补款动作，必须忽略，否则余额会被 +X 虚增。
     * 命中即整笔忽略（不进流水、不动余额），由采集层以 IGNORED 落库保留去重指纹防重复抓。
     */
    private val MONEY_FUND_KEYWORDS = listOf(
        "朝朝宝", "招银理财", "代销理财快赎", "朝朝盈", "日日欣", "现金宝",
        "待清算电子汇差", "招银理财有限责任公司", "享定存",
    )

    fun isMoneyFundMovement(merchant: String): Boolean =
        merchant.isNotBlank() && MONEY_FUND_KEYWORDS.any(merchant::contains)

    /** 关键词命中即判内部转账（含入账侧提现关键词），否则按符号保留原始方向。 */
    fun classifyType(merchant: String, isCredit: Boolean): TxType = when {
        isTransferMerchant(merchant, isCredit) -> TxType.TRANSFER
        isCredit -> TxType.INCOME
        else -> TxType.EXPENSE
    }

    /** 根据内部转账商户名推断本账本内的已知对手账户 key；外部钱包（如网银在线钱包）返回 null。 */
    fun inferCounterpartAccountKey(merchant: String): String? = when {
        merchant.isBlank() -> null
        HuabeiRules.isRepayment(merchant) -> "ALIPAY_HUABEI"
        merchant.contains("支付宝") || merchant.contains("余额宝") -> "ALIPAY_BALANCE"
        merchant.contains("微信") || merchant.contains("财付通") || merchant.contains("零钱") -> "WECHAT_BALANCE"
        merchant.contains("校园卡") || merchant.contains("东北大学") || merchant.contains("一卡通充值") ||
            merchant.contains("缴费服务大厅") || merchant.contains("统一支付平台") -> "NEU_CAMPUS"
        else -> null
    }

    /** ±120s 的一出一入配对；`amountCents` 严格相等，跨账户（同账户不算转账）。 */
    data class TransferCandidate(
        val txId: Long,
        val accountId: Long,
        val occurredAt: Long,
        val amountCents: Long,
        val isCredit: Boolean
    )

    data class TransferMatch(
        val outTxId: Long,
        val inTxId: Long,
        val amountCents: Long,
        val timeDeltaMs: Long
    )

    fun matchInternalTransfer(
        incoming: TransferCandidate,
        candidates: List<TransferCandidate>,
        windowMs: Long = TimeWindows.TRANSFER_WINDOW_MS
    ): List<TransferMatch> {
        if (incoming.amountCents <= 0L) return emptyList()
        return candidates
            .filter { it.txId != incoming.txId }
            .filter { it.accountId != incoming.accountId }
            .filter { it.isCredit != incoming.isCredit }
            .filter { it.amountCents == incoming.amountCents }
            .filter { TimeWindows.within(incoming.occurredAt, it.occurredAt, windowMs) }
            .map {
                val (outId, inId) = if (incoming.isCredit) it.txId to incoming.txId else incoming.txId to it.txId
                TransferMatch(outId, inId, incoming.amountCents, kotlin.math.abs(incoming.occurredAt - it.occurredAt))
            }
            .sortedWith(compareBy({ it.timeDeltaMs }, { it.outTxId }, { it.inTxId }))
    }

    /** 把一侧的 TRANSFER 归一成双账户余额变动；后端存储恒非负，方向由 `deltaCents` 符号表达。 */
    data class BalanceMove(val accountId: Long, val deltaCents: Long)

    fun balanceMoves(tx: Transaction): List<BalanceMove> {
        if (tx.type != TxType.TRANSFER) return emptyList()
        if (tx.reviewStatus == ReviewStatus.IGNORED) return emptyList()
        val target = tx.targetAccountId ?: return listOf(BalanceMove(tx.accountId, -tx.amountCents))
        return listOf(
            BalanceMove(tx.accountId, -tx.amountCents),
            BalanceMove(target, tx.amountCents)
        )
    }
}
