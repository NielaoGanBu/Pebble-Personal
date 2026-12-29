package com.quietledger.app.feature.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.view.View
import android.widget.RemoteViews
import com.quietledger.app.MainActivity
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.R
import com.quietledger.app.core.model.Money
import com.quietledger.app.feature.settings.ScreenPrivacyStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

// 先按授权选择字段，再生成 RemoteViews。不能仅隐藏控件，否则启动器仍可读到内容。
private class WidgetDisplay(context: Context, snapshot: WidgetSnapshot?) {
    private val privacy = ScreenPrivacyStore(context)
    private val amounts = snapshot?.takeIf { privacy.showWidgetAmounts }
    val count = snapshot?.pendingCount?.takeIf { privacy.showWidgetCount }
    private val overspent = amounts != null && amounts.overspentCents > 0
    val badge = when {
        amounts == null -> "预算已隐藏"
        !amounts.hasBudget -> "点击设预算"
        overspent -> "超支 ¥${Money.format(amounts.overspentCents)}"
        else -> "预算内 · ${amounts.usedPercent}%"
    }
    val badgeColor = Color.parseColor(if (overspent) "#D70015" else "#0066D6")

    fun bind(views: RemoteViews, quotaId: Int, netWorthId: Int, progressId: Int) {
        val quota = when {
            amounts == null -> "••••"
            !amounts.hasBudget -> "未设预算"
            else -> "¥" + Money.format(amounts.quotaDisplayCents)
        }
        views.setTextViewText(quotaId, quota)
        views.setTextColor(quotaId, Color.parseColor(if (overspent) "#D70015" else "#1C1C1E"))
        val netWorth = amounts?.let { Money.formatYuan(it.netWorthCents) } ?: "••••"
        views.setTextViewText(netWorthId, "净资产 $netWorth")
        views.setProgressBar(progressId, 100, amounts?.usedPercent ?: 0, false)
        views.setViewVisibility(progressId, if (amounts == null) View.INVISIBLE else View.VISIBLE)
    }
}

/** 4×2 白底蓝色主卡小组件：今日可花 + 预算进度 + 总净资产 + 待核对/记一笔快捷入口。 */
class HeroWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val pending = goAsync()
        LedgerWidgetUpdater.refresh(context, appWidgetManager, heroIds = appWidgetIds) { pending?.finish() }
    }

    companion object {
        fun buildHeroViews(context: Context, snap: WidgetSnapshot?): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_hero_4x2)
            val display = WidgetDisplay(context, snap)
            display.bind(views, R.id.widget_hero_quota, R.id.widget_hero_net_worth, R.id.widget_hero_progress)
            views.setTextViewText(R.id.widget_hero_badge, display.badge)
            views.setTextColor(R.id.widget_hero_badge, display.badgeColor)
            views.setTextViewText(R.id.widget_hero_pending_btn, display.count?.let { "待核对 $it 笔 →" } ?: "待核对 →")

            views.setOnClickPendingIntent(R.id.widget_hero_root, routePendingIntent(context, MainActivity.ROUTE_HOME, 1001))
            views.setOnClickPendingIntent(R.id.widget_hero_pending_btn, routePendingIntent(context, MainActivity.ROUTE_INBOX, 1002))
            views.setOnClickPendingIntent(R.id.widget_hero_manual_btn, routePendingIntent(context, MainActivity.ROUTE_MANUAL, 1003))
            return views
        }
    }
}

/** 2×2 极简方卡小组件：今日可花 + 待核对徽标 + 净资产 + 进度条。 */
class CompactWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val pending = goAsync()
        LedgerWidgetUpdater.refresh(context, appWidgetManager, compactIds = appWidgetIds) { pending?.finish() }
    }

    companion object {
        fun buildCompactViews(context: Context, snap: WidgetSnapshot?): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_compact_2x2)
            val display = WidgetDisplay(context, snap)
            display.bind(views, R.id.widget_compact_quota, R.id.widget_compact_net_worth, R.id.widget_compact_progress)
            views.setTextViewText(R.id.widget_compact_pending, display.count?.let { "$it 待核对" } ?: "待核对")
            views.setOnClickPendingIntent(R.id.widget_compact_root, routePendingIntent(context, MainActivity.ROUTE_HOME, 2001))
            return views
        }
    }
}

private fun routePendingIntent(context: Context, route: String, requestCode: Int): PendingIntent {
    val intent = Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        putExtra(MainActivity.EXTRA_WIDGET_ROUTE, route)
    }
    return PendingIntent.getActivity(
        context,
        requestCode,
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

/** 统一异步刷新器：入账、删单、校准、确认或改预算后静默刷新桌面小组件（无组件或测试环境不抛错）。 */
object LedgerWidgetUpdater {
    private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun refreshAsync(context: Context) = refresh(context)

    fun onPrivacyChanged(context: Context) = refresh(context, clearFirst = true)

    internal fun refresh(
        context: Context,
        manager: AppWidgetManager? = null,
        heroIds: IntArray? = null,
        compactIds: IntArray? = null,
        clearFirst: Boolean = false,
        onComplete: () -> Unit = {},
    ) {
        val app = context.applicationContext ?: context
        refreshScope.launch {
            try {
                val mgr = manager ?: AppWidgetManager.getInstance(app) ?: return@launch
                val heroes = heroIds ?: mgr.getAppWidgetIds(ComponentName(app, HeroWidgetProvider::class.java))
                val compact = compactIds ?: mgr.getAppWidgetIds(ComponentName(app, CompactWidgetProvider::class.java))
                if (heroes.isEmpty() && compact.isEmpty()) return@launch
                val privacy = ScreenPrivacyStore(app)
                val load = privacy.showWidgetAmounts || privacy.showWidgetCount
                // 关闭任何开关都先撤下旧卡片，数据库慢或不可用时也不留旧值。
                if (clearFirst || !load) publish(app, mgr, heroes, compact, null)
                if (!load) return@launch
                val snapshot = runCatching { LedgerWidgetSnapshot.load(QuietLedgerApp.sharedDatabase(app)) }.getOrNull()
                publish(app, mgr, heroes, compact, snapshot)
            } catch (_: RuntimeException) {
                // 启动器或 AppWidget 服务不可用时不阻塞记账。
            } finally {
                onComplete()
            }
        }
    }

    // 串行构造并提交，两种卡片在提交前重读开关，数据库旧请求不能覆盖更新后的保护。
    @Synchronized
    private fun publish(
        app: Context, manager: AppWidgetManager, heroes: IntArray, compact: IntArray, snapshot: WidgetSnapshot?,
    ) {
        if (heroes.isNotEmpty()) manager.updateAppWidget(heroes, HeroWidgetProvider.buildHeroViews(app, snapshot))
        if (compact.isNotEmpty()) manager.updateAppWidget(compact, CompactWidgetProvider.buildCompactViews(app, snapshot))
    }
}
