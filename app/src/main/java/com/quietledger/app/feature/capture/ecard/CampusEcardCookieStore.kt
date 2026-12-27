package com.quietledger.app.feature.capture.ecard

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.time.LocalDate
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 东北大学校园卡 WebVPN Cookie 与同步状态持久化（私有 SharedPreferences + AndroidKeyStore AES/GCM 加密）。
 *
 * 保存内容：WebVPN / selfsearch 会话 Cookie、同步元数据，以及用户主动开启「自动续签」时填写的
 * 学号与一卡通 6 位**查询密码**（均经 AndroidKeyStore AES/GCM 加密，仅用于 selfsearch 子系统掉线后静默重登）。
 * 红线：绝不保存统一身份认证（CAS / pass.neu.edu.cn）密码；所有数据只发往 webvpn.neu.edu.cn。
 */
object CampusEcardCookieStore {

    private const val PREFS_NAME = "campus_ecard_prefs"
    private const val KEY_COOKIE = "webvpn_cookie"
    private const val KEY_AUTO_STUDENT_ID = "auto_relogin_student_id"
    private const val KEY_AUTO_QUERY_PWD = "auto_relogin_query_pwd"
    private const val KEY_HAS_SYNCED_ONCE = "has_synced_once"
    private const val KEY_LAST_SYNC_AT = "last_sync_at"
    private const val KEY_LAST_AUTH_ALERT_DATE = "last_auth_alert_date"
    private const val KEY_AUTH_EXPIRED = "auth_expired"

    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "pebble_ecard_cookie_aes"
    private const val AES_TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val ENC_PREFIX = "enc_v1:"

    @Synchronized
    fun getCookie(context: Context): String? {
        migrateLegacySecrets(context)
        return readEncryptedString(context, KEY_COOKIE)
    }

    @Synchronized
    fun saveCookie(context: Context, cookie: String): Boolean {
        val cleaned = cookie.trim()
        if (cleaned.isEmpty()) return false
        val storedValue = encryptIfPossible(cleaned) ?: return false
        return prefs(context).edit()
            .putString(KEY_COOKIE, storedValue)
            .putBoolean(KEY_AUTH_EXPIRED, false)
            .commit()
    }

    @Synchronized
    fun clearCookie(context: Context) {
        prefs(context).edit()
            .remove(KEY_COOKIE)
            .putBoolean(KEY_AUTH_EXPIRED, false)
            .apply()
    }

    /** 清理失效 Cookie 并标为过期；刻意保留用户主动保存的自动续签凭证，仅在 CAS/续签失败时调用。 */
    @Synchronized
    fun markAuthExpired(context: Context) {
        prefs(context).edit()
            .remove(KEY_COOKIE)
            .putBoolean(KEY_AUTH_EXPIRED, true)
            .apply()
    }

    @Synchronized
    fun saveAutoReloginCredentials(context: Context, studentId: String, queryPassword: String): Boolean {
        val cleanId = studentId.trim()
        val cleanPwd = queryPassword.trim()
        if (cleanId.isEmpty() || !cleanPwd.matches(Regex("[0-9]{6}"))) return false
        val encId = encryptIfPossible(cleanId) ?: return false
        val encPwd = encryptIfPossible(cleanPwd) ?: return false
        return prefs(context).edit()
            .putString(KEY_AUTO_STUDENT_ID, encId)
            .putString(KEY_AUTO_QUERY_PWD, encPwd)
            .commit()
    }

    @Synchronized
    fun getAutoReloginCredentials(context: Context): Pair<String, String>? {
        migrateLegacySecrets(context)
        val id = readEncryptedString(context, KEY_AUTO_STUDENT_ID) ?: return null
        val pwd = readEncryptedString(context, KEY_AUTO_QUERY_PWD) ?: return null
        return id to pwd
    }

    @Synchronized
    fun clearAutoReloginCredentials(context: Context) {
        prefs(context).edit()
            .remove(KEY_AUTO_STUDENT_ID)
            .remove(KEY_AUTO_QUERY_PWD)
            .apply()
    }

    fun hasAutoReloginCredentials(context: Context): Boolean =
        getAutoReloginCredentials(context) != null

    // 旧版曾允许明文回退。首次读取时将遗留值成组迁移，失败则要求重新绑定。
    // 暂时无法解密的既有密文留在原处，设备解锁或系统恢复后仍可重试。
    private fun migrateLegacySecrets(context: Context) {
        val store = prefs(context)
        fun legacy(key: String) = store.getString(key, null)?.takeUnless { it.startsWith(ENC_PREFIX) }
        legacy(KEY_COOKIE)?.let {
            if (!saveCookie(context, it)) markAuthExpired(context)
        }
        if (legacy(KEY_AUTO_STUDENT_ID) == null && legacy(KEY_AUTO_QUERY_PWD) == null) return
        fun value(key: String) = legacy(key) ?: readEncryptedString(context, key)
        val id = value(KEY_AUTO_STUDENT_ID)
        val pwd = value(KEY_AUTO_QUERY_PWD)
        if (id == null || pwd == null || !saveAutoReloginCredentials(context, id, pwd)) {
            clearAutoReloginCredentials(context)
        }
    }

    private fun readEncryptedString(context: Context, key: String): String? =
        prefs(context).getString(key, null)?.takeIf { it.startsWith(ENC_PREFIX) }
            ?.let(::decrypt)?.trim()?.takeIf { it.isNotEmpty() }

    fun isAuthExpired(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTH_EXPIRED, false)

    fun hasSyncedOnce(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HAS_SYNCED_ONCE, false)

    fun markSyncedOnce(context: Context, nowMillis: Long) {
        prefs(context).edit()
            .putBoolean(KEY_HAS_SYNCED_ONCE, true)
            .putLong(KEY_LAST_SYNC_AT, nowMillis)
            .putBoolean(KEY_AUTH_EXPIRED, false)
            .apply()
    }

    fun lastSyncAt(context: Context): Long =
        prefs(context).getLong(KEY_LAST_SYNC_AT, 0L)

    fun shouldSendAuthExpiredAlert(context: Context, today: LocalDate): Boolean {
        val last = prefs(context).getString(KEY_LAST_AUTH_ALERT_DATE, null)
        return last != today.toString()
    }

    fun markAuthExpiredAlertSent(context: Context, today: LocalDate) {
        prefs(context).edit()
            .putString(KEY_LAST_AUTH_ALERT_DATE, today.toString())
            .apply()
    }

    private fun getOrCreateKey(create: Boolean): SecretKey? = runCatching {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return@runCatching it }
        if (!create) return@runCatching null
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        keyGen.init(spec)
        keyGen.generateKey()
    }.getOrNull()

    private fun encryptIfPossible(plainText: String): String? = runCatching {
        val key = getOrCreateKey(create = true) ?: return@runCatching null
        val cipher = Cipher.getInstance(AES_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val ivB64 = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val cipherB64 = Base64.encodeToString(cipher.doFinal(plainText.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        "$ENC_PREFIX$ivB64:$cipherB64"
    }.getOrNull()

    private fun decrypt(encoded: String): String? = runCatching {
        val key = getOrCreateKey(create = false) ?: return@runCatching null
        val payload = encoded.removePrefix(ENC_PREFIX)
        val sep = payload.indexOf(':')
        if (sep <= 0) return@runCatching null
        val iv = Base64.decode(payload.substring(0, sep), Base64.NO_WRAP)
        val cipherBytes = Base64.decode(payload.substring(sep + 1), Base64.NO_WRAP)
        val cipher = Cipher.getInstance(AES_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
    }.getOrNull()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
