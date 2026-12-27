package com.quietledger.app.feature.capture.ecard

import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.Security
import java.security.cert.Certificate
import java.util.Collections
import java.util.Date
import javax.crypto.KeyGenerator

/** Robolectric 没有设备密钥库。测试进程提供临时密钥，仍走生产 AES/GCM 加解密。 */
class TestCampusKeyStore : KeyStoreSpi() {
    companion object {
        private const val NAME = "PebbleUnitTest"
        private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

        fun install() {
            Security.addProvider(object : Provider(NAME, 1.0, "Ephemeral test store") {
                init { put("KeyStore.AndroidKeyStore", TestCampusKeyStore::class.java.name) }
            })
        }

        fun uninstall() { Security.removeProvider(NAME) }
    }

    override fun engineGetKey(alias: String, password: CharArray?): Key = key
    override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit
    override fun engineContainsAlias(alias: String) = true
    override fun engineIsKeyEntry(alias: String) = true
    override fun engineIsCertificateEntry(alias: String) = false
    override fun engineSize() = 1
    override fun engineAliases() = Collections.enumeration(listOf("pebble_ecard_cookie_aes"))
    override fun engineGetCreationDate(alias: String) = Date(0)
    override fun engineGetCertificateChain(alias: String): Array<Certificate>? = null
    override fun engineGetCertificate(alias: String): Certificate? = null
    override fun engineGetCertificateAlias(cert: Certificate): String? = null
    override fun engineStore(stream: OutputStream?, password: CharArray?) = error("read-only")
    override fun engineDeleteEntry(alias: String) = error("read-only")
    override fun engineSetCertificateEntry(alias: String, cert: Certificate) = error("read-only")
    override fun engineSetKeyEntry(alias: String, key: ByteArray, chain: Array<Certificate>) = error("read-only")
    override fun engineSetKeyEntry(alias: String, key: Key, password: CharArray?, chain: Array<Certificate>?) =
        error("read-only")
}
