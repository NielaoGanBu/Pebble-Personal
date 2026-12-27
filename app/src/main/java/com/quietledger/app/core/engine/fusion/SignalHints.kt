package com.quietledger.app.core.engine.fusion

import com.quietledger.app.core.model.SignalSource

/**
 * SPEC §4.1 规则 B：`SignalSource -> merchantHint` 派生常量。
 * 只是「展示用派生值」，绝不作为判断依据——真正的绑定永远由 ±15s 时间窗口决定。
 */
object SignalHints {

    private val HINTS: Map<SignalSource, String> = mapOf(
        SignalSource.PDD_NOTIF to "拼多多",
        SignalSource.TAOBAO_NOTIF to "淘宝",
        SignalSource.JD_NOTIF to "京东",
        SignalSource.MEITUAN_NOTIF to "美团",
        SignalSource.WECHAT_NOTIF to "微信",
        SignalSource.ALIPAY_NOTIF to "支付宝"
    )

    /** 未登记的来源返回空串，调用方需自行降级，禁止猜测平台名。 */
    fun hintOf(source: SignalSource): String = HINTS[source] ?: ""

    /** 显式校验：批量导出给规则 JSON 或调试面板时保持与枚举同序。 */
    fun allHints(): List<Pair<SignalSource, String>> =
        SignalSource.entries.map { it to hintOf(it) }
}
