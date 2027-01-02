package com.quietledger.app.core.update

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSigningInfo
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UpdateInstallerIntentTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test fun installIntentUsesReadOnlyContentGrant() {
        val uri = Uri.parse("content://${context.packageName}.fileprovider/update_cache/test.apk")
        val intent = UpdateInstaller.installIntent(uri)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("application/vnd.android.package-archive", intent.type)
        assertEquals(uri, intent.data)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags)
    }

    @Test fun fileProviderMapsOnlyTheUpdateCache() {
        val authority = "${context.packageName}.fileprovider"
        // AndroidX 检查根目录后的 '/'，Windows 的 File 默认只返回反斜线。
        // 保留主机的真实缓存路径，仅用 Android 的分隔符连接最后一段文件名。
        fun androidPath(directory: File): File = object : File(directory, "update.apk") {
            override fun getCanonicalPath(): String = "${directory.canonicalPath}/$name"
        }
        val file = androidPath(File(context.cacheDir, "updates"))
        val uri = FileProvider.getUriForFile(context, authority, file)
        assertEquals("content://$authority/update_cache/update.apk", uri.toString())
        assertThrows(IllegalArgumentException::class.java) {
            FileProvider.getUriForFile(context, authority, androidPath(context.cacheDir))
        }
        assertThrows(IllegalArgumentException::class.java) {
            FileProvider.getUriForFile(context, authority, androidPath(context.filesDir))
        }
    }

    @Test fun unknownSourcesIntentTargetsThisApplication() {
        val intent = UpdateInstaller.unknownSourcesIntent(context)
        assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, intent.action)
        assertEquals("package:${context.packageName}", intent.data?.toString())
        shadowOf(context.packageManager).setCanRequestPackageInstalls(false)
        assertFalse(UpdateInstaller.canInstall(context))
        shadowOf(context.packageManager).setCanRequestPackageInstalls(true)
        assertTrue(UpdateInstaller.canInstall(context))
    }

    @Test fun archiveMustMatchPackageReleaseCodeAndInstalledSigner() {
        val apk = File(context.cacheDir, "sample.apk").apply { writeText("fake archive") }
        val packages = shadowOf(context.packageManager)
        fun signedBy(key: Int) = SigningInfo().apply {
            Shadow.extract<ShadowSigningInfo>(this).setSignatures(arrayOf(Signature(byteArrayOf(key.toByte()))))
        }
        packages.getInternalMutablePackageInfo(context.packageName).apply {
            longVersionCode = 28L
            signingInfo = signedBy(1)
        }
        fun archive(code: Long = 29L, name: String = context.packageName, key: Int = 1) {
            packages.setPackageArchiveInfo(apk.absolutePath, PackageInfo().apply {
                packageName = name
                longVersionCode = code
                signingInfo = signedBy(key)
            })
        }
        archive()
        assertNull(UpdateInstaller.validateApk(context, apk, 29L))
        packages.setCanRequestPackageInstalls(false)
        assertNull(UpdateInstaller.prepare(context, apk, 29L))
        assertNotNull(UpdateInstaller.validateApk(context, apk, 30L))
        archive(code = 28L)
        assertNotNull(UpdateInstaller.validateApk(context, apk, 28L))
        archive(name = "other.app")
        assertNotNull(UpdateInstaller.validateApk(context, apk, 29L))
        archive(key = 2)
        packages.setCanRequestPackageInstalls(true)
        val mismatch = assertThrows(UpdateException.InvalidApk::class.java) {
            UpdateInstaller.prepare(context, apk, 29L)
        }
        assertTrue(mismatch.message!!.contains("签名"))
        assertNull(shadowOf(context as Application).nextStartedActivity)
        apk.delete()
        assertNotNull(UpdateInstaller.validateApk(context, apk, 29L))
    }
}
