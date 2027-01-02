package com.quietledger.app.feature.settings

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.foundation.selection.toggleable
import com.quietledger.app.feature.capture.BankSms
import com.quietledger.app.feature.capture.ListenerRecovery
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.quietledger.app.core.engine.classify.CategoryRulesSource
import com.quietledger.app.core.ui.theme.Dimens
import com.quietledger.app.core.ui.theme.QuietLedgerCard
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.core.ui.theme.QuietLedgerText
import com.quietledger.app.core.ui.theme.TypeTokens
import com.quietledger.app.feature.ledger.common.GlyphKind
import com.quietledger.app.feature.ledger.common.LedgerGlyph
import androidx.compose.runtime.DisposableEffect

/**
 * 「采集与权限」页。
 *
 * 区分系统授权、实际连接和应用采集开关。回到前台时重新读取。
 */
@Composable
fun CapturePermissionsContent(
    modifier: Modifier = Modifier,
    /** 返回后是否已经离开本页由调用方决定；这里只负责渲染与跳转。 */
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val colors = QuietLedgerTheme.colors
    var snapshot by remember { mutableStateOf(CapturePermissions.state(context)) }
    var grants by remember(context) { mutableStateOf(GrantSnapshot.read(context)) }
    var background by remember(context) { mutableStateOf(BackgroundSnapshot.read(context)) }
    val recovery = remember(context) { ListenerRecovery.get(context) }
    var options by remember(context) { mutableStateOf(RecoveryOptions.read(context)) }
    var repairMessage by remember(snapshot) { mutableStateOf<String?>(null) }
    var sms by remember(context) { mutableStateOf(BankSms.status(context)) }
    fun refresh() {
        snapshot = CapturePermissions.state(context)
        grants = GrantSnapshot.read(context)
        background = BackgroundSnapshot.read(context)
        options = RecoveryOptions.read(context)
        sms = BankSms.status(context)
    }

    // 从系统设置返回时自动重测：用户开完或重连后必须立刻反映实时连接状态。
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 仅在本页可见时跟踪授权后延迟绑定、断连和重连。
    LaunchedEffect(lifecycleOwner, context) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                kotlinx.coroutines.delay(2_000L)
                refresh()
            }
        }
    }

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())
        .padding(start = Dimens.screenPaddingX, end = Dimens.screenPaddingX,
            top = Dimens.pageHeadTop, bottom = Dimens.screenPaddingBottom)) {
        Row(Modifier.fillMaxWidth().padding(bottom = Dimens.pageHeadGap), verticalAlignment = Alignment.Bottom) {
            Column(Modifier.weight(1f)) {
                QuietLedgerText("采集", token = TypeTokens.labelSmall, color = colors.labelSecondary,
                    tabular = false, modifier = Modifier.padding(bottom = 3.dp))
                QuietLedgerText("采集与权限", token = TypeTokens.largeTitle, color = colors.label, tabular = false)
            }
            // 返回用文字而不是 chevron：GlyphKind.CHEVRON 是朝右的，拿去当返回箭头会指向相反方向。
            Box(Modifier.heightIn(min = Dimens.touchTargetMin).clip(RoundedCornerShape(14.dp))
                .semantics { contentDescription = "返回" }
                .clickable(role = Role.Button, onClick = onBack)
                .padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
                QuietLedgerText("返回", token = TypeTokens.footnote.copy(weight = 600),
                    color = colors.blue, tabular = false)
            }
        }

        CategoryRulesSource.lastFailureMessage?.let { reason ->
            Spacer(Modifier.height(Dimens.cardGap))
            StatusBanner(
                icon = GlyphKind.SCAN,
                tint = colors.orange,
                title = "分类规则加载异常",
                body = "已启用内置基础分类兜底（$reason），新流水仍可正常归类。",
            )
        }

        QuietLedgerCard(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                PermissionRow(snapshot) { openGrantSettings(context, GrantItem.LISTENER) }
                QuietLedgerText(
                    "授权后系统可提供含私人消息的通知。仅处理支持的支付、电商和银行通知。点上方管理或撤销授权。",
                    token = TypeTokens.footnote, color = colors.labelSecondary, tabular = false,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                )
                if (snapshot == CapturePermissions.State.ENABLED_BUT_NOT_RUNNING) {
                    QuietLedgerText(repairMessage ?: "系统尚未连接。可尝试重连一次，仍未连接请检查系统通知使用权。",
                        token = TypeTokens.footnote, color = colors.orange,
                        modifier = Modifier.padding(horizontal = 16.dp))
                    androidx.compose.material3.TextButton(onClick = {
                        repairMessage = if (recovery.repair()) "已请求重连，等待系统回调。若仍未连接，请检查通知使用权。"
                            else "未能请求重连，请检查通知使用权。"
                        refresh()
                    }) { QuietLedgerText("手动重连", token = TypeTokens.captionStrong, color = colors.blue) }
                }
            }
        }

        QuietLedgerText("微信、支付宝和招行不再读取页面或自动翻页。漏记可手记或导入 CSV，旧账仍可核对。",
            token = TypeTokens.labelSmall, color = colors.labelSecondary, tabular = false,
            modifier = Modifier.padding(top = Dimens.cardGap, start = 4.dp, end = 4.dp))

        Spacer(Modifier.height(Dimens.cardGap))
        BankSmsSetting(sms) { enable ->
            BankSms.setEnabled(context, enable)
            refresh()
        }

        Spacer(Modifier.height(Dimens.cardGap))
        RecoverySection(options, recovery, onRefresh = ::refresh)

        Spacer(Modifier.height(Dimens.cardGap))
        ShizukuGrantSection(grants, onRefresh = ::refresh)

        Spacer(Modifier.height(Dimens.cardGap))
        BackgroundProtectionSection(background, onRefresh = ::refresh)

        Spacer(Modifier.height(Dimens.sectionGapTop))
        Box(Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
            .clip(RoundedCornerShape(Dimens.radiusCard)).background(colors.fill)
            .clickable(role = Role.Button) { refresh() },
            contentAlignment = Alignment.Center) {
            QuietLedgerText("重新检测", token = TypeTokens.buttonLarge, color = colors.label, tabular = false)
        }
    }
}

/** 分类规则加载异常横幅。 */
@Composable
private fun StatusBanner(
    icon: GlyphKind,
    tint: androidx.compose.ui.graphics.Color,
    title: String,
    body: String,
) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(Dimens.radiusCard))
        .background(tint.copy(alpha = 0.14f)).padding(13.dp),
        verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        LedgerGlyph(icon, tint, Modifier.size(17.dp))
        Column(Modifier.weight(1f)) {
            QuietLedgerText(title, token = TypeTokens.subheadline.copy(weight = 650), color = tint, tabular = false)
            QuietLedgerText(
                body,
                token = TypeTokens.caption2.copy(weight = 500),
                color = tint.copy(alpha = 0.85f),
                tabular = false,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

@Composable
private fun PermissionRow(state: CapturePermissions.State, onClick: () -> Unit) {
    val colors = QuietLedgerTheme.colors
    val label = state.label
    val tint = when (state) {
        CapturePermissions.State.ENABLED -> colors.green
        CapturePermissions.State.DISABLED -> colors.labelSecondary
        else -> colors.orange
    }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 54.dp)
            .semantics { contentDescription = "通知使用权 $label" }
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp)) {
            Box(Modifier.size(28.dp).clip(RoundedCornerShape(8.dp))
                .background(colors.blue.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                LedgerGlyph(GlyphKind.TAG, colors.blue, Modifier.size(15.dp))
            }
            Column(Modifier.weight(1f)) {
                QuietLedgerText("通知使用权", token = SettingsSpec.TITLE, color = colors.label,
                    tabular = false, maxLines = 1, overflow = TextOverflow.Ellipsis)
                QuietLedgerText("点击管理授权", token = SettingsSpec.SUBTITLE, color = colors.labelTertiary,
                    tabular = false, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 1.dp))
            }
            // 状态点 + 文字：不只靠颜色区分（色觉障碍用户也要能读出来）。
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(tint))
                QuietLedgerText(label, token = TypeTokens.caption2.copy(weight = 600), color = tint,
                    tabular = false, maxLines = 1)
            }
            LedgerGlyph(GlyphKind.CHEVRON, colors.labelTertiary, Modifier.size(15.dp))
        }
    }
}

@Composable
private fun BankSmsSetting(status: BankSms.Status, update: (Boolean) -> Unit) {
    val context = LocalContext.current
    val colors = QuietLedgerTheme.colors
    val on = status.enabled
    var denied by remember(status.granted) { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        update(granted)
        denied = !granted
    }
    QuietLedgerCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Row(Modifier.fillMaxWidth().toggleable(value = on, role = Role.Switch) { enable ->
                denied = false
                if (enable && !status.granted) permission.launch(Manifest.permission.RECEIVE_SMS) else update(enable)
            }, verticalAlignment = Alignment.CenterVertically) {
                QuietLedgerText("银行短信记账", token = TypeTokens.captionStrong, color = colors.label,
                    modifier = Modifier.weight(1f))
                Switch(checked = on, onCheckedChange = null, colors = SwitchDefaults.colors(
                    checkedTrackColor = QuietLedgerTheme.accentFill, checkedThumbColor = colors.white))
            }
            QuietLedgerText("开启后接收新短信，只解析支持的银行服务号发来的动账信息。请先添加银行卡并填写尾号。不读历史短信，不保存短信原文。疑似重复的交易请在收件箱核对。",
                token = TypeTokens.footnote, color = colors.labelSecondary, modifier = Modifier.padding(top = 8.dp))
            if (status.granted && !on) {
                QuietLedgerText("已获得接收短信权限。打开上方开关后才会接收银行短信。",
                    token = TypeTokens.footnote, color = colors.labelSecondary, modifier = Modifier.padding(top = 8.dp))
            } else if (!status.granted && (denied || status.receiverEnabled)) {
                QuietLedgerText("未获得接收短信权限。若系统不允许授权，可继续使用银行 App 通知记账。",
                    token = TypeTokens.footnote, color = colors.orange, modifier = Modifier.padding(top = 8.dp))
                if (status.receiverEnabled) QuietLedgerText("原接收开关仍保留，重新授权后会恢复接收。",
                    token = TypeTokens.footnote, color = colors.orange, modifier = Modifier.padding(top = 4.dp))
                QuietLedgerText("查看应用权限", token = TypeTokens.footnote, color = colors.blue,
                    modifier = Modifier.clickable {
                        openGrantSettings(context, GrantItem.SMS)
                    }.padding(vertical = 12.dp))
            }
        }
    }
}
