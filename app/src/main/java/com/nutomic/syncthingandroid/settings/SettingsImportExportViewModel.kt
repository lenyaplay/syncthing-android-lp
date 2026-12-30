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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

sealed interface SettingsImportExportEffect {
    data class ShowToast(@param:StringRes val messageRes: Int) : SettingsImportExportEffect

    data class ApplyNightMode(val nightMode: Int) : SettingsImportExportEffect

    data object NavigateUp : SettingsImportExportEffect

    data object OpenLogs : SettingsImportExportEffect
}

class SettingsImportExportViewModel(
    connectionState: StateFlow<SyncthingConnectionState>,
    private val readAppThemeNightMode: () -> Int,
) : ViewModel() {

    private val _isTransferInProgress = MutableStateFlow(false)

    val isBusy: StateFlow<Boolean> =
        combine(connectionState, _isTransferInProgress) { state, transferInProgress ->
            transferInProgress || state is SyncthingConnectionState.Transitioning
        }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = connectionState.value is SyncthingConnectionState.Transitioning,
            )

    private val _effects = Channel<SettingsImportExportEffect>(Channel.BUFFERED)
    val effects: Flow<SettingsImportExportEffect> = _effects.receiveAsFlow()

    fun onExportConfirmed(runExport: ((Boolean) -> Unit) -> Unit) {
        if (!_isTransferInProgress.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                val success = suspendCancellableCoroutine { cont ->
                    runExport { result ->
                        if (cont.isActive) cont.resume(result)
                    }
                }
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

    fun onImportConfirmed(runImport: ((Boolean) -> Unit) -> Unit) {
        if (!_isTransferInProgress.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                val success = suspendCancellableCoroutine { cont ->
                    runImport { result ->
                        if (cont.isActive) cont.resume(result)
                    }
                }
                if (success) {
                    _effects.send(
                        SettingsImportExportEffect.ShowToast(R.string.config_imported_successful),
                    )
                    _effects.send(
                        SettingsImportExportEffect.ApplyNightMode(readAppThemeNightMode()),
                    )
                    _effects.send(SettingsImportExportEffect.NavigateUp)
                } else {
                    _effects.send(
                        SettingsImportExportEffect.ShowToast(R.string.config_import_failed_no_path),
                    )
                    _effects.send(SettingsImportExportEffect.OpenLogs)
                }
            } finally {
                _isTransferInProgress.value = false
            }
        }
    }

    companion object {
        fun factory(
            connectionState: StateFlow<SyncthingConnectionState>,
            sharedPreferences: SharedPreferences,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                SettingsImportExportViewModel(
                    connectionState = connectionState,
                    readAppThemeNightMode = {
                        // Old backups could save PREF_APP_THEME as Int or String.
                        when (val raw: Any? = sharedPreferences.all[Constants.PREF_APP_THEME]) {
                            is Int -> raw
                            is String -> raw.toIntOrNull()
                            else -> null
                        } ?: AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                    },
                )
            }
        }
    }
}
