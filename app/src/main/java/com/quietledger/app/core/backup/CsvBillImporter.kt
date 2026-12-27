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
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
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
)

/** 增量导入完成后的真实计数结果。 */
data class CsvImportOutcome(
    val insertedCount: Int,
    val skippedDuplicateCount: Int,
    val invalidCount: Int,
    val skippedMoneyFundCount: Int = 0,
    val failedCount: Int = 0,
)

/**
 * 增量 CSV 账单导入器（绝不清空现有账本）：
 * - 支持 AI 整理后的标准 UTF-8 CSV，固定表头 `时间,类型,金额,账户,商户,分类,备注`；
 * - 金额全程使用 Long 分、时区使用 [LedgerZone]；
 * - 单事务经 [UnifiedLedgerWriter] 写入，按 `(occurredAt, amountCents, merchantRaw)` 与同账户 ±2 分钟同金额防重；
 * - 默认不动账户余额，支持显式勾选同步变动余额；
 * - 自动命中 `merchant_memory` 展示别名与记忆分类。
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
        - 账户：使用银行名称（如 招商银行、中国银行、工商银行）、微信、支付宝 或 校园卡（如有尾号可写如 招商银行(0000)）。账户间内部互转（如银行卡充校园卡、银行卡互转、卡转微信/支付宝）必须在「账户」列写 转出账户->转入账户（如 招商银行(0000)->校园卡）且「类型」填 转账。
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
    )

    internal data class ParseResult(
        val validRows: List<ParsedRow>,
        val invalidCount: Int,
        val headerError: String? = null,
        val skippedMoneyFundCount: Int = 0,
    )

    private data class SeenBatchRow(
        val accountId: Long,
        val type: TxType,
        val amountCents: Long,
        val occurredAt: Long,
        val merchantRaw: String,
    )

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
        val seenHashes = HashSet<String>()
        val seenSameAccKeys = ArrayList<SeenBatchRow>()
        for (row in parsed.validRows) {
            if (isDuplicate(db, row, seenHashes, seenSameAccKeys, zone)) {
                dupCount++
            } else {
                newCount++
                seenHashes.add(row.dedupHash)
                seenSameAccKeys.add(SeenBatchRow(row.accountId, row.type, row.amountCents, row.occurredAt, row.merchantRaw))
            }
        }
        return CsvImportPreview(
            validCount = parsed.validRows.size,
            newCount = newCount,
            duplicateCount = dupCount + parsed.skippedMoneyFundCount,
            invalidCount = parsed.invalidCount,
            skippedMoneyFundCount = parsed.skippedMoneyFundCount,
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

        val outcome = IngestFailures.batch(
            parsed.validRows,
            { IngestFailures.Item("CSV 第 ${it.rowNumber} 条", it.occurredAt, it.amountCents) },
            CsvImportOutcome(0, 0, 0, failedCount = 1),
            { a, b -> CsvImportOutcome(a.insertedCount + b.insertedCount,
                a.skippedDuplicateCount + b.skippedDuplicateCount, 0, failedCount = a.failedCount + b.failedCount) },
        ) { rows -> importRows(db, rows, accounts.toMutableList(), updateBalance, zone, rulesJson) }
        if (outcome.insertedCount > 0) QuietLedgerApp.notifyLedgerChanged()
        return outcome.copy(
            invalidCount = parsed.invalidCount,
            skippedDuplicateCount = outcome.skippedDuplicateCount + parsed.skippedMoneyFundCount,
            skippedMoneyFundCount = parsed.skippedMoneyFundCount,
        )
    }

    private suspend fun importRows(
        db: AppDatabase, rows: List<ParsedRow>, accounts: MutableList<AccountEntity>,
        updateBalance: Boolean, zone: ZoneId, rulesJson: String,
    ): CsvImportOutcome {
        var inserted = 0
        var skipped = 0
        val seenHashes = HashSet<String>()
        val seenSameAccKeys = ArrayList<SeenBatchRow>()
        val nowMillis = System.currentTimeMillis()

        UnifiedLedgerWriter.ingestBatch(db, rulesJson) {
            val memoryIndex = com.quietledger.app.feature.capture.ScopedMerchantMemories(
                db.ledgerExtrasDao().getAllMerchantMemories(),
            )

            for (row in rows) {
                if (row.dedupHash in seenHashes ||
                    hasInBatchNearDuplicate(row, seenSameAccKeys, zone)
                ) {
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
                    fixedReviewStatus = if (csvFixedCategory != null) ReviewStatus.AUTO_CONFIRMED else null,
                    applyBalanceDelta = updateBalance,
                    traceEventKind = "CSV_IMPORT",
                    traceSanitizedText = "CSV导入 ${row.merchantRaw} ${Money.format(row.amountCents)}元",
                )
                val outcome = ingest(signal) { database ->
                    hasDbSameAccountNearDuplicate(database, row, zone)
                }
                if (outcome is UnifiedLedgerWriter.ItemOutcome.Inserted) {
                    inserted++
                    seenHashes.add(row.dedupHash)
                    seenSameAccKeys.add(SeenBatchRow(row.accountId, row.type, row.amountCents, row.occurredAt, row.merchantRaw))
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

    private suspend fun isDuplicate(
        db: AppDatabase,
        row: ParsedRow,
        seenHashes: Set<String>,
        seenSameAccKeys: List<SeenBatchRow>,
        zone: ZoneId,
    ): Boolean {
        if (row.dedupHash in seenHashes) return true
        if (hasInBatchNearDuplicate(row, seenSameAccKeys, zone)) return true
        if (db.transactionDao().findByDedupHash(row.dedupHash) != null) return true
        return hasDbSameAccountNearDuplicate(db, row, zone)
    }

    private fun hasInBatchNearDuplicate(
        row: ParsedRow,
        seenSameAccKeys: List<SeenBatchRow>,
        zone: ZoneId,
    ): Boolean = seenSameAccKeys.any { prev ->
        if (prev.accountId != row.accountId || prev.type != row.type || prev.amountCents != row.amountCents) {
            return@any false
        }
        if (isExactMidnight(prev.occurredAt, zone) && isExactMidnight(row.occurredAt, zone)) {
            prev.occurredAt == row.occurredAt && prev.merchantRaw.trim() == row.merchantRaw.trim()
        } else {
            abs(prev.occurredAt - row.occurredAt) <= NEAR_DUPLICATE_WINDOW_MS
        }
    }

    private suspend fun hasDbSameAccountNearDuplicate(db: AppDatabase, row: ParsedRow, zone: ZoneId): Boolean {
        val rowMidnight = isExactMidnight(row.occurredAt, zone)
        return db.transactionDao().findByAmountWithin(
            row.amountCents,
            row.occurredAt - NEAR_DUPLICATE_WINDOW_MS,
            row.occurredAt + NEAR_DUPLICATE_WINDOW_MS,
        ).any {
            if (it.accountId != row.accountId || it.type != row.type || it.reviewStatus == ReviewStatus.IGNORED) {
                return@any false
            }
            if (rowMidnight && isExactMidnight(it.occurredAt, zone)) {
                it.merchantRaw.trim() == row.merchantRaw.trim()
            } else {
                true
            }
        }
    }

    private fun isExactMidnight(millis: Long, zone: ZoneId): Boolean =
        Instant.ofEpochMilli(millis).atZone(zone).toLocalTime() == LocalTime.MIDNIGHT

    internal fun parse(
        csvText: String,
        accounts: List<AccountEntity>,
        categoryNames: Map<String, String>,
        zone: ZoneId = LedgerZone.current,
    ): ParseResult {
        val normalizedText = csvText.removePrefix("\uFEFF").trim()
        val lines = splitCsvRecords(normalizedText).filter { fields -> fields.any { it.isNotBlank() } }
        if (lines.isEmpty()) return ParseResult(emptyList(), 0, headerError = "CSV 内容为空")

        val header = lines.first().map { it.trim() }
        val expectedCols = listOf("时间", "类型", "金额", "账户", "商户", "分类", "备注")
        if (header.size < 6 || header.take(6) != expectedCols.take(6)) {
            return ParseResult(
                validRows = emptyList(),
                invalidCount = (lines.size - 1).coerceAtLeast(0),
                headerError = "表头须为：$EXPECTED_HEADER",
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
            var targetAccountId: Long? = null
            var needsExternalTarget = false
            if (parsedType == TxType.TRANSFER) {
                val arrowParts = accountStr.split("->", "→")
                val targetAcc = if (arrowParts.size > 1) {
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
                }
                if (targetAcc != null) {
                    targetAccountId = targetAcc.id
                } else {
                    val existingExternal = accounts.firstOrNull {
                        it.accountKey == AccountKeys.EXTERNAL_TRANSFER && it.id != account.id
                    }
                    if (existingExternal != null) {
                        targetAccountId = existingExternal.id
                    } else {
                        needsExternalTarget = true
                    }
                }
            }

            val catId = if (categoryStr.isNotBlank()) nameToCatId[categoryStr] else null
            val norm = MerchantNormalizer.normalize(merchantRaw)
            val dedupHash = DedupHash.txHash(occurredAt, amountCents, merchantRaw)
            valid.add(
                ParsedRow(
                    occurredAt = occurredAt,
                    type = parsedType,
                    amountCents = amountCents,
                    accountId = account.id,
                    targetAccountId = targetAccountId,
                    merchantRaw = merchantRaw,
                    merchantNormalized = norm,
                    csvCategoryId = catId,
                    dedupHash = dedupHash,
                    needsExternalTarget = needsExternalTarget,
                    rowNumber = idx + 1,
                ),
            )
        }
        return ParseResult(valid, invalid, skippedMoneyFundCount = skippedMoneyFund)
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
        if (field.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow.add(field.toString())
            records.add(currentRow.toList())
        }
        return records
    }
}
