package com.quietledger.app.feature.capture

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import android.provider.Telephony
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BankSmsBroadcastTest {
    // Synthetic 3GPP SMS-DELIVER, 95588, UCS-2, 2026-12-27 11:10 UTC.
    private fun pdu(text: String, sender: String = "95588"): ByteArray {
        val bytes = text.toByteArray(Charsets.UTF_16BE)
        val address = (sender + "F").chunked(2).map { it.reversed().toInt(16).toByte() }
        return byteArrayOf(0, 0, 5, 0x81.toByte()) + address.toByteArray() +
            byteArrayOf(0, 8, 0x62, 0x21, 0x72, 0x11, 0x01, 0, 0, bytes.size.toByte()) + bytes
    }

    private fun sms(vararg parts: ByteArray) =
        Intent(Telephony.Sms.Intents.SMS_RECEIVED_ACTION).putExtra("format", "3gpp")
            .putExtra("pdus", parts as java.io.Serializable)

    @Test fun multipartDeliveryRequiresConsentAndOneIssuer() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        LedgerCaptureBridge.install(db)
        LedgerCaptureBridge.installRules(app.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() })
        val receiver = BankSmsReceiver()
        app.registerReceiver(receiver, IntentFilter(Telephony.Sms.Intents.SMS_RECEIVED_ACTION), Context.RECEIVER_EXPORTED)
        try {
            val card = db.accountDao().upsertAccount(AccountEntity(name = "工商银行1234", type = AccountType.BANK_CARD,
                kind = AccountKind.ASSET, accountKey = "test-icbc", bankName = "工商银行", cardLast4 = "1234",
                balanceCents = 10000L, isEnabled = true))
            fun send(intent: Intent) {
                app.sendBroadcast(intent)
                shadowOf(Looper.getMainLooper()).idle()
            }
            val first = pdu("【工商银行】尾号1234消费")
            val second = pdu("12.00元，商户：青竹书店，余额88元")
            val allowed = sms(first, second)
            val decoded = Telephony.Sms.Intents.getMessagesFromIntent(allowed)
            assertEquals("95588", decoded.first().originatingAddress)
            assertEquals(2, decoded.size)
            shadowOf(app).grantPermissions(Manifest.permission.RECEIVE_SMS)
            send(allowed)
            assertFalse(shadowOf(receiver).wentAsync())
            BankSms.setEnabled(app, true)
            send(sms(first, pdu("12元", "95533")))
            assertFalse(shadowOf(receiver).wentAsync())
            send(sms(first, pdu("12元，商户：测试书店 身份核"), pdu("验码：6789")))
            assertFalse(shadowOf(receiver).wentAsync())
            send(sms(first, second, pdu(" demo@exam"), pdu("ple.org")))
            assertFalse(shadowOf(receiver).wentAsync())
            send(allowed)
            assertTrue(shadowOf(receiver).wentAsync())
            withTimeout(5000) { while (db.transactionDao().count() == 0) delay(10) }
            assertEquals(1, db.transactionDao().count())
            assertEquals(8800L, db.accountDao().findById(card)!!.balanceCents)
        } finally {
            app.unregisterReceiver(receiver)
            BankSms.setEnabled(app, false)
            LedgerCaptureBridge.uninstall(db)
            db.close()
        }
    }
}
