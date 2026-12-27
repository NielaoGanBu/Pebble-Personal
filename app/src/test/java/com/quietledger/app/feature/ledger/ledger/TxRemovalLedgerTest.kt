package com.quietledger.app.feature.ledger.ledger

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.ledger.TxRemoval
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 删除流水的落库回归。
 *
 * **断言全部落在数据库上**：行还在不在、余额变了多少。
 * 这是项目阶段 20 复查留下的硬教训——「函数返回了对象」证明不了任何事。
 *
 * 最关键的一条不变量：**余额必须严格回滚**。只删行不退钱，账本与钱包就永久对不上。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TxRemovalLedgerTest {

    private lateinit var db: AppDatabase
    private val now = 1_800_000_000_000L

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
            .build()
        runBlocking {
            db.accountDao().upsertAccount(
                com.quietledger.app.core.database.entity.AccountEntity(
                    name = "招商银行卡",
                    type = com.quietledger.app.core.model.AccountType.BANK_CARD,
                    kind = com.quietledger.app.core.model.AccountKind.ASSET,
                    accountKey = "CMB_4601",
                    bankName = "招商银行",
                    cardLast4 = "4601",
                ),
            )
            listOf("ALIPAY_BALANCE", "NEU_CAMPUS", "ALIPAY_HUABEI").forEach { key ->
                db.accountDao().findByAccountKey(key)?.let { db.accountDao().setEnabled(it.id, true) }
            }
            // 两个账户都给余额：验证回滚必须有真实余额，null 不参与加减。
            db.openHelper.writableDatabase.execSQL(
                "UPDATE accounts SET balance_cents = 100000 WHERE account_key = 'CMB_4601'",
            )
            db.openHelper.writableDatabase.execSQL(
                "UPDATE accounts SET balance_cents = 50000 WHERE account_key = 'WECHAT_BALANCE'",
            )
        }
    }

    @After
    fun tearDown() = db.close()

    private suspend fun idOf(key: String): Long = requireNotNull(db.accountDao().findByAccountKey(key)).id

    private suspend fun balanceOf(key: String): Long? = db.accountDao().findByAccountKey(key)?.balanceCents

    private suspend fun insertTx(
        type: TxType = TxType.EXPENSE,
        cents: Long = 10_000L,
        accountId: Long,
        targetAccountId: Long? = null,
        dedup: String = "h-" + System.nanoTime(),
    ): Long = db.transactionDao().insert(
        TransactionEntity(
            type = type, amountCents = cents, effectiveAmountCents = cents,
            accountId = accountId, targetAccountId = targetAccountId,
            merchantRaw = "测试商户", merchantNormalized = "测试商户", itemTitle = "测试商户",
            categoryId = "dining", classifyTier = ClassifyTier.TIER1_MEMORY,
            reviewStatus = ReviewStatus.USER_CONFIRMED, enrichmentState = EnrichmentState.RAW,
            dedupHash = dedup, occurredAt = now - 1_000L, createdAt = now,
        ),
    )

    // ---- 核心：行真的没了，余额真的退了 ----

    @Test
    fun testDeleteExpenseRemovesRowAndRefundsBalance() = runBlocking {
        val acc = idOf("CMB_4601")
        val txId = insertTx(type = TxType.EXPENSE, cents = 10_000L, accountId = acc)
        assertEquals(1, db.transactionDao().count())

        val result = TxRemovalLedger.remove(db, txId, now)

        assertEquals("必须返回带余额回滚的结果", TxRemovalLedger.Result.RemovedWithBalance::class.java, result.javaClass)
        assertEquals("行必须被删除", 0, db.transactionDao().count())
        assertNull("findById 应查不到", db.transactionDao().findById(txId))
        assertEquals("余额必须精确退回 10000 分", 110_000L, balanceOf("CMB_4601"))
    }

    @Test
    fun testDeleteIncomeDeductsBalance() = runBlocking {
        val acc = idOf("CMB_4601")
        val txId = insertTx(type = TxType.INCOME, cents = 50_000L, accountId = acc)

        TxRemovalLedger.remove(db, txId, now)

        assertEquals("收入删除必须扣回 50000 分", 50_000L, balanceOf("CMB_4601"))
    }

    /** 转账两侧都要动：来源加回、目标减掉。 */
    @Test
    fun testDeleteTransferRestoresBothAccounts() = runBlocking {
        val cmb = idOf("CMB_4601")
        val wechat = idOf("WECHAT_BALANCE")
        val txId = insertTx(type = TxType.TRANSFER, cents = 5_000L, accountId = cmb, targetAccountId = wechat)

        TxRemovalLedger.remove(db, txId, now)

        assertEquals("来源账户加回", 105_000L, balanceOf("CMB_4601"))
        assertEquals("目标账户减掉", 45_000L, balanceOf("WECHAT_BALANCE"))
    }

    /** 未校准账户：行删掉，余额保持 null（绝不把未校准当 0 退钱）。 */
    @Test
    fun testUncalibratedAccountBalanceStaysNull() = runBlocking {
        db.openHelper.writableDatabase.execSQL(
            "UPDATE accounts SET balance_cents = NULL WHERE account_key = 'CMB_4601'",
        )
        val acc = idOf("CMB_4601")
        val txId = insertTx(cents = 9_900L, accountId = acc)

        val result = TxRemovalLedger.remove(db, txId, now)

        assertEquals("行仍要删除", 0, db.transactionDao().count())
        assertTrue("无余额可退，应返回 Removed", result is TxRemovalLedger.Result.Removed)
        assertEquals(
            TxRemovalLedger.NoBalanceReason.WALLET_UNCALIBRATED,
            (result as TxRemovalLedger.Result.Removed).reason,
        )
        assertNull("未校准的余额必须保持 null", balanceOf("CMB_4601"))
    }

    /** 有符号真实余额：余额 3000 撤销 10000 的收入，应记为 -7000 而不是夹零。 */
    @Test
    fun testBalanceNeverGoesNegativeOnRollback() = runBlocking {
        db.openHelper.writableDatabase.execSQL(
            "UPDATE accounts SET balance_cents = 3000 WHERE account_key = 'CMB_4601'",
        )
        val acc = idOf("CMB_4601")
        // 收入 10000 意味着删除时要扣 10000，而余额只有 3000。
        val txId = insertTx(type = TxType.INCOME, cents = 10_000L, accountId = acc)

        TxRemovalLedger.remove(db, txId, now)

        assertEquals("保留真实有符号负余额以保证可逆性", -7_000L, balanceOf("CMB_4601"))
    }

    // ---- 关联保护 ----

    /** 被退款行引用的原支出：拒绝，且**什么都不改**。 */
    @Test
    fun testRefundReferenceBlocksDeletion() = runBlocking {
        val acc = idOf("CMB_4601")
        val origin = insertTx(cents = 10_000L, accountId = acc)
        // 造一条指向它的退款行。
        db.transactionDao().insert(
            TransactionEntity(
                type = TxType.INCOME, amountCents = 10_000L, effectiveAmountCents = 0L,
                accountId = acc, merchantRaw = "退款", merchantNormalized = "退款", itemTitle = "退款",
                categoryId = "dining", reviewStatus = ReviewStatus.PENDING, refundOfTxId = origin,
                dedupHash = "refund-hash", occurredAt = now, createdAt = now,
            ),
        )

        val result = TxRemovalLedger.remove(db, origin, now)

        assertEquals(TxRemoval.Rejection.REFERENCED_BY_REFUND, (result as TxRemovalLedger.Result.Rejected).reason)
        assertNotNull("原支出必须还在", db.transactionDao().findById(origin))
        assertEquals("余额不能被动过", 100_000L, balanceOf("CMB_4601"))
    }

    @Test
    fun concurrentRemovalRollsBalanceBackOnlyOnce() = runBlocking {
        val id = insertTx(accountId = idOf("CMB_4601"))
        val results = List(8) { async { TxRemovalLedger.remove(db, id, now) } }.map { it.await() }
        assertEquals(1, results.count { it is TxRemovalLedger.Result.RemovedWithBalance })
        assertEquals(7, results.count { it == TxRemovalLedger.Result.Rejected(TxRemoval.Rejection.NOT_FOUND) })
        assertEquals(110_000L, balanceOf("CMB_4601"))
    }

    @Test
    fun settledAaRemovalPreservesRepaymentWithAndWithoutRefunds() = runBlocking {
        val vm = LedgerViewModel(db)
        for (cascade in listOf(false, true)) {
            val id = insertTx(accountId = idOf("CMB_4601"))
            assertTrue(vm.splitAaByHeadcountInTx(id, 2, now))
            val aa = requireNotNull(db.ledgerExtrasDao().findAaByOriginTxId(id))
            val repayment = insertTx(TxType.INCOME, 5_000L, idOf("WECHAT_BALANCE"))
            assertTrue(vm.linkAaRepaymentInTx(repayment, aa.id))
            val result = if (cascade) {
                val refund = requireNotNull(db.transactionDao().findById(id)).copy(
                    id = 0, type = TxType.INCOME, aaReceivableId = null, refundOfTxId = id,
                    dedupHash = "aa-refund", amountCents = 100L, effectiveAmountCents = 0L,
                )
                db.transactionDao().insert(refund)
                TxRemovalLedger.removeWithRefunds(db, id, now)
            } else TxRemovalLedger.remove(db, id, now)
            assertTrue(result is TxRemovalLedger.Result.RemovedWithBalance)
            assertNull(db.transactionDao().findById(id))
            assertNull(db.ledgerExtrasDao().findAaReceivable(aa.id))
            assertNull(requireNotNull(db.transactionDao().findById(repayment)).aaReceivableId)
            assertEquals(50_000L, balanceOf("WECHAT_BALANCE"))
        }
        assertEquals(2, db.transactionDao().count())
        assertEquals(119_900L, balanceOf("CMB_4601"))
    }

    /** AA 未结清：拒绝删除。 */
    @Test
    fun testOpenAaBlocksDeletion() = runBlocking {
        val acc = idOf("CMB_4601")
        val txId = insertTx(cents = 8_000L, accountId = acc)
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO aa_receivables (origin_tx_id, total_paid_cents, self_share_cents, " +
                "remaining_cents, note, status, created_at) VALUES (?,?,?,?,?,?,?)",
            arrayOf<Any?>(txId, 8_000L, 3_000L, 5_000L, "", "OPEN", now),
        )
        val aaId = db.openHelper.readableDatabase
            .query("SELECT id FROM aa_receivables WHERE origin_tx_id = ?", arrayOf(txId))
            .use { if (it.moveToFirst()) it.getLong(0) else 0L }
        db.openHelper.writableDatabase.execSQL(
            "UPDATE transactions SET aa_receivable_id = ? WHERE id = ?", arrayOf<Any?>(aaId, txId),
        )

        val result = TxRemovalLedger.remove(db, txId, now)

        assertEquals(TxRemoval.Rejection.REFERENCED_BY_AA, (result as TxRemovalLedger.Result.Rejected).reason)
        assertNotNull("原支出必须还在", db.transactionDao().findById(txId))
    }

    /** 不存在的一笔：返回 NOT_FOUND，不抛异常。 */
    @Test
    fun testMissingTxRejected() = runBlocking {
        val result = TxRemovalLedger.remove(db, 999_999L, now)
        assertEquals(TxRemoval.Rejection.NOT_FOUND, (result as TxRemovalLedger.Result.Rejected).reason)
    }

    /** 删掉一笔后，同月统计立刻少这一笔（用查询验证，不靠「函数返回值」）。 */
    @Test
    fun testRowGoneFromMonthQuery() = runBlocking {
        val acc = idOf("CMB_4601")
        val keep = insertTx(cents = 2_000L, accountId = acc, dedup = "keep")
        val drop = insertTx(cents = 7_000L, accountId = acc, dedup = "drop")
        assertEquals(2, db.transactionDao().findBetween(now - 86_400_000L, now + 86_400_000L).size)

        TxRemovalLedger.remove(db, drop, now)

        val rows = db.transactionDao().findBetween(now - 86_400_000L, now + 86_400_000L)
        assertEquals(1, rows.size)
        assertEquals(keep, rows.first().id)
    }

    /** 第 1 项：连同关联退款一并级联删除，严格按各自 balanceApplied 回滚余额；未结清 AA 仍整体原子拒绝。 */
    @Test
    fun testCascadeDeleteOriginWithMixedBalanceAppliedRefunds() = runBlocking {
        val acc = idOf("CMB_4601")
        val origin = insertTx(type = TxType.EXPENSE, cents = 10_000L, accountId = acc, dedup = "orig-1")
        // 退款 A 计入了余额（-4000），退款 B 未计入余额（balanceApplied = false，不扣回）
        db.transactionDao().insert(
            TransactionEntity(
                type = TxType.INCOME, amountCents = 4_000L, effectiveAmountCents = 0L,
                accountId = acc, merchantRaw = "退款A", merchantNormalized = "退款A", itemTitle = "退款A",
                categoryId = "dining", reviewStatus = ReviewStatus.USER_CONFIRMED, refundOfTxId = origin,
                balanceApplied = true, dedupHash = "refund-a", occurredAt = now - 500L, createdAt = now,
            ),
        )
        db.transactionDao().insert(
            TransactionEntity(
                type = TxType.INCOME, amountCents = 2_000L, effectiveAmountCents = 0L,
                accountId = acc, merchantRaw = "退款B", merchantNormalized = "退款B", itemTitle = "退款B",
                categoryId = "dining", reviewStatus = ReviewStatus.PENDING, refundOfTxId = origin,
                balanceApplied = false, dedupHash = "refund-b", occurredAt = now - 200L, createdAt = now,
            ),
        )

        val res = TxRemovalLedger.removeWithRefunds(db, origin, now)
        assertTrue(res is TxRemovalLedger.Result.RemovedWithBalance)
        val rolled = (res as TxRemovalLedger.Result.RemovedWithBalance).rolledBack
        assertEquals(mapOf(acc to 6_000L), rolled)
        assertEquals(0, db.transactionDao().count())
        assertEquals("仅回滚 +10000 与 -4000，跳过未计余额的 2000", 106_000L, balanceOf("CMB_4601"))

        // 若原支出与关联退款均未计入余额，已校准账户也不变动且返回 NOT_APPLIED
        val unappliedOrigin = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 5_000L, effectiveAmountCents = 5_000L,
                accountId = acc, merchantRaw = "离线导入", merchantNormalized = "离线导入", itemTitle = "离线导入",
                categoryId = "dining", reviewStatus = ReviewStatus.USER_CONFIRMED, balanceApplied = false,
                dedupHash = "unapplied-orig", occurredAt = now, createdAt = now,
            ),
        )
        db.transactionDao().insert(
            TransactionEntity(
                type = TxType.INCOME, amountCents = 5_000L, effectiveAmountCents = 0L,
                accountId = acc, merchantRaw = "离线退款", merchantNormalized = "离线退款", itemTitle = "离线退款",
                categoryId = "dining", reviewStatus = ReviewStatus.USER_CONFIRMED, refundOfTxId = unappliedOrigin,
                balanceApplied = false, dedupHash = "unapplied-refund", occurredAt = now + 100L, createdAt = now,
            ),
        )
        val unappliedRes = TxRemovalLedger.removeWithRefunds(db, unappliedOrigin, now)
        assertEquals(
            TxRemovalLedger.Result.Removed(TxRemovalLedger.NoBalanceReason.NOT_APPLIED),
            unappliedRes,
        )
        assertEquals(0, db.transactionDao().count())
        assertEquals(106_000L, balanceOf("CMB_4601"))
    }

    /** 第 2 项：区分删除后未变动余额的原因，确保 LedgerViewModel 返回正确提示且单删关联退款自动重开原详情。 */
    @Test
    fun testViewModelRemoveTxMessageAndRelatedRefundDeletion() = runBlocking {
        fun awaitMain(condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + 5_000L
            while (!condition() && System.currentTimeMillis() < deadline) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(10L)
            }
            assertTrue("等待 ViewModel 主线程回调超时", condition())
        }

        val acc = idOf("CMB_4601")
        // 1. 已校准账户删除 balanceApplied = false 记录 → 明确提示「未计入余额」，不得误报「钱包未校准」
        val notAppliedId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 3_000L, effectiveAmountCents = 3_000L,
                accountId = acc, merchantRaw = "未计余额", merchantNormalized = "未计余额", itemTitle = "未计余额",
                categoryId = "dining", reviewStatus = ReviewStatus.USER_CONFIRMED, balanceApplied = false,
                dedupHash = "vm-not-applied", occurredAt = now, createdAt = now,
            ),
        )
        val vm = LedgerViewModel(db)
        var msg1: String? = null
        vm.removeTx(notAppliedId) { msg1 = it }
        awaitMain { msg1 != null }
        assertTrue("提示必须说明未计入余额: $msg1", msg1!!.contains("未计入余额"))
        assertTrue("绝不能误报该钱包未校准: $msg1", !msg1!!.contains("未校准"))

        // 2. 打开存在关联退款的原支出，单条删除关联退款后刷新原支出且移除死锁
        val origin = insertTx(type = TxType.EXPENSE, cents = 8_000L, accountId = acc, dedup = "vm-orig")
        val refundId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.INCOME, amountCents = 3_000L, effectiveAmountCents = 0L,
                accountId = acc, merchantRaw = "退款", merchantNormalized = "退款", itemTitle = "退款",
                categoryId = "dining", reviewStatus = ReviewStatus.USER_CONFIRMED, refundOfTxId = origin,
                balanceApplied = true, dedupHash = "vm-refund", occurredAt = now - 100L, createdAt = now,
            ),
        )
        vm.openTx(refundId)
        vm.openWallet(acc)

        vm.openTx(origin)
        awaitMain { vm.detail.value is LedgerDetail.Tx }
        val opened = (vm.detail.value as LedgerDetail.Tx).model
        assertEquals(origin, opened.row.txId)
        assertEquals(1, opened.relatedRefunds.size)
        assertEquals(refundId, opened.relatedRefunds.single().txId)

        var msg2: String? = null
        vm.removeRelatedRefund(origin, refundId) { msg2 = it }
        awaitMain { msg2 != null }
        assertTrue(msg2!!.contains("-¥30.00"))
        assertNull(db.transactionDao().findById(refundId))
        // 确认自动刷新后的原支出详情中关联退款已清空
        awaitMain { (vm.detail.value as? LedgerDetail.Tx)?.model?.relatedRefunds?.isEmpty() == true }

        // 确认随后原支出可继续删除
        // 删除回调晚到也不能关闭用户新打开的钱包。
        vm.openWallet(acc)
        awaitMain { vm.detail.value is LedgerDetail.Wallet }

        var msg3: String? = null
        vm.removeTx(origin) { msg3 = it }
        awaitMain { msg3 != null }
        assertTrue(msg3!!.contains("+¥80.00"))
        assertEquals(105_000L, balanceOf("CMB_4601"))
        assertTrue(vm.detail.value is LedgerDetail.Wallet)
        vm.openWallet(acc)
        vm.closeDetail()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertNull(vm.detail.value)
    }
}
