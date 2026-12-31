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
    private val transferReceipt = Regex("""收到(?:跨行汇款|转账)(?!退款|退回|退费)""")
    private val bankSignature = Regex("""^【[^】]{2,16}】|【[^】]{2,16}】$""")
    private const val YUAN = """\s*(?:[:：]\s*)?(?:(?:人民币|[¥￥])\s*)?(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d{1,2})?\s*元"""
    private val postedTransfer = Regex(
        """(?:您(?:的)?|贵户)?尾号\s*\d{4}\s*的?账户\s*(?:已经?)?${transferReceipt.pattern}$YUAN""" +
            """(?:[，,]?\s*已(?:到账|入账))?(?:[，,。]\s*(?:可用|账户|当前)?余额$YUAN)?[。.]?""",
    )

    fun safeBody(body: String) = body.length in 5..1200 && !SensitiveText.isSensitive(body)

    fun parse(body: String): BankNotificationParser.Fields? {
        if (!safeBody(body)) return null
        val visible = body.replace(invisible, "")
        if (unsafe.containsMatchIn(visible)) return null
        // 保留原始换行，避免下一行内容被并入商户；仅补全明确的本人卡尾。
        val normalized = visible.replace(
            Regex("""(您|贵户)(\d{4})(?=账户|卡|储蓄卡|信用卡|借记卡)"""), "$1尾号$2 ",
        )
        val movement = normalizeTransfer(normalized) ?: return null
        return BankNotificationParser.parseFields("", movement)
    }

    private fun normalizeTransfer(body: String): String? {
        // 金额之后的摘要可能提到“收到转账”，不能改变原交易方向。
        if ("收到" !in body || !transferReceipt.containsMatchIn(body.substringBefore('元'))) return body
        val text = body.trim().replace(bankSignature) {
            val name = it.value.removeSurrounding("【", "】")
            if (name == "招商银行" || BankApp.forName(name) != null) "" else it.value
        }.trim()
        // 先验证整条回执（含余额之后的内容），防止仅凭“到账”把待收、撤销或汇总记成收入。
        if (!postedTransfer.matches(text)) return null
        return text.replace(transferReceipt, "转入")
    }

    suspend fun handle(db: AppDatabase, sender: String, body: String, at: Long) {
        if (!accepts(sender) || at <= 0) return
        val fields = parse(body) ?: return
        val tail = fields.tail ?: return
        val issuer = number(sender)
        val accounts = db.accountDao().getEnabled()
        val token = "sms-" + DedupHash.sha256Hex(issuer, at.toString(), body)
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
