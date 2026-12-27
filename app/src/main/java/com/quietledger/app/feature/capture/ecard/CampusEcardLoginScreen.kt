package com.quietledger.app.feature.capture.ecard

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.engine.campus.CampusEcardApiClient
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.core.work.CampusEcardSyncWorker
import com.quietledger.app.feature.ledger.common.QuietToastController
import com.quietledger.app.feature.ledger.common.ToastTone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 东北大学校园卡 WebVPN 登录页（内嵌 WebView）：
 * - 仅加载 `webvpn.neu.edu.cn` 与 `pass.neu.edu.cn`，拦截一切外部跳转；
 * - 不保存统一认证密码。登录成功后加密保存会话，用户可单独开启一卡通自动续签。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun CampusEcardLoginScreen(
    onBack: () -> Unit,
    onCompleted: (String) -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var loadProgress by remember { mutableIntStateOf(0) }
    var statusText by remember { mutableStateOf("请登录东北大学统一身份认证以获取校园卡会话") }
    var currentUrl by remember { mutableStateOf(CampusEcardApiClient.CONSUME_INFO_URL) }
    var handledSuccess by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    var autoReloginEnabled by remember { mutableStateOf(CampusEcardCookieStore.hasAutoReloginCredentials(context)) }
    var autoPanelExpanded by remember { mutableStateOf(false) }
    var studentIdInput by remember { mutableStateOf("") }
    var queryPwdInput by remember { mutableStateOf("") }
    var savingCredentials by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.apply {
                stopLoading()
                destroy()
                // 本应用只有校园卡登录使用 WebView。退出后不额外保留网页的会话副本。
                CookieManager.getInstance().removeAllCookies(null)
            }
            webViewRef = null
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.bgGrouped),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.bgSecondary)
                    .clickable(onClick = onBack)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "返回",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.green,
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "校园卡 WebVPN 登录",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = colors.label,
                )
                Text(
                    text = statusText,
                    fontSize = 11.5.sp,
                    color = colors.labelSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.bgSecondary)
                    .clickable { webViewRef?.reload() }
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "刷新",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.labelSecondary,
                )
            }
        }

        if (loadProgress in 1..99) {
            LinearProgressIndicator(
                progress = { loadProgress / 100f },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp),
                color = colors.green,
                trackColor = colors.bgSecondary,
            )
        }

        Text(
            text = currentUrl,
            fontSize = 11.sp,
            color = colors.labelTertiary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.bgSecondary)
                .padding(horizontal = 16.dp, vertical = 6.dp),
        )

        AutoReloginConfigBar(
            enabled = autoReloginEnabled,
            expanded = autoPanelExpanded,
            studentId = studentIdInput,
            queryPassword = queryPwdInput,
            onToggleExpand = { autoPanelExpanded = !autoPanelExpanded },
            onStudentIdChange = { raw ->
                studentIdInput = raw.filter { !it.isWhitespace() }.take(20)
            },
            onQueryPasswordChange = { raw ->
                queryPwdInput = raw.filter(Char::isDigit).take(6)
            },
            onSave = save@{
                if (savingCredentials) return@save
                val sid = studentIdInput.trim()
                val pwd = queryPwdInput.trim()
                if (sid.isEmpty() || pwd.length != 6) {
                    QuietToastController.show("请输入学号与 6 位数字查询密码", ToastTone.WARNING)
                } else {
                    savingCredentials = true
                    queryPwdInput = ""
                    focusManager.clearFocus()
                    scope.launch {
                        val saved = withContext(Dispatchers.IO) {
                            CampusEcardCookieStore.saveAutoReloginCredentials(context, sid, pwd)
                        }
                        savingCredentials = false
                        if (saved) {
                            autoReloginEnabled = true
                            studentIdInput = ""
                            autoPanelExpanded = false
                            QuietToastController.show("已加密保存自动续签凭证", ToastTone.SUCCESS)
                        } else {
                            QuietToastController.show("无法安全保存，本次续签设置未生效", ToastTone.WARNING)
                        }
                    }
                }
            },
            onClear = clear@{
                if (savingCredentials) return@clear
                CampusEcardCookieStore.clearAutoReloginCredentials(context)
                autoReloginEnabled = false
                studentIdInput = ""
                queryPwdInput = ""
                focusManager.clearFocus()
                QuietToastController.show("已清除自动续签凭证", ToastTone.WARNING)
            },
        )

        AndroidView(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            update = { webView ->
                if (webView.layoutParams?.width != ViewGroup.LayoutParams.MATCH_PARENT ||
                    webView.layoutParams?.height != ViewGroup.LayoutParams.MATCH_PARENT
                ) {
                    webView.layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                }
            },
            factory = { ctx ->
                val cookieMgr = CookieManager.getInstance()
                cookieMgr.setAcceptCookie(true)
                WebView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    cookieMgr.setAcceptThirdPartyCookies(this, true)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.useWideViewPort = true
                    settings.loadWithOverviewMode = true
                    settings.setSupportZoom(true)
                    settings.builtInZoomControls = true
                    settings.displayZoomControls = false
                    settings.saveFormData = false

                    webChromeClient = object : WebChromeClient() {
                        override fun onProgressChanged(view: WebView?, newProgress: Int) {
                            loadProgress = newProgress
                        }
                    }

                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): Boolean {
                            val target = request?.url?.toString() ?: return false
                            if (target == "about:blank") return false
                            val allowed = CampusEcardApiClient.isAllowedUrl(target)
                            if (!allowed) {
                                statusText = "已拦截白名单外域名跳转"
                            }
                            return !allowed
                        }

                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            if (!url.isNullOrBlank()) currentUrl = url
                            when {
                                url != null && url.contains(CampusEcardApiClient.PASS_HOST, ignoreCase = true) ->
                                    statusText = "正在等待统一身份认证..."
                                url != null && url.contains("/selfsearch/", ignoreCase = true) &&
                                    url.contains("Login", ignoreCase = true) ->
                                    statusText = "请登录一卡通自助服务并输入验证码（可双指缩放）"
                            }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            if (!url.isNullOrBlank()) currentUrl = url
                            if (view == null || url.isNullOrBlank()) return

                            // 旧版桌面 selfsearch 页面使用绝对定位/负 margin-top 会把上半截表单顶出可视区，注入无害样式修正并聚焦登录区
                            if (url.contains("/selfsearch/", ignoreCase = true) &&
                                !url.contains("ConsumeInfo.aspx", ignoreCase = true)
                            ) {
                                view.evaluateJavascript(
                                    """
                                    (function(){
                                      try {
                                        var meta = document.querySelector('meta[name="viewport"]');
                                        if (!meta) {
                                          meta = document.createElement('meta');
                                          meta.name = 'viewport';
                                          document.head && document.head.appendChild(meta);
                                        }
                                        meta.content = 'width=device-width, initial-scale=1.0, maximum-scale=4.0, user-scalable=yes';
                                        if (document.documentElement) {
                                          document.documentElement.style.height = 'auto';
                                          document.documentElement.style.overflow = 'auto';
                                        }
                                        if (document.body) {
                                          document.body.style.height = 'auto';
                                          document.body.style.minHeight = '100vh';
                                          document.body.style.overflow = 'auto';
                                          document.body.style.paddingTop = '12px';
                                        }
                                        var els = document.querySelectorAll('div, table, form');
                                        for (var i = 0; i < els.length; i++) {
                                          var el = els[i];
                                          var cs = window.getComputedStyle(el);
                                          var r = el.getBoundingClientRect();
                                          if (r.top < 0 && r.height > 40) {
                                            if (cs.position === 'absolute' || cs.position === 'fixed') {
                                              el.style.position = 'relative';
                                              el.style.top = '0px';
                                            }
                                            if (parseFloat(cs.marginTop) < 0) {
                                              el.style.marginTop = '12px';
                                            }
                                            el.style.transform = 'none';
                                          }
                                        }
                                        var pwd = document.querySelector('input[type="password"]');
                                        if (pwd) {
                                          setTimeout(function(){
                                            pwd.scrollIntoView({ behavior: 'auto', block: 'center', inline: 'center' });
                                          }, 120);
                                        }
                                      } catch (e) {}
                                    })();
                                    """.trimIndent(),
                                    null,
                                )
                            }

                            if (handledSuccess) return
                            if (!url.contains("ConsumeInfo.aspx", ignoreCase = true) ||
                                url.contains(CampusEcardApiClient.PASS_HOST, ignoreCase = true)
                            ) {
                                // 若用户刚完成 selfsearch 登录跳到了首页/默认页而非 ConsumeInfo，自动跳转消费明细页触发采集
                                if (url.contains("/selfsearch/User/", ignoreCase = true) &&
                                    !url.contains("Login", ignoreCase = true)
                                ) {
                                    view.loadUrl(CampusEcardApiClient.CONSUME_INFO_URL)
                                }
                                return
                            }

                            // 校验 ConsumeInfo.aspx 已真正呈现校园卡页而非登录中转页，避免抢跑提取未完备 Cookie。
                            view.evaluateJavascript(
                                "(function(){return document.getElementById('__VIEWSTATE')!=null;})()",
                            ) { result ->
                                if (handledSuccess) return@evaluateJavascript
                                if (result?.trim() != "true") return@evaluateJavascript

                                val cookie = CookieManager.getInstance()
                                    .getCookie(CampusEcardApiClient.CONSUME_INFO_URL)
                                    ?.trim()
                                    ?.takeIf { it.isNotEmpty() }
                                    ?: CookieManager.getInstance()
                                        .getCookie(CampusEcardApiClient.WEBVPN_ORIGIN)
                                        ?.trim()
                                        ?.takeIf { it.isNotEmpty() }
                                    ?: return@evaluateJavascript

                                handledSuccess = true
                                statusText = "正在加密保存校园卡会话…"
                                scope.launch {
                                    val saved = withContext(Dispatchers.IO) {
                                        CampusEcardCookieStore.saveCookie(context, cookie)
                                    }
                                    if (!saved) {
                                        statusText = "无法安全保存会话，请返回后重新绑定"
                                        QuietToastController.show(statusText, ToastTone.WARNING)
                                        return@launch
                                    }
                                    statusText = "登录成功，正在同步校园卡账单…"
                                    runCatching { CampusEcardSyncWorker.schedule(context) }
                                    val db = QuietLedgerApp.sharedDatabase(context)
                                    val msg = when (
                                        val outcome = CampusEcardSyncCoordinator.syncWithContext(context, db)
                                    ) {
                                        is CampusEcardSyncCoordinator.SyncOutcome.Success ->
                                            if (outcome.sessionSaveFailed) "新增 ${outcome.inserted} 笔，无法安全保存新会话，请重新绑定"
                                            else "校园卡绑定并同步完成：新增 ${outcome.inserted} 笔（拉取 ${outcome.fetched} 笔）"
                                        CampusEcardSyncCoordinator.SyncOutcome.AuthExpired ->
                                            "校园卡登录态校验失败，请重试登录"
                                        CampusEcardSyncCoordinator.SyncOutcome.Disabled ->
                                            "已绑定，请在管理账户中开启校园卡后同步"
                                        CampusEcardSyncCoordinator.SyncOutcome.NoCookie ->
                                            "未能读取校园卡登录态，请重试"
                                        is CampusEcardSyncCoordinator.SyncOutcome.InvalidCredentials ->
                                            outcome.reason
                                        is CampusEcardSyncCoordinator.SyncOutcome.NetworkError ->
                                            "Cookie 已保存，本次同步失败：${outcome.reason}"
                                    }
                                    onCompleted(msg)
                                }
                            }
                        }
                    }

                    loadUrl(CampusEcardApiClient.CONSUME_INFO_URL)
                    webViewRef = this
                }
            },
        )
    }
}

@Composable
private fun AutoReloginConfigBar(
    enabled: Boolean,
    expanded: Boolean,
    studentId: String,
    queryPassword: String,
    onToggleExpand: () -> Unit,
    onStudentIdChange: (String) -> Unit,
    onQueryPasswordChange: (String) -> Unit,
    onSave: () -> Unit,
    onClear: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val pinePrimary = if (QuietLedgerTheme.isDark) colors.green else Color(0xFF194336)
    val badgeBg = if (enabled) pinePrimary.copy(alpha = 0.14f) else colors.fill
    val badgeColor = if (enabled) pinePrimary else colors.labelSecondary

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(colors.bgSecondary)
            .border(1.dp, colors.label.copy(alpha = 0.08f), RoundedCornerShape(14.dp)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggleExpand)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = "自动续签一卡通会话",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.label,
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(badgeBg)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = if (enabled) "已开启自动续签" else "未开启",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = badgeColor,
                    )
                }
            }
            Text(
                text = if (expanded) "收起" else "配置",
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                color = pinePrimary,
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "开启后，学号与 6 位一卡通查询密码加密保存在本机，仅用于续签。可随时清除。不会保存统一身份认证密码。",
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    color = colors.labelTertiary,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CompactCredentialInput(
                        value = studentId,
                        onValueChange = onStudentIdChange,
                        placeholder = if (enabled) "输入新学号可覆盖" else "学号",
                        keyboardType = KeyboardType.Ascii,
                        isPassword = false,
                        modifier = Modifier.weight(1f),
                    )
                    CompactCredentialInput(
                        value = queryPassword,
                        onValueChange = onQueryPasswordChange,
                        placeholder = "6位查询密码",
                        keyboardType = KeyboardType.NumberPassword,
                        isPassword = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (enabled) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(colors.fill)
                                .clickable(onClick = onClear)
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text = "清除凭证",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.labelSecondary,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(pinePrimary)
                            .clickable(onClick = onSave)
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = if (enabled) "更新凭证" else "保存并开启",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFFF6F4EE),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactCredentialInput(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    keyboardType: KeyboardType,
    isPassword: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = QuietLedgerTheme.colors
    val embedBg = if (QuietLedgerTheme.isDark) colors.fill else Color(0xFFF3F1EA)
    Box(
        modifier = modifier
            .height(40.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(embedBg)
            .border(1.dp, colors.label.copy(alpha = 0.08f), RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (value.isEmpty()) {
            Text(
                text = placeholder,
                fontSize = 12.5.sp,
                color = colors.labelTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            visualTransformation = if (isPassword) {
                PasswordVisualTransformation()
            } else {
                androidx.compose.ui.text.input.VisualTransformation.None
            },
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            textStyle = TextStyle(
                color = colors.label,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            ),
            cursorBrush = SolidColor(colors.green),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
