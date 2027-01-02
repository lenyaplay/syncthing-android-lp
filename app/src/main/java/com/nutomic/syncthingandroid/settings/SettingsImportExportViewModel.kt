package com.nutomic.syncthingandroid.settings

import android.content.SharedPreferences
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.http.retrofit.SyncthingConnectionState
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.service.ImportConfigResult
import com.nutomic.syncthingandroid.service.SyncthingProcessController
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface SettingsImportExportEffect {
    data class ShowToast(@param:StringRes val messageRes: Int) : SettingsImportExportEffect

    data class ApplyNightMode(val nightMode: Int) : SettingsImportExportEffect

    data object NavigateUp : SettingsImportExportEffect

    data object OpenLogs : SettingsImportExportEffect
}

class SettingsImportExportViewModel(
    connectionState: StateFlow<SyncthingConnectionState>,
    private val readAppThemeNightMode: () -> Int,
    private val runExport: suspend () -> Boolean,
    private val runImport: suspend () -> ImportConfigResult,
) : ViewModel() {

    private val _isTransferInProgress = MutableStateFlow(false)

    val canRunBackup: StateFlow<Boolean> =
        combine(connectionState, _isTransferInProgress) { state, transferInProgress ->
            !transferInProgress && state !is SyncthingConnectionState.Transitioning
        }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = connectionState.value !is SyncthingConnectionState.Transitioning,
            )

    private val _effects = Channel<SettingsImportExportEffect>(Channel.BUFFERED)
    val effects: Flow<SettingsImportExportEffect> = _effects.receiveAsFlow()

    fun onExportConfirmed() {
        if (!_isTransferInProgress.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                val success = runExport()
                if (success) {
                    _effects.send(
                        SettingsImportExportEffect.ShowToast(
                            R.string.config_export_successful_no_path,
                        ),
                    )
                    _effects.send(SettingsImportExportEffect.NavigateUp)
                } else {
                    _effects.send(
                        SettingsImportExportEffect.ShowToast(R.string.config_export_failed),
                    )
                    _effects.send(SettingsImportExportEffect.OpenLogs)
                }
            } finally {
                _isTransferInProgress.value = false
            }
        }
    }

    fun onImportConfirmed() {
        if (!_isTransferInProgress.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                when (runImport()) {
                    ImportConfigResult.SUCCESS -> {
                        _effects.send(
                            SettingsImportExportEffect.ShowToast(R.string.config_imported_successful),
                        )
                        _effects.send(
                            SettingsImportExportEffect.ApplyNightMode(readAppThemeNightMode()),
                        )
                        _effects.send(SettingsImportExportEffect.NavigateUp)
                    }
                    ImportConfigResult.BUSY -> {
                        _effects.send(
                            SettingsImportExportEffect.ShowToast(R.string.config_import_failed_busy),
                        )
                    }
                    ImportConfigResult.ZIP_NOT_FOUND -> {
                        _effects.send(
                            SettingsImportExportEffect.ShowToast(
                                R.string.config_import_failed_zip_not_found,
                            ),
                        )
                    }
                    ImportConfigResult.WRONG_PASSWORD_OR_ENCRYPTION -> {
                        _effects.send(
                            SettingsImportExportEffect.ShowToast(
                                R.string.config_import_failed_wrong_password,
                            ),
                        )
                    }
                    ImportConfigResult.UNSUPPORTED_SCHEMA_VERSION -> {
                        _effects.send(
                            SettingsImportExportEffect.ShowToast(
                                R.string.config_import_failed_unsupported_version,
                            ),
                        )
                    }
                    ImportConfigResult.INVALID_ARCHIVE -> {
                        _effects.send(
                            SettingsImportExportEffect.ShowToast(
                                R.string.config_import_failed_invalid_archive,
                            ),
                        )
                        _effects.send(SettingsImportExportEffect.OpenLogs)
                    }
                    ImportConfigResult.IO_ERROR -> {
                        _effects.send(
                            SettingsImportExportEffect.ShowToast(
                                R.string.config_import_failed_io_error,
                            ),
                        )
                        _effects.send(SettingsImportExportEffect.OpenLogs)
                    }
                }
            } finally {
                _isTransferInProgress.value = false
            }
        }
    }

    companion object {
        fun factory(
            processController: SyncthingProcessController,
            connectionState: StateFlow<SyncthingConnectionState>,
            sharedPreferences: SharedPreferences,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                SettingsImportExportViewModel(
                    connectionState = connectionState,
                    readAppThemeNightMode = {
                        // Old backups could save PREF_APP_THEME as Int, Long, or String.
                        sharedPreferences.all[Constants.PREF_APP_THEME]
                            ?.toString()
                            ?.toIntOrNull()
                            ?: AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                    },
                    runExport = processController::exportConfig,
                    runImport = processController::importConfig,
                )
            }
        }
    }
}
