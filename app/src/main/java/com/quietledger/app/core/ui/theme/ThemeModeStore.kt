package com.quietledger.app.core.ui.theme

import android.content.Context
import androidx.core.content.edit

/**
 * 外观档位的持久化层：`SharedPreferences` 读写，键名与默认值全部取自 [ThemePreference]。
 *
 * 项目没有 DataStore 依赖，沿用 `CaptureHealthNotifier` 的 `getSharedPreferences` 写法。
 * 两个方向都用 `runCatching` 兜底——读失败回落默认档、写失败只影响「下次启动能否记住」，
 * 绝不能因为一个偏好项让界面切不动或崩掉。
 */
object ThemeModeStore {

    /** 读取已保存的档位；从未保存、存档损坏或读不到时返回 [ThemePreference.DEFAULT]。 */
    fun read(context: Context): ThemeMode {
        val raw = runCatching {
            prefs(context).getString(ThemePreference.KEY_MODE, null)
        }.getOrNull()
        return ThemePreference.decode(raw)
    }

    /** 写入档位。写失败静默忽略，本次会话的切换仍然生效（状态还在 Compose 里）。 */
    fun write(context: Context, mode: ThemeMode) {
        runCatching {
            // 用 KTX 的 `edit {}`：写失败会被它内部吞掉，且 lint 的 UseKtx 检查认这条路径。
            prefs(context).edit { putString(ThemePreference.KEY_MODE, ThemePreference.encode(mode)) }
        }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(ThemePreference.PREFS_NAME, Context.MODE_PRIVATE)
}
