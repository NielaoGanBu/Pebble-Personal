package com.quietledger.app.feature.capture.accessibility

import com.quietledger.app.core.database.dao.TransactionDao
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.privacy.SensitiveText

/** 在本轮入账事务内重新挂起已删除的合并项。商户只取本次匹配到的账单，不从已删流水或历史样本恢复。 */
internal suspend fun TransactionDao.reopenScannedReview(
    prior: SyncReviewEntity, accountId: Long?, amountCents: Long, isCredit: Boolean, merchant: String,
): Boolean {
    if (prior.accountId != accountId || prior.amountCents != amountCents || prior.isCredit != isCredit) return false
    if (reopenOrphanedReview(prior.dedupHash, prior.accountId) != 1) return false
    val fresh = merchant.trim().takeUnless(SensitiveText::isSensitive).orEmpty()
    if (prior.merchantRaw != fresh) {
        removeReview(prior.dedupHash)
        check(addReview(prior.copy(merchantRaw = fresh, resolved = false, originTxId = 0L)) != -1L)
    }
    return true
}
