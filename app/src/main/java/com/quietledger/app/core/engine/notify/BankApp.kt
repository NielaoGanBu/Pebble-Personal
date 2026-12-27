package com.quietledger.app.core.engine.notify

/** 只列个人手机银行。招行继续使用独立入口，不能仅靠通知标题猜测发卡行。 */
enum class BankApp(val packageName: String, val label: String, vararg aliases: String) {
    ICBC("com.icbc", "工商银行", "中国工商银行", "工行"),
    CCB("com.chinamworld.main", "建设银行", "中国建设银行", "建行"),
    ABC("com.android.bankabc", "农业银行", "中国农业银行", "农行"),
    BOC("com.chinamworld.bocmbci", "中国银行", "中行"),
    BOCOM("com.bankcomm.Bankcomm", "交通银行", "交行"),
    PSBC("com.yitong.mbank.psbc", "邮储银行", "中国邮政储蓄银行", "邮政储蓄银行", "邮储"),
    PAB("com.pingan.paces.ccms", "平安银行", "平安口袋银行"),
    CITIC("com.ecitic.bank.mobile", "中信银行"),
    SPDB("cn.com.spdb.mobilebank.per", "浦发银行", "上海浦东发展银行"),
    CEB("com.cebbank.mobile.cemb", "光大银行", "中国光大银行"),
    CIB("com.cib.cibmb", "兴业银行"),
    CMBC("cn.com.cmbc.newmbank", "民生银行", "中国民生银行"),
    CGB("com.cgbchina.xpt", "广发银行");

    private val names = setOf(label, *aliases)

    companion object {
        private val packages = entries.associateBy { it.packageName }
        fun forPackage(pkg: String): BankApp? = packages[pkg]
        fun forName(name: String?): BankApp? {
            val bank = name?.trim()?.removeSuffix("股份有限公司") ?: return null
            return entries.singleOrNull { bank in it.names }
        }
    }
}
