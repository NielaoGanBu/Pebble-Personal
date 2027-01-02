package com.quietledger.app.feature.settings

import android.content.Context
import android.content.Intent
import androidx.core.content.edit
import com.quietledger.app.MainActivity

internal class ReleaseNote(val version: String, val date: String, vararg val changes: Change)
internal class Change(val kind: String, val text: String)

private fun added(text: String) = Change("新增", text)
private fun improved(text: String) = Change("优化", text)
private fun fixed(text: String) = Change("修复", text)

// 发布时在顶部追加一版。只写用户能感知的变化，避免个人交易示例和开发记录。
internal val releaseNotes = listOf(
    ReleaseNote("1.5.0", "2027-01-03",
        added("账单 → 统计可查看近 6 个月净收入和净支出。点月份查看净结余，可选择连续 1 至 6 个月。转账不计入收支。"),
        added("在「我的 → 应用更新」检查 GitHub 正式版。启动检查默认关闭，开启后每 24 小时最多一次。"),
        improved("仅检查更新和下载时联网，不上传账本。下载与安装均需确认，安装由 Android 系统处理。"),
    ),
    ReleaseNote("1.4.0", "2027-01-02",
        fixed("修复部分工商银行「手机银行收入（网转）」短信漏记。请核对旧账，升级不会重读历史短信。"),
        added("在「采集与权限」检查通知监听连接，可手动重连，按需开启开机恢复、断线重连或常驻状态通知。"),
        added("可隐藏或恢复最近任务卡片，桌面图标不变。"),
        improved("移除微信、支付宝和招行页面读取与自动翻页，旧账保留。仍可使用通知、银行新短信、手记和 CSV 导入。"),
    ),
    ReleaseNote("1.2.3", "2027-01-02",
        fixed("左右滑动主页面时，底栏高亮随页面移动，停稳后不再滞后滑动。"),
        improved("拖到一半反向滑动或滑回原页时，底栏图标和文字也会跟着切换。"),
    ),
    ReleaseNote("1.2.2", "2027-01-02",
        fixed("修复支付宝部分免密或自动扣款交易提醒漏记。"),
        improved("这类提醒和银行短信能唯一匹配时只记一笔。有多笔候选时请在收件箱核对。"),
    ),
    ReleaseNote("1.2.1", "2027-01-01",
        improved("桌面图标换成蓝底双层账本和双色水滴，主题图标保留单层账本和镂空水滴。"),
        improved("版本名简化为 1.2.1，账本数据和权限设置保持不变。"),
    ),
    ReleaseNote("1.2.1-personal.5", "2027-01-01",
        added("正式版可选用 Shizuku 协助授权和后台保护。豁免可能增加耗电，不保证常驻。"),
        fixed("修复跨行来账漏记和冲正误退旧单。升级不会自动纠正旧账。"),
        improved("支持回导 CSV 普通收支。短信经模拟器电话服务注入验证，未测真机基带。"),
    ),
    ReleaseNote("1.2.1-personal.4", "2026-12-30",
        fixed("修复手记误合并、微信退款漏记、CSV 导入和 AA 核销等问题。旧账请自行核对。"),
        fixed("首页跨月刷新预算和流水，待核对提醒计入收件箱里的未决记录。"),
        improved("成功恢复主账本会清除本机商家归并。从 personal.3 之前升级请重设自动备份。本预发行版尚未上机验证。"),
    ),
    ReleaseNote("1.2.1-personal.3", "2026-12-29",
        added("新建的账本和存款备份使用口令加密。请重新设置自动备份，妥善保管口令。"),
        added("在「我的」中可开启应用锁、管理屏幕和桌面小组件隐私，或预览并清理历史敏感记录。"),
        improved("加强短信、通知和账单页面的敏感信息过滤。CSV 和旧版备份仍为明文。"),
    ),
    ReleaseNote("1.2.1-personal.2", "2026-12-29",
        added("在页面内容区左右滑动，即可在首页、账单、收件箱和我的之间切换。"),
        improved("横向列表优先滚动，预览相邻页面时不会弹出该页的手记草稿。"),
    ),
    ReleaseNote("1.2.1-personal.1", "2026-12-29",
        added("可选银行短信记账。添加银行卡后，在「我的 → 采集与权限」中开启。"),
        improved("首页集中展示净资产、预算与钱包。滑动底栏可切换账单、收件箱和设置。"),
        fixed("改善付款提醒与银行卡回执的重复记账、退款匹配和余额校准。"),
        fixed("切换页面后保留手记草稿，并区分不同账户和方向的同额手记。"),
    ),
    ReleaseNote("1.2.1（上游版）", "2026-12-28",
        fixed("简体中文微信账单页显示「收支统计」时，同步可能停在账单页。"),
        fixed("微信转账被对方退还后，仍可能计入支出。同步时会核对原单的退还状态。"),
        improved("连续转出相同金额时，重复同步已识别的退还记录不会再冲抵另一笔转账。"),
    ),
    ReleaseNote("1.2.0", "2026-12-28",
        improved("1.2.0 当时移除了联网和查看网络状态的权限。从 1.5.0 起，仅应用更新使用这两项权限。"),
        improved("移除校园卡登录、自动同步和验证码识别，安装包更小。旧账户和流水继续保留，可手动维护余额。"),
        fixed("没有启用校园卡账户时，部分学校扣款会被当成内部转账，导致少算支出。"),
        fixed("微信用招行卡付款时，两边按支付渠道和商户核对，避免同一笔消费重复扣款。"),
    ),
    ReleaseNote("1.1.16", "2026-12-28",
        fixed("微信用招行卡付款时，先同步微信或先同步招行，都能核对同一笔消费，避免在零钱和银行卡各扣一次。"),
        improved("同一分钟有多笔相似付款时，微信同步会按需核对详情。仍无法确认的记录留在收件箱。"),
    ),
    ReleaseNote("1.1.15", "2026-12-27",
        added("工行、建行等 13 家银行支持通过动账通知自动记账。"),
        improved("支付宝从首次同步当月开始核对，区分余额和银行卡付款。再次同步时优先查新账，长按同步按钮可重新核对详情。"),
        improved("银行和微信、支付宝同时提醒付款时，会核对是否为同一笔。存疑的账单先放入收件箱。"),
        improved("招行通知记账仅保留招商银行 App，不再读取掌上生活通知。"),
        fixed("同步支付宝时，翻页偶尔会漏掉账单，同一订单也可能重复入账。"),
    ),
    ReleaseNote("1.1.14", "2026-12-27",
        added("升级后首次打开可查看本次更新。历次更新可在「我的 → 关于 → 更新说明」里回看。"),
        improved("存款和商家卡片换上了海湾灯塔和水岸街市插画。"),
        fixed("在明细、存款、统计和商家之间切换时，标签栏会上下跳动。"),
        fixed("快速切换商家统计时段时，按钮偶尔会闪出黑框。"),
    ),
    ReleaseNote("1.1.13", "2026-12-27",
        fixed("连续给同一位微信好友转相同金额时，偶尔只记下一笔。"),
        fixed("微信转账和红包金额相同时，可能漏记其中一笔。"),
        fixed("同步微信账单时，部分已记过的红包会重复入账。"),
    ),
    ReleaseNote("1.1.12", "2026-12-26",
        fixed("忽略疑似重复的招行账单后，原账单有时无法补全商户和交易时间。"),
        improved("补全账单时，保留你设置的「非本月预算」。"),
    ),
    ReleaseNote("1.1.11", "2026-12-26",
        improved("同步招行时，已记过的支出也能补全商户和交易时间，并沿用记住的分类。你手动改过的内容会保留。"),
    ),
    ReleaseNote("1.1.10", "2026-12-26",
        improved("招行同步减少了页面跳转，登录后会等交易明细显示再继续。"),
        improved("部分境外消费可以补全实际付款时间。"),
    ),
    ReleaseNote("1.1.9", "2026-12-26",
        improved("招行要求验证身份时，同步会暂停等待 8 秒。未完成验证就停止本轮同步，不会入账。"),
    ),
    ReleaseNote("1.1.8", "2026-12-26",
        improved("再次同步招行时，已核对的交易无需逐笔重查，同步更快。"),
        improved("有多张招行卡时，会分别核对每张卡的交易。"),
    ),
    ReleaseNote("1.1.7", "2026-12-26",
        improved("首页「今日可花」换上了「松间月色」背景。"),
        improved("商家统计卡片更紧凑，归并商家时更容易对照名称和金额。"),
    ),
    ReleaseNote("1.1.6", "2026-12-26",
        added("部分退款也能关联原支出，找不到时可手动查找近 90 天的账单。"),
        added("在「账单 → 商家」查看常去的店、消费次数和金额。同一家店的不同名称可以合并统计。"),
    ),
    ReleaseNote("1.1.5", "2026-12-24",
        fixed("部分招行交易会漏记或重复入账。"),
        fixed("同额退款可能漏记，部分微信退款会关联到错误的支出。"),
        fixed("校园卡停用后仍会同步，部分银行卡恢复后未计入总资产。"),
    ),
    ReleaseNote("1.1.4", "2026-12-22",
        added("可以搜索账单、按商户筛选，也可以为账本设置定时备份。"),
        improved("退款可匹配近 30 天的支出。没有标明退款的收入也可以手动关联原支出。"),
        fixed("删除已合并的招行账单后，再次同步时找不到这笔交易。"),
    ),
    ReleaseNote("1.1.3", "2026-12-16",
        improved("交易日期存疑的招行账单会先放入收件箱。你可以确认、合并或忽略这次识别。"),
        fixed("同步微信和支付宝账单时，部分商户的分类会被改掉。"),
    ),
    ReleaseNote("1.1.2", "2026-12-14",
        improved("一键同步只处理已开启的钱包，支持招商银行。校园卡可以在后台同步。"),
        fixed("微信或支付宝重复发送付款通知时，可能多记一笔。"),
    ),
    ReleaseNote("1.1.1", "2026-12-14",
        fixed("招行重复发送扣款通知时，可能重复记账。无法确定的同额交易会先放入收件箱。"),
    ),
    ReleaseNote("1.1.0", "2026-12-14",
        added("一笔支出可以分摊到本月剩余天数，也可以为常用商户记住这个选择。"),
        improved("收件箱会区分新增账单、商户名更新和疑似重复的交易。"),
        fixed("在用餐时段付款时，已记住分类的商户偶尔仍会被分到餐饮。"),
    ),
)

internal object ReleaseNotesReminder {
    private const val PREFS = "release_notes"
    private const val SEEN = "last_seen_version_code"

    fun forLaunch(context: Context, intent: Intent?): AppVersionBadge? {
        // 通知、小组件和钱包同步后自动返回，都不打断当前操作。
        if (intent?.action != Intent.ACTION_MAIN || !intent.hasCategory(Intent.CATEGORY_LAUNCHER) ||
            intent.hasExtra(MainActivity.EXTRA_WIDGET_ROUTE) ||
            intent.flags and Intent.FLAG_ACTIVITY_REORDER_TO_FRONT != 0
        ) return null
        val installed = readAppVersionBadge(context) ?: return null
        return pending(context, installed)
    }

    internal fun pending(context: Context, installed: AppVersionBadge): AppVersionBadge? {
        if (installed.versionName.removeSuffix("-debug") != releaseNotes.first().version) return null
        val seen = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(SEEN, 0L)
        if (seen >= installed.versionCode) return null
        // 旧版没有已读记录。首次加入此功能时，用安装时间区分新装与覆盖升级。
        if (seen == 0L && !installed.isUpgrade) {
            acknowledge(context, installed)
            return null
        }
        return installed
    }

    fun acknowledge(context: Context, installed: AppVersionBadge) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putLong(SEEN, installed.versionCode)
        }
    }
}
