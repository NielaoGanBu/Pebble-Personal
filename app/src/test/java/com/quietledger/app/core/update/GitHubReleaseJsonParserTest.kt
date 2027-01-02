package com.quietledger.app.core.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GitHubReleaseJsonParserTest {
    private fun fixture(): String = """
        {
          "tag_name": "v1.5.0",
          "name": "Pebble Personal 1.5.0",
          "body": "# Pebble Personal v1.5.0\n\n正式版 · Android 8.0 及以上 · 版本代码 29\n\n## 本次变化\n\n- 优化账本导入提示。",
          "draft": false,
          "prerelease": false,
          "published_at": "2027-01-03T08:00:00Z",
          "html_url": "https://github.com/NielaoGanBu/Pebble-Personal/releases/tag/v1.5.0",
          "assets": [
            {
              "name": "Pebble-Personal-1.5.0.apk",
              "browser_download_url": "https://github.com/NielaoGanBu/Pebble-Personal/releases/download/v1.5.0/Pebble-Personal-1.5.0.apk"
            },
            {
              "name": "SHA256SUMS.txt",
              "browser_download_url": "https://github.com/NielaoGanBu/Pebble-Personal/releases/download/v1.5.0/SHA256SUMS.txt"
            }
          ]
        }
    """.trimIndent()

    @Test fun replaysStableReleaseApiResponse() {
        val release = GitHubReleaseApi { url ->
            assertEquals("https://api.github.com/repos/NielaoGanBu/Pebble-Personal/releases/latest", url.toString())
            FakeResponse(url, fixture().toByteArray())
        }.fetchLatestStable()

        assertEquals("v1.5.0", release.tagName)
        assertEquals("1.5.0", release.versionName)
        assertEquals(29L, release.versionCode)
        assertEquals("Pebble-Personal-1.5.0.apk", release.apkName)
        assertTrue(release.apkUrl.startsWith("https://"))
        assertTrue(release.releaseNotes.contains("优化账本导入提示"))
    }

    /** 可传入 GitHub latest 的原始响应。默认用内置回放，整个测试不联网。 */
    @Test fun latestReleaseReplayChecksPreviousAndCurrentCodes() {
        val json = System.getenv("PEBBLE_LATEST_JSON")?.let { java.io.File(it).readText() } ?: fixture()
        val api = GitHubReleaseApi { url -> FakeResponse(url, json.toByteArray()) }
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        val checked = UpdateManager(app, api, online = { true }).check()
        val release = checked.release
        val expected = System.getenv("PEBBLE_LATEST_CODE")?.toLong() ?: 29L
        assertEquals(expected, release.versionCode)
        assertEquals(com.quietledger.app.BuildConfig.VERSION_CODE.toLong(), checked.currentVersionCode)
        assertEquals(expected > checked.currentVersionCode, checked.hasUpdate)
        assertTrue(UpdateCheck(release, expected - 1L).hasUpdate)
        assertFalse(UpdateCheck(release, expected).hasUpdate)
        assertEquals("Pebble-Personal-${release.versionName}.apk", release.apkName)
        assertEquals(assetUrl(release.tagName, release.apkName), release.apkUrl)
        println("Replay ${release.tagName} ($expected), previous=update, same=current, appHasUpdate=${checked.hasUpdate}")
    }

    @Test fun comparesReleaseVersionCodeInsteadOfVersionName() {
        val release = GitHubReleaseJsonParser.parse(fixture())
        assertTrue(UpdateCheck(release, 28L).hasUpdate)
        assertFalse(UpdateCheck(release, 29L).hasUpdate)
        assertFalse(UpdateCheck(release, 30L).hasUpdate)
        assertEquals(29L, ReleaseVersionCode.fromBody("版本代码：29"))
        assertEquals(30L, ReleaseVersionCode.fromBody("versionCode = 30"))
    }

    @Test(expected = UpdateException.InvalidRelease::class)
    fun rejectsPrereleaseResponseEvenIfEndpointReturnsIt() {
        GitHubReleaseJsonParser.parse(fixture().replace("\"prerelease\": false", "\"prerelease\": true"))
    }

    @Test fun malformedDraftMissingOrMismatchedAssetsAreRejected() {
        listOf(
            "{}",
            "bad json",
            fixture().replace("\"draft\": false", "\"draft\": true"),
            fixture().replace("版本代码 29", "版本代码 0"),
            fixture().replace("版本代码 29", "无版本信息"),
            fixture().replace("\"assets\":", "\"other\":"),
            fixture().replace("github.com/", "github.com.example.org/"),
            fixture().replace("releases/download/v1.5.0", "releases/download/v1.4.0"),
            fixture().replace("https:", "http:"),
        ).forEach { body ->
            assertThrows(UpdateException.InvalidRelease::class.java) { GitHubReleaseJsonParser.parse(body) }
        }
        assertEquals(28L, ReleaseVersionCode.fromBody("正式版 · 版本代码 28\n从旧版版本代码 27 升级"))
    }

    @Test(expected = UpdateException.InvalidRelease::class)
    fun rejectsAnApkFromAnotherPathOrName() {
        GitHubReleaseJsonParser.parse(
            fixture().replace(
                "Pebble-Personal-1.5.0.apk",
                "other-app.apk",
            ),
        )
    }

    @Test(expected = UpdateException.InvalidRelease::class)
    fun rejectsAnUnboundedReleaseBody() {
        GitHubReleaseJsonParser.parse(
            fixture().replace(
                "优化账本导入提示。",
                "x".repeat(MAX_RELEASE_NOTES_CHARS + 1),
            ),
        )
    }
}
