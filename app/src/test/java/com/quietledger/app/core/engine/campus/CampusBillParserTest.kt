package com.quietledger.app.core.engine.campus

import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.TxType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.xml.parsers.DocumentBuilderFactory

/** 校园卡合成夹具回归：`n2` 首屏 / `n3` 滑 1 屏 / `n4` 累积 34 笔 / `records.json` 同批虚构基线。 */
class CampusBillParserTest {

    private data class FixtureRecord(val merchant: String, val time: String, val signed: String, val cents: Long)

    /** required_test #1：整批虚构流水逐笔解析、金额分对齐基线、重复喂入不翻倍。 */
    @Test
    fun testSyntheticRecordsParsed() {
        val root = fixtureRoot()
        val baseline = loadRecords(root)
        assertTrue("合成夹具至少 $MIN_EXPECTED_RECORDS 条，实际 ${baseline.size}", baseline.size >= MIN_EXPECTED_RECORDS)
        val texts = readTextNodes(File(root, "n4.xml"))
        val records = CampusBillParser.parseNodes(texts)
        assertEquals("合成流水条数必须与 records.json 基线完全一致", baseline.size, records.size)
        assertEquals("去重后的指纹必须两两不同", records.size, records.map { it.dedupHash }.toSet().size)
        val byKey = records.associateBy { it.merchant to formatTime(it.occurredAt) }
        baseline.forEach { expected ->
            val actual = requireNotNull(byKey[expected.merchant to expected.time]) { "基线流水缺失：${expected.merchant}" }
            assertEquals("金额分不符：${expected.merchant} @ ${expected.time}", expected.cents, actual.amountCents)
            assertEquals("金额方向不符：${expected.signed}", expected.signed.startsWith("+"), actual.isCredit)
        }
        val twice = CampusBillParser.parseNodes(texts + texts)
        assertEquals("重复喂入必须被 dedupHash 吞掉", baseline.size, twice.size)
        assertEquals(records.map { it.dedupHash }.toSet(), twice.map { it.dedupHash }.toSet())
        val noise = listOf("受网络延迟", "交易明细", "筛选")
        records.forEach { record ->
            assertFalse("噪声混入结果：${record.merchant}", noise.any { record.merchant.contains(it) })
            assertFalse("纯月份标题混入结果：${record.merchant}", Regex("^\\d{1,2}月$").matches(record.merchant))
        }
    }

    /** required_test #2：`+` 号充值流水必须判内部转账，不能算收入。 */
    @Test
    fun testRechargeKeywordsBecomeTransfer() {
        val texts = mutableListOf<String>()
        listOf(
            Triple("缴费服务大厅-统一支付平台", "2025-09-21 17:10:19", "+100.00元"),
            Triple("支付宝充值圈款-网上充值", "2025-09-10 15:14:03", "+100.00元"),
            Triple("餐费支出-松风食堂甲档", "2025-09-21 17:19:34", "-11.00元"),
            Triple("奖学金发放", "2025-09-09 10:00:00", "+500.00元")
        ).forEach { (merchant, time, amount) ->
            texts += listOf(merchant, "创建时间: $time\n支付时间: $time", amount)
        }
        val records = CampusBillParser.parseNodes(texts)
        assertEquals(4, records.size)
        val hall = records.single { it.merchant == "缴费服务大厅-统一支付平台" }
        assertEquals(TxType.TRANSFER, hall.type)
        assertTrue(hall.isCredit)
        assertEquals(10_000L, hall.amountCents)
        assertTrue(hall.isRechargeTransfer)
        assertEquals(TxType.TRANSFER, records.single { it.merchant == "支付宝充值圈款-网上充值" }.type)
        assertEquals(TxType.EXPENSE, records.single { it.merchant == "餐费支出-松风食堂甲档" }.type)
        assertEquals(TxType.INCOME, records.single { it.merchant == "奖学金发放" }.type)
        val sampleCredits = CampusBillParser.parseNodes(readTextNodes(File(fixtureRoot(), "n4.xml"))).filter { it.isCredit }
        assertTrue(sampleCredits.isNotEmpty())
        assertTrue("示例入账流水应全部判 TRANSFER", sampleCredits.all { it.type == TxType.TRANSFER })
    }

    /** 支付时间优先于创建时间；页面时间按北京时间 UTC+8 解释，期望值取 UTC 绝对时刻，避免自证循环。 */
    @Test
    fun testPayTimeWinsOverCreateTime() {
        val texts = listOf("餐费支出-食堂自助机甲", "创建时间: 2025-09-19 16:55:42\n支付时间: 2025-09-19 17:05:11", "-15.82元")
        val record = CampusBillParser.parseNodes(texts).single()
        assertEquals("17:05:11(+08:00) 的 epoch 必须是 09:05:11Z", PAY_EPOCH_MS, record.occurredAt)
        assertEquals("创建时间同样按 +08:00 解释", CREATE_EPOCH_MS, record.createdTimeMillis)
        assertEquals("去重基准只认支付时间", DedupHash.txHash(PAY_EPOCH_MS, 1_582L, "餐费支出-食堂自助机甲"), record.dedupHash)
        assertEquals("页面时间基准必须是显式 +8 时区", ZoneOffset.ofHours(8), CampusTimeParser.PAGE_ZONE)
    }

    /** 非严格金额一律 null；零元流水按契约不合法（`CampusBillRecord.amountCents > 0`）。 */
    @Test
    fun testStrictAmountRegexRejectsMalformed() {
        listOf("-11.0元", "-11.000元", "-11元", "11.00元", "-1,011.00元", "-11.00圆", "  -11.00元x", "¥-11.00元", "+0.00元", "-0.00元", "", "abc")
            .forEach { bad -> assertNull("不应解析：$bad", CampusAmountParser.parse(bad)) }
        assertEquals(CampusAmountParser.Amount(false, 1_100L), CampusAmountParser.parse("-11.00元"))
        assertEquals(CampusAmountParser.Amount(true, 10_000L), CampusAmountParser.parse("+100.00元"))
        assertEquals(CampusAmountParser.Amount(false, 1_104L), CampusAmountParser.parse("-11.04元\n"))
    }

    /** 结构残缺的三元组整条丢弃，只有完整那条保留。 */
    @Test
    fun testMalformedTripleDroppedInsteadOfGuessed() {
        val texts = listOf(
            "餐费支出-松风食堂甲档", "创建时间: 2025-09-21 17:19:34\n支付时间: 2025-09-21 17:19:34", "-11元",
            "餐费支出-松风食堂乙档", "创建时间: 2025-09-14 17:48:00\n支付时间: 2025-09-14 17:48:00",
            "餐费支出-松风食堂丙档", "创建时间: 2025-09-17 11:36:04\n支付时间: 2025-09-17 11:36:04", "-10.00元"
        )
        val record = CampusBillParser.parseNodes(texts).single()
        assertEquals("餐费支出-松风食堂丙档", record.merchant)
        assertEquals(1_000L, record.amountCents)
    }

    /** 三张滚动快照增量单调，累积喂入等价，结果恒为新→旧。 */
    @Test
    fun testRollingSnapshotsAreIncrementalAndStable() {
        val root = fixtureRoot()
        val n2 = CampusBillParser.parseNodes(readTextNodes(File(root, "n2.xml")))
        val n3 = CampusBillParser.parseNodes(readTextNodes(File(root, "n3.xml")))
        val n4 = CampusBillParser.parseNodes(readTextNodes(File(root, "n4.xml")))
        val hashes2 = n2.map { it.dedupHash }.toSet()
        assertTrue("首屏必须有流水", n2.isNotEmpty())
        assertEquals("滑 1 屏与首屏一致（旧节点保留）", hashes2, n3.map { it.dedupHash }.toSet())
        assertTrue("滑 2 屏只增不减", n4.map { it.dedupHash }.toSet().containsAll(hashes2))
        assertTrue("滑 2 屏应比首屏多出流水", n4.size > n2.size)
        val merged = CampusBillParser.parseNodes(readTextNodes(File(root, "n2.xml")) + readTextNodes(File(root, "n4.xml")))
        assertEquals(n4.map { it.dedupHash }.toSet(), merged.map { it.dedupHash }.toSet())
        assertEquals(n4.sortedByDescending { it.occurredAt }, n4)
    }

    /** 充值只与 ±120s 内**同金额**出账配对；反向用例构造「同窗口不同金额」证伪「任意金额都配对」。 */
    @Test
    fun testRechargePairsWithDebitWithinTransferWindow() {
        fun debit(id: Long, at: Long, cents: Long) = LegacyCampusTransfers.DebitCandidate(id, at, cents)
        fun match(candidates: List<LegacyCampusTransfers.DebitCandidate>) =
            LegacyCampusTransfers.matchRechargeCounterparts(7L, RECHARGE_AT, 10_000L, candidates)
        val match = match(
            listOf(
                debit(11L, RECHARGE_AT - 301_000L, 10_000L), debit(12L, RECHARGE_AT - 90_000L, 10_000L),
                debit(13L, RECHARGE_AT - 30_000L, 9_900L), debit(7L, RECHARGE_AT, 10_000L)
            )
        ).single()
        assertEquals(12L, match.debitTxId)
        assertEquals(90_000L, match.timeDeltaMs)
        assertEquals(10_000L, match.amountCents)
        assertTrue("同窗口金额不等必须不配对", match(listOf(debit(13L, RECHARGE_AT - 30_000L, 9_900L))).isEmpty())
        assertTrue("金额差 1 分也不得配对", match(listOf(debit(14L, RECHARGE_AT, 10_001L))).isEmpty())
        assertTrue("窗口外 301s 不配对", match(listOf(debit(11L, RECHARGE_AT - 301_000L, 10_000L))).isEmpty())
        assertEquals("±300s 边界含等号", 1, match(listOf(debit(15L, RECHARGE_AT + 300_000L, 10_000L))).size)
        assertTrue("不得与自身配对", match(listOf(debit(7L, RECHARGE_AT, 10_000L))).isEmpty())
    }

    /** Gradle 单测工作目录是模块目录 `app/`，向上最多 5 层找仓库根的 fixtures。 */
    private fun fixtureRoot(): File = generateSequence(File("").absoluteFile) { it.parentFile }.take(6)
        .map { File(it, "fixtures/neu_campus") }.firstOrNull { it.isDirectory }
        ?: throw AssertionError("未找到 fixtures/neu_campus，起于 ${File("").absolutePath}")

    /** 只用 JDK 自带 DOM 解析 dump，按文档顺序取非空 text 节点。 */
    private fun readTextNodes(file: File): List<String> {
        val nodes = DocumentBuilderFactory.newInstance().also { it.isNamespaceAware = false }.newDocumentBuilder().parse(file).getElementsByTagName("node")
        return (0 until nodes.length).map { (nodes.item(it) as org.w3c.dom.Element).getAttribute("text") }.filter(String::isNotEmpty)
    }

    /** records.json 固定四字段，轻量扫描足够，不额外引 JSON 依赖。 */
    private fun loadRecords(root: File): List<FixtureRecord> =
        Regex("\\{[^}]*}").findAll(File(root, "records.json").readText(Charsets.UTF_8)).map {
            FixtureRecord(stringField(it.value, "merchant"), stringField(it.value, "time"), stringField(it.value, "signed"),
                Regex("\"cents\"\\s*:\\s*(\\d+)").find(it.value)!!.groupValues[1].toLong())
        }.toList()

    private fun stringField(body: String, name: String): String =
        Regex("\"$name\"\\s*:\\s*\"([^\"]*)\"").find(body)?.groupValues?.get(1) ?: throw AssertionError("records.json 缺少字段 $name")

    private fun formatTime(millis: Long): String = LocalDateTime.ofEpochSecond(millis / 1000L, 0, BILL_ZONE).format(TIME_FORMATTER)

    private companion object {
        val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        val BILL_ZONE: ZoneOffset = ZoneOffset.ofHours(8)
        const val MIN_EXPECTED_RECORDS = 34
        /** 独立基准：页面 `2025-09-19 17:05:11`（+08:00）即 UTC `09:05:11Z`。 */
        val PAY_EPOCH_MS: Long = Instant.parse("2025-09-19T09:05:11Z").toEpochMilli()
        val CREATE_EPOCH_MS: Long = Instant.parse("2025-09-19T08:55:42Z").toEpochMilli()
        val RECHARGE_AT: Long = Instant.parse("2025-09-21T09:10:19Z").toEpochMilli()
    }
}
