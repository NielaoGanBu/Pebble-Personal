package com.quietledger.app.feature.settings

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.PowerManager
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import androidx.annotation.Keep
import com.quietledger.app.BuildConfig
import com.quietledger.app.feature.capture.LedgerNotificationListener
import java.util.Timer
import kotlin.concurrent.schedule
import kotlin.system.exitProcess

internal object GrantProtocol {
    const val TOKEN = "com.quietledger.app.permission.Grant"
    const val DESTROY = 16777115 // Shizuku UserService 生命周期事务

    fun operation(code: Int, sdk: Int, callingUid: Int, appUid: Int, packageName: String): GrantItem? {
        if (callingUid != appUid || packageName != BuildConfig.APPLICATION_ID) return null
        return GrantItem.entries.singleOrNull { it.code == code && it.supported(sdk) }
    }

    // PackageManager 权限标记。只读，不清除固定标记、不改安装器白名单。
    private const val FIXED = 0x2 or 0x4 or 0x10 // USER_FIXED, POLICY_FIXED, SYSTEM_FIXED
    private const val EXEMPT = 0x800 or 0x1000 or 0x2000 // INSTALLER, SYSTEM, UPGRADE
    private const val APPLY_RESTRICTION = 0x4000

    fun runtimeAllowed(item: GrantItem, sdk: Int, flags: Int): Boolean {
        if (item == GrantItem.LISTENER || !item.supported(sdk) || flags and FIXED != 0) return false
        if (sdk >= 29 && flags and APPLY_RESTRICTION != 0) return false
        return item != GrantItem.SMS || sdk < 29 || flags and EXEMPT != 0
    }
}

/** 每次连接只接受一种工作。电池变更仅限一次同步调用，不能夹带包名、命令或权限参数。 */
internal class GrantTransactions {
    private val used = mutableSetOf<GrantItem>()
    private var usedBattery = false

    fun accept(item: GrantItem?, battery: BatteryAction?, extraBytes: Int, flags: Int): Boolean {
        if (extraBytes != 0 || flags and IBinder.FLAG_ONEWAY != 0 || usedBattery) return false
        if (item != null) return battery == null && used.add(item)
        if (battery == null || used.isNotEmpty()) return false
        usedBattery = true
        return true
    }
}

/**
 * 仅由 Shizuku API 13+ 以本 APK 的 Context 构造，不注册 Android Service。
 * 调用方只能给出事务号。目标应用、用户、权限和通知组件全部来自本地。
 */
@Keep
class PermissionGrantService(private val context: Context) : Binder() {
    private val privileged = Process.myUid() == 2000 || Process.myUid() == 0
    private val transactions = GrantTransactions()

    init {
        // 管理器突然掉线而无法送达 DESTROY 时也不驻留。只退出独立 UserService 进程。
        if (privileged) Timer("permission-timeout", true).schedule(25_000L) { exitProcess(0) }
    }

    @Synchronized
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (!privileged) return false
        val caller = getCallingUid()
        if (code == GrantProtocol.DESTROY && (caller == Process.myUid() || caller == context.applicationInfo.uid)) {
            exitProcess(0)
        }
        val uid = context.applicationInfo.uid
        val item = GrantProtocol.operation(code, Build.VERSION.SDK_INT, caller, uid, context.packageName)
        val action = BatteryAction.resolve(code, Build.VERSION.SDK_INT, caller, uid, context.packageName)
        if (item == null && action == null) return false
        data.enforceInterface(GrantProtocol.TOKEN)
        if (reply == null || !transactions.accept(item, action, data.dataAvail(), flags)) return false
        val identity = clearCallingIdentity()
        val result = try {
            val user = UserHandle.getUserHandleForUid(caller)
            when (item) {
                GrantItem.SMS -> runtime(item, Manifest.permission.RECEIVE_SMS, user)
                GrantItem.POST -> runtime(item, Manifest.permission.POST_NOTIFICATIONS, user)
                GrantItem.LISTENER -> listener(user)
                null -> battery(requireNotNull(action), user, caller)
            }
        } catch (_: ReflectiveOperationException) {
            GrantResult.MANUAL
        } catch (_: SecurityException) {
            GrantResult.RESTRICTED
        } catch (_: RuntimeException) {
            GrantResult.FAILED
        } finally {
            restoreCallingIdentity(identity)
        }
        reply.writeNoException()
        reply.writeInt(result.ordinal)
        return true
    }

    private fun battery(action: BatteryAction, user: UserHandle, caller: Int): GrantResult {
        // 系统按 appId 维护常规豁免，跨用户共享。无法证明只有系统用户、独立 UID 就不写。
        if (user != Process.myUserHandle() || !BackgroundSnapshot.canRequest(context)) return GrantResult.RESTRICTED
        val users = context.getSystemService(UserManager::class.java) ?: return GrantResult.MANUAL
        val power = context.getSystemService(PowerManager::class.java) ?: return GrantResult.MANUAL
        val pkg = BuildConfig.APPLICATION_ID
        val manager = Class.forName("android.os.PowerExemptionManager")
        val api = manager.getConstructor(Context::class.java).newInstance(context)
        val change = manager.getMethod(when (action) {
            BatteryAction.ENABLE -> "addToPermanentAllowList"
            BatteryAction.UNDO -> "removeFromPermanentAllowList"
        }, String::class.java)
        val allUsers = UserManager::class.java.getMethod("getUsers").invoke(users) as? List<*>
        val packages = context.packageManager.getPackagesForUid(caller)
        return changeOwnExemption(action, allUsers?.size, packages,
            read = { power.isIgnoringBatteryOptimizations(pkg) },
            apply = { change.invoke(api, pkg) })
    }

    // 系统接口仅在 UserService 使用。厂商未提供、权限检查失败时终止该项，绝不回退写设置。
    private fun runtime(item: GrantItem, permission: String, user: UserHandle): GrantResult {
        val pm = context.packageManager
        val pkg = BuildConfig.APPLICATION_ID
        val signature = arrayOf(String::class.java, String::class.java, UserHandle::class.java)
        val flags = PackageManager::class.java.getMethod("getPermissionFlags", *signature)
            .invoke(pm, permission, pkg, user) as Int
        if (!GrantProtocol.runtimeAllowed(item, Build.VERSION.SDK_INT, flags)) return GrantResult.RESTRICTED
        PackageManager::class.java.getMethod("grantRuntimePermission", *signature).invoke(pm, pkg, permission, user)
        return GrantResult.GRANTED
    }

    private fun listener(user: UserHandle): GrantResult {
        val userId = UserHandle::class.java.getMethod("getIdentifier").invoke(user) as Int
        val component = ComponentName(BuildConfig.APPLICATION_ID, LedgerNotificationListener::class.java.name)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return GrantResult.MANUAL
        NotificationManager::class.java.getMethod("setNotificationListenerAccessGrantedForUser",
            ComponentName::class.java, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            .invoke(manager, component, userId, true)
        return GrantResult.GRANTED
    }
}
