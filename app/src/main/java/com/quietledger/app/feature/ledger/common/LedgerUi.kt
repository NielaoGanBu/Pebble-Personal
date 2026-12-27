package com.quietledger.app.feature.ledger.common

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.ui.theme.*

/** 定制语义矢量图标族：使用 Compose Canvas 手绘语义图形，彻底告别通用占位图标。 */
enum class GlyphKind {
    BANK, CHAT, DIAMOND, CAMPUS, SAVINGS,
    FOOD, BAG, GIFT, TAG, SCAN, CHEVRON, CLOSE, CHECK, SPLIT, PLUS, EDIT, TRASH,
    TRANSPORT, DAILY, UTILITIES, ENTERTAINMENT, MEDICAL, EDUCATION,
    PRIVACY, RADAR, BACKUP_RESTORE, CSV_TABLE,
}

enum class LedgerTint { BLUE, GREEN, ORANGE, PURPLE, TEAL, GRAY, RED }

/** [accountTint] 仅账户图标有值，分类图标为 null。 */
data class GlyphStyle(val kind: GlyphKind, val tint: LedgerTint, val accountTint: AccountTint? = null)

/** 统一按压缩放触感：按下 scale = 0.97f，松手弹簧回弹，不引发多余重组。 */
@Composable
fun Modifier.pressScale(interactionSource: InteractionSource): Modifier {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.97f else 1f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMedium),
        label = "press_scale",
    )
    return graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

@Composable
fun LedgerGlyph(kind: GlyphKind, color: Color, modifier: Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val strokeWidth = (minOf(w, h) * 0.11f).coerceIn(1.3.dp.toPx(), 2.2.dp.toPx())
        val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawSemanticGlyph(kind, color, w, h, stroke, strokeWidth)
    }
}

private fun DrawScope.drawSemanticGlyph(
    kind: GlyphKind, color: Color, w: Float, h: Float, stroke: Stroke, sw: Float,
) {
    when (kind) {
        GlyphKind.BANK -> {
            // 圆角银行卡 + 磁条
            drawRoundRect(color, Offset(w * 0.10f, h * 0.22f), Size(w * 0.80f, h * 0.56f), CornerRadius(w * 0.12f), style = stroke)
            drawLine(color, Offset(w * 0.12f, h * 0.42f), Offset(w * 0.88f, h * 0.42f), strokeWidth = sw * 1.15f)
            drawLine(color, Offset(w * 0.24f, h * 0.62f), Offset(w * 0.44f, h * 0.62f), strokeWidth = sw, cap = StrokeCap.Round)
        }
        GlyphKind.CHAT -> {
            // 微信对话气泡
            val p = Path().apply {
                moveTo(w * 0.22f, h * 0.72f)
                lineTo(w * 0.16f, h * 0.86f)
                lineTo(w * 0.34f, h * 0.76f)
                cubicTo(w * 0.52f, h * 0.82f, w * 0.86f, h * 0.72f, w * 0.86f, h * 0.47f)
                cubicTo(w * 0.86f, h * 0.24f, w * 0.64f, h * 0.14f, w * 0.48f, h * 0.14f)
                cubicTo(w * 0.26f, h * 0.14f, w * 0.14f, h * 0.30f, w * 0.14f, h * 0.48f)
                cubicTo(w * 0.14f, h * 0.58f, w * 0.17f, h * 0.66f, w * 0.22f, h * 0.72f)
            }
            drawPath(p, color, style = stroke)
            drawCircle(color, sw * 0.55f, Offset(w * 0.39f, h * 0.46f))
            drawCircle(color, sw * 0.55f, Offset(w * 0.59f, h * 0.46f))
        }
        GlyphKind.DIAMOND, GlyphKind.PRIVACY -> {
            // 盾牌 + 对勾（支付宝 / 隐私离线）
            val shield = Path().apply {
                moveTo(w * 0.50f, h * 0.12f)
                lineTo(w * 0.82f, h * 0.24f)
                lineTo(w * 0.82f, h * 0.50f)
                cubicTo(w * 0.82f, h * 0.70f, w * 0.66f, h * 0.82f, w * 0.50f, h * 0.88f)
                cubicTo(w * 0.34f, h * 0.82f, w * 0.18f, h * 0.70f, w * 0.18f, h * 0.50f)
                lineTo(w * 0.18f, h * 0.24f)
                close()
            }
            drawPath(shield, color, style = stroke)
            if (kind == GlyphKind.DIAMOND) {
                val check = Path().apply {
                    moveTo(w * 0.35f, h * 0.51f)
                    lineTo(w * 0.46f, h * 0.62f)
                    lineTo(w * 0.66f, h * 0.40f)
                }
                drawPath(check, color, style = stroke)
            } else {
                drawCircle(color, w * 0.08f, Offset(w * 0.50f, h * 0.46f), style = stroke)
                drawLine(color, Offset(w * 0.50f, h * 0.54f), Offset(w * 0.50f, h * 0.64f), sw, StrokeCap.Round)
            }
        }
        GlyphKind.CAMPUS -> {
            // 学位帽 / 一卡通
            val cap = Path().apply {
                moveTo(w * 0.50f, h * 0.20f)
                lineTo(w * 0.90f, h * 0.38f)
                lineTo(w * 0.50f, h * 0.56f)
                lineTo(w * 0.10f, h * 0.38f)
                close()
            }
            drawPath(cap, color, style = stroke)
            val base = Path().apply {
                moveTo(w * 0.28f, h * 0.48f)
                lineTo(w * 0.28f, h * 0.70f)
                cubicTo(w * 0.28f, h * 0.78f, w * 0.72f, h * 0.78f, w * 0.72f, h * 0.70f)
                lineTo(w * 0.72f, h * 0.48f)
            }
            drawPath(base, color, style = stroke)
            drawLine(color, Offset(w * 0.85f, h * 0.40f), Offset(w * 0.85f, h * 0.66f), sw, StrokeCap.Round)
        }
        GlyphKind.SAVINGS -> {
            // 存款基金：圆角保险箱 + 投币口
            drawRoundRect(color, Offset(w * 0.14f, h * 0.22f), Size(w * 0.72f, h * 0.58f), CornerRadius(w * 0.14f), style = stroke)
            drawLine(color, Offset(w * 0.36f, h * 0.14f), Offset(w * 0.64f, h * 0.14f), sw, StrokeCap.Round)
            drawCircle(color, w * 0.12f, Offset(w * 0.50f, h * 0.51f), style = stroke)
            drawLine(color, Offset(w * 0.50f, h * 0.46f), Offset(w * 0.50f, h * 0.56f), sw * 0.85f, StrokeCap.Round)
        }
        GlyphKind.FOOD -> {
            // 餐饮：左叉右刀
            drawLine(color, Offset(w * 0.32f, h * 0.16f), Offset(w * 0.32f, h * 0.84f), sw, StrokeCap.Round)
            drawLine(color, Offset(w * 0.22f, h * 0.16f), Offset(w * 0.22f, h * 0.40f), sw, StrokeCap.Round)
            drawLine(color, Offset(w * 0.42f, h * 0.16f), Offset(w * 0.42f, h * 0.40f), sw, StrokeCap.Round)
            drawLine(color, Offset(w * 0.22f, h * 0.40f), Offset(w * 0.42f, h * 0.40f), sw, StrokeCap.Round)
            drawLine(color, Offset(w * 0.68f, h * 0.16f), Offset(w * 0.68f, h * 0.84f), sw, StrokeCap.Round)
            val blade = Path().apply {
                moveTo(w * 0.68f, h * 0.16f)
                cubicTo(w * 0.82f, h * 0.24f, w * 0.82f, h * 0.46f, w * 0.68f, h * 0.52f)
            }
            drawPath(blade, color, style = stroke)
        }
        GlyphKind.GIFT -> {
            // 转账：双向箭头
            drawLine(color, Offset(w * 0.18f, h * 0.36f), Offset(w * 0.82f, h * 0.36f), sw, StrokeCap.Round)
            val topArrow = Path().apply {
                moveTo(w * 0.64f, h * 0.20f)
                lineTo(w * 0.82f, h * 0.36f)
                lineTo(w * 0.64f, h * 0.50f)
            }
            drawPath(topArrow, color, style = stroke)
            drawLine(color, Offset(w * 0.82f, h * 0.64f), Offset(w * 0.18f, h * 0.64f), sw, StrokeCap.Round)
            val botArrow = Path().apply {
                moveTo(w * 0.36f, h * 0.50f)
                lineTo(w * 0.18f, h * 0.64f)
                lineTo(w * 0.36f, h * 0.80f)
            }
            drawPath(botArrow, color, style = stroke)
        }
        GlyphKind.TAG -> {
            // 待分类：标签外形 + 圆孔
            val tag = Path().apply {
                moveTo(w * 0.18f, h * 0.18f)
                lineTo(w * 0.50f, h * 0.18f)
                lineTo(w * 0.84f, h * 0.52f)
                lineTo(w * 0.52f, h * 0.84f)
                lineTo(w * 0.18f, h * 0.50f)
                close()
            }
            drawPath(tag, color, style = stroke)
            drawCircle(color, sw * 0.7f, Offset(w * 0.34f, h * 0.34f))
        }
        GlyphKind.BAG -> {
            drawRoundRect(color, Offset(w * 0.20f, h * 0.34f), Size(w * 0.60f, h * 0.50f), CornerRadius(w * 0.10f), style = stroke)
            val handle = Path().apply {
                moveTo(w * 0.35f, h * 0.34f)
                cubicTo(w * 0.35f, h * 0.16f, w * 0.65f, h * 0.16f, w * 0.65f, h * 0.34f)
            }
            drawPath(handle, color, style = stroke)
        }
        GlyphKind.TRANSPORT -> {
            drawRoundRect(color, Offset(w * 0.22f, h * 0.16f), Size(w * 0.56f, h * 0.58f), CornerRadius(w * 0.14f), style = stroke)
            drawLine(color, Offset(w * 0.24f, h * 0.46f), Offset(w * 0.76f, h * 0.46f), sw)
            drawLine(color, Offset(w * 0.34f, h * 0.74f), Offset(w * 0.26f, h * 0.86f), sw, StrokeCap.Round)
            drawLine(color, Offset(w * 0.66f, h * 0.74f), Offset(w * 0.74f, h * 0.86f), sw, StrokeCap.Round)
        }
        GlyphKind.DAILY -> {
            val house = Path().apply {
                moveTo(w * 0.16f, h * 0.48f); lineTo(w * 0.50f, h * 0.18f); lineTo(w * 0.84f, h * 0.48f)
                moveTo(w * 0.26f, h * 0.42f); lineTo(w * 0.26f, h * 0.82f); lineTo(w * 0.74f, h * 0.82f); lineTo(w * 0.74f, h * 0.42f)
            }
            drawPath(house, color, style = stroke)
        }
        GlyphKind.UTILITIES -> {
            val bolt = Path().apply {
                moveTo(w * 0.56f, h * 0.14f); lineTo(w * 0.26f, h * 0.54f); lineTo(w * 0.50f, h * 0.54f)
                lineTo(w * 0.44f, h * 0.86f); lineTo(w * 0.74f, h * 0.46f); lineTo(w * 0.50f, h * 0.46f); close()
            }
            drawPath(bolt, color, style = stroke)
        }
        GlyphKind.ENTERTAINMENT -> {
            drawCircle(color, w * 0.36f, Offset(w * 0.50f, h * 0.50f), style = stroke)
            val play = Path().apply {
                moveTo(w * 0.43f, h * 0.36f); lineTo(w * 0.64f, h * 0.50f); lineTo(w * 0.43f, h * 0.64f); close()
            }
            drawPath(play, color, style = stroke)
        }
        GlyphKind.MEDICAL -> {
            drawRoundRect(color, Offset(w * 0.18f, h * 0.18f), Size(w * 0.64f, h * 0.64f), CornerRadius(w * 0.14f), style = stroke)
            drawLine(color, Offset(w * 0.50f, h * 0.34f), Offset(w * 0.50f, h * 0.66f), sw, StrokeCap.Round)
            drawLine(color, Offset(w * 0.34f, h * 0.50f), Offset(w * 0.66f, h * 0.50f), sw, StrokeCap.Round)
        }
        GlyphKind.RADAR -> {
            // 采集与权限：雷达波
            drawCircle(color, sw * 0.8f, Offset(w * 0.50f, h * 0.50f))
            drawArc(color, -45f, 90f, false, Offset(w * 0.28f, h * 0.28f), Size(w * 0.44f, h * 0.44f), style = stroke)
            drawArc(color, 135f, 90f, false, Offset(w * 0.28f, h * 0.28f), Size(w * 0.44f, h * 0.44f), style = stroke)
            drawArc(color, -45f, 90f, false, Offset(w * 0.12f, h * 0.12f), Size(w * 0.76f, h * 0.76f), style = stroke)
            drawArc(color, 135f, 90f, false, Offset(w * 0.12f, h * 0.12f), Size(w * 0.76f, h * 0.76f), style = stroke)
        }
        GlyphKind.BACKUP_RESTORE -> {
            // 备份与恢复：上下双箭头
            drawLine(color, Offset(w * 0.34f, h * 0.78f), Offset(w * 0.34f, h * 0.22f), sw, StrokeCap.Round)
            val up = Path().apply {
                moveTo(w * 0.20f, h * 0.36f); lineTo(w * 0.34f, h * 0.22f); lineTo(w * 0.48f, h * 0.36f)
            }
            drawPath(up, color, style = stroke)
            drawLine(color, Offset(w * 0.66f, h * 0.22f), Offset(w * 0.66f, h * 0.78f), sw, StrokeCap.Round)
            val down = Path().apply {
                moveTo(w * 0.52f, h * 0.64f); lineTo(w * 0.66f, h * 0.78f); lineTo(w * 0.80f, h * 0.64f)
            }
            drawPath(down, color, style = stroke)
        }
        GlyphKind.CSV_TABLE -> {
            // 导出 CSV：表格
            drawRoundRect(color, Offset(w * 0.16f, h * 0.20f), Size(w * 0.68f, h * 0.60f), CornerRadius(w * 0.10f), style = stroke)
            drawLine(color, Offset(w * 0.16f, h * 0.42f), Offset(w * 0.84f, h * 0.42f), sw)
            drawLine(color, Offset(w * 0.16f, h * 0.62f), Offset(w * 0.84f, h * 0.62f), sw)
            drawLine(color, Offset(w * 0.46f, h * 0.20f), Offset(w * 0.46f, h * 0.80f), sw)
        }
        GlyphKind.SCAN -> {
            drawRoundRect(color, Offset(w * 0.18f, h * 0.18f), Size(w * 0.64f, h * 0.64f), CornerRadius(w * 0.12f), style = stroke)
            drawLine(color, Offset(w * 0.32f, h * 0.40f), Offset(w * 0.68f, h * 0.40f), sw, StrokeCap.Round)
            drawLine(color, Offset(w * 0.32f, h * 0.58f), Offset(w * 0.56f, h * 0.58f), sw, StrokeCap.Round)
        }
        GlyphKind.CHEVRON -> {
            val chev = Path().apply {
                moveTo(w * 0.36f, h * 0.22f); lineTo(w * 0.64f, h * 0.50f); lineTo(w * 0.36f, h * 0.78f)
            }
            drawPath(chev, color, style = stroke)
        }
        GlyphKind.CLOSE -> {
            drawLine(color, Offset(w * 0.24f, h * 0.24f), Offset(w * 0.76f, h * 0.76f), sw, StrokeCap.Round)
            drawLine(color, Offset(w * 0.76f, h * 0.24f), Offset(w * 0.24f, h * 0.76f), sw, StrokeCap.Round)
        }
        GlyphKind.CHECK -> {
            val chk = Path().apply {
                moveTo(w * 0.22f, h * 0.52f); lineTo(w * 0.42f, h * 0.72f); lineTo(w * 0.78f, h * 0.30f)
            }
            drawPath(chk, color, style = stroke)
        }
        GlyphKind.SPLIT -> {
            drawCircle(color, sw * 0.8f, Offset(w * 0.26f, h * 0.50f))
            drawCircle(color, sw * 0.8f, Offset(w * 0.74f, h * 0.28f))
            drawCircle(color, sw * 0.8f, Offset(w * 0.74f, h * 0.72f))
            drawLine(color, Offset(w * 0.32f, h * 0.48f), Offset(w * 0.68f, h * 0.30f), sw, StrokeCap.Round)
            drawLine(color, Offset(w * 0.32f, h * 0.52f), Offset(w * 0.68f, h * 0.70f), sw, StrokeCap.Round)
        }
        GlyphKind.EDUCATION -> {
            // 学习：翻开的书本
            val book = Path().apply {
                moveTo(w * 0.14f, h * 0.26f)
                cubicTo(w * 0.30f, h * 0.20f, w * 0.44f, h * 0.24f, w * 0.50f, h * 0.32f)
                cubicTo(w * 0.56f, h * 0.24f, w * 0.70f, h * 0.20f, w * 0.86f, h * 0.26f)
                lineTo(w * 0.86f, h * 0.74f)
                cubicTo(w * 0.70f, h * 0.68f, w * 0.56f, h * 0.72f, w * 0.50f, h * 0.80f)
                cubicTo(w * 0.44f, h * 0.72f, w * 0.30f, h * 0.68f, w * 0.14f, h * 0.74f)
                close()
            }
            drawPath(book, color, style = stroke)
            drawLine(color, Offset(w * 0.50f, h * 0.32f), Offset(w * 0.50f, h * 0.80f), sw, StrokeCap.Round)
        }
        GlyphKind.PLUS -> {
            drawLine(color, Offset(w * 0.22f, h * 0.50f), Offset(w * 0.78f, h * 0.50f), sw, StrokeCap.Round)
            drawLine(color, Offset(w * 0.50f, h * 0.22f), Offset(w * 0.50f, h * 0.78f), sw, StrokeCap.Round)
        }
        GlyphKind.EDIT -> {
            // 铅笔图标：斜向笔身 + 笔尖 + 笔帽横线
            val pen = Path().apply {
                moveTo(w * 0.22f, h * 0.78f)
                lineTo(w * 0.28f, h * 0.58f)
                lineTo(w * 0.68f, h * 0.18f)
                lineTo(w * 0.82f, h * 0.32f)
                lineTo(w * 0.42f, h * 0.72f)
                close()
            }
            drawPath(pen, color, style = stroke)
            drawLine(color, Offset(w * 0.58f, h * 0.28f), Offset(w * 0.72f, h * 0.42f), sw * 0.9f, StrokeCap.Round)
        }
        GlyphKind.TRASH -> {
            // 极简垃圾桶：顶盖 + 提手 + 桶身 + 双竖筋
            drawLine(color, Offset(w * 0.20f, h * 0.28f), Offset(w * 0.80f, h * 0.28f), sw, StrokeCap.Round)
            val handle = Path().apply {
                moveTo(w * 0.38f, h * 0.28f); lineTo(w * 0.38f, h * 0.16f)
                lineTo(w * 0.62f, h * 0.16f); lineTo(w * 0.62f, h * 0.28f)
            }
            drawPath(handle, color, style = stroke)
            val bin = Path().apply {
                moveTo(w * 0.26f, h * 0.28f); lineTo(w * 0.30f, h * 0.82f)
                lineTo(w * 0.70f, h * 0.82f); lineTo(w * 0.74f, h * 0.28f)
            }
            drawPath(bin, color, style = stroke)
            drawLine(color, Offset(w * 0.43f, h * 0.43f), Offset(w * 0.43f, h * 0.67f), sw * 0.85f, StrokeCap.Round)
            drawLine(color, Offset(w * 0.57f, h * 0.43f), Offset(w * 0.57f, h * 0.67f), sw * 0.85f, StrokeCap.Round)
        }
    }
}

/** 分类 / 账户图标与语义色：颜色一律取主题语义色，不新造色值。 */
object LedgerVisuals {
    val fallback = GlyphStyle(GlyphKind.TAG, LedgerTint.GRAY)
    private val categories = mapOf(
        "dining" to GlyphStyle(GlyphKind.FOOD, LedgerTint.ORANGE),
        "shopping" to GlyphStyle(GlyphKind.BAG, LedgerTint.PURPLE),
        "social_transfer" to GlyphStyle(GlyphKind.GIFT, LedgerTint.BLUE),
        "transport" to GlyphStyle(GlyphKind.TRANSPORT, LedgerTint.BLUE),
        "daily" to GlyphStyle(GlyphKind.DAILY, LedgerTint.GREEN),
        "utilities" to GlyphStyle(GlyphKind.UTILITIES, LedgerTint.ORANGE),
        "entertainment" to GlyphStyle(GlyphKind.ENTERTAINMENT, LedgerTint.GREEN),
        "medical" to GlyphStyle(GlyphKind.MEDICAL, LedgerTint.RED),
        "education" to GlyphStyle(GlyphKind.EDUCATION, LedgerTint.PURPLE),
        "uncategorized" to GlyphStyle(GlyphKind.TAG, LedgerTint.ORANGE),
    )
    private val accounts = mapOf(
        "BANK_CARD" to GlyphStyle(GlyphKind.BANK, LedgerTint.BLUE, AccountTints.BANK_CARD),
        "WECHAT_BALANCE" to GlyphStyle(GlyphKind.CHAT, LedgerTint.GREEN, AccountTints.WECHAT_BALANCE),
        "ALIPAY_BALANCE" to GlyphStyle(GlyphKind.DIAMOND, LedgerTint.BLUE, AccountTints.ALIPAY_BALANCE),
        "CAMPUS_CARD" to GlyphStyle(GlyphKind.CAMPUS, LedgerTint.ORANGE, AccountTints.CAMPUS_CARD),
        "ALIPAY_HUABEI" to GlyphStyle(GlyphKind.BANK, LedgerTint.RED, AccountTints.ALIPAY_HUABEI),
        "SAVINGS_FUND" to GlyphStyle(GlyphKind.SAVINGS, LedgerTint.GREEN, AccountTints.WECHAT_BALANCE),
    )
    fun ofCategory(categoryId: String): GlyphStyle = categories[categoryId] ?: fallback
    fun ofAccountType(typeName: String): GlyphStyle = accounts[typeName] ?: fallback

    @Composable @ReadOnlyComposable
    fun foreground(tint: LedgerTint): Color = when (tint) {
        LedgerTint.BLUE -> QuietLedgerTheme.colors.blue
        LedgerTint.GREEN -> QuietLedgerTheme.colors.green
        LedgerTint.ORANGE -> QuietLedgerTheme.colors.orange
        LedgerTint.PURPLE -> QuietLedgerTheme.colors.purple
        LedgerTint.TEAL -> QuietLedgerTheme.colors.teal
        LedgerTint.RED -> QuietLedgerTheme.colors.red
        LedgerTint.GRAY -> QuietLedgerTheme.colors.labelSecondary
    }

    /** 图标容器底色：按高定规范使用墨松绿/珊瑚红/梅子紫 11%、琥珀金 12%、钴蓝 10%。 */
    @Composable @ReadOnlyComposable
    fun container(style: GlyphStyle): Color = style.accountTint?.backgroundIn(QuietLedgerTheme.isDark)
        ?: foreground(style.tint).copy(
            alpha = when (style.tint) {
                LedgerTint.ORANGE -> 0.12f
                LedgerTint.BLUE -> 0.10f
                else -> 0.11f
            }
        )
}

/** 交易流水行：36dp 图标 + 15sp 标题 + 13sp 副标题（可选 AA 胶囊标签）+ 17sp 金额，行高 ≥ 60dp。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TransactionRow(
    title: String,
    subtitle: String,
    amountCents: Long,
    type: TxType,
    categoryId: String,
    isIgnored: Boolean,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 0.dp,
    showSeparator: Boolean = false,
    onClick: () -> Unit = {},
    onLongClick: (() -> Unit)? = null,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    aaBadgeText: String? = null,
    aaSettled: Boolean = false,
    excludeFromBudget: Boolean = false,
    monthlySpread: Boolean = false,
    excludeFromStats: Boolean = false,
    /** 已全额退款：图标与标题置灰、只在金额上划删除线（局部划线），并挂「退款」胶囊。 */
    fullyRefunded: Boolean = false,
    /** 部分退款的胶囊文字（如「已退 ¥5.00」）；全额退款时忽略。 */
    partialRefundText: String? = null,
    /** 右侧金额下方的次要文字（如搜索结果行的时间 `12/21 17:36`）；为 null 时保持单行金额原样。 */
    trailingSubtext: String? = null,
    /** 可选关键词高亮标题；非 null 时替代 [title] 渲染，保持主账单页零改动。 */
    highlightedTitle: AnnotatedString? = null,
) {
    val colors = QuietLedgerTheme.colors
    val style = LedgerVisuals.ofCategory(categoryId)
    val clickModifier = if (onLongClick != null) {
        Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick)
    } else {
        Modifier.clickable(onClick = onClick)
    }
    Column(modifier) {
        if (showSeparator) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = horizontalPadding)
                    .height(Dimens.tabBarTopLine)
                    .background(colors.separatorSoft),
            )
        }
        Row(
            Modifier.fillMaxWidth().heightIn(min = ROW_MIN_HEIGHT).then(clickModifier)
                .padding(horizontal = horizontalPadding, vertical = Dimens.listRowPaddingV),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimens.listRowGap),
        ) {
            if (selectionMode) {
                Box(
                    Modifier.size(22.dp).clip(CircleShape)
                        .background(if (selected) colors.green else Color.Transparent)
                        .border(1.5.dp, if (selected) colors.green else colors.separator, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (selected) {
                        LedgerGlyph(GlyphKind.CHECK, Color.White, Modifier.size(13.dp))
                    }
                }
            }
            Box(
                Modifier.size(36.dp).graphicsLayer(alpha = if (fullyRefunded) 0.5f else 1f)
                    .clip(RoundedCornerShape(10.dp)).background(LedgerVisuals.container(style)),
                contentAlignment = Alignment.Center,
            ) {
                LedgerGlyph(style.kind, LedgerVisuals.foreground(style.tint), Modifier.size(18.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                val titleColor = if (isIgnored || fullyRefunded) colors.labelTertiary else colors.label
                if (highlightedTitle != null) {
                    BasicText(
                        text = highlightedTitle,
                        style = TextStyle(
                            color = titleColor,
                            fontSize = TypeTokens.subheadline.sizeSp.sp,
                            fontWeight = FontWeight(TypeTokens.subheadline.weight),
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    QuietLedgerText(
                        title, token = TypeTokens.subheadline, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = titleColor,
                    )
                }
                val displaySubtitle = if (aaBadgeText != null) subtitle.replace(" · $aaBadgeText", "") else subtitle
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    QuietLedgerText(
                        displaySubtitle, token = TypeTokens.footnote, color = colors.labelSecondary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (aaBadgeText != null) {
                        val badgeColor = if (aaSettled) colors.green else colors.purple
                        TransactionRowBadge(
                            text = aaBadgeText,
                            fgColor = badgeColor,
                            bgColor = badgeColor.copy(alpha = 0.11f),
                            borderColor = badgeColor,
                        )
                    }
                    if (excludeFromStats && type == TxType.EXPENSE) {
                        TransactionRowBadge(
                            text = "非本月支出",
                            fgColor = if (QuietLedgerTheme.isDark) Color(0xFFE5736D) else Color(0xFFB43E38),
                            bgColor = if (QuietLedgerTheme.isDark) Color(0xFF3A1E1C) else Color(0xFFFDEFEA),
                            borderColor = Color(0xFFC8524B),
                        )
                    }
                    if (excludeFromStats && type == TxType.INCOME) {
                        TransactionRowBadge(
                            text = "非本月收入",
                            fgColor = if (QuietLedgerTheme.isDark) Color(0xFF4CC398) else Color(0xFF16684C),
                            bgColor = if (QuietLedgerTheme.isDark) Color(0xFF162D24) else Color(0xFFEAF6F1),
                            borderColor = Color(0xFF1E7E5E),
                        )
                    }
                    if (fullyRefunded || partialRefundText != null) {
                        // 钴蓝：与「非本月支出」红、「非本月收入」绿、「非本月预算」琥珀区分开，表示钱已原路退回。
                        TransactionRowBadge(
                            text = if (fullyRefunded) "退款" else partialRefundText.orEmpty(),
                            fgColor = if (QuietLedgerTheme.isDark) Color(0xFF7FA6F0) else Color(0xFF2358C8),
                            bgColor = if (QuietLedgerTheme.isDark) Color(0xFF1A2335) else Color(0xFFEEF3FC),
                            borderColor = Color(0xFF2358C8),
                        )
                    }
                    if (excludeFromBudget || monthlySpread) {
                        TransactionRowBadge(
                            text = if (excludeFromBudget) "非本月预算" else "本月均摊",
                            fgColor = if (QuietLedgerTheme.isDark) Color(0xFFF0A64A) else Color(0xFFA6600B),
                            bgColor = if (QuietLedgerTheme.isDark) Color(0xFF352714) else Color(0xFFFDF5E9),
                            borderColor = Color(0xFFC87A19),
                        )
                    }
                }
            }
            if (trailingSubtext == null) {
                IgnoredAwareAmount(amountCents, type, isIgnored || fullyRefunded)
            } else {
                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    IgnoredAwareAmount(amountCents, type, isIgnored || fullyRefunded)
                    QuietLedgerText(
                        trailingSubtext,
                        token = TypeTokens.caption2,
                        color = colors.labelTertiary,
                        tabular = true,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun TransactionRowBadge(
    text: String,
    fgColor: Color,
    bgColor: Color,
    borderColor: Color = fgColor,
) {
    Box(
        Modifier.clip(RoundedCornerShape(5.dp))
            .background(bgColor)
            .border(0.75.dp, borderColor.copy(alpha = 0.45f), RoundedCornerShape(5.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        QuietLedgerText(
            text,
            token = TypeTokens.caption2.copy(weight = 650),
            color = fgColor,
            tabular = false,
            maxLines = 1,
        )
    }
}

/** 四大主 Tab（首页 / 账单 / 收件箱 / 我的）统一左上角页面眉标与主标题组件。 */
@Composable
fun QuietPageHead(
    eyebrow: String,
    title: String,
    modifier: Modifier = Modifier,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    val colors = QuietLedgerTheme.colors
    Row(
        modifier.fillMaxWidth().defaultMinSize(minHeight = 49.dp).padding(bottom = Dimens.pageHeadGap),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(Modifier.weight(1f)) {
            androidx.compose.foundation.text.BasicText(
                text = eyebrow,
                style = TypeTokens.labelSmall.style.tabularNumbers().copy(
                    fontSize = 11.5.sp,
                    lineHeight = 15.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    color = colors.labelSecondary,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(bottom = 3.dp),
            )
            androidx.compose.foundation.text.BasicText(
                text = title,
                style = TypeTokens.largeTitle.style.copy(
                    fontSize = 25.sp,
                    lineHeight = 31.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                    letterSpacing = (-0.5).sp,
                    color = colors.label,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically, content = trailing)
    }
}

/** 紧凑 3×3 九宫格分类选择器：图标在上、名称在下，当前选中态高亮深松墨边框与浅底。 */
@Composable
fun CategoryGrid3x3(
    categories: List<Pair<String, String>>,
    selectedId: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val pinePrimary = if (isDark) colors.green else Color(0xFF1E7E5E)
    val pineBg = if (isDark) colors.green.copy(alpha = 0.14f) else Color(0xFFEAF6F1)
    val itemBg = if (isDark) colors.fill else Color(0xFFF3F1EA)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        categories.chunked(3).forEach { rowCats ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                rowCats.forEach { (id, name) ->
                    val selected = id == selectedId
                    val style = LedgerVisuals.ofCategory(id)
                    Column(
                        Modifier.weight(1f).heightIn(min = Dimens.touchTargetMin)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (selected) pineBg else itemBg)
                            .border(
                                if (selected) 1.5.dp else 1.dp,
                                if (selected) pinePrimary else colors.separatorSoft,
                                RoundedCornerShape(12.dp),
                            )
                            .clickable(role = Role.RadioButton) { onSelect(id) }
                            .padding(vertical = 10.dp, horizontal = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterVertically),
                    ) {
                        LedgerGlyph(
                            style.kind,
                            if (selected) pinePrimary else LedgerVisuals.foreground(style.tint),
                            Modifier.size(20.dp),
                        )
                        QuietLedgerText(
                            name,
                            token = TypeTokens.caption2.copy(weight = if (selected) 700 else 600),
                            color = if (selected) pinePrimary else colors.label,
                            tabular = false,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                repeat(3 - rowCats.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/** 48dp 隐形热区 + 内层圆形按压缩放关闭按钮，彻底消除外框方形水波纹溢出。 */
@Composable
fun QuietCloseHitArea(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    innerSize: Dp = 29.dp,
) {
    val colors = QuietLedgerTheme.colors
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier.size(Dimens.touchTargetMin)
            .semantics { contentDescription = "关闭" }
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClose),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(innerSize).pressScale(interaction).clip(CircleShape).background(colors.fill),
            contentAlignment = Alignment.Center,
        ) {
            LedgerGlyph(GlyphKind.CLOSE, colors.labelSecondary, Modifier.size(15.dp))
        }
    }
}

@Composable
private fun IgnoredAwareAmount(amountCents: Long, type: TxType, isIgnored: Boolean) {
    val color = amountColor(type, isIgnored)
    if (!isIgnored) {
        MoneyText(amountCents, type, Modifier, TypeTokens.amount, color)
        return
    }
    QuietLedgerText(
        AnnotatedString(Money.formatSigned(amountCents, type), SpanStyle(textDecoration = TextDecoration.LineThrough)),
        token = TypeTokens.amount, color = color, maxLines = 1,
    )
}

/** 行高下限 60dp；整行热区随行高 ≥ 48dp。 */
val ROW_MIN_HEIGHT = 60.dp

/** 金额颜色：支出 label、收入 green、转账 blue、已忽略 labelTertiary。 */
@Composable
fun amountColor(type: TxType, isIgnored: Boolean): Color = when {
    isIgnored -> QuietLedgerTheme.colors.labelTertiary
    type == TxType.INCOME -> QuietLedgerTheme.colors.green
    type == TxType.TRANSFER -> QuietLedgerTheme.colors.blue
    else -> QuietLedgerTheme.colors.label
}

/** 已开启自动采集权限时的清爽胶囊提示。 */
@Composable
fun AutoCaptureActivePill(modifier: Modifier = Modifier) {
    val colors = QuietLedgerTheme.colors
    Row(
        modifier.clip(Dimens.pillShape)
            .background(colors.green.copy(alpha = 0.11f))
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(colors.green))
        QuietLedgerText(
            "静默自动采集运行中",
            token = TypeTokens.caption2.copy(weight = 650),
            color = colors.green,
            tabular = false,
        )
    }
}
