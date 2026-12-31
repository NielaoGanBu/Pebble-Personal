package com.quietledger.app.core.backup

import com.quietledger.app.feature.capture.IngestFailures

import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.BankCardLookup
import com.quietledger.app.core.database.SeedData
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.ledger.TransferRules
import com.quietledger.app.core.model.AccountKeys
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.CaptureSignal
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import com.quietledger.app.feature.capture.UnifiedLedgerWriter
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import kotlin.math.abs

/** CSV 预览结果：展示识别总数、预计新增、防重跳过与格式异常行数。 */
data class CsvImportPreview(
    val validCount: Int = 0,
    val newCount: Int = 0,
    val duplicateCount: Int = 0,
    val invalidCount: Int = 0,
    val headerError: String? = null,
    val skippedMoneyFundCount: Int = 0,
    val skippedUnsupportedCount: Int = 0,
    val isPebbleExport: Boolean = false,
)

/** 增量导入完成后的真实计数结果。 */
data class CsvImportOutcome(
    val insertedCount: Int,
    val skippedDuplicateCount: Int,
    val invalidCount: Int,
    val skippedMoneyFundCount: Int = 0,
    val failedCount: Int = 0,
    val skippedUnsupportedCount: Int = 0,
)

/**
 * 增量 CSV 账单导入器（绝不清空现有账本）：
 * - 中文模板沿用账本时区与 ±2 分钟防重，按来源、目标、方向、金额、原始商户隔离；
 * - 本应用八列导出固定为北京时间、元，只还原可识别的已确认普通收支，按导出精度逐笔匹配；
 * - 两种格式均经 [UnifiedLedgerWriter] 写入，金额全程使用 Long 分；
 * - 默认不动账户余额，支持显式勾选同步变动余额；
 * - 中文模板优先使用商户记忆分类，英文导出保留原分类。
 */
object CsvBillImporter {

    const val EXPECTED_HEADER = "时间,类型,金额,账户,商户,分类,备注"
    const val NEAR_DUPLICATE_WINDOW_MS = 120_000L

    val AI_PROMPT: String = """
        请帮我将我发送给你的账单记录（微信/支付宝/银行账单截图或文本）整理为标准 UTF-8 CSV 表格，要求如下：
        1. 第一行必须严格使用固定表头（英文逗号分隔）：
        时间,类型,金额,账户,商户,分类,备注
        2. 字段规范：
        - 时间：严格使用 yyyy-MM-dd HH:mm 格式（北京时间，例如 2026-11-28 12:30）；银行 PDF 流水等无具体 HH:mm 时分的记录可统一填 yyyy-MM-dd 00:00。
        - 类型：只能填 支出、收入 或 转账 之一。
        - 金额：正数保留两位小数，不带货币符号和千分位逗号（例如 18.50）。
- 账户：使用银行名称（如 招商银行、中国银行、工商银行）、微信或支付宝（如有尾号可写如 招商银行(0000)）。账户间内部互转（如银行卡互转、卡转微信或支付宝）必须在「账户」列写 转出账户->转入账户（如 招商银行(0000)->支付宝）且「类型」填 转账。
        - 商户：保留原始商户或交易对方名称（如字段含逗号请用英文双引号包裹）。
        - 分类：请从内置 9 类中匹配：餐饮、网购、转账、交通、日用、水电/通讯、娱乐、医疗、学习；无法确定填 待分类。
        - 备注：可选，无内容留空即可。
        3. 过滤规则（重要）：
        - 跳过朝朝宝/招银理财/零钱通/余额宝等理财申购与赎回内部划转，不输出到 CSV。
        4. 请仅输出纯 CSV 内容（放入一个代码块中），不要输出解释文字或多余空行。
    """.trimIndent()

    private val TIME_MINUTES = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm")
        .withResolverStyle(ResolverStyle.STRICT)
    private val TIME_SECONDS = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
        .withResolverStyle(ResolverStyle.STRICT)

    private val CATEGORY_NAME_TO_ID: Map<String, String> = mapOf(
        "餐饮" to "dining",
        "网购" to "shopping",
        "购物" to "shopping",
        "转账" to "social_transfer",
        "人情/转账" to "social_transfer",
        "交通" to "transport",
        "日用" to "daily",
        "水电/通讯" to "utilities",
        "水电" to "utilities",
        "通讯" to "utilities",
        "娱乐" to "entertainment",
        "医疗" to "medical",
        "学习" to "education",
        "待分类" to SeedData.CATEGORY_UNCATEGORIZED,
        "未分类" to SeedData.CATEGORY_UNCATEGORIZED,
    )

    internal data class ParsedRow(
        val occurredAt: Long,
        val type: TxType,
        val amountCents: Long,
        val accountId: Long,
        val targetAccountId: Long?,
        val merchantRaw: String,
        val merchantNormalized: String,
        val csvCategoryId: String?,
        val dedupHash: String,
        val needsExternalTarget: Boolean = false,
        val rowNumber: Int = 0,
        val exportStatus: ReviewStatus? = null,
    )

    internal data class ParseResult(
        val validRows: List<ParsedRow>,
        val invalidCount: Int,
        val headerError: String? = null,
        val skippedMoneyFundCount: Int = 0,
        val skippedUnsupportedCount: Int = 0,
        val isPebbleExport: Boolean = false,
    )

    private data class Movement(
        val accountId: Long,
        val targetAccountId: Long?,
        val type: TxType,
        val amountCents: Long,
        val merchantRaw: String,
    )

    private fun ParsedRow.movement() = Movement(accountId, targetAccountId, type, amountCents, merchantRaw)

    private class SeenBatch {
        private val times = mutableMapOf<Movement, MutableList<Long>>()

        operator fun contains(row: ParsedRow): Boolean = times[row.movement()]?.any {
            abs(it - row.occurredAt) <= NEAR_DUPLICATE_WINDOW_MS
        } == true

        fun add(row: ParsedRow) {
            times.getOrPut(row.movement()) { mutableListOf() }.add(row.occurredAt)
        }
    }

    suspend fun preview(
        db: AppDatabase,
        csvText: String,
        zone: ZoneId = LedgerZone.current,
    ): CsvImportPreview {
        if (csvText.isBlank()) return CsvImportPreview()
        val accounts = db.accountDao().getAll()
        val categories = db.accountDao().getCategories()
        val parsed = parse(csvText, accounts, categories.associate { it.id to it.name }, zone)
        if (parsed.headerError != null) {
            return CsvImportPreview(
                invalidCount = parsed.invalidCount,
                headerError = parsed.headerError,
            )
        }
        var newCount = 0
        var dupCount = 0
        val seen = SeenBatch()
        val matched = mutableSetOf<Long>()
        for (row in parsed.validRows) {
            if (row.exportStatus != null) {
                if (newExportRow(db, row, matched) == null) dupCount++ else newCount++
            } else if (row in seen || db.transactionDao().findByDedupHash(row.dedupHash) != null ||
                hasDbNearDuplicate(db, row, row.targetAccountId)
            ) {
                dupCount++
            } else {
                newCount++
                seen.add(row)
            }
        }
        return CsvImportPreview(
            validCount = parsed.validRows.size,
            newCount = newCount,
            duplicateCount = dupCount + parsed.skippedMoneyFundCount,
            invalidCount = parsed.invalidCount,
            skippedMoneyFundCount = parsed.skippedMoneyFundCount,
            skippedUnsupportedCount = parsed.skippedUnsupportedCount,
            isPebbleExport = parsed.isPebbleExport,
        )
    }

    suspend fun import(
        db: AppDatabase,
        csvText: String,
        updateBalance: Boolean = false,
        zone: ZoneId = LedgerZone.current,
        rulesJson: String = LedgerCaptureBridge.rulesJson,
    ): CsvImportOutcome {
        if (csvText.isBlank()) return CsvImportOutcome(0, 0, 0)
        val accounts = db.accountDao().getAll().toMutableList()
        val categories = db.accountDao().getCategories()
        val parsed = parse(csvText, accounts, categories.associate { it.id to it.name }, zone)
        if (parsed.headerError != null) {
            return CsvImportOutcome(0, 0, parsed.invalidCount)
        }

        val outcome = IngestFailures.batchWithMatches(
            parsed.validRows,
            { IngestFailures.Item("CSV 第 ${it.rowNumber} 条", it.occurredAt, it.amountCents) },
            CsvImportOutcome(0, 0, 0, failedCount = 1),
            { a, b -> CsvImportOutcome(a.insertedCount + b.insertedCount,
                a.skippedDuplicateCount + b.skippedDuplicateCount, 0, failedCount = a.failedCount + b.failedCount) },
        ) { rows, matched -> importRows(db, rows, accounts.toMutableList(), updateBalance, rulesJson, matched) }
        if (outcome.insertedCount > 0) QuietLedgerApp.notifyLedgerChanged()
        return outcome.copy(
            invalidCount = parsed.invalidCount,
            skippedDuplicateCount = outcome.skippedDuplicateCount + parsed.skippedMoneyFundCount,
            skippedMoneyFundCount = parsed.skippedMoneyFundCount,
            skippedUnsupportedCount = parsed.skippedUnsupportedCount,
        )
    }

    private suspend fun importRows(
        db: AppDatabase, rows: List<ParsedRow>, accounts: MutableList<AccountEntity>,
        updateBalance: Boolean, rulesJson: String, matched: MutableSet<Long>,
    ): CsvImportOutcome {
        var inserted = 0
        var skipped = 0
        val seen = SeenBatch()
        val nowMillis = System.currentTimeMillis()

        UnifiedLedgerWriter.ingestBatch(db, rulesJson) {
            val memoryIndex = com.quietledger.app.feature.capture.ScopedMerchantMemories(
                db.ledgerExtrasDao().getAllMerchantMemories(),
            )

            for (input in rows) {
                val row = if (input.exportStatus == null) input else newExportRow(db, input, matched)
                if (row == null || row in seen) {
                    skipped++
                    continue
                }
                val resolvedTargetId = if (row.type == TxType.TRANSFER && row.needsExternalTarget) {
                    resolveOrCreateExternalAccount(db, accounts, nowMillis).id
                } else {
                    row.targetAccountId
                }
                val mem = if (row.type == TxType.TRANSFER) {
                    null
                } else {
                    memoryIndex.find(row.merchantNormalized, row.accountId, row.type)
                }
                val csvFixedCategory = when {
                    row.exportStatus != null -> row.csvCategoryId
                    row.type == TxType.TRANSFER -> "social_transfer"
                    mem != null -> null // 命中商户记忆时优先走记忆分类
                    row.csvCategoryId != null && row.csvCategoryId != SeedData.CATEGORY_UNCATEGORIZED -> row.csvCategoryId
                    else -> null
                }
                val signal = CaptureSignal(
                    source = CaptureSource.CMB_APP_NOTIF,
                    packageName = "csv.import",
                    type = row.type,
                    amountCents = row.amountCents,
                    effectiveAmountCents = if (row.type == TxType.TRANSFER) 0L else row.amountCents,
                    accountId = row.accountId,
                    targetAccountId = resolvedTargetId,
                    merchantRaw = row.merchantRaw,
                    merchantNormalized = row.merchantNormalized,
                    itemTitle = row.merchantRaw,
                    dedupHash = row.dedupHash,
                    occurredAt = row.occurredAt,
                    enrichmentState = EnrichmentState.ENRICHED,
                    fixedCategoryId = csvFixedCategory,
                    fixedClassifyTier = if (csvFixedCategory != null) ClassifyTier.TIER2_RULE else null,
                    fixedReviewStatus = row.exportStatus ?: if (csvFixedCategory != null) ReviewStatus.AUTO_CONFIRMED else null,
                    // 未校准的账户无法执行余额更新，回导后也不能留下将来可被误回滚的标记。
                    applyBalanceDelta = updateBalance && (row.exportStatus == null ||
                        db.accountDao().findById(row.accountId)?.balanceCents != null),
                    traceEventKind = "CSV_IMPORT",
                    traceSanitizedText = "CSV导入 ${row.merchantRaw} ${Money.format(row.amountCents)}元",
                )
                val outcome = ingest(signal) { database ->
                    row.exportStatus == null && hasDbNearDuplicate(database, row, resolvedTargetId)
                }
                if (outcome is UnifiedLedgerWriter.ItemOutcome.Inserted) {
                    inserted++
                    if (row.exportStatus == null) seen.add(row) else matched.add(outcome.entity.id)
                } else {
                    skipped++
                }
            }
        }
        return CsvImportOutcome(inserted, skipped, 0)
    }

    private suspend fun resolveOrCreateExternalAccount(
        db: AppDatabase,
        accounts: MutableList<AccountEntity>,
        nowMillis: Long,
    ): AccountEntity {
        accounts.firstOrNull { it.accountKey == AccountKeys.EXTERNAL_TRANSFER }?.let { return it }
        db.accountDao().findByAccountKey(AccountKeys.EXTERNAL_TRANSFER)?.let {
            accounts += it
            return it
        }
        val entity = AccountEntity(
            name = "外部转入/转出",
            type = AccountType.BANK_CARD,
            kind = AccountKind.LIABILITY,
            accountKey = AccountKeys.EXTERNAL_TRANSFER,
            bankName = "外部账户",
            balanceCents = null,
            isIncludedInNetWorth = false,
            isEnabled = false,
            updatedAt = nowMillis,
        )
        val id = db.accountDao().upsertAccount(entity)
        return entity.copy(id = id).also { accounts += it }
    }

    /**
     * 导出丢失毫秒且优先展示归一化商户。按同一秒、账户、方向、金额逐笔占用原单，
     * 避免把相邻的真实连付折成一笔。导出中完全相同的多行也按实际笔数重放。
     */
    private suspend fun newExportRow(db: AppDatabase, row: ParsedRow, matched: MutableSet<Long>): ParsedRow? {
        val dao = db.transactionDao()
        val existing = dao.findByAmountWithin(row.amountCents, row.occurredAt, row.occurredAt + 999L)
        if (existing.any {
                it.accountId == row.accountId && it.type == row.type && it.targetAccountId == null &&
                    it.reviewStatus != ReviewStatus.IGNORED && it.refundOfTxId == null && it.aaReceivableId == null &&
                    (it.merchantNormalized.ifBlank { it.merchantRaw }.trim() == row.merchantRaw ||
                        it.merchantRaw.trim() == row.merchantRaw) && matched.add(it.id)
            }) return null

        // 商户可能在入库后被脱敏。保留 csv-v2 指纹与负债方向，只有已匹配的同秒副本才递增序号。
        var hash = row.dedupHash
        var sequence = 0
        while (true) {
            val prior = dao.findByDedupHash(hash) ?: return row.copy(dedupHash = hash)
            if (matched.add(prior.id)) return null
            hash = "${row.dedupHash}#${++sequence}"
        }
    }

    private suspend fun hasDbNearDuplicate(db: AppDatabase, row: ParsedRow, targetId: Long?): Boolean {
        // 旧指纹未区分账户和方向，只有在同一组内才有效。旧行即使已脱敏也能识别原文件重放。
        val legacyHash = DedupHash.txHash(row.occurredAt, row.amountCents, row.merchantRaw)
        return db.transactionDao().findByAmountWithin(
            row.amountCents,
            row.occurredAt - NEAR_DUPLICATE_WINDOW_MS,
            row.occurredAt + NEAR_DUPLICATE_WINDOW_MS,
        ).any {
            it.accountId == row.accountId && it.type == row.type && it.targetAccountId == targetId &&
                (it.dedupHash == legacyHash ||
                    it.reviewStatus != ReviewStatus.IGNORED && it.merchantRaw.trim() == row.merchantRaw)
        }
    }

    internal fun parse(
        csvText: String,
        accounts: List<AccountEntity>,
        categoryNames: Map<String, String>,
        zone: ZoneId = LedgerZone.current,
    ): ParseResult {
        val normalizedText = csvText.trim().removePrefix("\uFEFF").trim()
        val lines = try {
            splitCsvRecords(normalizedText).filter { fields -> fields.any { it.isNotBlank() } }
        } catch (_: IllegalArgumentException) {
            return ParseResult(emptyList(), 0, headerError = "CSV 双引号未闭合，请检查文件是否完整")
        }
        if (lines.isEmpty()) return ParseResult(emptyList(), 0, headerError = "CSV 内容为空")

        val header = lines.first().map { it.trim() }
        if (header == CsvExporter.HEADER.split(',')) return parseExport(lines, accounts, categoryNames)
        val expectedCols = listOf("时间", "类型", "金额", "账户", "商户", "分类", "备注")
        if (header.size < 6 || header.take(6) != expectedCols.take(6)) {
            return ParseResult(
                validRows = emptyList(),
                invalidCount = (lines.size - 1).coerceAtLeast(0),
                headerError = "请使用本应用导出的英文八列表头或中文模板\n$EXPECTED_HEADER",
            )
        }

        val nameToCatId = buildMap {
            putAll(CATEGORY_NAME_TO_ID)
            categoryNames.forEach { (id, name) ->
                put(name.trim(), id)
                put(id, id)
            }
        }
        val valid = ArrayList<ParsedRow>()
        var invalid = 0
        var skippedMoneyFund = 0

        for (idx in 1 until lines.size) {
            val cols = lines[idx]
            if (cols.size < 5) {
                invalid++
                continue
            }
            val timeStr = cols.getOrElse(0) { "" }.trim()
            val typeStr = cols.getOrElse(1) { "" }.trim()
            val amountStr = cols.getOrElse(2) { "" }.trim()
            val accountStr = cols.getOrElse(3) { "" }.trim()
            val merchantStr = cols.getOrElse(4) { "" }.trim()
            val categoryStr = cols.getOrElse(5) { "" }.trim()
            val noteStr = cols.getOrElse(6) { "" }.trim()

            val occurredAt = parseTimeMillis(timeStr, zone)
            val parsedType = when (typeStr) {
                "支出" -> TxType.EXPENSE
                "收入" -> TxType.INCOME
                "转账" -> TxType.TRANSFER
                else -> null
            }
            val amountCents = Money.fromYuan(amountStr)?.takeIf { it > 0L }
            val account = resolveAccount(accounts, accountStr)
            val merchantRaw = merchantStr.ifBlank { noteStr }

            if (occurredAt == null || parsedType == null || amountCents == null || account == null || merchantRaw.isBlank()) {
                invalid++
                continue
            }
            if (TransferRules.isMoneyFundMovement(merchantRaw)) {
                skippedMoneyFund++
                continue
            }

            // 转账无法解析显式对手账户时：优先按商户识别内置对手户，否则绑定内部虚拟账户 EXTERNAL_TRANSFER，绝不降级污染普通支出。
            val target = if (parsedType == TxType.TRANSFER) {
                val arrowParts = accountStr.split("->", "→")
                if (arrowParts.size > 1) {
                    val explicit = arrowParts.getOrNull(1)?.let { resolveAccount(accounts, it) }
                    if (arrowParts.size != 2 || explicit == null || explicit.id == account.id) {
                        invalid++
                        continue
                    }
                    explicit
                } else {
                    resolveAccount(accounts, noteStr)?.takeIf { it.id != account.id }
                        ?: TransferRules.inferCounterpartAccountKey(merchantRaw)?.let { key ->
                            accounts.firstOrNull { it.accountKey == key && it.id != account.id }
                        }
                        ?: accounts.firstOrNull { it.accountKey == AccountKeys.EXTERNAL_TRANSFER && it.id != account.id }
                }
            } else null

            val catId = if (categoryStr.isNotBlank()) nameToCatId[categoryStr] else null
            val norm = MerchantNormalizer.normalize(merchantRaw)
            // 虚拟对手账户可能在首次写入时才创建，预览和重导都使用固定键。
            val targetKey = when {
                parsedType != TxType.TRANSFER -> ""
                target == null || target.accountKey == AccountKeys.EXTERNAL_TRANSFER -> AccountKeys.EXTERNAL_TRANSFER
                else -> target.id.toString()
            }
            val dedupHash = DedupHash.csvHash(occurredAt, amountCents, merchantRaw, parsedType, account.id, targetKey)
            valid.add(
                ParsedRow(
                    occurredAt = occurredAt,
                    type = parsedType,
                    amountCents = amountCents,
                    accountId = account.id,
                    targetAccountId = target?.id,
                    merchantRaw = merchantRaw,
                    merchantNormalized = norm,
                    csvCategoryId = catId,
                    dedupHash = dedupHash,
                    needsExternalTarget = parsedType == TxType.TRANSFER && target == null,
                    rowNumber = idx + 1,
                ),
            )
        }
        return ParseResult(valid, invalid, skippedMoneyFundCount = skippedMoneyFund)
    }

    // 英文列名沿用早期版本，但两列内容均是两位小数的元。拒绝裸整数，避免把分错当成元。
    private val exportAmount = Regex("[0-9]+\\.[0-9]{2}")
    private val refundLabel = Regex("退款|退回|退还|退货|退费|冲正|refund", RegexOption.IGNORE_CASE)

    private fun parseExport(
        records: List<List<String>>, accounts: List<AccountEntity>, categoryNames: Map<String, String>,
    ): ParseResult {
        // 导出只给出展示名。不能用中文模板的模糊匹配猜测同名卡、默认卡或分类。
        val wallets = accounts.groupBy { CsvExporter.protectFormula(it.name) }
        val categories = categoryNames.keys.groupBy { CsvExporter.protectFormula(categoryNames.getValue(it)) }
        val rows = ArrayList<ParsedRow>()
        var invalid = 0
        var unsupported = 0
        for (index in 1 until records.size) {
            val fields = records[index]
            if (fields.size != 8) {
                invalid++
                continue
            }
            val type = when (fields[1].trim()) {
                "EXPENSE" -> TxType.EXPENSE
                "INCOME" -> TxType.INCOME
                else -> null
            }
            val status = when (fields[7].trim()) {
                "AUTO_CONFIRMED" -> ReviewStatus.AUTO_CONFIRMED
                "USER_CONFIRMED" -> ReviewStatus.USER_CONFIRMED
                else -> null
            }
            if (type == null || status == null) {
                unsupported++
                continue
            }
            val occurredAt = runCatching {
                LocalDateTime.parse(fields[0].trim(), TIME_SECONDS).toInstant(CsvExporter.EXPORT_ZONE).toEpochMilli()
            }.getOrNull()
            val amount = fields[2].trim().takeIf(exportAmount::matches)?.let(Money::fromYuan)
            val effective = fields[3].trim().takeIf(exportAmount::matches)?.let(Money::fromYuan)
            if (occurredAt == null || occurredAt <= 0L || amount == null || amount <= 0L || effective == null) {
                invalid++
                continue
            }
            val merchant = CsvExporter.unprotectFormula(fields[6]).trim()
            if (amount != effective || type == TxType.INCOME && refundLabel.containsMatchIn(merchant) ||
                TransferRules.isMoneyFundMovement(merchant)) {
                unsupported++
                continue
            }
            val account = wallets[fields[4]]?.singleOrNull()
            val category = categories[fields[5]]?.singleOrNull()
                ?: fields[5].takeIf { it !in categories && it in categoryNames }
            if (account == null || account.accountKey == AccountKeys.EXTERNAL_TRANSFER ||
                category == null || merchant.isBlank()) {
                invalid++
                continue
            }
            rows += ParsedRow(
                occurredAt = occurredAt, type = type, amountCents = amount,
                accountId = account.id, targetAccountId = null,
                merchantRaw = merchant, merchantNormalized = MerchantNormalizer.normalize(merchant),
                csvCategoryId = category, exportStatus = status, rowNumber = index + 1,
                dedupHash = DedupHash.csvHash(occurredAt, amount, merchant, type, account.id, ""),
            )
        }
        return ParseResult(rows, invalid, skippedUnsupportedCount = unsupported, isPebbleExport = true)
    }

    private fun parseTimeMillis(raw: String, zone: ZoneId): Long? {
        if (raw.isBlank()) return null
        val normalized = raw.replace("/", "-")
        val ldt = runCatching { LocalDateTime.parse(normalized, TIME_MINUTES) }.getOrNull()
            ?: runCatching { LocalDateTime.parse(normalized, TIME_SECONDS) }.getOrNull()
            ?: return null
        return ldt.atZone(zone).toInstant().toEpochMilli()
    }

    internal fun resolveAccount(accounts: List<AccountEntity>, raw: String): AccountEntity? {
        val text = raw.trim().substringBefore("->").substringBefore("→").trim()
        if (text.isEmpty()) return null
        val enabled = accounts.filter { it.isEnabled }.ifEmpty { accounts }
        val pool = accounts

        // 明确指定尾号时不回退到默认卡，避免错记另一张卡的余额。
        Regex("\\d{4}").find(text)?.value?.let { last4 ->
            val bank = when {
                "招商" in text || "招行" in text -> "招商"
                "平安" in text -> "平安"
                "中国银行" in text || "中行" in text -> "中国银行"
                else -> null
            }
            return pool.singleOrNull {
                it.cardLast4 == last4 && (bank == null || it.bankName?.contains(bank) == true || bank in it.name)
            }
        }
        // 2. 账户名或银行名精确 / 包含匹配（优先启用账户）
        enabled.firstOrNull { it.name == text || it.bankName == text }?.let { return it }
        enabled.firstOrNull { text.contains(it.name) || it.name.contains(text) }?.let { return it }
        pool.firstOrNull { text.contains(it.name) || it.name.contains(text) }?.let { return it }

        // 3. 标准渠道关键字映射
        return when {
            text.contains("微信") -> pool.firstOrNull { it.accountKey == "WECHAT_BALANCE" }
            text.contains("花呗") -> pool.firstOrNull { it.accountKey == "ALIPAY_HUABEI" }
            text.contains("支付宝") -> pool.firstOrNull { it.accountKey == "ALIPAY_BALANCE" }
            text.contains("校园") -> pool.firstOrNull { it.accountKey == "NEU_CAMPUS" }
            text.contains("招商") || text.contains("招行") ->
                BankCardLookup.findDefaultCmb(accounts)
                    ?: pool.firstOrNull {
                        it.type == AccountType.BANK_CARD &&
                            (it.bankName?.contains("招商") == true || it.accountKey.startsWith("CMB_"))
                    }
            text.contains("平安") ->
                enabled.firstOrNull { it.bankName?.contains("平安") == true || it.name.contains("平安") }
                    ?: pool.firstOrNull { it.bankName?.contains("平安") == true || it.name.contains("平安") }
            text.contains("中国银行") || text.contains("中行") ->
                enabled.firstOrNull { it.bankName?.contains("中国银行") == true || it.name.contains("中国银行") || it.name.contains("中行") }
                    ?: pool.firstOrNull { it.bankName?.contains("中国银行") == true || it.name.contains("中国银行") || it.name.contains("中行") }
            else -> pool.firstOrNull { it.bankName != null && text.contains(it.bankName) }
        }
    }

    /** RFC 4180 记录拆分器：支持双引号内逗号与双写 `""` 转义及换行符。 */
    internal fun splitCsvRecords(input: String): List<List<String>> {
        val records = ArrayList<List<String>>()
        val currentRow = ArrayList<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            when {
                inQuotes -> {
                    if (ch == '"') {
                        if (i + 1 < input.length && input[i + 1] == '"') {
                            field.append('"')
                            i++
                        } else {
                            inQuotes = false
                        }
                    } else {
                        field.append(ch)
                    }
                }
                ch == '"' -> inQuotes = true
                ch == ',' -> {
                    currentRow.add(field.toString())
                    field.setLength(0)
                }
                ch == '\r' -> {
                    if (i + 1 < input.length && input[i + 1] == '\n') i++
                    currentRow.add(field.toString())
                    field.setLength(0)
                    records.add(currentRow.toList())
                    currentRow.clear()
                }
                ch == '\n' -> {
                    currentRow.add(field.toString())
                    field.setLength(0)
                    records.add(currentRow.toList())
                    currentRow.clear()
                }
                else -> field.append(ch)
            }
            i++
        }
        // 文件末尾截断时不能把最后一个未闭合的状态字段误认作已确认。
        require(!inQuotes)
        if (field.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow.add(field.toString())
            records.add(currentRow.toList())
        }
        return records
    }
}
