package com.quietledger.app.core.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.net.toUri
import java.io.File

object UpdateInstaller {
    fun unknownSourcesIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri())

    fun canInstall(context: Context): Boolean =
        runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    /** 只生成给系统处理的只读 Intent，由前台页面在用户确认后启动。 */
    fun prepare(context: Context, apk: File, expectedVersionCode: Long): Intent? {
        validateApk(context, apk, expectedVersionCode)?.let { throw UpdateException.InvalidApk(it) }
        if (!canInstall(context)) return null
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        return installIntent(uri)
    }

    internal fun installIntent(uri: Uri): Intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, "application/vnd.android.package-archive")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    @Suppress("DEPRECATION")
    fun validateApk(context: Context, apk: File, expectedVersionCode: Long): String? {
        if (!apk.isFile || apk.length() <= 0L) return "更新文件不存在，请重新下载"
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val archive = runCatching { pm.getPackageArchiveInfo(apk.absolutePath, flags) }.getOrNull()
            ?: return "更新文件无法识别，请重新下载"
        val installed = runCatching { pm.getPackageInfo(context.packageName, flags) }.getOrNull()
            ?: return "无法核对当前应用版本"
        if (archive.packageName != context.packageName) return "更新包与当前应用的包名不同，无法覆盖安装"
        val version = PackageInfoCompat.getLongVersionCode(archive)
        if (version != expectedVersionCode || version <= PackageInfoCompat.getLongVersionCode(installed)) {
            return "更新包版本与发布说明不一致或不高于当前版本"
        }
        val signers = installed.signers()
        if (signers.isEmpty() || signers != archive.signers()) return "更新包与当前应用的签名不一致"
        return null
    }

    @Suppress("DEPRECATION")
    private fun PackageInfo.signers(): Set<Signature> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            signingInfo?.apkContentsSigners.orEmpty().toSet()
        } else {
            signatures.orEmpty().toSet()
        }
}
