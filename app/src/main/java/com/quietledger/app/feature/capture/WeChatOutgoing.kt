package com.quietledger.app.feature.capture

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.fusion.CaptureRole
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.engine.wechat.WeChatTextNormalizer
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TimeWindows
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityCoordinator

/** 同一笔微信转账或红包的收银台、通知和成功页只配对一次。 */
internal object WeChatOutgoing {
    private const val PREFIX = "wxp-"
    private const val WINDOW = TimeWindows.MERGE_WINDOW_MS

    fun isSocial(kind: PaymentKind) = kind == PaymentKind.TRANSFER_OUT || kind == PaymentKind.RED_PACKET_OUT

    fun pageKey(kind: PaymentKind, cents: Long, startedAt: Long) =
        PREFIX + kind.name + "-" + DedupHash.sha256Hex("wechat", kind.name, cents.toString(), startedAt.toString())

    fun isPage(key: String) = key.startsWith(PREFIX)
    fun kind(key: String): PaymentKind? = when {
        key.startsWith(PREFIX + "TRANSFER_OUT-") -> PaymentKind.TRANSFER_OUT
        key.startsWith(PREFIX + "RED_PACKET_OUT-") -> PaymentKind.RED_PACKET_OUT
        else -> null
    }

    // 「单发」是红包类型，不能当作好友昵称。
    private val packetLabel = Regex("^红包[（(](?:单发|群红包|普通红包|拼手气红包)[）)]")

    private fun person(title: String): String {
        val name = WeChatTextNormalizer.toSimplified(title.trim()).removePrefix("微信支付-").removePrefix("微信")
            .removePrefix("转账-转给").removePrefix("转账给").removePrefix("转账-")
            .replaceFirst(packetLabel, "红包")
            .removePrefix("红包-发给").removePrefix("红包-")
        return if (name in setOf("支付", "支付成功", "付款成功", "转账", "红包", "零钱", "转账支出")) ""
            else MerchantNormalizer.normalize(name)
    }

    fun inferredPacketName(title: String): Boolean =
        title.startsWith("微信红包-") && !title.startsWith("微信红包-发给")

    fun compatible(a: String, b: String): Boolean {
        val left = person(a)
        val right = person(b)
        return left.isBlank() || right.isBlank() || left == right
    }

    // 仅供同一次收银台的成功信号配对。聊天备注可能与微信支付实名不同。
    fun sameCheckout(kind: PaymentKind, pageTitle: String, other: String): Boolean =
        (kind == PaymentKind.RED_PACKET_OUT && inferredPacketName(pageTitle)) || compatible(pageTitle, other)

    // 成功页复用通知时保留原通知指纹，在已解决的关联记录里保存付款凭据。
    class Evidence(val links: List<SyncReviewEntity>, private val notifications: Map<Long, PaymentKind>) {
        private val pageKeys = links.filter { it.resolved && isPage(it.dedupHash) }
            .associate { it.originTxId to it.dedupHash }

        fun pageKind(tx: TransactionEntity) = kind(tx.dedupHash) ?: pageKeys[tx.id]?.let(::kind)
        fun recordedKind(tx: TransactionEntity) = pageKind(tx) ?: notifications[tx.id] ?: when {
            tx.merchantRaw.startsWith("微信红包") || tx.merchantRaw == "红包" -> PaymentKind.RED_PACKET_OUT
            tx.merchantRaw.startsWith("转账-转给") || tx.merchantRaw.startsWith("微信转账") -> PaymentKind.TRANSFER_OUT
            else -> null
        }

        fun canPair(
            tx: TransactionEntity, incoming: PaymentKind, title: String, activeCheckout: Boolean = false,
        ): Boolean {
            val existing = recordedKind(tx)
            if (existing != null && existing != incoming) return false
            if (activeCheckout && existing == incoming) return sameCheckout(incoming, title, tx.merchantRaw)
            return !isSocial(incoming) || compatible(tx.merchantRaw, title)
        }

        // 红包发出提示没有对方字段，「微信红包-昵称」可能来自聊天页的备注或控件。
        // 只在同一分钟、同种支出内用微信账单核实，不把弱提示当成排除原单的依据。
        fun canPairBill(tx: TransactionEntity, incoming: PaymentKind, title: String, minute: Long): Boolean {
            if (canPair(tx, incoming, title)) return true
            return incoming == PaymentKind.RED_PACKET_OUT && recordedKind(tx) == incoming &&
                tx.occurredAt / 60_000L == minute && tx.syncKind.isEmpty() &&
                tx.mergedRolesMask and CaptureRole.PAYMENT_PAGE.bit != 0 &&
                inferredPacketName(tx.merchantRaw)
        }

        fun availableNotice(tx: TransactionEntity) = pageKind(tx) == null &&
            tx.mergedRolesMask == CaptureRole.PAYMENT_NOTIFY.bit && tx.reviewStatus != ReviewStatus.USER_CONFIRMED
    }

    suspend fun evidence(db: AppDatabase, account: Long, cents: Long, at: Long, window: Long = WINDOW): Evidence {
        val links = db.transactionDao().bankReviewsAt(account, cents, false, at - window, at + window)
        val notifications = db.rawCaptureEventDao().recentNotifications(at - window, at + window, cents,
            LedgerCaptureBridge.EVENT_PAYMENT).mapNotNull { raw ->
            val id = raw.linkedTransactionId ?: return@mapNotNull null
            val label = raw.rawTextSanitized.substringAfter(" wxKind=", "").substringBefore(' ')
            val kind = PaymentKind.entries.firstOrNull { isSocial(it) && it.name == label } ?: return@mapNotNull null
            id to kind
        }.toMap()
        return Evidence(links, notifications)
    }

    /** 通知后到时仅配尚未使用过的成功页。另一轮支付已在进行时，先留给那轮付款确认。 */
    suspend fun matchLateNotice(db: AppDatabase, intent: PaymentIntent, account: Long): TransactionEntity? {
        if (intent.channel != PayChannel.WECHAT || intent.type != TxType.EXPENSE) return null
        val at = intent.capturedAt
        if (WeChatAccessibilityCoordinator.awaitingPayment(at, intent.amountCents)) return null
        val dao = db.transactionDao()
        val pages = dao.findByAmountWithin(intent.amountCents, at - WINDOW, at + WINDOW).filter {
            it.accountId == account && it.type == TxType.EXPENSE && it.reviewStatus != ReviewStatus.IGNORED &&
                kind(it.dedupHash) != null && (!isSocial(intent.kind) || kind(it.dedupHash) == intent.kind) &&
                (compatible(it.merchantRaw, intent.merchantRaw) ||
                    (intent.kind == PaymentKind.RED_PACKET_OUT && inferredPacketName(it.merchantRaw) &&
                        at - it.occurredAt in 0..WeChatAccessibilityCoordinator.CHECKOUT_TTL_MS))
        }
        if (pages.isEmpty()) return null
        val claimed = dao.bankReviewsAt(account, intent.amountCents, false, at - 2 * WINDOW, at + 2 * WINDOW)
            .filter { it.resolved && WalletNotificationGuard.owns(it.dedupHash) }
            .map { it.originTxId }.toSet()
        return pages.filterNot { it.id in claimed }.minByOrNull { kotlin.math.abs(it.occurredAt - at) }
    }
}
