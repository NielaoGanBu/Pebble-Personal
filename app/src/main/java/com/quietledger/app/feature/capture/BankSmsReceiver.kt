package com.quietledger.app.feature.capture

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Telephony
import android.util.Log
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.BankCardLookup
import com.quietledger.app.core.engine.notify.BankApp
import com.quietledger.app.core.engine.notify.BankNotificationParser
import com.quietledger.app.core.engine.notify.NotifyEvent
import com.quietledger.app.core.engine.notify.NotifyEvent.BankMovement.Kind
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.privacy.SensitiveText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BankSmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION || !BankSms.enabled(context)) return
        val parts = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }.getOrNull() ?: return
        val first = parts.firstOrNull() ?: return
        val sender = first.originatingAddress ?: return
        if (!BankSms.accepts(sender) || parts.size > 10 ||
            parts.any { it.originatingAddress != sender || it.messageBody == null }) return
        val body = parts.joinToString("") { it.messageBody }
        // 先合并分段再检查，认证类短信不进入异步任务或数据库。
        if (!BankSms.safeBody(body)) return
        val at = first.timestampMillis.takeIf { it > 0 } ?: return
        val app = context.applicationContext
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (BankSms.enabled(app)) BankSms.handle(QuietLedgerApp.sharedDatabase(app), sender, body, at)
            } catch (_: Exception) {
                Log.w("BankSms", "Bank message processing failed")
            } finally {
                pending.finish()
            }
        }
    }
}

internal object BankSms {
    private const val CMB = "95555"
    private val banks = mapOf(
        "95588" to BankApp.ICBC, "95533" to BankApp.CCB, "95599" to BankApp.ABC,
        "95566" to BankApp.BOC, "95559" to BankApp.BOCOM, "95580" to BankApp.PSBC,
        "95511" to BankApp.PAB, "95558" to BankApp.CITIC, "95528" to BankApp.SPDB,
        "95595" to BankApp.CEB, "95561" to BankApp.CIB, "95568" to BankApp.CMBC,
        "95508" to BankApp.CGB,
    )
    private fun number(sender: String) = sender.removePrefix("+86")
    fun accepts(sender: String) = number(sender) == CMB || number(sender) in banks
    private fun component(context: Context) = ComponentName(context, BankSmsReceiver::class.java)
    data class Status(val granted: Boolean, val receiverEnabled: Boolean) {
        val enabled get() = granted && receiverEnabled
    }

    fun status(context: Context) = Status(
        granted = context.checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED,
        receiverEnabled = context.packageManager.getComponentEnabledSetting(component(context)) ==
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
    )

    fun enabled(context: Context) = status(context).enabled

    fun setEnabled(context: Context, on: Boolean) {
        context.packageManager.setComponentEnabledSetting(component(context),
            if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP)
    }

    private val invisible = Regex("""\p{Cf}""")
    private val unsafe = Regex(
        """https?://|www\.|验证|动态口令|交易码|勿告知|勿转发|优惠|营销|可享|如需办理|可领取|钓鱼|疑似|风险|""" +
            """请点击|请回复|活动期间|消费满|消费达|可获|积分|抽奖|返现活动|达标|邀请您|未扣款|未入账|未支付|不成功""",
        RegexOption.IGNORE_CASE,
    )

    fun safeBody(body: String) = body.length in 5..1200 && !SensitiveText.isSensitive(body)

    fun parse(body: String): BankNotificationParser.Fields? = read(body)?.fields

    private fun read(body: String): BankSmsMovement.Parsed? {
        if (!safeBody(body)) return null
        val visible = body.replace(invisible, "")
        if (unsafe.containsMatchIn(visible)) return null
        // 保留原始换行，避免下一行内容被并入商户；仅补全明确的本人卡尾。
        val normalized = visible.replace(
            Regex("""(您|贵户)(\d{4})(?=账户|卡|储蓄卡|信用卡|借记卡)"""), "$1尾号$2 ",
        )
        return BankSmsMovement.parse(normalized)
    }

    suspend fun handle(db: AppDatabase, sender: String, body: String, at: Long) {
        if (!accepts(sender) || at <= 0) return
        val parsed = read(body) ?: return
        val fields = parsed.fields
        val tail = fields.tail ?: return
        val issuer = number(sender)
        val token = "sms-" + DedupHash.sha256Hex(issuer, at.toString(), body)
        if (parsed.reviewOnly) {
            // 短信里的原交易引用无法与本地订单直接核验。同额同商户也只能交给用户选单。
            UnifiedLedgerWriter.withIngestLock(db) {
                val accounts = db.accountDao().getEnabled()
                val card = if (issuer == CMB) BankCardLookup.resolveCmb(accounts, tail)
                    else BankNotificationLedger.choices(fields.movement(banks.getValue(issuer), at), accounts).singleOrNull()
                if (card != null && db.transactionDao().findByDedupHash(token) == null &&
                    !AccountRefundLedger.hasReview(db, token)) {
                    AccountRefundLedger.holdRefund(db, card.id, fields.cents, at, "原交易冲正", token)
                }
            }
            return
        }
        val accounts = db.accountDao().getEnabled()
        if (issuer != CMB) {
            val event = fields.movement(banks.getValue(issuer), at)
            if (BankNotificationLedger.choices(event, accounts).singleOrNull() == null) return
            BankNotificationLedger.record(db, event, token, smsDigest = DedupHash.sha256Hex(issuer, body))
            return
        }
        BankCardLookup.resolveCmb(accounts, tail) ?: return
        val merchant = CmbCaptureCoordinator.smsMerchant(fields.channel, fields.merchant, body)
        val source = "bank.sms"
        val rules = LedgerCaptureBridge.rulesJson
        suspend fun trace(event: NotifyEvent) = CmbNotificationGuard.Trace(
            LedgerCaptureBridge.persistInto(db, event), token, smsDigest = DedupHash.sha256Hex(issuer, body),
        )
        when (fields.kind) {
            Kind.DEBIT -> {
                val event = NotifyEvent.CmbDebit(tail, fields.cents, merchant, at, source)
                CmbCaptureCoordinator.record(db, event, rules, trace = trace(event))
            }
            Kind.CREDIT -> {
                val event = NotifyEvent.CmbCredit(tail, fields.cents, merchant, at, source)
                CmbCaptureCoordinator.recordCredit(db, event, rules, trace = trace(event))
            }
            Kind.REFUND -> CmbCaptureCoordinator.recordRefund(db, NotifyEvent.CmbRefund(tail, fields.cents, merchant, at, source))
        }
    }
}
