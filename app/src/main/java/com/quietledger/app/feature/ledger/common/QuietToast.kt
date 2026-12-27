package com.quietledger.app.feature.ledger.common

import android.graphics.Color as AndroidColor
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

enum class ToastTone {
    SUCCESS,
    WARNING,
    ERROR,
}

data class ToastPayload(
    val id: Long,
    val message: String,
    val tone: ToastTone = ToastTone.SUCCESS,
)

/**
 * 全局单槽位即时 HUD 提示控制器：
 * 每次调用 [show] 直接覆写当前 [ToastPayload]（不进系统排队队列），彻底消除连续操作后的滞后弹窗。
 */
object QuietToastController {
    private val seq = AtomicLong(0L)
    private val _current = MutableStateFlow<ToastPayload?>(null)
    val current: StateFlow<ToastPayload?> = _current.asStateFlow()

    @Volatile
    private var pendingResumePayload: Pair<String, ToastTone>? = null

    fun show(message: String, tone: ToastTone = inferTone(message)) {
        val clean = message.trim()
        if (clean.isEmpty()) return
        pendingResumePayload = null
        _current.value = ToastPayload(
            id = seq.incrementAndGet(),
            message = clean,
            tone = tone,
        )
    }

    /** 若当前不在本应用前台（如机主切出到桌面/微信），先暂存提示，等切回本应用 `ON_RESUME` 时再弹出胶囊。 */
    fun showOrQueueForResume(isForeground: Boolean, message: String, tone: ToastTone = inferTone(message)) {
        val clean = message.trim()
        if (clean.isEmpty()) return
        if (isForeground) {
            show(clean, tone)
        } else {
            pendingResumePayload = clean to tone
        }
    }

    fun consumePendingOnResume() {
        val pending = pendingResumePayload ?: return
        pendingResumePayload = null
        show(pending.first, pending.second)
    }

    fun dismiss(id: Long? = null) {
        val cur = _current.value ?: return
        if (id == null || cur.id == id) {
            _current.value = null
        }
    }

    fun inferTone(message: String): ToastTone = when {
        message.contains("失败") ||
            message.contains("错误") ||
            message.contains("无法") ||
            message.contains("不足") ||
            message.contains("不能为空") ||
            message.contains("异常") -> ToastTone.ERROR

        message.contains("已切出") ||
            message.contains("已停止") ||
            message.contains("非本月") ||
            message.contains("不计入") ||
            message.contains("提醒") ||
            message.contains("等待") ||
            message.contains("失效") ||
            message.contains("尚未") -> ToastTone.WARNING

        else -> ToastTone.SUCCESS
    }
}

private val HudCapsuleBg = Color(0xF0194336)
private val HudWarmText = Color(0xFFF6F4EE)
private val HudCapsuleBorder = Color(0x2EF6F4EE)
private val DotSuccess = Color(0xFF66D19E)
private val DotWarning = Color(0xFFF2C14E)
private val DotError = Color(0xFFFF7D75)

/**
 * 悬浮于顶层透明非聚焦 [Dialog] 窗口中的深松墨绿胶囊 HUD：
 * - 浮在 `ModalBottomSheet` 等任意弹层之上，且彻底不拦截底层触摸、不抢焦点；
 * - 缓存 [lastPayload] 与 [MutableTransitionState]，保证 1600ms 到期后完整播放 160ms 淡出 + 180ms 下沉动画。
 */
@Composable
fun QuietToastHost(modifier: Modifier = Modifier) {
    val payload by QuietToastController.current.collectAsState()
    var lastPayload by remember { mutableStateOf<ToastPayload?>(null) }
    val transitionState = remember { MutableTransitionState(false) }
    val scaleAnim = remember { Animatable(1f) }

    if (payload != null) {
        lastPayload = payload
        transitionState.targetState = true
    } else {
        transitionState.targetState = false
    }

    LaunchedEffect(payload?.id) {
        val id = payload?.id ?: return@LaunchedEffect
        scaleAnim.snapTo(0.94f)
        scaleAnim.animateTo(
            targetValue = 1f,
            animationSpec = spring(dampingRatio = 0.68f, stiffness = Spring.StiffnessMedium),
        )
    }

    LaunchedEffect(payload?.id) {
        val id = payload?.id ?: return@LaunchedEffect
        delay(1_600L)
        QuietToastController.dismiss(id)
    }

    LaunchedEffect(transitionState.currentState, transitionState.targetState, payload) {
        if (payload == null && !transitionState.currentState && !transitionState.targetState) {
            lastPayload = null
        }
    }

    val active = lastPayload
    val shouldMountDialog = active != null && (payload != null || transitionState.currentState || transitionState.targetState)
    if (!shouldMountDialog) return

    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        val view = LocalView.current
        SideEffect {
            val window = (view.parent as? DialogWindowProvider)?.window ?: return@SideEffect
            window.addFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            )
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.setDimAmount(0f)
            window.setBackgroundDrawable(ColorDrawable(AndroidColor.TRANSPARENT))
            window.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        }
        Box(
            modifier = modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                .padding(bottom = 84.dp, start = 24.dp, end = 24.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            AnimatedVisibility(
                visibleState = transitionState,
                enter = fadeIn(tween(160)) + slideInVertically(tween(200)) { it / 3 },
                exit = fadeOut(tween(160)) + slideOutVertically(tween(180)) { it / 4 },
            ) {
                val dotColor = when (active.tone) {
                    ToastTone.SUCCESS -> DotSuccess
                    ToastTone.WARNING -> DotWarning
                    ToastTone.ERROR -> DotError
                }
                val shape = RoundedCornerShape(999.dp)
                Row(
                    modifier = Modifier
                        .widthIn(max = 320.dp)
                        .graphicsLayer {
                            val s = scaleAnim.value
                            scaleX = s
                            scaleY = s
                        }
                        .shadow(elevation = 10.dp, shape = shape, clip = false)
                        .clip(shape)
                        .background(HudCapsuleBg)
                        .border(1.dp, HudCapsuleBorder, shape)
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                    BasicText(
                        text = active.message,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = androidx.compose.ui.text.TextStyle(
                            color = HudWarmText,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            lineHeight = 18.sp,
                            textAlign = TextAlign.Center,
                        ),
                    )
                }
            }
        }
    }
}
