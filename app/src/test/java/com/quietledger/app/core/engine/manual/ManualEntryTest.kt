package com.quietledger.app.core.engine.manual

import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.TxType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 手动记账的纯规则回归。
 *
 * 这里钉死四件事，每一件都对应一个「看起来能用其实会出事」的隐患：
 * 1. 指纹与自动采集**必须**不同（否则手记与采集互相顶掉，表现为「记了没进账」）；
 * 2. 手记行的审核状态是 `USER_CONFIRMED`（不进收件箱，也不许被补全推翻）；
 * 3. 金额为 0 / 负数 / 未来时间一律拒绝；
 * 4. 商户留空时有可读兜底，不写空串。
 */
class ManualEntryTest {

    private val now = 1_800_000_000_000L

    private fun draft(
        cents: Long = 999L,
        type: TxType = TxType.EXPENSE,
        accountId: Long = 1L,
        categoryId: String = "dining",
        merchant: String = "二食堂",
        occurredAt: Long = now - 1_000L,
    ) = ManualEntry.Draft(cents, type, accountId, categoryId, merchant, occurredAt)

    private fun accepted(d: ManualEntry.Draft) =
        ManualEntry.build(d, accountExists = true, nowMillis = now) as ManualEntry.Outcome.Accepted

    private fun rejected(d: ManualEntry.Draft, accountExists: Boolean = true) =
        (ManualEntry.build(d, accountExists, now) as ManualEntry.Outcome.Rejected).reason

    // ---- 1. 指纹隔离：最容易被忽略、后果最隐蔽的一条 ----

    /** 手记指纹必须与「自动采集用同参数算出来的指纹」不同，否则两条链路会互相顶掉。 */
    @Test
    fun testDedupHashDiffersFromAutoCapture() {
        val at = now - 1_000L
        val auto = DedupHash.txHash(at, 999L, "二食堂")
        val manual = accepted(draft(occurredAt = at)).entry.dedupHash
        assertNotEquals("手记指纹必须与自动采集不同", auto, manual)
        assertNotEquals(ManualEntry.dedupHashOf(at, 999L, "二食堂"), manual)
    }

    /** 同一毫秒、同一金额、不同商户的两笔手记是两条独立记录（盐不能吃掉标题）。 */
    @Test
    fun testDedupHashKeepsTitleDistinct() {
        val a = accepted(draft(merchant = "二食堂")).entry.dedupHash
        val b = accepted(draft(merchant = "三食堂")).entry.dedupHash
        assertNotEquals(a, b)
    }

    /** 指纹稳定：同参数两次结果一致（回归「盐里掺了随机值」这类写法）。 */
    @Test
    fun testDedupHashIsStable() {
        val d = draft(cents = 500L, merchant = "超市")
        assertEquals(accepted(d).entry.dedupHash, accepted(d).entry.dedupHash)
    }

    @Test
    fun testDedupUsesAccountDirectionAndCalendarMinute() {
        val at = now - 60_000L
        val d = draft(merchant = "  ", occurredAt = at)
        val hash = accepted(d).entry.dedupHash
        val retry = accepted(d.copy(merchant = "", occurredAt = at + 59_999L)).entry
        assertEquals(hash, retry.dedupHash)
        assertEquals(at + 59_999L, retry.occurredAt)
        assertNotEquals(hash, accepted(d.copy(occurredAt = at - 1L)).entry.dedupHash)
        assertNotEquals(hash, accepted(d.copy(accountId = 2L)).entry.dedupHash)
        assertNotEquals(hash, accepted(d.copy(type = TxType.INCOME)).entry.dedupHash)
    }

    // ---- 2. 审核状态与分类层级 ----

    @Test
    fun testReviewStatusIsUserConfirmed() {
        assertEquals(com.quietledger.app.core.model.ReviewStatus.USER_CONFIRMED, ManualEntry.REVIEW)
    }

    @Test
    fun testAcceptedCarriesChosenCategory() {
        val entry = accepted(draft(categoryId = "shopping")).entry
        assertEquals("shopping", entry.categoryId)
    }

    // ---- 3. 非法输入一律拒绝 ----

    @Test
    fun testRejectsZeroAmount() {
        assertEquals(ManualEntry.Rejection.AMOUNT_NOT_POSITIVE, rejected(draft(cents = 0L)))
    }

    @Test
    fun testRejectsNegativeAmount() {
        assertEquals(ManualEntry.Rejection.AMOUNT_NOT_POSITIVE, rejected(draft(cents = -100L)))
    }

    /** 转账要选两个账户，表单里不做，因此类型必须被拒而不是悄悄按支出处理。 */
    @Test
    fun testRejectsTransferType() {
        assertEquals(ManualEntry.Rejection.TYPE_NOT_ALLOWED, rejected(draft(type = TxType.TRANSFER)))
    }

    @Test
    fun testRejectsMissingAccount() {
        assertEquals(ManualEntry.Rejection.ACCOUNT_MISSING,
            ManualEntry.build(draft(), accountExists = false, nowMillis = now).let {
                (it as ManualEntry.Outcome.Rejected).reason
            })
    }

    @Test
    fun testRejectsBlankCategory() {
        assertEquals(ManualEntry.Rejection.CATEGORY_BLANK, rejected(draft(categoryId = "  ")))
    }

    /** 未来时间会记出一笔「用户看不到」的幽灵账，必须拒。 */
    @Test
    fun testRejectsFutureTime() {
        assertEquals(ManualEntry.Rejection.TIME_INVALID, rejected(draft(occurredAt = now + 10 * 60_000L)))
    }

    /** 60 秒内的时钟偏差要容忍：个别机型时钟略快，不该因此记不上账。 */
    @Test
    fun testToleratesSmallClockSkew() {
        val entry = accepted(draft(occurredAt = now + 30_000L)).entry
        assertTrue(entry.amountCents > 0L)
    }

    @Test
    fun testRejectsNonPositiveTime() {
        assertEquals(ManualEntry.Rejection.TIME_INVALID, rejected(draft(occurredAt = 0L)))
    }

    // ---- 4. 商户兜底 ----

    @Test
    fun testBlankMerchantFallsBackToReadableTitle() {
        val entry = accepted(draft(merchant = "   ")).entry
        assertEquals(ManualEntry.FALLBACK_TITLE, entry.merchantRaw)
        assertTrue("兜底标题必须能被归一化", entry.merchantNormalized.isNotBlank())
    }

    /**
     * 商户名归一化走与分类器同一个函数，否则手记的商户永远命中不了 `merchant_memory`。
     *
     * 注意断言的期望值要按「先 trim 再归一化」算：[ManualEntry.build] 会先 `trim()`，
     * 这样 `removePrefix("微信支付")` 才不会被前导空格挡住。直接拿带空格的原文去算会得到不同结果，
     * 那是测试写错，不是实现错。
     */
    @Test
    fun testMerchantIsNormalizedLikeClassifier() {
        val raw = "  微信支付  二食堂  "
        val entry = accepted(draft(merchant = raw)).entry
        assertEquals(
            com.quietledger.app.core.engine.classify.MerchantNormalizer.normalize(raw.trim()),
            entry.merchantNormalized,
        )
        // 去掉「微信支付」前缀与多余空格后应当是干净的商户名。
        assertEquals("二食堂", entry.merchantNormalized)
        assertFalse(entry.merchantNormalized.contains("  "))
    }

    // ---- 5. 收入方向 ----

    @Test
    fun testIncomeAccepted() {
        val entry = accepted(draft(type = TxType.INCOME)).entry
        assertEquals(TxType.INCOME, entry.type)
    }

    /** 只有支出与收入两种可手记。 */
    @Test
    fun testAllowedTypesAreExactlyExpenseAndIncome() {
        assertEquals(setOf(TxType.EXPENSE, TxType.INCOME), ManualEntry.ALLOWED_TYPES)
    }
}
