package com.quietledger.app.feature.settings

import android.app.Application
import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.quietledger.app.core.update.UpdateException
import com.quietledger.app.core.update.UpdateInstaller
import com.quietledger.app.core.update.UpdateManager
import com.quietledger.app.core.update.UpdatePreferences
import com.quietledger.app.core.update.UpdateRelease
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class UpdateStatus { IDLE, CHECKING, UP_TO_DATE, AVAILABLE, DOWNLOADING, READY_TO_INSTALL, OFFLINE, FAILED }

data class UpdateUiState(
    val showSheet: Boolean = false,
    val status: UpdateStatus = UpdateStatus.IDLE,
    val release: UpdateRelease? = null,
    val progress: Int? = null,
    val message: String? = null,
    val startupCheckEnabled: Boolean = false,
    val unknownSourcesRequired: Boolean = false,
    val verifying: Boolean = false,
)

class UpdateViewModel(
    private val app: Application,
    private val manager: UpdateManager = UpdateManager(app),
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val preferences = UpdatePreferences(app)
    private var downloadedApk: File? = null
    private var autoPromptPending = false
    private val _state = MutableStateFlow(UpdateUiState(startupCheckEnabled = preferences.startupCheckEnabled))
    val state = _state.asStateFlow()

    fun setStartupCheckEnabled(enabled: Boolean) {
        preferences.startupCheckEnabled = enabled
        if (!enabled) autoPromptPending = false
        _state.update { it.copy(startupCheckEnabled = enabled) }
    }

    fun checkFromSettings() {
        autoPromptPending = false
        when (state.value.status) {
            UpdateStatus.CHECKING, UpdateStatus.DOWNLOADING, UpdateStatus.READY_TO_INSTALL ->
                _state.update { it.copy(showSheet = true) }
            else -> beginCheck(startup = false)
        }
    }

    fun checkOnStartup() {
        if (state.value.status != UpdateStatus.IDLE || !preferences.shouldCheckOnLaunch()) return
        preferences.markStartupCheck()
        beginCheck(startup = true)
    }

    private fun beginCheck(startup: Boolean) {
        autoPromptPending = startup
        _state.value = UpdateUiState(
            showSheet = !startup,
            status = UpdateStatus.CHECKING,
            startupCheckEnabled = preferences.startupCheckEnabled,
        )
        viewModelScope.launch {
            try {
                val checked = withContext(io) { manager.check() }
                if (checked.hasUpdate) {
                    val code = checked.release.versionCode
                    val visible = state.value.showSheet || (autoPromptPending && preferences.shouldPromptFor(code))
                    if (visible) preferences.markPrompted(code)
                    _state.update {
                        it.copy(showSheet = visible, status = UpdateStatus.AVAILABLE, release = checked.release)
                    }
                } else {
                    _state.update { it.copy(status = UpdateStatus.UP_TO_DATE) }
                }
            } catch (error: Exception) {
                fail(error, "无法连接 GitHub，请检查网络后重试")
            } finally {
                autoPromptPending = false
            }
        }
    }

    fun retry() {
        if (state.value.release == null) checkFromSettings() else download()
    }

    fun download() {
        val release = state.value.release ?: return
        if (state.value.status !in setOf(UpdateStatus.AVAILABLE, UpdateStatus.FAILED, UpdateStatus.OFFLINE)) return
        _state.update {
            it.copy(status = UpdateStatus.DOWNLOADING, progress = null, message = "正在下载 ${release.apkName}")
        }
        viewModelScope.launch {
            try {
                downloadedApk = withContext(io) {
                    manager.download(release) { received, total ->
                        ensureActive()
                        val progress = if (total > 0L) (received * 100L / total).coerceIn(0, 100).toInt() else null
                        if (state.value.progress != progress) _state.update { it.copy(progress = progress) }
                    }
                }
                _state.update {
                    it.copy(
                        status = UpdateStatus.READY_TO_INSTALL,
                        progress = 100,
                        unknownSourcesRequired = !UpdateInstaller.canInstall(app),
                        message = "更新包已验证，请确认后交给系统安装器",
                    )
                }
            } catch (error: Exception) {
                fail(error, "下载失败，请检查网络和可用存储空间后重试")
            }
        }
    }

    // 仅由前台确认弹窗调用。页面退出后协程随页面取消，授权返回不会接续安装。
    suspend fun prepareInstall(): Intent? {
        val file = downloadedApk ?: return null
        val release = state.value.release ?: return null
        if (!state.value.showSheet || state.value.verifying || state.value.unknownSourcesRequired) return null
        _state.update { it.copy(verifying = true) }
        return try {
            val intent = withContext(io) { UpdateInstaller.prepare(app, file, release.versionCode) }
            if (intent == null) _state.update { it.copy(unknownSourcesRequired = true) }
            intent?.takeIf { state.value.showSheet }
        } catch (error: UpdateException.InvalidApk) {
            downloadedApk = null
            fail(error, "请重新下载更新包")
            withContext(io) { file.delete() }
            null
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            launchFailed()
            null
        } finally {
            _state.update { it.copy(verifying = false) }
        }
    }

    fun refreshInstallAuthorization() {
        if (state.value.status != UpdateStatus.READY_TO_INSTALL) return
        _state.update {
            it.copy(
                unknownSourcesRequired = !UpdateInstaller.canInstall(app),
                message = "更新包已验证，请确认后交给系统安装器",
            )
        }
    }

    fun launchFailed() {
        _state.update {
            val message = if (it.unknownSourcesRequired) {
                "无法打开授权页，请在系统设置中手动允许安装未知应用"
            } else {
                "无法打开系统安装器，请稍后重试"
            }
            it.copy(message = message)
        }
    }

    private fun fail(error: Exception, fallback: String) {
        if (error is CancellationException) throw error
        _state.update {
            it.copy(
                status = if (error is UpdateException.Offline) UpdateStatus.OFFLINE else UpdateStatus.FAILED,
                message = (error as? UpdateException)?.message ?: fallback,
                progress = null,
            )
        }
    }

    fun dismiss() {
        autoPromptPending = false
        _state.update { it.copy(showSheet = false) }
    }
}
