package com.quietledger.app.feature.capture.accessibility

import com.quietledger.app.core.engine.cmb.CmbQueryParser

internal class CmbScreen(
    val pkg: String?,
    val nodes: List<Node> = emptyList(),
    val block: Block? = null,
    private val awaitingUser: Boolean = false,
) {
    data class Node(val text: String, val x: Float, val y: Float, val visible: Boolean = true) {
        val label = text.removeSuffix("按钮").trimEnd('，', ',', ' ')
    }
    enum class Block { SECURITY, INTERRUPTED, TRUNCATED }

    val texts = nodes.map { it.text }
    val query by lazy { CmbQueryParser.query(texts) }
    val isDetail get() = "交易详情" in texts && "交易卡号" in texts && "交易时间" in texts
    val isMessageList get() = visible { it.label == "动账通知" && it.y < .15f } != null && !isCenter
    val isCenter get() = button("动账通知") != null && nodes.any { it.label == "一键已读" || it.label == "待办" || it.label == "服务通知" }
    val isFunctions get() = nodes.any { it.label == "交易查询" } &&
        "子账户" !in texts && ("全部" in texts || "全部功能" in texts || nodes.any { it.text.endsWith("查询按钮") })
    val isHome get() = nodes.any { it.label == "账户总览" || it.label == "收支明细" } &&
        visible { it.label == "全部" } != null && "子账户" !in texts &&
        (!isFunctions || visible { it.label == "首页" && it.y > .78f } != null)
    val isCardPicker get() = texts.any { "选择银行卡" in it } && texts.any { CmbQueryParser.optionNumber(it) != null }
    val isRangePicker get() = "最近三月" in texts && "最近一月" in texts && "最近一周" in texts
    val isEmpty get() = texts.any { it.contains("暂无交易") || it.contains("暂无记录") ||
        it.contains("暂无数据") || it.contains("未查询到") || it.contains("没有符合") || it.contains("暂无符合") }
    val busy get() = texts.any { it.contains("加载中") || it.contains("正在查询") || it.contains("请稍候") }
    val login by lazy {
        awaitingUser || PatrolForeground.isSystemOverlay(pkg) || nodes.any { it.visible && isLoginPrompt(it.label) }
    }
    val loginCancelled by lazy { nodes.any { it.visible && cancelled.containsMatchIn(it.label) } }
    val queryReady get() = query?.let { it.rows.isNotEmpty() || isEmpty } == true && !isRangePicker && !busy
    val viewport get() = nodes.filter { it.visible }.map { it.text to (it.y * 100).toInt() }

    // 仅输出预定义字段是否存在，诊断页面改版时不保存节点正文或卡号。
    fun markers(): String = listOf("首页", "全部", "全部功能", "账户总览", "收支明细", "交易查询", "动账通知",
        "银行卡", "选择银行卡", "子账户", "人民币", "活期", "最近一周", "最近一月", "最近三月", "余额",
        "交易详情", "交易账户", "交易时间", "交易币种", "银行交易类型", "交易卡号", "备注", "登录",
        "消息", "暂无", "安全提示", "网络异常").filter { key -> texts.any { key in it } }.joinToString(",")

    fun visible(test: (Node) -> Boolean): Int? = nodes.indices.firstOrNull { nodes[it].visible && test(nodes[it]) }
    fun button(label: String): Int? = visible { it.label == label && it.text.endsWith("按钮") }
        ?: visible { it.label == label }

    companion object {
        private val loginLabels = setOf("请输入登录密码", "请输入密码", "指纹登录", "人脸登录",
            "请验证指纹", "请验证身份", "密码登录", "请输入取款密码", "登录已过期", "请重新登录",
            "指纹验证", "验证指纹", "验证身份", "身份验证", "指纹识别中", "请按压指纹")
        private val biometric = Regex("""(?:请|正在|使用|通过).{0,8}(?:指纹|人脸).{0,10}(?:登录|验证|识别)|请.{0,8}(?:验证|按压|触摸).{0,6}指纹""")
        private val cancelled = Regex("""已取消(?:指纹|人脸|身份)?(?:登录|验证)|(?:指纹|人脸|身份)?(?:登录|验证)已取消""")

        private fun isLoginPrompt(label: String): Boolean = label in loginLabels || biometric.containsMatchIn(label)

        fun isSecurityWarning(text: String): Boolean =
            text.contains("ScreenShareWaringActivity", true) || text.contains("ScreenShareWarningActivity", true) ||
                text.contains("共享/录制屏幕") || text.contains("系统屏幕录制") ||
                text.contains("屏幕共享功能") || text.contains("正在录屏") || text.contains("正在共享屏幕")
    }
}

/** 系统指纹窗口短暂出现不表示用户切走。其他应用（包括桌面）不继续操作。 */
internal object PatrolForeground {
    private val systemOverlays = listOf(
        "com.android.systemui", "com.miui.securitycenter", "com.android.permissioncontroller",
        "com.google.android.permissioncontroller", "com.oplus.securitypermission", "com.coloros.safecenter",
        "com.vivo.permissionmanager", "com.android.biometrics", "com.miui.biometrics",
    )
    fun isSystemOverlay(pkg: String?): Boolean =
        pkg != null && systemOverlays.any { pkg == it || pkg.startsWith("$it/") }

    fun hasLeftTargetPackage(currentPkg: String?, targetPkg: String): Boolean =
        currentPkg != null && currentPkg != targetPkg && !isSystemOverlay(currentPkg)
}
