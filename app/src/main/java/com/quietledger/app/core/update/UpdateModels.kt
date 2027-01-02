package com.quietledger.app.core.update

data class UpdateRelease(
    val tagName: String,
    val versionCode: Long,
    val releaseNotes: String,
    val apkName: String,
    val apkUrl: String,
) {
    val versionName: String get() = tagName.removePrefix("v").removePrefix("V")
}

data class UpdateCheck(val release: UpdateRelease, val currentVersionCode: Long) {
    val hasUpdate: Boolean get() = release.versionCode > currentVersionCode
}

sealed class UpdateException(message: String) : Exception(message) {
    class Offline : UpdateException("当前无网络连接，请连接网络后重试")
    class InvalidRelease(message: String) : UpdateException(message)
    class InvalidApk(message: String) : UpdateException(message)
    class HttpFailure(code: Int) : UpdateException(
        if (code == 403 || code == 429) "GitHub 暂时限制了请求，请稍后重试"
        else "GitHub 请求失败（HTTP $code），请稍后重试",
    )
}

object ReleaseVersionCode {
    // 正式版首段给出本次版本代码。下方的升级说明可能提到更早的版本。
    private val pattern = Regex("""(?i)(?:version\s*code|版本代码)\s*[:：=为]?\s*(\d+)(?![\d.])""")

    fun fromBody(body: String): Long? =
        pattern.find(body)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0L }
}
