package com.quietledger.app.core.update

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.BuildConfig
import com.quietledger.app.feature.settings.UpdateStatus
import com.quietledger.app.feature.settings.UpdateViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

internal class FakeResponse(
    url: URL,
    private val bytes: ByteArray = byteArrayOf(),
    private val code: Int = 200,
    private val length: Long = bytes.size.toLong(),
    private val location: String? = null,
) : HttpURLConnection(url) {
    override fun getResponseCode() = code
    override fun getContentLengthLong() = length
    override fun getInputStream() = bytes.inputStream()
    override fun getHeaderField(name: String) = if (name == "Location") location else null
    override fun disconnect() = Unit
    override fun connect() = Unit
    override fun usingProxy() = false
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UpdateReplayTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val apk = "Pebble-Personal-1.5.0.apk"
    private val release = UpdateRelease("v1.5.0", BuildConfig.VERSION_CODE + 1L, "说明", apk, assetUrl("v1.5.0", apk))
    private val cache get() = File(app.cacheDir, "updates")
    private val prefs get() = UpdatePreferences(app)

    @Before fun reset() {
        app.getSharedPreferences(UpdatePreferences.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun viewModel(
        api: ReleaseApi = ReleaseApi { release },
        online: () -> Boolean = { true },
        downloader: ApkDownloader = ApkDownloader(app, { error("unexpected download") }),
    ) = UpdateViewModel(app, UpdateManager(app, api, online, downloader), Dispatchers.Main.immediate)

    @Test fun coldStartDoesNotEvenQueryNetworkStateByDefault() {
        val vm = viewModel(
            api = ReleaseApi { throw AssertionError("Unexpected request") },
            online = { throw AssertionError("Unexpected network query") },
        )
        vm.checkOnStartup()
        assertEquals(UpdateStatus.IDLE, vm.state.value.status)
        assertFalse(vm.state.value.startupCheckEnabled)
        assertFalse(vm.state.value.showSheet)
    }

    @Test fun offlineThenLimitedThenRetrySucceeds() {
        var connected = false
        var requests = 0
        val vm = viewModel(ReleaseApi {
            if (++requests == 1) throw UpdateException.HttpFailure(429)
            release
        }, { connected })
        vm.checkFromSettings()
        assertEquals(UpdateStatus.OFFLINE, vm.state.value.status)
        assertEquals(0, requests)
        connected = true
        vm.retry()
        assertEquals(UpdateStatus.FAILED, vm.state.value.status)
        assertTrue(vm.state.value.message!!.contains("限制"))
        vm.retry()
        assertEquals(UpdateStatus.AVAILABLE, vm.state.value.status)
        assertEquals(2, requests)
    }

    @Test fun noUpdateAndStartupErrorsStayQuiet() {
        prefs.startupCheckEnabled = true
        val vm = viewModel(ReleaseApi { release.copy(versionCode = BuildConfig.VERSION_CODE.toLong()) })
        vm.checkOnStartup()
        assertEquals(UpdateStatus.UP_TO_DATE, vm.state.value.status)
        assertFalse(vm.state.value.showSheet)
        prefs.markStartupCheck(0L)
        val offline = viewModel(online = { false })
        offline.checkOnStartup()
        assertEquals(UpdateStatus.OFFLINE, offline.state.value.status)
        assertFalse(offline.state.value.showSheet)
    }

    @Test fun optInAndReminderSurviveFreshViewModels() {
        val first = viewModel()
        first.checkOnStartup()
        assertEquals(UpdateStatus.IDLE, first.state.value.status)
        first.setStartupCheckEnabled(true)
        first.checkOnStartup()
        assertTrue(first.state.value.showSheet)
        first.dismiss()
        val next = viewModel()
        next.checkOnStartup()
        assertEquals(UpdateStatus.IDLE, next.state.value.status)
        prefs.markStartupCheck(0L)
        next.checkOnStartup()
        assertFalse(next.state.value.showSheet)
        next.checkFromSettings()
        assertTrue(next.state.value.showSheet)
    }

    @Test fun openingAndClosingAnActiveCheckDoesNotReopenOnCompletion() {
        prefs.startupCheckEnabled = true
        lateinit var vm: UpdateViewModel
        vm = viewModel(ReleaseApi {
            vm.checkFromSettings()
            assertTrue(vm.state.value.showSheet)
            vm.dismiss()
            release
        })
        vm.checkOnStartup()
        assertEquals(UpdateStatus.AVAILABLE, vm.state.value.status)
        assertFalse(vm.state.value.showSheet)
        assertTrue(prefs.shouldPromptFor(release.versionCode))
        prefs.markStartupCheck(0L)
        vm = viewModel(ReleaseApi {
            vm.setStartupCheckEnabled(false)
            release
        })
        vm.checkOnStartup()
        assertFalse(vm.state.value.showSheet)
    }

    @Test fun interruptedDownloadIsCleanedAndRetryWaitsForExplicitInstallation() {
        var attempt = 0
        lateinit var vm: UpdateViewModel
        val downloader = ApkDownloader(app, { url ->
            if (++attempt == 1) FakeResponse(url, byteArrayOf(1), length = 2L)
            else {
                vm.dismiss()
                FakeResponse(url, byteArrayOf(1, 2))
            }
        }) { _, _ -> null }
        shadowOf(app.packageManager).setCanRequestPackageInstalls(false)
        vm = viewModel(downloader = downloader)
        vm.checkFromSettings()
        vm.download()
        assertEquals(UpdateStatus.FAILED, vm.state.value.status)
        assertTrue(cache.listFiles()!!.isEmpty())
        vm.retry()
        assertEquals(UpdateStatus.READY_TO_INSTALL, vm.state.value.status)
        assertTrue(vm.state.value.unknownSourcesRequired)
        assertFalse(vm.state.value.showSheet)
        vm.checkFromSettings()
        assertTrue(vm.state.value.showSheet)
        vm.refreshInstallAuthorization()
        assertTrue(vm.state.value.unknownSourcesRequired)
        shadowOf(app.packageManager).setCanRequestPackageInstalls(true)
        vm.refreshInstallAuthorization()
        assertFalse(vm.state.value.unknownSourcesRequired)
        assertNull(shadowOf(app).nextStartedActivity)
        cache.listFiles()!!.single().delete()
        assertNull(runBlocking { vm.prepareInstall() })
        assertEquals(UpdateStatus.FAILED, vm.state.value.status)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun followsApprovedRedirectAndReportsProgressBeforeValidatingCache() {
        val bytes = ByteArray(24_000) { 1 }
        var requests = 0
        val downloader = ApkDownloader(app, { url ->
            requests++
            if (url.host == "github.com") {
                FakeResponse(url, code = 302, location = "https://release-assets.githubusercontent.com/file")
            } else FakeResponse(url, bytes)
        }) { file, _ -> if (file.readBytes().contentEquals(bytes)) null else "损坏" }
        val progress = mutableListOf<Long>()
        val file = downloader.download(release) { read, total ->
            assertEquals(bytes.size.toLong(), total)
            progress.add(read)
        }
        assertTrue(progress.size > 1)
        assertEquals(bytes.size.toLong(), progress.last())
        assertEquals(file, downloader.download(release) { _, _ -> })
        assertEquals(2, requests)
        file.writeText("坏缓存")
        downloader.download(release) { _, _ -> }
        assertEquals(4, requests)
        assertTrue(file.readBytes().contentEquals(bytes))
    }

    @Test fun invalidRedirectAndCorruptOrOversizeDownloadsNeverBecomeInstallable() {
        for (location in listOf("http://github.com/file", "https://github.com.example.org/file")) {
            var requests = 0
            val downloader = ApkDownloader(app, { url ->
                requests++
                FakeResponse(url, code = 302, location = location)
            })
            assertThrows(UpdateException.InvalidRelease::class.java) { downloader.download(release) { _, _ -> } }
            assertEquals(1, requests)
        }
        for (length in listOf(0L, 1L, 300_000_000L)) {
            val downloader = ApkDownloader(app, { url -> FakeResponse(url, byteArrayOf(1), length = length) }) { _, _ -> "损坏" }
            assertThrows(UpdateException.InvalidApk::class.java) { downloader.download(release) { _, _ -> } }
            assertTrue(cache.listFiles()!!.isEmpty())
        }
    }
}
