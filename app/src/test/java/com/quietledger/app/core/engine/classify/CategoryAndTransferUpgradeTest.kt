package com.quietledger.app.core.engine.classify

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.engine.ledger.TransferRules
import com.quietledger.app.core.model.TxType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CategoryAndTransferUpgradeTest {

    private fun loadRules(): CategoryRules {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val json = ctx.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() }
        return RuleLoader.parse(json)
    }

    @Test
    fun categoryRulesMatchPlatformWrappedAndSpecificMerchants() {
        val rules = loadRules()
        val cases = listOf(
            "支付宝-上海拉扎斯信息科技有限公司" to "dining",
            "网银在线-塔斯汀·中国汉堡-京东商城" to "dining",
            "网银在线-中华商务进口图书直营店-京东商城" to "education",
            "国家税务总局重庆市税务局" to "medical",
            "支付宝-高德信息技术有限公司" to "transport",
            "四川航空股份有限公司" to "transport",
            "中移电子商务" to "utilities",
            "天翼支付科技有限公司" to "utilities",
            "示例云桥共享洗衣有限公司" to "daily",
            "上海米哈游影铁科技有限公司" to "entertainment",
            "完美世界(北京)互动娱乐有限公司" to "entertainment",
            "美团" to "dining",
            "美团单车" to "transport",
            "夸克网盘" to "entertainment",
            "百度网盘" to "entertainment",
        )
        for ((merchant, expectedId) in cases) {
            val hit = rules.match(merchant)
            assertNotNull("商户 [$merchant] 未命中任何分类", hit)
            assertEquals("商户 [$merchant] 分类错误", expectedId, hit!!.id)
        }
    }

    @Test
    fun transferRulesClassifyWealthManagementAndInternalTransfers() {
        val merchants = listOf(
            "朝朝宝转出",
            "待清算电子汇差-代销理财快赎投资",
            "招银理财有限责任公司",
            "网银在线-肯特瑞小金库网银平台",
            "网银转款本金",
            "微信零钱充值账户",
            "东北大学_充值_一卡通充值",
        )
        for (merchant in merchants) {
            assertEquals("支出方向 [$merchant] 应为 TRANSFER", TxType.TRANSFER, TransferRules.classifyType(merchant, isCredit = false))
            assertEquals("入账方向 [$merchant] 应为 TRANSFER", TxType.TRANSFER, TransferRules.classifyType(merchant, isCredit = true))
        }
        assertEquals(
            true,
            com.quietledger.app.core.engine.campus.CampusTransferRules.isRechargeMerchant("东北大学_充值_一卡通充值"),
        )
    }
}
