package com.quietledger.app.feature.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.widget.RemoteViews
import com.quietledger.app.MainActivity
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.R
import com.quietledger.app.core.model.Money
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** 4×2 宣纸墨松风主卡小组件：今日可花 + 预算进度 + 总净资产 + 待核对/记一笔快捷入口。 */
class HeroWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val pending = goAsync()
        LedgerWidgetUpdater.refreshScope.launch {
            try {
                val snap = LedgerWidgetSnapshot.load(QuietLedgerApp.sharedDatabase(context))
                for (id in appWidgetIds) {
                    appWidgetManager.updateAppWidget(id, buildHeroViews(context, snap))
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        fun buildHeroViews(context: Context, snap: WidgetSnapshot): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_hero_4x2)
            val overspent = snap.overspentCents > 0L
            val quotaText = if (!snap.hasBudget) "未设预算" else "¥" + Money.format(snap.quotaDisplayCents)
            views.setTextViewText(R.id.widget_hero_quota, quotaText)
            views.setTextColor(
                R.id.widget_hero_quota,
                Color.parseColor(if (overspent) "#FB7185" else "#F3F2ED"),
            )

            val badgeText = when {
                !snap.hasBudget -> "点击设预算"
                overspent -> "超支 ¥${Money.format(snap.overspentCents)}"
                else -> "预算内 · ${snap.usedPercent}%"
            }
            views.setTextViewText(R.id.widget_hero_badge, badgeText)
            views.setTextColor(
                R.id.widget_hero_badge,
                Color.parseColor(if (overspent) "#FB7185" else "#34D399"),
            )
            views.setTextViewText(R.id.widget_hero_net_worth, "净资产 ${Money.formatYuan(snap.netWorthCents)}")
            views.setProgressBar(R.id.widget_hero_progress, 100, snap.usedPercent, false)
            views.setTextViewText(R.id.widget_hero_pending_btn, "待核对 ${snap.pendingCount} 笔 →")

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
        LedgerWidgetUpdater.refreshScope.launch {
            try {
                val snap = LedgerWidgetSnapshot.load(QuietLedgerApp.sharedDatabase(context))
                for (id in appWidgetIds) {
                    appWidgetManager.updateAppWidget(id, buildCompactViews(context, snap))
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        fun buildCompactViews(context: Context, snap: WidgetSnapshot): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_compact_2x2)
            val overspent = snap.overspentCents > 0L
            val quotaText = if (!snap.hasBudget) "未设预算" else "¥" + Money.format(snap.quotaDisplayCents)
            views.setTextViewText(R.id.widget_compact_quota, quotaText)
            views.setTextColor(
                R.id.widget_compact_quota,
                Color.parseColor(if (overspent) "#D6453A" else "#141B18"),
            )
            views.setTextViewText(R.id.widget_compact_pending, "${snap.pendingCount} 待核对")
            views.setTextViewText(R.id.widget_compact_net_worth, "净资产 ${Money.formatYuan(snap.netWorthCents)}")
            views.setProgressBar(R.id.widget_compact_progress, 100, snap.usedPercent, false)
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
    internal val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun refreshAsync(context: Context) {
        val appContext = context.applicationContext ?: return
        refreshScope.launch {
            runCatching {
                val mgr = AppWidgetManager.getInstance(appContext) ?: return@runCatching
                val heroIds = mgr.getAppWidgetIds(ComponentName(appContext, HeroWidgetProvider::class.java))
                val compactIds = mgr.getAppWidgetIds(ComponentName(appContext, CompactWidgetProvider::class.java))
                if (heroIds.isEmpty() && compactIds.isEmpty()) return@runCatching
                val snap = LedgerWidgetSnapshot.load(QuietLedgerApp.sharedDatabase(appContext))
                for (id in heroIds) {
                    mgr.updateAppWidget(id, HeroWidgetProvider.buildHeroViews(appContext, snap))
                }
                for (id in compactIds) {
                    mgr.updateAppWidget(id, CompactWidgetProvider.buildCompactViews(appContext, snap))
                }
            }
        }
    }
}
