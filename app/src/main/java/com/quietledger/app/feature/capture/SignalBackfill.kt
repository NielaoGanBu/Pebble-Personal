package com.quietledger.app.feature.capture

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.fusion.FusionEngine
import com.quietledger.app.core.engine.fusion.FusionTx
import com.quietledger.app.core.engine.fusion.SignalLink
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.PendingSignal
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TimeWindows

/**
 * SPEC §4.1 规则 B 的第二路：**信号后到**时的反向回填（阶段 20 观察项 3 的修复点）。
 *
 * 第一路（扣款先到）在 [CmbCaptureCoordinator.recordInTx] 里查信号；这一路处理相反的时序：
 * 电商「支付成功」信号晚于招行扣款几秒落地，此时那笔支出已入库且 `merchantRaw` 为空。
 * 判据全部复用 [FusionEngine.attachSignalToExistingTx]，本对象只负责查候选与写回，
 * **多候选一律不猜**（[SignalLink.Ambiguous] 直接返回，交收件箱人工确认）。
 */
object SignalBackfill {

    /**
     * 把已入库信号回填到 ±15s 内唯一一笔「商户名为空的裸扣款」上。
     * 命中则写 `merchantRaw` / `merchantNormalized` 并置 `CONTEXT_LINKED`，同时消费信号。
     *
     * **补完商户名必须重跑分类**：扣款到达时商户名为空，分类器只能给 `uncategorized` + PENDING；
     * 补成「淘宝」之后若不重跑，用户看到的就是「淘宝 · 待分类」，等于白补。
     * `rulesJson` 由调用方传入（采集层从 assets 读一次即可），为空时只补商户名、不动分类。
     */
    suspend fun applyToExisting(
        db: AppDatabase,
        signal: PendingSignal,
        rulesJson: String = "",
        nowMillis: Long = signal.capturedAt,
    ): Long? = UnifiedLedgerWriter.withIngestLock(db) {
        val window = TimeWindows.SIGNAL_WINDOW_MS
        val candidates = db.transactionDao()
            .findBetween(signal.capturedAt - window, signal.capturedAt + window)
        if (candidates.isEmpty()) return@withIngestLock null
        val link = FusionEngine.attachSignalToExistingTx(
            signal,
            candidates.map { it.toFusion() },
            nowMillis,
        )
        val hitId = (link as? SignalLink.Linked)?.txId ?: return@withIngestLock null
        val target = candidates.firstOrNull { it.id == hitId } ?: return@withIngestLock null
        db.transactionDao().updateMerchantAndEnrichment(
            id = target.id,
            merchantRaw = signal.merchantHint,
            merchantNormalized = MerchantNormalizer.normalize(signal.merchantHint),
            itemTitle = target.itemTitle.ifBlank { signal.merchantHint },
            orderId = null,
            enrichmentState = EnrichmentState.CONTEXT_LINKED,
        )
        // 商户名变了，分类与首次出现标记都要按新商户重算；规则文件不可用时保持原分类不猜。
        reclassify(db, rulesJson, target.id, signal.merchantHint, target.amountCents, target.occurredAt)
        db.pendingSignalDao().markConsumed(signal.id)
        target.id
    }

    /**
     * 按补全后的商户名重跑四级分类并写回。只在分类结果确实变了时才 UPDATE，
     * 避免把用户**手动改过**的分类覆盖掉（`USER_CONFIRMED` 的行一律不动）。
     */
    private suspend fun reclassify(
        db: AppDatabase,
        rulesJson: String,
        txId: Long,
        merchant: String,
        amountCents: Long,
        occurredAt: Long,
    ) {
        if (rulesJson.isBlank()) return
        val row = db.transactionDao().findById(txId) ?: return
        // 用户已经亲手确认过分类，补全不许推翻人工判断。
        if (row.reviewStatus == ReviewStatus.USER_CONFIRMED) return
        val verdict = runCatching {
            LedgerCaptureBridge.parseRules(rulesJson)
            LedgerCaptureBridge.classify(
                db, rulesJson, merchant, amountCents, occurredAt,
                accountId = row.accountId, txType = row.type,
            )
        }.getOrNull() ?: return
        db.transactionDao().updateClassification(
            id = txId,
            categoryId = verdict.categoryId,
            tier = verdict.tier,
            status = verdict.reviewStatus,
            isFirstSeen = verdict.isFirstSeen,
        )
    }

    /** `transactions` 行 → 融合输入契约；来源统一按通知采集口径填（判据只看金额/时间/商户是否为空）。 */
    private fun TransactionEntity.toFusion(): FusionTx = FusionTx(
        id = id,
        amountCents = amountCents.coerceAtLeast(1L),
        occurredAt = occurredAt.coerceAtLeast(1L),
        source = CaptureSource.CMB_APP_NOTIF,
        merchantRaw = merchantRaw,
        orderId = orderId,
        enrichmentState = enrichmentState,
    )
}
