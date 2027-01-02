package com.quietledger.app.core.update

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.quietledger.app.BuildConfig
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class UpdateManager(
    context: Context,
    private val api: ReleaseApi = GitHubReleaseApi(),
    private val online: () -> Boolean = { isOnline(context.applicationContext) },
    private val downloader: ApkDownloader = ApkDownloader(context.applicationContext),
) {
    fun check(): UpdateCheck {
        if (!online()) throw UpdateException.Offline()
        return UpdateCheck(api.fetchLatestStable(), BuildConfig.VERSION_CODE.toLong())
    }

    fun download(release: UpdateRelease, onProgress: (Long, Long) -> Unit): File {
        if (!online()) throw UpdateException.Offline()
        return downloader.download(release, onProgress)
    }
}

private fun isOnline(context: Context): Boolean {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
    val network = manager.activeNetwork ?: return false
    val capabilities = manager.getNetworkCapabilities(network) ?: return false
    return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}

class ApkDownloader(
    context: Context,
    private val openConnection: (URL) -> HttpURLConnection = ::openGitHubConnection,
    private val validate: (File, Long) -> String? = { file, version ->
        UpdateInstaller.validateApk(context.applicationContext, file, version)
    },
) {
    private val directory = File(context.cacheDir, "updates")

    fun download(release: UpdateRelease, onProgress: (Long, Long) -> Unit): File {
        if (release.apkUrl != assetUrl(release.tagName, release.apkName)) {
            throw UpdateException.InvalidRelease("更新地址与正式版不匹配")
        }
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("更新缓存不可用")
        val apk = File(directory, "pebble-${release.versionCode}.apk")
        // 本目录只存放更新包，同一时刻只保留本次下载。缓存命中时也重新核对签名。
        directory.listFiles()?.filter { it != apk && it.isFile }?.forEach { it.delete() }
        if (apk.isFile) {
            if (validate(apk, release.versionCode) == null) {
                onProgress(apk.length(), apk.length())
                return apk
            }
            if (!apk.delete()) throw IOException("更新缓存不可用")
        }
        val partial = File(directory, "${apk.name}.part")
        val connection = connect(URL(release.apkUrl))
        try {
            val total = connection.contentLengthLong
            if (total > MAX_APK_BYTES) throw UpdateException.InvalidApk("更新包过大")
            var received = 0L
            connection.inputStream.buffered().use { input ->
                partial.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        received += count
                        if (received > MAX_APK_BYTES) throw UpdateException.InvalidApk("更新包过大")
                        output.write(buffer, 0, count)
                        onProgress(received, total)
                    }
                }
            }
            if (received == 0L || (total >= 0L && received != total)) {
                throw UpdateException.InvalidApk("下载不完整，请重新下载")
            }
            if (!partial.renameTo(apk)) throw IOException("无法保存更新包")
            validate(apk, release.versionCode)?.let {
                apk.delete()
                throw UpdateException.InvalidApk(it)
            }
            return apk
        } finally {
            connection.disconnect()
            partial.delete()
        }
    }

    // 逐跳核对 GitHub 资产重定向，在发出下一次请求前拒绝非 HTTPS 和其他域名。
    private fun connect(initialUrl: URL): HttpURLConnection {
        var url = initialUrl
        repeat(5) {
            if (url.protocol != "https" || url.userInfo != null || url.port !in setOf(-1, 443) ||
                url.host !in DOWNLOAD_HOSTS
            ) {
                throw UpdateException.InvalidRelease("更新包下载地址不受信任")
            }
            val connection = openConnection(url)
            try {
                val code = connection.responseCode
                if (code == HttpURLConnection.HTTP_OK) return connection
                val location = connection.getHeaderField("Location")
                if (code !in setOf(301, 302, 303, 307, 308) || location.isNullOrBlank()) {
                    throw UpdateException.HttpFailure(code)
                }
                url = URL(url, location)
            } catch (error: Exception) {
                connection.disconnect()
                throw error
            }
            connection.disconnect()
        }
        throw UpdateException.InvalidRelease("更新包重定向次数过多")
    }

    private companion object {
        const val MAX_APK_BYTES = 256L * 1024L * 1024L
        val DOWNLOAD_HOSTS = setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")
    }
}
