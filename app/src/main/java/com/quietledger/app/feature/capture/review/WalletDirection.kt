package com.quietledger.app.feature.capture.review

import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.model.TxType

/**
 * 同账户同资金方向匹配（允许与用户手工转换或跨源升级后的 TRANSFER 互通，严禁 INCOME 与 EXPENSE 反向互认）：
 * - EXPENSE（出账）：[TransactionEntity.accountId] == [accountId]，类型可为 EXPENSE 或 TRANSFER；
 * - INCOME（入账）：[TransactionEntity.accountId] == [accountId] 的 INCOME，或 [TransactionEntity.targetAccountId] == [accountId] 的 TRANSFER。
 */
internal fun matchesDirectionalWalletTx(
    existing: TransactionEntity,
    accountId: Long,
    expectedType: TxType,
): Boolean = when (expectedType) {
    TxType.EXPENSE -> existing.accountId == accountId &&
        (existing.type == TxType.EXPENSE || existing.type == TxType.TRANSFER)
    TxType.INCOME -> (existing.accountId == accountId && existing.type == TxType.INCOME) ||
        (existing.type == TxType.TRANSFER && existing.targetAccountId == accountId)
    TxType.TRANSFER -> existing.type == TxType.TRANSFER && existing.accountId == accountId
}
