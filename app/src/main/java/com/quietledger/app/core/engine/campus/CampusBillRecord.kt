package com.quietledger.app.core.engine.campus

import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.TxType

/** 智慧东大「交易明细」一条流水：occurredAt 取支付时间按 UTC+8 解释的 epoch，amountCents 恒正，方向由 isCredit 表达。 */
data class CampusBillRecord(
    val merchant: String, val occurredAt: Long, val amountCents: Long, val isCredit: Boolean,
    val type: TxType, val dedupHash: String, val createdTimeMillis: Long? = null,
    val source: CaptureSource = CaptureSource.NEU_CAMPUS_A11Y
) {
    init {
        require(merchant.isNotBlank()) { "商户名不可为空" }
        require(occurredAt > 0L) { "occurredAt 必须是正的 UTC 毫秒" }
        require(amountCents > 0L) { "amountCents 必须是正整数分" }
        require(dedupHash.isNotBlank()) { "去重指纹不可为空" }
    }

    /** 充值入账（`+` 号且命中关键词）判内部转账，不计收入。 */
    val isRechargeTransfer: Boolean get() = type == TxType.TRANSFER
}
