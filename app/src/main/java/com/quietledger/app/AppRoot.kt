package com.quietledger.app
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.ui.theme.QuietLedgerText
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.core.ui.theme.ThemeMode
import com.quietledger.app.core.ui.theme.TypeTokens
import com.quietledger.app.feature.ledger.common.QuietToastController
import com.quietledger.app.feature.ledger.common.QuietToastHost
import com.quietledger.app.feature.inbox.InboxContent; import com.quietledger.app.feature.inbox.InboxViewModel
import com.quietledger.app.feature.ledger.home.HomeContent; import com.quietledger.app.feature.ledger.home.HomeViewModel
import com.quietledger.app.feature.ledger.home.LocalManualEntryKey
import com.quietledger.app.feature.ledger.home.LocalManualEntryActive
import com.quietledger.app.feature.ledger.home.manualEntrySession
import com.quietledger.app.feature.ledger.ledger.LedgerContent; import com.quietledger.app.feature.ledger.ledger.LedgerDetailHost
import com.quietledger.app.feature.ledger.ledger.LedgerFilter
import com.quietledger.app.feature.ledger.ledger.LedgerSearchScreen
import com.quietledger.app.feature.ledger.ledger.LedgerSubTab
import com.quietledger.app.feature.ledger.ledger.LedgerViewModel
import com.quietledger.app.feature.settings.AutoBackupSheet
import com.quietledger.app.feature.settings.CapturePermissions
import com.quietledger.app.feature.settings.CapturePermissionsContent
import com.quietledger.app.feature.settings.CsvImportSheet
import com.quietledger.app.feature.settings.MerchantMemoryScreen
import com.quietledger.app.feature.settings.SettingsContent; import com.quietledger.app.feature.settings.SettingsViewModel
import com.quietledger.app.feature.settings.readRulesJson; import com.quietledger.app.feature.settings.rememberSettingsActions

/**
 * 应用外壳。底栏只负责选择主页面，搜索、详情和二级页仍由各自的返回操作关闭。
 *
 * @param themeMode 当前外观档位，由 [MainActivity] 按 `ThemeModeStore` 初始化并透传下来。
 *   主题包裹必须留在 Activity 层（`QuietLedgerTheme` 要在 `Surface` 之外），
 *   所以在首页点选新档位后，通过 [onSelectThemeMode] 回到 Activity 改状态，整棵树随之重组变色。
 */
@Composable
fun AppRoot(
    themeMode: ThemeMode,
    onSelectThemeMode: (ThemeMode) -> Unit,
    pendingRoute: String? = null,
    onConsumedRoute: () -> Unit = {},
) {
    var current by rememberSaveable { mutableIntStateOf(AppTab.HOME.ordinal) }
    val ledgerManual = manualEntrySession(AppTab.LEDGER.name)
    val colors = QuietLedgerTheme.colors; val context = LocalContext.current
    val container = remember(context) { QuietLedgerApp.containerOf(context) }
    val viewModel: HomeViewModel = viewModel(factory = container.homeViewModelFactory)
    val state by viewModel.state.collectAsState()
    val inboxViewModel: InboxViewModel = viewModel(factory = container.inboxViewModelFactory)
    val inboxState by inboxViewModel.state.collectAsState()
    val ledgerViewModel: LedgerViewModel = viewModel(factory = container.ledgerViewModelFactory)
    val ledgerDetail by ledgerViewModel.detail.collectAsState()
    val settingsViewModel: SettingsViewModel = viewModel(factory = container.settingsViewModelFactory)
    val settingsState by settingsViewModel.state.collectAsState()
    val merchantMemories by settingsViewModel.merchantMemories.collectAsState()
    val categories by settingsViewModel.categories.collectAsState()
    val accounts by settingsViewModel.accounts.collectAsState()
    val rulesJson by produceState("") { value = readRulesJson(context) }
    val onSettingsAction = rememberSettingsActions(settingsViewModel, rulesJson)
    // 二级页面返回到进入前的 Tab。
    var showCapturePermissions by rememberSaveable { mutableStateOf(false) }
    var showMerchantMemory by rememberSaveable { mutableStateOf(false) }
    var showCsvImportSheet by rememberSaveable { mutableStateOf(false) }
    var showAutoBackupSheet by rememberSaveable { mutableStateOf(false) }
    var showLedgerSearch by rememberSaveable { mutableStateOf(false) }
    val pickAutoBackupFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) settingsViewModel.onAutoBackupFolderPicked(uri)
    }
    var ledgerSubTab by rememberSaveable { mutableStateOf(LedgerSubTab.DETAILS) }
    val openCapture: () -> Unit = {
        showMerchantMemory = false
        showCapturePermissions = true
    }
    val openMerchantMemory: () -> Unit = {
        showCapturePermissions = false
        showMerchantMemory = true
    }
    var captureWarning by remember { mutableStateOf(captureWarningText(context)) }
    val currentTab = AppTab.entries[current]
    val selectTab: (AppTab) -> Unit = { tab ->
        ledgerSubTab = nextLedgerSubTabForTabSelection(tab, ledgerSubTab)
        current = tab.ordinal
    }
    val showingSubpage = showCapturePermissions || showMerchantMemory
    var lastHomeBackAtMs by remember(currentTab, showingSubpage) { mutableLongStateOf(0L) }
    val closeCapture = {
        showCapturePermissions = false
        captureWarning = captureWarningText(context)
    }
    // 搜索和页面内的选择模式由各自的 BackHandler 优先处理。
    BackHandler(enabled = !showLedgerSearch) {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        when (
            val action = resolveRootBackAction(
                showCapturePermissions = showCapturePermissions,
                showMerchantMemory = showMerchantMemory,
                currentTab = currentTab,
                lastHomeBackAtMs = lastHomeBackAtMs,
                nowMs = nowMs,
            )
        ) {
            MainBackAction.CloseCapturePermissions -> closeCapture()
            MainBackAction.CloseMerchantMemory -> showMerchantMemory = false
            MainBackAction.BackToHome -> {
                ledgerSubTab = LedgerSubTab.DETAILS
                current = AppTab.HOME.ordinal
            }
            MainBackAction.ExitApp -> (context as? android.app.Activity)?.finish()
            is MainBackAction.PromptExitAgain -> {
                lastHomeBackAtMs = action.recordedAtMs
                QuietToastController.show("再按一次退出${context.getString(R.string.app_name)}")
            }
        }
    }
    // 冷启动 20 秒宽限期结束后重测一次：避免刚进首页系统还在绑定时误弹，超时仍未连上则自动浮出提示。
    LaunchedEffect(Unit) {
        val waitMs = CapturePermissions.coldStartRemainingMs()
        if (waitMs > 0L) {
            kotlinx.coroutines.delay(waitMs + 150L)
            captureWarning = captureWarningText(context)
        }
    }
    // 账单页删除/修改流水的结果提示（成功要说清变化，失败要说清为什么）。
    var ledgerHint by remember { mutableStateOf<String?>(null) }
    // 桌面小组件和晚间提醒直达目标 Tab。
    LaunchedEffect(pendingRoute) {
        val route = pendingRoute ?: return@LaunchedEffect
        val target = when (route) {
            MainActivity.ROUTE_INBOX -> AppTab.INBOX
            MainActivity.ROUTE_LEDGER, MainActivity.ROUTE_MANUAL -> AppTab.LEDGER
            MainActivity.ROUTE_HOME -> AppTab.HOME
            else -> null
        }
        if (target != null) {
            showCapturePermissions = false
            showMerchantMemory = false
            showLedgerSearch = false
            if (target == AppTab.LEDGER) ledgerSubTab = LedgerSubTab.DETAILS
            current = target.ordinal
            // 与路由消费同步，避免切页后、账单页首次组合前重建丢失请求。
            if (route == MainActivity.ROUTE_MANUAL) ledgerManual.visible.value = true
        }
        onConsumedRoute()
    }
    // 回到前台时刷新账本与权限体检：保证通知/无障碍入账与设置改动立即反映在当前页。
    val lifecycleOwner = LocalLifecycleOwner.current
    // 切页已有独立的刷新逻辑，避免重新注册观察器时重复触发 ON_RESUME。
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                captureWarning = captureWarningText(context)
                QuietToastController.consumePendingOnResume()
                settingsViewModel.checkAutoBackupOverdue()
                if (AppTab.entries[current] == AppTab.INBOX) {
                    inboxViewModel.refresh()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    Box(Modifier.fillMaxSize()) {
        Scaffold(Modifier.fillMaxSize(), containerColor = colors.bgGrouped,
            bottomBar = {
                if (!showingSubpage && !showLedgerSearch) {
                    QuietLedgerTabBar(currentTab, inboxState.pendingCount, selectTab)
                }
            },
        ) { inner ->
            TabPage(inner, if (showingSubpage) null else currentTab,
                swipeEnabled = !showLedgerSearch && !showCsvImportSheet && !showAutoBackupSheet,
                onSelect = selectTab,
            ) { page ->
                if (showCapturePermissions) {
                    CapturePermissionsContent(onBack = closeCapture)
                } else if (showMerchantMemory) {
                    MerchantMemoryScreen(
                        memories = merchantMemories,
                        categories = categories,
                        onUpdateCategory = settingsViewModel::updateMerchantMemoryCategory,
                        onUpdateAlias = settingsViewModel::updateMerchantMemoryAlias,
                        onDelete = settingsViewModel::deleteMerchantMemory,
                        onDeleteBatch = settingsViewModel::deleteMerchantMemories,
                        onBack = { showMerchantMemory = false },
                        accounts = accounts,
                    )
                } else when (page) {
                    null -> Unit
                    AppTab.HOME -> HomeContent(state, { current = AppTab.INBOX.ordinal },
                        { ledgerSubTab = LedgerSubTab.DETAILS; current = AppTab.LEDGER.ordinal },
                        { current = AppTab.ME.ordinal },
                        themeMode = themeMode, onSelectThemeMode = onSelectThemeMode,
                        onOpenCapturePermissions = openCapture, captureWarning = captureWarning,
                        onOpenLedgerAccount = { accountId ->
                            ledgerViewModel.selectFilter(LedgerFilter.account(accountId).id)
                            ledgerSubTab = LedgerSubTab.DETAILS
                            current = AppTab.LEDGER.ordinal
                        },
                        onOpenSavingsInLedger = {
                            ledgerSubTab = LedgerSubTab.SAVINGS
                            current = AppTab.LEDGER.ordinal
                        })
                    AppTab.INBOX -> InboxContent(
                        inboxState,
                        onConfirm = { id ->
                            if (inboxState.cards.any { it.txId == id && it.reviewRefund }) {
                                ledgerSubTab = LedgerSubTab.DETAILS
                                current = AppTab.LEDGER.ordinal
                                ledgerViewModel.openTx(id, startInLinkRefund = true)
                            } else inboxViewModel.confirm(id)
                        },
                        onChangeCategory = inboxViewModel::setCategory,
                        onLinkAaRepayment = { txId, aaId ->
                            inboxViewModel.linkAaRepayment(txId, aaId) { ok, hint ->
                                if (!ok) ledgerHint = hint
                            }
                        },
                        onDelete = inboxViewModel::delete,
                        onAaRefund = { plan, keep ->
                            inboxViewModel.confirmAaRefund(plan, keep) { QuietToastController.show(it) }
                        },
                        onAlipayAccount = { hash, id ->
                            inboxViewModel.confirmAlipayAccount(hash, id) { QuietToastController.show(it) }
                        },
                        onIgnoreBankReview = { hash ->
                            inboxViewModel.ignoreBankReview(hash) { QuietToastController.show(it) }
                        },
                        loadRefunds = inboxViewModel::refundOptions,
                        onPickRefund = { hash, option ->
                            inboxViewModel.resolveDuplicate(hash, option.originId, option) { QuietToastController.show(it) }
                        },
                        onResolve = { hash, id ->
                            inboxViewModel.resolveDuplicate(hash, id) { QuietToastController.show(it) }
                        },
                    )
                    AppTab.LEDGER -> {
                        val ledgerState by ledgerViewModel.state.collectAsState()
                        LedgerContent(
                            ledgerState, ledgerViewModel::shiftMonthPrev, ledgerViewModel::shiftMonthNext,
                            ledgerViewModel::selectFilter, ledgerViewModel::openTx, { current = AppTab.ME.ordinal },
                            onOpenCapturePermissions = openCapture,
                            onDeleteTxs = { ids -> ledgerViewModel.removeTxs(ids) { hint -> ledgerHint = hint } },
                            onSelectMonth = ledgerViewModel::selectMonth,
                            selectedSubTab = ledgerSubTab,
                            merchantViewModel = ledgerViewModel,
                            onSelectSubTab = { ledgerSubTab = it },
                            onApplySavingsTransfer = { delta, note ->
                                ledgerViewModel.applySavingsTransfer(context, delta, note) { hint ->
                                    QuietToastController.show(hint)
                                }
                            },
                            onCalibrateSavingsBalance = { target ->
                                ledgerViewModel.calibrateSavingsBalance(context, target) { hint ->
                                    QuietToastController.show(hint)
                                }
                            },
                            onDeleteSavingsRecord = { recId ->
                                ledgerViewModel.deleteSavingsRecord(context, recId) { hint ->
                                    QuietToastController.show(hint)
                                }
                            },
                            onSelectExpenseRange = ledgerViewModel::setExpenseChartRange,
                            onResetExpenseRange = ledgerViewModel::resetExpenseChartRange,
                            onSelectSavingsRange = ledgerViewModel::setSavingsChartRange,
                            onResetSavingsRange = ledgerViewModel::resetSavingsChartRange,
                            manualAccounts = state.accounts,
                            manualCategories = state.categoryOptions,
                            onRecordManual = viewModel::recordManual,
                            onOpenSearch = { showLedgerSearch = true },
                        )
                        // 删除/编辑流水：ViewModel 内部做事务，结果通过即时胶囊 HUD 回报。
                        LedgerDetailHost(
                            ledgerDetail, ledgerViewModel::openTx, ledgerViewModel::calibrateBalance, ledgerViewModel::closeDetail,
                            onDeleteTx = { txId -> ledgerViewModel.removeTx(txId) { hint -> ledgerHint = hint } },
                            onDeleteTxWithRefunds = { txId ->
                                ledgerViewModel.removeTxWithRefunds(txId) { hint -> ledgerHint = hint }
                            },
                            onDeleteRelatedRefund = { originTxId, refundTxId ->
                                ledgerViewModel.removeRelatedRefund(originTxId, refundTxId) { hint -> ledgerHint = hint }
                            },
                            onUpdateTx = { txId, catId, merchant, applyToFuture ->
                                ledgerViewModel.updateTx(txId, catId, merchant, applyToFuture) { hint -> ledgerHint = hint }
                            },
                            onConvertTransferToExpense = { txId ->
                                ledgerViewModel.convertTransferToExpense(txId) { hint -> ledgerHint = hint }
                            },
                            onConvertExpenseToTransfer = { txId, targetAccountId ->
                                ledgerViewModel.convertExpenseToTransfer(txId, targetAccountId) { hint -> ledgerHint = hint }
                            },
                            onSplitAa = { txId, headcount ->
                                ledgerViewModel.splitAaByHeadcount(txId, headcount) { hint -> ledgerHint = hint }
                            },
                            onMarkAaSettled = { txId ->
                                ledgerViewModel.markAaSettled(txId) { hint -> ledgerHint = hint }
                            },
                            onLinkAaRepayment = { txId, aaId ->
                                ledgerViewModel.linkAaRepayment(txId, aaId) { hint -> ledgerHint = hint }
                            },
                            onLinkRefund = { txId, option ->
                                ledgerViewModel.linkRefund(txId, option) { hint -> ledgerHint = hint }
                            },
                            onConfirmRefundAsOrdinaryIncome = { txId ->
                                ledgerViewModel.confirmRefundAsOrdinaryIncome(txId) { hint -> ledgerHint = hint }
                            },
                            onBudgetMode = { txId, mode, remember ->
                                ledgerViewModel.setBudgetMode(txId, mode, remember) { hint -> ledgerHint = hint }
                            },
                            onToggleExcludeFromStats = { txId ->
                                ledgerViewModel.toggleExcludeFromStats(txId) { hint -> ledgerHint = hint }
                            },
                        )
                    }
                    AppTab.ME -> {
                        SettingsContent(settingsState.copy(toast = null), onSettingsAction, settingsViewModel::dismissToast,
                            onOpenCapturePermissions = openCapture,
                            onOpenMerchantMemory = openMerchantMemory,
                            merchantMemoryCount = merchantMemories.size,
                            onOpenCsvImport = { showCsvImportSheet = true },
                            onOpenAutoBackup = { showAutoBackupSheet = true })
                        if (showCsvImportSheet) {
                            CsvImportSheet(
                                onPreview = settingsViewModel::previewCsvImport,
                                onConfirmImport = { csvText, updateBalance ->
                                    settingsViewModel.importCsv(csvText, updateBalance) {
                                        showCsvImportSheet = false
                                    }
                                },
                                onShowHint = settingsViewModel::showToast,
                                onDismiss = { showCsvImportSheet = false },
                            )
                        }
                        if (showAutoBackupSheet) {
                            AutoBackupSheet(
                                config = settingsState.autoBackup,
                                isRunning = settingsState.autoBackupRunning,
                                onPickFolder = { pickAutoBackupFolder.launch(null) },
                                onRunNow = settingsViewModel::runAutoBackupNow,
                                onSave = { enabled, interval, customDays, hour, minute, retentionCount ->
                                    settingsViewModel.saveAutoBackupConfig(
                                        enabled = enabled,
                                        interval = interval,
                                        customDays = customDays,
                                        hour = hour,
                                        minute = minute,
                                        retentionCount = retentionCount,
                                    )
                                    showAutoBackupSheet = false
                                },
                                onDismiss = { showAutoBackupSheet = false },
                            )
                        }
                    }
                }
            }
        }
        AnimatedVisibility(
            visible = showLedgerSearch &&
                AppTab.entries[current] == AppTab.LEDGER &&
                !showCapturePermissions && !showMerchantMemory,
            enter = slideInHorizontally(
                initialOffsetX = { it / 4 },
                animationSpec = tween(260, easing = FastOutSlowInEasing),
            ) + fadeIn(tween(220)),
            exit = slideOutHorizontally(
                targetOffsetX = { it / 4 },
                animationSpec = tween(220, easing = FastOutSlowInEasing),
            ) + fadeOut(tween(180)),
        ) {
            LedgerSearchScreen(
                db = container.database,
                onDismiss = { showLedgerSearch = false },
                onOpenTx = { txId -> ledgerViewModel.openTx(txId) },
            )
        }
        QuietToastHost()
    }
    // 切 Tab 时刷新收件箱（首页与账单页已改由 Room Flow 自动推送，无需手动 refresh）。
    LaunchedEffect(current) {
        if (AppTab.entries[current] == AppTab.INBOX) {
            inboxViewModel.refresh()
        }
    }
    // 钱包同步结果使用应用内提示。
    LaunchedEffect(state.syncHint) {
        state.syncHint?.let {
            QuietToastController.show(it)
            viewModel.clearSyncHint()
        }
    }
    // 删除/编辑流水的结果提示，同样即时顶替消费。
    LaunchedEffect(ledgerHint) {
        ledgerHint?.let {
            QuietToastController.show(it)
            ledgerHint = null
        }
    }
    LaunchedEffect(settingsState.toast) {
        settingsState.toast?.let {
            QuietToastController.show(it)
            settingsViewModel.dismissToast()
        }
    }
    state.wechatBalanceMismatchPrompt?.let { prompt ->
        val observedText = Money.formatYuan(prompt.observedBalanceCents)
        val recordedText = prompt.recordedBalanceCents?.let(Money::formatYuan) ?: "尚未设置"
        val diffLine = prompt.recordedBalanceCents?.let { recorded ->
            val diff = prompt.observedBalanceCents - recorded
            when {
                diff > 0L -> "\n差额：微信比账本多 ${Money.formatYuan(diff)}"
                diff < 0L -> "\n差额：微信比账本少 ${Money.formatYuan(-diff)}"
                else -> ""
            }
        }.orEmpty()
        AlertDialog(
            onDismissRequest = viewModel::dismissWeChatBalanceMismatch,
            containerColor = colors.bgSecondary,
            title = {
                QuietLedgerText("微信钱包余额不一致", token = TypeTokens.sheetTitle, color = colors.label, tabular = false)
            },
            text = {
                QuietLedgerText(
                    "微信实读钱包余额：$observedText\nPebble 账本当前余额：$recordedText$diffLine\n\n可能存在未同步的红包、零钱通收益或手动误差，是否将账本微信余额同步校准为 $observedText？",
                    token = TypeTokens.footnote,
                    color = colors.labelSecondary,
                    tabular = false,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.updateWalletBalance(prompt.accountId, prompt.observedBalanceCents)
                    viewModel.dismissWeChatBalanceMismatch()
                }) {
                    QuietLedgerText(
                        "校准为 $observedText",
                        token = TypeTokens.button,
                        color = colors.blue,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissWeChatBalanceMismatch) {
                    QuietLedgerText("暂不调整", token = TypeTokens.button, color = colors.labelSecondary)
                }
            },
        )
    }
}

/** 每个主页面保存自己的滚动位置和 rememberSaveable 状态，二级页不覆盖来源页。 */
@Composable
internal fun TabPage(
    padding: PaddingValues,
    tab: AppTab?,
    swipeEnabled: Boolean = true,
    onSelect: (AppTab) -> Unit = {},
    content: @Composable (AppTab?) -> Unit,
) {
    val states = rememberSaveableStateHolder()
    Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
        if (tab == null) {
            content(null)
            return@Box
        }
        val pager = rememberPagerState(initialPage = tab.ordinal) { AppTab.entries.size }
        val select by rememberUpdatedState(onSelect)
        // 底栏、返回键和小组件直接定位。仅在翻页停稳后提交手势，避免中途刷新经过的页面。
        LaunchedEffect(tab, pager) {
            if (pager.currentPage != tab.ordinal || pager.isScrollInProgress) pager.scrollToPage(tab.ordinal)
            snapshotFlow { pager.settledPage }.collect { page ->
                if (page != tab.ordinal) select(AppTab.entries[page])
            }
        }
        HorizontalPager(
            state = pager, modifier = Modifier.fillMaxSize(),
            userScrollEnabled = swipeEnabled, key = { AppTab.entries[it].name },
        ) { index ->
            val page = AppTab.entries[index]
            // 外部导航时及时卸载旧窗口。仅在用户拖动期间允许邻页参与绘制。
            if (page != tab && !pager.isScrollInProgress) return@HorizontalPager
            states.SaveableStateProvider(page.name) {
                CompositionLocalProvider(
                    LocalManualEntryKey provides page.name,
                    LocalManualEntryActive provides (page == tab),
                ) { content(page) }
            }
        }
    }
}

private fun captureWarningText(context: android.content.Context): String? =
    CapturePermissions.warningText(context)

internal fun nextLedgerSubTabForTabSelection(
    targetTab: AppTab,
    currentSubTab: LedgerSubTab,
): LedgerSubTab = if (targetTab == AppTab.LEDGER) LedgerSubTab.DETAILS else currentSubTab

internal sealed interface MainBackAction {
    data object CloseCapturePermissions : MainBackAction
    data object CloseMerchantMemory : MainBackAction
    data object BackToHome : MainBackAction
    data class PromptExitAgain(val recordedAtMs: Long) : MainBackAction
    data object ExitApp : MainBackAction
}

internal const val BACK_EXIT_WINDOW_MS: Long = 2_000L

internal fun resolveRootBackAction(
    showCapturePermissions: Boolean,
    showMerchantMemory: Boolean,
    currentTab: AppTab,
    lastHomeBackAtMs: Long,
    nowMs: Long,
): MainBackAction = when {
    showCapturePermissions -> MainBackAction.CloseCapturePermissions
    showMerchantMemory -> MainBackAction.CloseMerchantMemory
    currentTab != AppTab.HOME -> MainBackAction.BackToHome
    lastHomeBackAtMs > 0L && (nowMs - lastHomeBackAtMs) in 0L..BACK_EXIT_WINDOW_MS -> MainBackAction.ExitApp
    else -> MainBackAction.PromptExitAgain(nowMs)
}
