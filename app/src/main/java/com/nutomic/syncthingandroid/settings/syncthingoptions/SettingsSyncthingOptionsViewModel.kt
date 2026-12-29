package com.nutomic.syncthingandroid.settings.syncthingoptions

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.google.common.base.Splitter
import com.nutomic.syncthingandroid.http.retrofit.GuiRepository
import com.nutomic.syncthingandroid.http.retrofit.OptionsRepository
import com.nutomic.syncthingandroid.http.retrofit.data.dto.GuiConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.OptionsConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchGuiConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchOptionsConfigDto
import com.nutomic.syncthingandroid.service.RestApi
import com.nutomic.syncthingandroid.settings.Keys
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.compose.preference.MapPreferences
import me.zhanghai.compose.preference.Preferences
import retrofit2.HttpException

private const val TAG = "SettingsSyncthingOptionsVM"
private val LIST_SPLITTER = Splitter.on(",").trimResults().omitEmptyStrings()

sealed interface SettingsSyncthingOptionsEffect {
    data class ShowError(val message: String? = null) : SettingsSyncthingOptionsEffect

    data class ShowInvalidInteger(val min: Int, val max: Int) : SettingsSyncthingOptionsEffect

    data class ShowInvalidPort(val min: Int, val max: Int) : SettingsSyncthingOptionsEffect
}

@OptIn(FlowPreview::class)
class SettingsSyncthingOptionsViewModel(
    private val optionsRepository: OptionsRepository,
    private val guiRepository: GuiRepository,
) : ViewModel() {
    val apiPrefFlow: MutableStateFlow<Preferences> = MutableStateFlow(MapPreferences())
    val options: StateFlow<OptionsConfigDto?> = optionsRepository.options
    val gui: StateFlow<GuiConfigDto?> = guiRepository.gui
    val webGuiPassword: StateFlow<String> = guiRepository.webGuiPassword
    val urVersionMax: StateFlow<Int?> = optionsRepository.urVersionMax
    private var currentRestApi: RestApi? = null
    private var lastSyncedPrefs: Preferences = MapPreferences()
    private val _effects = Channel<SettingsSyncthingOptionsEffect>(Channel.BUFFERED)
    val effects: Flow<SettingsSyncthingOptionsEffect> = _effects.receiveAsFlow()

    init {
        viewModelScope.launch {
            optionsRepository.reloadOptions()
        }
        viewModelScope.launch {
            guiRepository.reloadGui()
        }
        viewModelScope.launch {
            apiPrefFlow.debounce(0.5.seconds).collect { prefs ->
                if (prefs == lastSyncedPrefs) return@collect
                val api = currentRestApi ?: return@collect
                lastSyncedPrefs = prefs
                api.preferences = prefs
            }
        }
    }

    fun onListenAddressesChanged(listenAddressesText: String) {
        val listenAddresses =
            LIST_SPLITTER.splitToList(listenAddressesText).ifEmpty { listOf("default") }
        if (listenAddresses == options.value?.listenAddresses) return
        patchOptions(PatchOptionsConfigDto(listenAddresses = listenAddresses))
    }

    fun onIncomingRateLimitChanged(maxRecvKbps: Int) {
        if (maxRecvKbps == options.value?.maxRecvKbps) return
        patchOptions(PatchOptionsConfigDto(maxRecvKbps = maxRecvKbps))
    }

    fun onOutgoingRateLimitChanged(maxSendKbps: Int) {
        if (maxSendKbps == options.value?.maxSendKbps) return
        patchOptions(PatchOptionsConfigDto(maxSendKbps = maxSendKbps))
    }

    fun onNatTraversalChanged(enabled: Boolean) {
        if (enabled == options.value?.natEnabled) return
        patchOptions(PatchOptionsConfigDto(natEnabled = enabled))
    }

    fun onLocalDiscoveryChanged(enabled: Boolean) {
        if (enabled == options.value?.localAnnounceEnabled) return
        patchOptions(PatchOptionsConfigDto(localAnnounceEnabled = enabled))
    }

    fun onGlobalDiscoveryChanged(enabled: Boolean) {
        if (enabled == options.value?.globalAnnounceEnabled) return
        patchOptions(PatchOptionsConfigDto(globalAnnounceEnabled = enabled))
    }

    fun onRelayingChanged(enabled: Boolean) {
        if (enabled == options.value?.relaysEnabled) return
        patchOptions(PatchOptionsConfigDto(relaysEnabled = enabled))
    }

    fun onGlobalAnnounceServersChanged(serversText: String) {
        val servers = LIST_SPLITTER.splitToList(serversText).ifEmpty { listOf("default") }
        if (servers == options.value?.globalAnnounceServers) return
        patchOptions(PatchOptionsConfigDto(globalAnnounceServers = servers))
    }

    fun onWebGuiPortChanged(port: Int) {
        runPatch { guiRepository.setPort(port) }
    }

    fun onWebGuiRemoteAccessChanged(enabled: Boolean) {
        runPatch { guiRepository.setRemoteAccess(enabled) }
    }

    fun onWebGuiUsernameChanged(username: String) {
        if (username == gui.value?.user) return
        runPatch { guiRepository.patchGui(PatchGuiConfigDto(user = username)) }
    }

    fun onWebGuiPasswordChanged(password: String) {
        runPatch { guiRepository.setPassword(password) }
    }

    fun onCrashReportingChanged(enabled: Boolean) {
        if (enabled == options.value?.crashReportingEnabled) return
        patchOptions(PatchOptionsConfigDto(crashReportingEnabled = enabled))
    }

    fun onUsageReportingChanged(accepted: Boolean) {
        runPatch { optionsRepository.setUsageReporting(accepted) }
    }

    private fun patchOptions(patch: PatchOptionsConfigDto) {
        runPatch { optionsRepository.patchOptions(patch) }
    }

    private fun runPatch(action: suspend () -> Result<Unit>) {
        viewModelScope.launch {
            action().onFailure { error ->
                handlePatchError(error as? Exception ?: throw error)
            }
        }
    }

    fun parseRateLimit(text: String): Int? {
        val parsed = text.trim().toIntOrNull()
        if (parsed == null || parsed < 0) {
            _effects.trySend(SettingsSyncthingOptionsEffect.ShowInvalidInteger(0, Int.MAX_VALUE))
            return null
        }
        return parsed
    }

    fun parseWebGuiPort(text: String): Int? {
        val parsed = text.trim().toIntOrNull()
        if (parsed == null || parsed !in 1024..65535) {
            _effects.trySend(SettingsSyncthingOptionsEffect.ShowInvalidPort(1024, 65535))
            return null
        }
        return parsed
    }

    private suspend fun handlePatchError(error: Exception) {
        Log.w(TAG, "Failed to update Syncthing config", error)
        val details =
            withContext(Dispatchers.IO) {
                val errorBody = (error as? HttpException)?.response()?.errorBody()
                try {
                    errorBody?.string()?.trim()?.takeIf { it.isNotEmpty() }
                } catch (_: Exception) {
                    null
                }
            }
        _effects.send(SettingsSyncthingOptionsEffect.ShowError(details))
    }

    fun onRestApiChanged(api: RestApi?) {
        if (api === currentRestApi) return
        currentRestApi = api
        if (api != null) {
            val loaded = api.preferences
            lastSyncedPrefs = loaded
            apiPrefFlow.value = loaded
        }
    }

    companion object {
        fun factory(
            optionsRepository: OptionsRepository,
            guiRepository: GuiRepository,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                SettingsSyncthingOptionsViewModel(
                    optionsRepository = optionsRepository,
                    guiRepository = guiRepository,
                )
            }
        }
    }
}

private var RestApi.preferences: Preferences
    get() {
        if (!this.isConfigLoaded) return MapPreferences()
        return MapPreferences(mapOf(Keys.DEVICE_NAME to this.localDevice.name))
    }
    set(value) {
        val localDevice = this.localDevice
        val deviceName = value.asMap()[Keys.DEVICE_NAME] as String? ?: localDevice.name
        localDevice.name = deviceName
        this.updateDevice(localDevice)
    }
