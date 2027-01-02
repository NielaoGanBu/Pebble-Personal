package com.quietledger.app.feature.settings

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.core.content.edit

/** 只改当前 Activity 所在的任务，不改启动器组件或系统提示。 */
internal object RecentTaskVisibility {
    private fun prefs(context: Context) = context.getSharedPreferences("screen_privacy", Context.MODE_PRIVATE)
    fun hidden(context: Context) = prefs(context).getBoolean("exclude_from_recents", false)

    private tailrec fun activity(context: Context): Activity? = when (context) {
        is Activity -> context
        is ContextWrapper -> activity(context.baseContext)
        else -> null
    }

    @Suppress("DEPRECATION")
    fun apply(context: Context, hide: Boolean): Boolean = runCatching {
        val host = activity(context) ?: return false
        val own = host.getSystemService(ActivityManager::class.java).appTasks.firstOrNull {
            val info = it.taskInfo ?: return@firstOrNull false
            (if (Build.VERSION.SDK_INT >= 29) info.taskId else info.id) == host.taskId
        } ?: return false
        own.setExcludeFromRecents(hide)
        prefs(context).edit { putBoolean("exclude_from_recents", hide) }
        true
    }.getOrDefault(false)
}
