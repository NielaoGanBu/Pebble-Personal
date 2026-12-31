package com.quietledger.app.feature.settings

import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageInfo
import android.os.Binder
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import moe.shizuku.server.IShizukuApplication
import moe.shizuku.server.IShizukuService
import moe.shizuku.server.IShizukuServiceConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuApiConstants as Api
import rikka.shizuku.ShizukuProvider

/** 真实 SDK 和客户端，进程内的假管理器与假 UserService。测试进程没有任何特权。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ShizukuGrantSessionTest {
    @Test fun rejectedThenApprovedIgnoresUnrelatedCallbacksAndUnbinds() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = ShizukuProvider.MANAGER_APPLICATION_ID
        })
        val requests = CopyOnWriteArrayList<Int>()
        val bindings = CopyOnWriteArrayList<Bundle>()
        val grants = CopyOnWriteArrayList<Int>()
        val removals = CopyOnWriteArrayList<Boolean>()
        lateinit var client: IShizukuApplication
        val service = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface(GrantProtocol.TOKEN)
                check(data.dataAvail() == 0)
                grants += code
                requireNotNull(reply).writeNoException()
                reply.writeInt(GrantResult.GRANTED.ordinal)
                return true
            }
        }
        val manager = object : IShizukuService.Default() {
            override fun checkSelfPermission() = requests.size >= 2
            override fun requestPermission(requestCode: Int) {
                requests += requestCode
                fun answer(code: Int, granted: Boolean) = client.dispatchRequestPermissionResult(code,
                    Bundle().apply { putBoolean(Api.REQUEST_PERMISSION_REPLY_ALLOWED, granted) })
                answer(requestCode - 1, !checkSelfPermission())
                answer(requestCode, checkSelfPermission())
            }
            override fun addUserService(conn: IShizukuServiceConnection, args: Bundle): Int {
                bindings += args
                conn.connected(service)
                return 0
            }
            override fun removeUserService(conn: IShizukuServiceConnection?, args: Bundle): Int {
                removals += args.getBoolean(Api.USER_SERVICE_ARG_REMOVE)
                return 0
            }
        }
        val descriptor = "moe.shizuku.server.IShizukuService"
        val bridge = object : Binder() {
            init { attachInterface(manager, descriptor) }
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                check(code == 18) // SDK 13 attachApplication
                data.enforceInterface(descriptor)
                client = IShizukuApplication.Stub.asInterface(data.readStrongBinder())
                client.bindApplication(Bundle().apply {
                    putInt(Api.BIND_APPLICATION_SERVER_VERSION, 13)
                    putInt(Api.BIND_APPLICATION_SERVER_PATCH_VERSION, 5)
                })
                requireNotNull(reply).writeNoException()
                return true
            }
        }
        suspend fun pumpUntil(done: () -> Boolean) = withTimeout(10_000) {
            while (!done()) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(5)
            }
        }
        suspend fun attempt(): GrantResult? {
            val job = async {
                grantSelected(setOf(GrantItem.POST), 34, { grants.contains(it.code) }, ShizukuGrantSession(app))
            }
            pumpUntil { job.isCompleted }
            return job.await()[GrantItem.POST]
        }
        Shizuku.onBinderReceived(bridge, app.packageName)
        try {
            assertEquals(GrantResult.DENIED, attempt())
            assertTrue(bindings.isEmpty())
            assertTrue(grants.isEmpty())
            assertEquals(GrantResult.GRANTED, attempt())
            assertEquals(2, requests.distinct().size)
            assertEquals(listOf(GrantItem.POST.code), grants.toList())
            assertFalse(bindings.single().getBoolean(Api.USER_SERVICE_ARG_DAEMON, true))
            assertEquals(ComponentName(app, PermissionGrantService::class.java),
                bindings.single().getParcelable(Api.USER_SERVICE_ARG_COMPONENT, ComponentName::class.java))
            pumpUntil { removals.size == 2 }
            assertEquals(listOf(true, false), removals.toList())

            val users = shadowOf(requireNotNull(app.getSystemService(UserManager::class.java)))
            users.setIsSystemUser(true)
            users.setUserForeground(true)
            for (action in BatteryAction.entries) {
                val job = async {
                    changeBackground(action, ShizukuGrantSession(app), {
                        BackgroundSnapshot(if (action.code in grants) action.target else !action.target, true, true)
                    }, { true })
                }
                pumpUntil { job.isCompleted }
                assertEquals(GrantResult.GRANTED, job.await())
            }
            pumpUntil { removals.size == 6 }
            assertEquals(listOf(GrantItem.POST.code, BatteryAction.ENABLE.code, BatteryAction.UNDO.code), grants.toList())
            assertTrue(bindings.all { !it.getBoolean(Api.USER_SERVICE_ARG_DAEMON, true) })
            assertEquals(3, removals.count { it })
            assertEquals(3, removals.count { !it })
        } finally {
            Shizuku.onBinderReceived(null, app.packageName)
        }
    }
}
