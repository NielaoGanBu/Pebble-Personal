package com.quietledger.app.core.engine.notify

import com.quietledger.app.core.model.SignalSource

/**
 * SPEC §2「显式隐私与包名白名单」的唯一事实来源。
 *
 * 采集入口必须用 [isAllowed] 做首行拦截：非白名单包名直接 return，绝不读取或记录任何内容。
 */
object PackageWhitelist {

    const val CMB = "cmb.pb"
    const val PINDUODUO = "com.xunmeng.pinduoduo"
    const val TAOBAO = "com.taobao.taobao"
    const val JD = "com.jingdong.app.mall"
    const val WECHAT = "com.tencent.mm"
    const val ALIPAY = "com.eg.android.AlipayGphone"
    const val NEU_CAMPUS = "com.sunyt.testdemo"

    /**
     * 京东金融：只读「退款成功通知」与「支付信息待确认」两类推送，
     * 用来补上微信退款通知不带金额的缺口；营销 / 白条 / 理财推送由 [JdFinanceParser] 丢弃。
     */
    const val JD_FINANCE = "com.jd.jrapp"

    /** 内部联调曾用的虚构来源。公开版本不允许该来源触发记账。 */
    const val CMB_STUB = "cmb.stub"

    /**
     * 采集链路真机验证开关：`true` 时把 [CMB_STUB] 一并视为招行包。
     *
     * **交付状态必须是 `false`。** 改它属于临时改动，验完必须还原（`git diff` 里不该出现它）。
     */
    const val TEST_STUB_ENABLED: Boolean = false

    /** 个人手机银行还须在读取正文前核对已启用的发卡行。 */
    val ALL: Set<String> = linkedSetOf(
        CMB, PINDUODUO, TAOBAO, JD, WECHAT, ALIPAY, NEU_CAMPUS, JD_FINANCE
    ) + BankApp.entries.map { it.packageName } + if (TEST_STUB_ENABLED) setOf(CMB_STUB) else emptySet()

    val CMB_PACKAGES: Set<String> = setOf(CMB) +
        if (TEST_STUB_ENABLED) setOf(CMB_STUB) else emptySet()

    val ECOMMERCE_PACKAGES: Set<String> = setOf(PINDUODUO, TAOBAO, JD)

    fun isAllowed(packageName: String?): Boolean = packageName != null && packageName in ALL

    fun isCmb(packageName: String?): Boolean = packageName != null && packageName in CMB_PACKAGES

    /** 电商包名 → 无金额信号来源；非电商返回 null，调用方不得猜平台名。 */
    fun ecommerceSourceOf(packageName: String?): SignalSource? = when (packageName) {
        PINDUODUO -> SignalSource.PDD_NOTIF
        TAOBAO -> SignalSource.TAOBAO_NOTIF
        JD -> SignalSource.JD_NOTIF
        else -> null
    }
}
