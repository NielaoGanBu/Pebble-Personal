package com.quietledger.app.feature.settings

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.UserManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** 本次操作仅持有枚举快照。采集开关和其他应用没有对应操作。 */
internal enum class GrantItem(val title: String, val purpose: String, val code: Int) {
    SMS("接收短信", "允许接收新短信，用于银行动账识别。若原记账开关已开，授权后会恢复接收。", 1),
    POST("发送通知", "允许 Pebble 发送状态通知、核对、掉线和备份失败提醒，不能读取其他应用的通知。", 2),
    LISTENER("通知使用权", "特殊访问。开启后系统可能向 Pebble 提供包括私人消息在内的通知内容，用于识别支付和退款。", 3);

    fun supported(sdk: Int) = when (this) {
        SMS -> sdk >= 26
        POST -> sdk >= 33
        // 只使用 Android 11–12L 支持指定用户的服务接口。更高版本可能有受限设置。
        LISTENER -> sdk in 30..32
    }

    fun granted(context: Context): Boolean = when (this) {
        SMS -> context.checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
        POST -> Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        LISTENER -> CapturePermissions.listenerGranted(context)
    }

    fun allowedByPolicy(context: Context): Boolean = runCatching {
        val users = context.getSystemService(UserManager::class.java) ?: return false
        !users.hasUserRestriction(UserManager.DISALLOW_APPS_CONTROL) && when (this) {
            SMS -> !users.hasUserRestriction(UserManager.DISALLOW_SMS)
            POST -> true
            LISTENER -> Build.VERSION.SDK_INT >= 30 && !users.isManagedProfile
        }
    }.getOrDefault(false)
}

internal enum class GrantResult(val label: String) {
    ALREADY("已授权，无需操作"), GRANTED("已核实授权"), MANUAL("请在系统设置中确认"),
    RESTRICTED("受系统、安装来源或用户选择限制"), UNCHANGED("未生效，请手动设置"),
    MISSING("未安装 Shizuku"), STOPPED("未连接，请先启动 Shizuku"),
    OLD("请使用支持 API 13 的 Shizuku"), DENIED("未获 Shizuku 许可，请在管理器中检查"),
    DISCONNECTED("Shizuku 已断开"), TIMEOUT("等待超时，请重新检查权限"), FAILED("授权失败，请手动设置"),
}

internal data class GrantSnapshot(
    val granted: Set<GrantItem>,
    val notificationsEnabled: Boolean,
    val restricted: Set<GrantItem> = emptySet(),
) {
    companion object {
        fun read(context: Context) = GrantSnapshot(
            GrantItem.entries.filterTo(mutableSetOf()) { runCatching { it.granted(context) }.getOrDefault(false) },
            runCatching { context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() }
                .getOrNull() == true,
            GrantItem.entries.filterTo(mutableSetOf()) { it.supported(Build.VERSION.SDK_INT) && !it.allowedByPolicy(context) },
        )
    }
}

internal interface GrantSession {
    /** null 表示获得 Shizuku 许可并连上了本次的 UserService。 */
    suspend fun connect(): GrantResult?
    suspend fun grant(item: GrantItem): GrantResult
    fun close()
}

private suspend fun GrantSession.connectOnce(timeout: Long): GrantResult = try {
    withTimeoutOrNull(timeout) { connect() ?: GrantResult.GRANTED } ?: GrantResult.TIMEOUT
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    GrantResult.FAILED
}

/** 顺序执行，任何成功结论都依据本应用重新查询的真实权限。断连或超时后不再派发。 */
internal suspend fun grantSelected(
    selected: Set<GrantItem>,
    sdk: Int,
    granted: (GrantItem) -> Boolean,
    session: GrantSession,
    connectTimeout: Long = 55_000,
    itemTimeout: Long = 4_000,
    beforeGrant: suspend () -> Unit = {},
): Map<GrantItem, GrantResult> {
    val items = GrantItem.entries.filter { it in selected }
    var sessionStatus: GrantResult? = null
    return try {
        items.associateWith { item ->
            currentCoroutineContext().ensureActive()
            if (!item.supported(sdk)) return@associateWith GrantResult.MANUAL
            try {
                if (granted(item)) return@associateWith GrantResult.ALREADY
                // 连接本身抛错时不再请求许可。单项回读失败不应阻塞其他选项。
                val status = sessionStatus ?: session.connectOnce(connectTimeout).also { sessionStatus = it }
                if (status != GrantResult.GRANTED) return@associateWith status
                currentCoroutineContext().ensureActive()
                val response = withTimeoutOrNull(itemTimeout) {
                    beforeGrant()
                    currentCoroutineContext().ensureActive()
                    if (granted(item)) return@withTimeoutOrNull GrantResult.ALREADY
                    session.grant(item)
                } ?: GrantResult.TIMEOUT
                if (response == GrantResult.DISCONNECTED || response == GrantResult.TIMEOUT) sessionStatus = response
                when {
                    response == GrantResult.ALREADY -> GrantResult.ALREADY
                    granted(item) -> GrantResult.GRANTED
                    response == GrantResult.GRANTED -> GrantResult.UNCHANGED
                    else -> response
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                GrantResult.FAILED
            }
        }
    } finally {
        session.close()
    }
}
