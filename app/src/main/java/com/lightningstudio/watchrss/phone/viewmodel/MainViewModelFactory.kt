package com.lightningstudio.watchrss.phone.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.lightningstudio.watchrss.phone.connection.bluetooth.PhoneBluetoothSyncManager
import com.lightningstudio.watchrss.phone.data.backup.WatchRssBackupService
import com.lightningstudio.watchrss.phone.data.db.PhoneLlmTokenUsageRepository
import com.lightningstudio.watchrss.phone.data.repo.PhoneCompanionRepository
import com.lightningstudio.watchrss.phone.data.telemetry.PhoneUsageTelemetry
import com.lightningstudio.watchrss.phone.offline.OfflineDownloadManager
import com.lightningstudio.watchrss.phone.tips.TipManager
import com.lightningstudio.watchrss.phone.support.DiagnosticLogCollector
import com.lightningstudio.watchrss.phone.support.DiagnosticLogReporter

class MainViewModelFactory(
    private val repository: PhoneCompanionRepository,
    private val bluetoothSyncManager: PhoneBluetoothSyncManager,
    private val llmTokenUsageRepository: PhoneLlmTokenUsageRepository,
    private val usageTelemetry: PhoneUsageTelemetry,
    private val backupService: WatchRssBackupService,
    private val tipManager: TipManager,
    private val onLocalContentChanged: () -> Unit = {},
    private val offlineDownloadManager: OfflineDownloadManager? = null,
    private val diagnosticLogReporter: DiagnosticLogReporter? = null,
    private val diagnosticLogCollector: DiagnosticLogCollector? = null
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(MainViewModel::class.java)) {
            return MainViewModel(
                repository,
                bluetoothSyncManager,
                llmTokenUsageRepository,
                usageTelemetry,
                backupService,
                tipManager,
                onLocalContentChanged,
                offlineDownloadManager,
                diagnosticLogReporter,
                diagnosticLogCollector
            ) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
    }
}
