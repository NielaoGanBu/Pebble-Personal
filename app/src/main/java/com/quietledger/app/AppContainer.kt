package com.quietledger.app

import android.app.Application
import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.quietledger.app.core.backup.BackupRepository
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import com.quietledger.app.feature.inbox.InboxViewModel
import com.quietledger.app.feature.ledger.home.HomeViewModel
import com.quietledger.app.feature.ledger.ledger.LedgerViewModel
import com.quietledger.app.feature.settings.SettingsViewModel
import com.quietledger.app.feature.settings.UpdateViewModel

/**
 * 标准应用级依赖容器（零第三方 DI 框架）：
 * 统一托管进程内唯一 [AppDatabase]、[BackupRepository] 以及各页面官方 `viewModelFactory`，
 * 配合 Compose `viewModel(factory = ...)` 将 `viewModelScope` 绑定到页面/Activity 生命周期。
 */
class AppContainer(private val appContext: Context) {

    val database: AppDatabase by lazy {
        LedgerCaptureBridge.databaseOrNull() ?: AppDatabase.build(appContext)
    }

    val backupRepository: BackupRepository by lazy {
        BackupRepository(database, appContext.contentResolver, merchantGroups)
    }

    val homeViewModelFactory: ViewModelProvider.Factory = viewModelFactory {
        initializer { HomeViewModel(db = database, appContext = appContext) }
    }

    val merchantGroups = com.quietledger.app.feature.ledger.ledger.MerchantGroups(appContext)

    val ledgerViewModelFactory: ViewModelProvider.Factory = viewModelFactory {
        initializer { LedgerViewModel(db = database, appContext = appContext, merchantGroups = merchantGroups) }
    }

    val inboxViewModelFactory: ViewModelProvider.Factory = viewModelFactory {
        initializer { InboxViewModel(db = database, merchantGroups = merchantGroups) }
    }

    val settingsViewModelFactory: ViewModelProvider.Factory = viewModelFactory {
        initializer { SettingsViewModel(repo = backupRepository, db = database, appContext = appContext) }
    }

    val updateViewModelFactory: ViewModelProvider.Factory = viewModelFactory {
        initializer { UpdateViewModel(appContext.applicationContext as Application) }
    }
}
