package com.quietledger.app.feature.settings

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.DeadObjectException
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import com.quietledger.app.BuildConfig
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuProvider

/** 一次确认对应一个请求码和一个非驻留服务。只在本次授权期间持有 SDK 回调。 */
internal class ShizukuGrantSession(context: Context) : GrantSession, BackgroundSession {
    private val app = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val requestCode = nextRequest.incrementAndGet()
    private val closed = AtomicBoolean()
    private val bound = AtomicBoolean()
    private val ready = CompletableDeferred<Unit>()
    private val disconnected = CompletableDeferred<Unit>()
    private val permission = CompletableDeferred<Boolean>()
    private val service = CompletableDeferred<IBinder>()
    private val component = ComponentName(app, PermissionGrantService::class.java)
    private val args = Shizuku.UserServiceArgs(component)
        .daemon(false).processNameSuffix("permission").version(BuildConfig.VERSION_CODE)
        .tag("pebble.permission.$requestCode")

    private val received = Shizuku.OnBinderReceivedListener { ready.complete(Unit) }
    private val dead = Shizuku.OnBinderDeadListener { disconnected.complete(Unit) }
    private val decision = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code == requestCode && !closed.get()) permission.complete(result == PackageManager.PERMISSION_GRANTED)
    }
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (!closed.get() && name == component) service.complete(binder)
        }
        override fun onServiceDisconnected(name: ComponentName) { disconnected.complete(Unit) }
    }

    private suspend fun <T> waitFor(result: CompletableDeferred<T>): T = select {
        disconnected.onAwait { throw DeadObjectException() }
        result.onAwait { it }
    }

    // Binder 的同步 IPC 可能阻塞。等待方超时或取消后，迟到的回调不能继续派发下一项。
    private suspend fun <T> remote(block: () -> T): T {
        val result = CompletableDeferred<T>()
        Dispatchers.IO.dispatch(EmptyCoroutineContext) {
            if (!closed.get() && !disconnected.isCompleted && result.isActive) {
                runCatching(block).fold(result::complete, result::completeExceptionally)
            }
        }
        return try { waitFor(result) } finally { result.cancel() }
    }

    override suspend fun connect(): GrantResult? = try {
        open()
    } catch (e: CancellationException) {
        throw e
    } catch (_: PackageManager.NameNotFoundException) {
        GrantResult.MISSING
    } catch (_: SecurityException) {
        GrantResult.DENIED
    } catch (_: DeadObjectException) {
        GrantResult.DISCONNECTED
    } catch (_: RuntimeException) {
        if (disconnected.isCompleted) GrantResult.DISCONNECTED else GrantResult.FAILED
    }

    private suspend fun open(): GrantResult? {
        @Suppress("DEPRECATION")
        remote { app.packageManager.getApplicationInfo(ShizukuProvider.MANAGER_APPLICATION_ID, 0) }
        Shizuku.addBinderDeadListener(dead, handler)
        Shizuku.addBinderReceivedListenerSticky(received, handler)
        if (withTimeoutOrNull(1_500) { waitFor(ready) } == null) return GrantResult.STOPPED
        if (remote { Shizuku.isPreV11() || Shizuku.getVersion() < 13 }) return GrantResult.OLD
        if (remote { Shizuku.checkSelfPermission() } != PackageManager.PERMISSION_GRANTED) {
            if (remote { Shizuku.shouldShowRequestPermissionRationale() }) return GrantResult.DENIED
            Shizuku.addRequestPermissionResultListener(decision, handler)
            try {
                remote { Shizuku.requestPermission(requestCode) }
                if (!waitFor(permission)) return GrantResult.DENIED
            } finally {
                Shizuku.removeRequestPermissionResultListener(decision)
            }
        }
        if (remote { Shizuku.checkSelfPermission() } != PackageManager.PERMISSION_GRANTED) return GrantResult.DENIED
        remote {
            try {
                Shizuku.bindUserService(args, connection)
            } finally {
                bound.set(true)
                if (closed.get()) releaseService()
            }
        }
        return if (withTimeoutOrNull(8_000) { waitFor(service) } == null) GrantResult.TIMEOUT else null
    }

    override suspend fun grant(item: GrantItem) = send(item.code) { item.allowedByPolicy(app) }

    override suspend fun change(action: BatteryAction) = send(action.code) { BackgroundSnapshot.canRequest(app) }

    private suspend fun send(code: Int, allowed: () -> Boolean): GrantResult = try {
        val binder = waitFor(service)
        remote {
            when {
                !Shizuku.pingBinder() || !binder.isBinderAlive -> GrantResult.DISCONNECTED
                !allowed() -> GrantResult.RESTRICTED
                closed.get() || disconnected.isCompleted -> GrantResult.DISCONNECTED
                else -> transact(binder, code)
            }
        }
    } catch (_: DeadObjectException) {
        GrantResult.DISCONNECTED
    }

    private fun transact(binder: IBinder, code: Int): GrantResult {
        val request = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            request.writeInterfaceToken(GrantProtocol.TOKEN)
            if (!binder.transact(code, request, reply, 0)) return GrantResult.FAILED
            reply.readException()
            GrantResult.entries.getOrNull(reply.readInt()) ?: GrantResult.FAILED
        } finally {
            request.recycle()
            reply.recycle()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        Shizuku.removeBinderReceivedListener(received)
        Shizuku.removeBinderDeadListener(dead)
        Shizuku.removeRequestPermissionResultListener(decision)
        disconnected.complete(Unit)
        releaseService()
    }

    private fun releaseService() {
        if (!bound.compareAndSet(true, false)) return
        Dispatchers.IO.dispatch(EmptyCoroutineContext) {
            // SDK 13.1.5 的 remove=true 负责销毁远端，false 负责移除客户端缓存的连接。
            runCatching { Shizuku.unbindUserService(args, connection, true) }
            runCatching { Shizuku.unbindUserService(args, connection, false) }
        }
    }

    private companion object {
        val nextRequest = AtomicInteger()
    }
}
