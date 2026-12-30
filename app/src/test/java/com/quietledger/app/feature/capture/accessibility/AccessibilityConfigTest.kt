package com.quietledger.app.feature.capture.accessibility

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import com.google.android.accessibility.selecttospeak.SelectToSpeakService
import com.quietledger.app.feature.capture.LedgerNotificationListener
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 使用构建变体合并后的包信息，覆盖第三方清单合入权限的情况。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AccessibilityConfigTest {
    private val app get() = ApplicationProvider.getApplicationContext<Context>()

    @Suppress("DEPRECATION")
    private val info get() = app.packageManager.getPackageInfo(
        app.packageName, PackageManager.GET_SERVICES or PackageManager.GET_PERMISSIONS or
            PackageManager.GET_META_DATA or PackageManager.GET_PROVIDERS,
    )

    @Test fun bothNetworkPermissionsAreAbsentFromTheMergedPackage() {
        val requested = info.requestedPermissions.orEmpty().toSet()
        assertTrue(Manifest.permission.POST_NOTIFICATIONS in requested)
        assertFalse(Manifest.permission.INTERNET in requested)
        assertFalse(Manifest.permission.ACCESS_NETWORK_STATE in requested)
    }

    @Test fun shizukuOnlyAddsProtectedBridgeAndClientPermission() {
        val requested = info.requestedPermissions.orEmpty().toSet()
        assertTrue("moe.shizuku.manager.permission.API_V23" in requested)
        assertFalse("android.permission.INTERACT_ACROSS_USERS_FULL" in requested)
        assertFalse(Manifest.permission.WRITE_SECURE_SETTINGS in requested)
        assertFalse(Manifest.permission.READ_SMS in requested)
        val provider = info.providers.orEmpty().single { it.name == "rikka.shizuku.ShizukuProvider" }
        assertTrue(provider.exported && provider.enabled && !provider.multiprocess)
        assertEquals(app.packageName + ".shizuku", provider.authority)
        assertEquals("android.permission.INTERACT_ACROSS_USERS_FULL", provider.readPermission)
        assertEquals(provider.readPermission, provider.writePermission)
        assertFalse(info.services.orEmpty().any { it.name.endsWith(".PermissionGrantService") })
    }

    @Test fun installedAssetsContainRulesAndLicensesButNoCaptchaModels() {
        val assets = app.assets
        assertTrue("categories_v1.json" in assets.list("rules").orEmpty())
        assertTrue(assets.list("ocr").isNullOrEmpty())
        assertFalse(assets.list("").orEmpty().any { it.endsWith(".onnx", ignoreCase = true) })
        assertEquals(setOf("Apache-2.0.txt", "Gradle-NOTICE.txt", "Shizuku-MIT.txt"),
            assets.list("licenses").orEmpty().toSet())
        assets.open("licenses/Shizuku-MIT.txt").bufferedReader().use {
            assertTrue(it.readText().contains("Copyright (c) 2021 RikkaW"))
        }
        for (name in listOf("LICENSE", "THIRD_PARTY_NOTICES.md")) {
            assets.open(name).bufferedReader().use { reader ->
                val text = reader.readText()
                assertTrue(text.isNotBlank())
                assertFalse(text.contains("ONNX", ignoreCase = true))
            }
        }
    }

    @Test fun noRuntimeOrRetiredWorkerOnClasspath() {
        val loader = javaClass.classLoader
        for (name in listOf(
            "ai.onnxruntime.OrtEnvironment",
            "com.quietledger.app.core.engine.ocr.RapidOcrOnnxEngine",
            "com.quietledger.app.core.engine.campus.CampusEcardCaptchaOcr",
            "com.quietledger.app.core.engine.campus.CampusEcardApiClient",
            "com.quietledger.app.core.work.CampusEcardSyncWorker",
            "com.quietledger.app.feature.capture.accessibility.CampusAccessibilityService",
        )) {
            assertThrows(name, ClassNotFoundException::class.java) { Class.forName(name, false, loader) }
        }
    }

    @Test fun exactlyOneBillServiceAndOneNotificationListenerRemain() {
        val services = info.services.orEmpty().toList()
        val bill = services.single { it.permission == Manifest.permission.BIND_ACCESSIBILITY_SERVICE }
        assertEquals(SelectToSpeakService::class.java.name, bill.name)
        assertFalse(bill.exported)
        assertTrue(bill.metaData.getInt("android.accessibilityservice") != 0)
        val listener = services.single { it.permission == Manifest.permission.BIND_NOTIFICATION_LISTENER_SERVICE }
        assertEquals(LedgerNotificationListener::class.java.name, listener.name)
        assertFalse(listener.exported)
    }

    @Test fun billServiceIsRestrictedToExactlyThreePackages() {
        val bill = info.services.orEmpty().single { it.permission == Manifest.permission.BIND_ACCESSIBILITY_SERVICE }
        val id = bill.metaData.getInt("android.accessibilityservice")
        app.resources.getXml(id).use { xml ->
            while (xml.next() != org.xmlpull.v1.XmlPullParser.START_TAG) {
                check(xml.eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT)
            }
            fun attr(key: String) = xml.getAttributeValue("http://schemas.android.com/apk/res/android", key)
            assertEquals(setOf("com.tencent.mm", "com.eg.android.AlipayGphone", "cmb.pb"),
                attr("packageNames").split(",").toSet())
            assertEquals("true", attr("canRetrieveWindowContent"))
            assertEquals("true", attr("canPerformGestures"))
            assertFalse(attr("canRequestFilterKeyEvents") == "true")
        }
    }

    @Test fun noCampusComponentCanBeResolved() {
        assertTrue(info.services.orEmpty().none { it.name.contains("Campus") })
        assertFalse(com.quietledger.app.core.engine.notify.PackageWhitelist.isAllowed("com.sunyt.testdemo"))
    }
}
