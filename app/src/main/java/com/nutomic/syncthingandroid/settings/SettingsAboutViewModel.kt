package com.nutomic.syncthingandroid.settings

import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.nutomic.syncthingandroid.http.retrofit.SyncthingConnectionState
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingSystemApi
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.util.Util
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.cancellation.CancellationException

sealed interface AboutUiState {
    data object Loading : AboutUiState

    data class Content(
        val appVersion: String? = null,
        val syncthingVersion: String? = null,
        val dbSizeBytes: Long? = null,
        val fileLimit: String? = null,
    ) : AboutUiState
}

private data class LocalAboutInfo(
    val dbSizeBytes: Long?,
    val fileLimit: String?,
    val cachedVersion: String?,
)

class SettingsAboutViewModel(
    appVersion: String?,
    connectionState: StateFlow<SyncthingConnectionState>,
    cachedBinaryVersion: () -> String?,
    calculateDbSize: suspend () -> Long?,
    getOpenFileLimit: suspend () -> String?,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private val localInfoFlow: Flow<LocalAboutInfo?> =
        flow<LocalAboutInfo?> {
                val info =
                    withContext(ioDispatcher) {
                        LocalAboutInfo(
                            dbSizeBytes = calculateDbSize(),
                            fileLimit = getOpenFileLimit(),
                            cachedVersion = cachedBinaryVersion()?.takeIf { it.isNotBlank() },
                        )
                    }
                emit(info)
            }
            .onStart { emit(null) }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val liveVersionFlow: Flow<String?> =
        connectionState
            .filterIsInstance<SyncthingConnectionState.Online>()
            .mapLatest { fetchVersion(it.systemApi) }
            .onStart { emit(null) }

    val uiState: StateFlow<AboutUiState> =
        combine(
                localInfoFlow,
                liveVersionFlow,
            ) { localInfo, liveVersion ->
                if (localInfo == null) {
                    AboutUiState.Loading
                } else {
                    AboutUiState.Content(
                        appVersion = appVersion,
                        syncthingVersion = liveVersion ?: localInfo.cachedVersion,
                        dbSizeBytes = localInfo.dbSizeBytes,
                        fileLimit = localInfo.fileLimit,
                    )
                }
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.Lazily,
                initialValue = AboutUiState.Loading,
            )

    private suspend fun fetchVersion(api: SyncthingSystemApi): String? =
        try {
            api.getVersion().version.takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to fetch Syncthing version", e)
            null
        }

    companion object {
        private const val TAG = "SettingsAboutViewModel"

        private fun readOpenFileLimit(): String? {
            val shellCommand =
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    "/system/bin/ulimit -n"
                } else {
                    "ulimit -n"
                }
            return Util.runShellCommandGetOutput(shellCommand)?.trim()?.takeIf { it.isNotEmpty() }
        }

        fun factory(
            connectionState: StateFlow<SyncthingConnectionState>,
            prefs: SharedPreferences,
            dbDir: File,
            appVersion: String?,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                SettingsAboutViewModel(
                    appVersion = appVersion,
                    connectionState = connectionState,
                    cachedBinaryVersion = {
                        prefs.getString(Constants.PREF_LAST_BINARY_VERSION, null)
                    },
                    calculateDbSize = {
                        if (!dbDir.exists()) {
                            null
                        } else {
                            dbDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                        }
                    },
                    getOpenFileLimit = ::readOpenFileLimit,
                )
            }
        }
    }
}
