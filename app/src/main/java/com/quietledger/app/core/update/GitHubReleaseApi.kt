package com.quietledger.app.core.update

import org.json.JSONException
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

fun interface ReleaseApi {
    fun fetchLatestStable(): UpdateRelease
}

internal const val MAX_RELEASE_NOTES_CHARS = 64 * 1024
private const val MAX_RELEASE_RESPONSE_CHARS = 1024 * 1024
private const val REPOSITORY = "NielaoGanBu/Pebble-Personal"
private val stableTag = Regex("""[vV]?\d+\.\d+\.\d+(?:-personal\.\d+)?""")

internal fun assetUrl(tag: String, name: String) =
    "https://github.com/$REPOSITORY/releases/download/$tag/$name"

internal fun openGitHubConnection(url: URL) = (url.openConnection() as HttpURLConnection).apply {
    connectTimeout = 15_000
    readTimeout = 30_000
    useCaches = false
    instanceFollowRedirects = false
    setRequestProperty("User-Agent", "Pebble-Personal-auto-update")
}

class GitHubReleaseApi(
    private val openConnection: (URL) -> HttpURLConnection = ::openGitHubConnection,
) : ReleaseApi {
    override fun fetchLatestStable(): UpdateRelease {
        val connection = openConnection(URL("https://api.github.com/repos/$REPOSITORY/releases/latest"))
        try {
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw UpdateException.HttpFailure(code)
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { input ->
                val text = StringBuilder()
                val buffer = CharArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (text.length + count > MAX_RELEASE_RESPONSE_CHARS) {
                        throw UpdateException.InvalidRelease("GitHub 返回内容过大")
                    }
                    text.append(buffer, 0, count)
                }
                text.toString()
            }
            return GitHubReleaseJsonParser.parse(body)
        } finally {
            connection.disconnect()
        }
    }
}

object GitHubReleaseJsonParser {
    fun parse(json: String): UpdateRelease {
        val root = try {
            JSONObject(json)
        } catch (_: JSONException) {
            throw UpdateException.InvalidRelease("GitHub 返回了无法识别的数据")
        }
        if (root.opt("draft") != false || root.opt("prerelease") != false) {
            throw UpdateException.InvalidRelease("未找到正式版发布")
        }
        val tag = root.optString("tag_name").trim()
        if (!stableTag.matches(tag)) throw UpdateException.InvalidRelease("正式版标签格式无效")
        val body = root.optString("body").trim()
        if (body.length > MAX_RELEASE_NOTES_CHARS) throw UpdateException.InvalidRelease("版本说明过长")
        val versionCode = ReleaseVersionCode.fromBody(body)
            ?: throw UpdateException.InvalidRelease("发布说明缺少有效的版本代码")
        val version = tag.removePrefix("v").removePrefix("V")
        val name = "Pebble-Personal-$version.apk"
        val url = assetUrl(tag, name)
        val assets = root.optJSONArray("assets")
        if (assets == null || (0 until assets.length()).none { index ->
                val asset = assets.optJSONObject(index)
                asset?.optString("name") == name && asset.optString("browser_download_url") == url
            }
        ) {
            throw UpdateException.InvalidRelease("未找到与正式版匹配的 APK")
        }
        return UpdateRelease(tag, versionCode, body, name, url)
    }
}
