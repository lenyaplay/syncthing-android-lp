package com.nutomic.syncthingandroid.settings

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.http.retrofit.SyncthingConnectionState
import com.nutomic.syncthingandroid.service.HttpsCertOutcome
import com.nutomic.syncthingandroid.service.HttpsCertReplaceResult
import com.nutomic.syncthingandroid.service.HttpsCertificateManager
import com.nutomic.syncthingandroid.util.CertificateValidator
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class CustomCertApplyFailure(
    val outcome: HttpsCertReplaceResult,
    val detail: String?,
)

data class SettingsCustomCertificateUiState(
    val currentInfo: CertificateValidator.CertInfo? = null,
    val certName: String? = null,
    val keyName: String? = null,
    val validation: CertificateValidator.ValidationResult? = null,
    val applying: Boolean = false,
    val applyFailure: CustomCertApplyFailure? = null,
    val isTransitioning: Boolean = false,
) {
    val canApply: Boolean
        get() = validation?.canApply == true && !applying && !isTransitioning

    val canReset: Boolean
        get() = !applying && !isTransitioning
}

sealed interface SettingsCustomCertificateEffect {
    data class ShowToast(@param:StringRes val messageRes: Int) : SettingsCustomCertificateEffect
    data object NavigateUp : SettingsCustomCertificateEffect
}

class SettingsCustomCertificateViewModel(
    private val httpsCertificateManager: HttpsCertificateManager,
    connectionState: StateFlow<SyncthingConnectionState>,
    private val certFile: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private val currentInfo = MutableStateFlow<CertificateValidator.CertInfo?>(null)
    private val certBytes = MutableStateFlow<ByteArray?>(null)
    private val keyBytes = MutableStateFlow<ByteArray?>(null)
    private val certName = MutableStateFlow<String?>(null)
    private val keyName = MutableStateFlow<String?>(null)
    private val validation = MutableStateFlow<CertificateValidator.ValidationResult?>(null)
    private val applying = MutableStateFlow(false)
    private val applyFailure = MutableStateFlow<CustomCertApplyFailure?>(null)

    private val _effects = Channel<SettingsCustomCertificateEffect>(Channel.BUFFERED)
    val effects: Flow<SettingsCustomCertificateEffect> = _effects.receiveAsFlow()

    val uiState: StateFlow<SettingsCustomCertificateUiState> =
        combine(
            combine(currentInfo, certName, keyName, validation) { info, cName, kName, valResult ->
                SettingsCustomCertificateUiState(
                    currentInfo = info,
                    certName = cName,
                    keyName = kName,
                    validation = valResult,
                )
            },
            applying,
            applyFailure,
            connectionState,
        ) { base, isApplying, failure, state ->
            base.copy(
                applying = isApplying,
                applyFailure = failure,
                isTransitioning = state is SyncthingConnectionState.Transitioning,
            )
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = SettingsCustomCertificateUiState(
                isTransitioning = connectionState.value is SyncthingConnectionState.Transitioning,
            ),
        )

    init {
        refreshCurrentCertificateInfo()
    }

    fun refreshCurrentCertificateInfo() {
        viewModelScope.launch {
            currentInfo.value = withContext(ioDispatcher) {
                try {
                    if (certFile.exists()) CertificateValidator.describe(certFile.readBytes()) else null
                } catch (_: Exception) {
                    null
                }
            }
        }
    }

    fun onCertSelected(name: String, bytes: ByteArray) {
        certName.value = name
        certBytes.value = bytes
        applyFailure.value = null
        revalidate()
    }

    fun onKeySelected(name: String, bytes: ByteArray) {
        keyName.value = name
        keyBytes.value = bytes
        applyFailure.value = null
        revalidate()
    }

    private fun revalidate() {
        val c = certBytes.value
        val k = keyBytes.value
        if (c == null || k == null) {
            validation.value = null
            return
        }
        viewModelScope.launch {
            val result = withContext(ioDispatcher) { CertificateValidator.validate(c, k) }
            // Only publish if the picked pair did not change while validating.
            if (certBytes.value === c && keyBytes.value === k) {
                validation.value = result
            }
        }
    }

    fun onApplyClicked() {
        val result = validation.value ?: return
        if (!result.canApply) return
        if (!applying.compareAndSet(expect = false, update = true)) return
        applyFailure.value = null
        viewModelScope.launch {
            try {
                val outcome = httpsCertificateManager.replaceHttpsCertificate(
                    certPem = result.certPem,
                    keyPem = result.keyPem,
                )
                handleApplyOutcome(outcome)
            } finally {
                applying.value = false
            }
        }
    }

    fun onResetConfirmed() {
        if (!applying.compareAndSet(expect = false, update = true)) return
        applyFailure.value = null
        viewModelScope.launch {
            try {
                val outcome = httpsCertificateManager.resetHttpsCertificate()
                if (isSuccess(outcome.result)) {
                    _effects.send(
                        SettingsCustomCertificateEffect.ShowToast(R.string.custom_cert_reset_done),
                    )
                    _effects.send(SettingsCustomCertificateEffect.NavigateUp)
                } else {
                    applyFailure.value = CustomCertApplyFailure(outcome.result, outcome.errorDetail)
                }
            } finally {
                applying.value = false
            }
        }
    }

    private suspend fun handleApplyOutcome(outcome: HttpsCertOutcome) {
        when (outcome.result) {
            HttpsCertReplaceResult.SUCCESS -> {
                _effects.send(
                    SettingsCustomCertificateEffect.ShowToast(R.string.custom_cert_applied),
                )
                _effects.send(SettingsCustomCertificateEffect.NavigateUp)
            }

            HttpsCertReplaceResult.SUCCESS_PENDING_START -> {
                _effects.send(
                    SettingsCustomCertificateEffect.ShowToast(R.string.custom_cert_applied_pending),
                )
                _effects.send(SettingsCustomCertificateEffect.NavigateUp)
            }

            else -> {
                applyFailure.value = CustomCertApplyFailure(outcome.result, outcome.errorDetail)
            }
        }
    }

    private fun isSuccess(result: HttpsCertReplaceResult): Boolean =
        result == HttpsCertReplaceResult.SUCCESS ||
            result == HttpsCertReplaceResult.SUCCESS_PENDING_START

    companion object {
        fun factory(
            httpsCertificateManager: HttpsCertificateManager,
            connectionState: StateFlow<SyncthingConnectionState>,
            certFile: File,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                SettingsCustomCertificateViewModel(
                    httpsCertificateManager = httpsCertificateManager,
                    connectionState = connectionState,
                    certFile = certFile,
                )
            }
        }
    }
}
