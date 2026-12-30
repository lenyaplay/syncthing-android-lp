package com.nutomic.syncthingandroid.main

import android.util.Log
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.util.Consumer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.http.retrofit.OptionsRepository
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder
import com.nutomic.syncthingandroid.http.retrofit.SyncthingConnectionState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

sealed interface MainUiEffect {
    data class ShowToast(
        @StringRes val resId: Int,
        val length: Int = Toast.LENGTH_LONG,
    ) : MainUiEffect
}

data class MainUiState(
    val usageReportingDialogReport: String? = null,
)

/**
 * Partial ViewModel for [com.nutomic.syncthingandroid.activities.MainActivity].
 * Currently manages only the Usage Reporting prompt flow.
 */
class MainViewModel(
    private val optionsRepository: OptionsRepository,
    private val clientHolder: SyncthingClientHolder,
    private val firstInstallTimeMs: Long,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val dialogDelayMs: Long = USAGE_REPORTING_DIALOG_DELAY_MS,
    private val debugForceDialog: Boolean = false,
) : ViewModel() {

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private val _effects = Channel<MainUiEffect>(Channel.BUFFERED)
    val effects: Flow<MainUiEffect> = _effects.receiveAsFlow()

    private var lastOnlineState: SyncthingConnectionState.Online? = null
    private var activeFetchJob: Job? = null
    private var activeFetchState: SyncthingConnectionState.Online? = null
    private var isSavingDecision = false
    private var usageReportingPromptSuppressed = false
    private var fetchFailedForCurrentOnlineSession = false

    init {
        viewModelScope.launch {
            combine(
                clientHolder.connectionState,
                optionsRepository.options,
                optionsRepository.urVersionMax,
                optionsRepository.syncedConnectionState,
            ) { connectionState, options, urVersionMax, syncedConnectionState ->
                PromptSnapshot(connectionState, options, urVersionMax, syncedConnectionState)
            }.collect { (connectionState, options, urVersionMax, syncedConnectionState) ->
                if (connectionState !is SyncthingConnectionState.Online) {
                    resetSession(newOnlineState = null)
                    _uiState.update {
                        if (it.usageReportingDialogReport != null) {
                            it.copy(usageReportingDialogReport = null)
                        } else {
                            it
                        }
                    }
                    return@collect
                }

                if (connectionState !== lastOnlineState) {
                    resetSession(newOnlineState = connectionState)
                    _uiState.update {
                        if (it.usageReportingDialogReport != null) {
                            it.copy(usageReportingDialogReport = null)
                        } else {
                            it
                        }
                    }
                }

                // Wait until options loaded for this exact Online session.
                if (options == null || syncedConnectionState !== connectionState) {
                    activeFetchJob?.cancel()
                    activeFetchJob = null
                    activeFetchState = null
                    if (_uiState.value.usageReportingDialogReport != null) {
                        _uiState.update { it.copy(usageReportingDialogReport = null) }
                    }
                    return@collect
                }

                val isDecided = options.isUsageReportingDecided(urVersionMax)
                if (!debugForceDialog && isDecided) {
                    if (_uiState.value.usageReportingDialogReport != null) {
                        _uiState.update { it.copy(usageReportingDialogReport = null) }
                    }
                    return@collect
                }

                if (_uiState.value.usageReportingDialogReport != null) return@collect
                if (activeFetchJob?.isActive == true || isSavingDecision) return@collect
                if (usageReportingPromptSuppressed || fetchFailedForCurrentOnlineSession) {
                    return@collect
                }

                val delayPassed = nowMs() > firstInstallTimeMs + dialogDelayMs
                val shouldPrompt = debugForceDialog || delayPassed
                if (!shouldPrompt) return@collect

                fetchUsageReport(connectionState)
            }
        }
    }

    private fun resetSession(newOnlineState: SyncthingConnectionState.Online?) {
        activeFetchJob?.cancel()
        activeFetchJob = null
        activeFetchState = null
        lastOnlineState = newOnlineState
        fetchFailedForCurrentOnlineSession = false
    }

    private fun fetchUsageReport(onlineAtStart: SyncthingConnectionState.Online) {
        activeFetchJob?.cancel()
        activeFetchState = onlineAtStart
        activeFetchJob =
            viewModelScope.launch {
                val result = optionsRepository.getUsageReport()
                if (
                    clientHolder.connectionState.value !== onlineAtStart ||
                        activeFetchState !== onlineAtStart
                ) {
                    return@launch
                }
                activeFetchJob = null
                activeFetchState = null
                result
                    .onSuccess { report ->
                        val latestOptions = optionsRepository.options.value
                        val latestUrVersionMax = optionsRepository.urVersionMax.value
                        val latestSynced = optionsRepository.syncedConnectionState.value
                        val stillNeedsPrompt =
                            debugForceDialog ||
                                (latestOptions != null &&
                                    latestSynced === onlineAtStart &&
                                    !latestOptions.isUsageReportingDecided(latestUrVersionMax))
                        if (
                            !usageReportingPromptSuppressed &&
                                !isSavingDecision &&
                                stillNeedsPrompt
                        ) {
                            _uiState.update { it.copy(usageReportingDialogReport = report) }
                        }
                    }
                    .onFailure { error ->
                        fetchFailedForCurrentOnlineSession = true
                        Log.w(TAG, "Failed to fetch usage report", error)
                    }
            }
    }

    fun onUsageReportingDecision(accepted: Boolean) {
        if (isSavingDecision) return
        isSavingDecision = true
        usageReportingPromptSuppressed = true
        _uiState.update { it.copy(usageReportingDialogReport = null) }
        viewModelScope.launch {
            try {
                val result = optionsRepository.setUsageReporting(accepted)
                result.onFailure { error ->
                    Log.w(TAG, "Failed to save usage reporting decision", error)
                    _effects.trySend(MainUiEffect.ShowToast(R.string.usage_reporting_save_failed))
                }
            } finally {
                isSavingDecision = false
            }
        }
    }

    fun onUsageReportingDialogDismissed() {
        usageReportingPromptSuppressed = true
        _uiState.update { it.copy(usageReportingDialogReport = null) }
    }

    fun observeUiState(
        owner: LifecycleOwner,
        onState: Consumer<MainUiState>,
    ) {
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                withContext(Dispatchers.Main.immediate) {
                    uiState.collect { state ->
                        onState.accept(state)
                    }
                }
            }
        }
    }

    fun observeEffects(
        owner: LifecycleOwner,
        onEffect: Consumer<MainUiEffect>,
    ) {
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                withContext(Dispatchers.Main.immediate) {
                    effects.collect { effect ->
                        onEffect.accept(effect)
                    }
                }
            }
        }
    }

    private data class PromptSnapshot(
        val connectionState: SyncthingConnectionState,
        val options: com.nutomic.syncthingandroid.http.retrofit.data.dto.OptionsConfigDto?,
        val urVersionMax: Int?,
        val syncedConnectionState: SyncthingConnectionState?,
    )

    companion object {
        private const val TAG = "MainViewModel"
        val USAGE_REPORTING_DIALOG_DELAY_MS: Long = TimeUnit.DAYS.toMillis(3)

        @JvmStatic
        fun factory(
            optionsRepository: OptionsRepository,
            clientHolder: SyncthingClientHolder,
            firstInstallTimeMs: Long,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                MainViewModel(
                    optionsRepository = optionsRepository,
                    clientHolder = clientHolder,
                    firstInstallTimeMs = firstInstallTimeMs,
                )
            }
        }
    }
}
