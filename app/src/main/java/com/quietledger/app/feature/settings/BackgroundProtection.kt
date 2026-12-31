package com.quietledger.app.feature.settings

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.UserManager
import com.quietledger.app.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

/** 与授权清单分开，绝不随“选择本次授权”一起执行。 */
internal enum class BatteryAction(val code: Int, val target: Boolean) {
    ENABLE(10, true), UNDO(11, false);

    companion object {
        fun resolve(code: Int, sdk: Int, caller: Int, uid: Int, pkg: String): BatteryAction? {
            if (sdk < 31 || caller != uid || pkg != BuildConfig.APPLICATION_ID) return null
            return entries.singleOrNull { it.code == code }
        }
    }
}

internal data class BackgroundSnapshot(val exempt: Boolean?, val eligible: Boolean, val connected: Boolean) {
    companion object {
        fun read(context: Context) = BackgroundSnapshot(
            runCatching {
                context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(BuildConfig.APPLICATION_ID)
            }.getOrNull(),
            canRequest(context),
            runCatching { Shizuku.getBinder()?.isBinderAlive == true }.getOrDefault(false),
        )

        // 普通进程看不到不相关的其他用户，特权侧写入前还要检查完整用户列表。
        fun canRequest(context: Context): Boolean = Build.VERSION.SDK_INT >= 31 && runCatching {
            val users = context.getSystemService(UserManager::class.java) ?: return false
            users.isSystemUser && users.isUserForeground && !users.isManagedProfile &&
                users.userProfiles.singleOrNull() == Process.myUserHandle() &&
                !users.hasUserRestriction(UserManager.DISALLOW_APPS_CONTROL)
        }.getOrDefault(false)
    }
}

internal interface BackgroundSession {
    suspend fun connect(): GrantResult?
    suspend fun change(action: BatteryAction): GrantResult
    fun close()
}

internal fun changeOwnExemption(
    action: BatteryAction,
    userCount: Int?,
    packages: Array<String>?,
    read: () -> Boolean,
    apply: () -> Unit,
): GrantResult {
    if (userCount != 1 || packages?.singleOrNull() != BuildConfig.APPLICATION_ID) return GrantResult.RESTRICTED
    if (read() == action.target) return GrantResult.ALREADY
    apply()
    return if (read() == action.target) GrantResult.GRANTED else GrantResult.UNCHANGED
}

/** UI 和 UserService 都先检查、再读回。已有豁免永远不能产生本次操作的撤销资格。 */
internal suspend fun changeBackground(
    action: BatteryAction,
    session: BackgroundSession,
    read: () -> BackgroundSnapshot,
    canUndo: () -> Boolean,
    beforeChange: suspend () -> Unit = {},
    connectTimeout: Long = 55_000,
    changeTimeout: Long = 4_000,
): GrantResult {
    fun blocked(): GrantResult? {
        val state = read()
        return when {
            state.exempt == null -> GrantResult.MANUAL
            state.exempt == action.target -> GrantResult.ALREADY
            !state.eligible -> GrantResult.RESTRICTED
            action == BatteryAction.UNDO && !canUndo() -> GrantResult.MANUAL
            else -> null
        }
    }
    return try {
        blocked()?.let { return it }
        val connection = withTimeoutOrNull(connectTimeout) { session.connect() ?: GrantResult.GRANTED }
            ?: return GrantResult.TIMEOUT
        if (connection != GrantResult.GRANTED) return connection
        withTimeoutOrNull(changeTimeout) {
            beforeChange()
            currentCoroutineContext().ensureActive()
            blocked()?.let { return@withTimeoutOrNull it }
            val result = session.change(action)
            if (result == GrantResult.GRANTED && read().exempt != action.target) GrantResult.UNCHANGED else result
        } ?: GrantResult.TIMEOUT
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        GrantResult.FAILED
    } finally {
        session.close()
    }
}
