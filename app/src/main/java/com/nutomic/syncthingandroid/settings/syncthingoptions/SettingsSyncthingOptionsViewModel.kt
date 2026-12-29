package com.nutomic.syncthingandroid.settings.syncthingoptions

import android.content.Intent
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.google.common.base.Splitter
import com.nutomic.syncthingandroid.http.retrofit.OptionsRepository
import com.nutomic.syncthingandroid.http.retrofit.data.dto.OptionsConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchOptionsConfigDto
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.service.RestApi
import com.nutomic.syncthingandroid.service.SyncthingService
import com.nutomic.syncthingandroid.settings.BIND_ALL
import com.nutomic.syncthingandroid.settings.BIND_LOCALHOST
import com.nutomic.syncthingandroid.settings.Keys
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import me.zhanghai.compose.preference.MapPreferences
import me.zhanghai.compose.preference.Preferences
import org.mindrot.jbcrypt.BCrypt
import retrofit2.HttpException

private const val TAG = "SettingsSyncthingOptionsVM"
private val LIST_SPLITTER = Splitter.on(",").trimResults().omitEmptyStrings()

sealed interface SettingsSyncthingOptionsEffect {
    data class ShowError(val message: String? = null) : SettingsSyncthingOptionsEffect
}

@OptIn(FlowPreview::class)
class SettingsSyncthingOptionsViewModel(
    private val restartService: (RestApi) -> Unit,
    private val optionsRepository: OptionsRepository,
) : ViewModel() {
    val apiPrefFlow: MutableStateFlow<Preferences> = MutableStateFlow(MapPreferences())
    val options: StateFlow<OptionsConfigDto?> = optionsRepository.options
    private var currentRestApi: RestApi? = null
    private var lastSyncedPrefs: Preferences = MapPreferences()
    private val _effects = Channel<SettingsSyncthingOptionsEffect>(Channel.BUFFERED)
    val effects: Flow<SettingsSyncthingOptionsEffect> = _effects.receiveAsFlow()

    init {
        viewModelScope.launch {
            optionsRepository.reloadOptions()
        }
        viewModelScope.launch {
            apiPrefFlow.debounce(0.5.seconds).collect { prefs ->
                if (prefs == lastSyncedPrefs) return@collect
                val api = currentRestApi ?: return@collect
                lastSyncedPrefs = prefs

                val localDiscoveryBefore = api.options?.localAnnounceEnabled
                api.preferences = prefs
                val localDiscoveryAfter = prefs.asMap()[Keys.LOCAL_DISCOVERY] as Boolean?
                if (
                    localDiscoveryBefore != null &&
                        localDiscoveryAfter != null &&
                        localDiscoveryBefore != localDiscoveryAfter
                ) {
                    restartService(api)
                }
            }
        }
    }

    fun onListenAddressesChanged(listenAddressesText: String) {
        val listenAddresses =
            LIST_SPLITTER.splitToList(listenAddressesText).ifEmpty { listOf("default") }
        patchOptions(PatchOptionsConfigDto(listenAddresses = listenAddresses))
    }

    private fun patchOptions(patch: PatchOptionsConfigDto) {
        viewModelScope.launch {
            optionsRepository.patchOptions(patch).onFailure { error ->
                Log.w(TAG, "Failed to update Syncthing options", error)
                val errorBody = (error as? HttpException)?.response()?.errorBody()
                val details =
                    try {
                        errorBody?.string()?.trim()?.takeIf { it.isNotEmpty() }
                    } catch (_: Exception) {
                        null
                    }
                _effects.send(SettingsSyncthingOptionsEffect.ShowError(details))
            }
        }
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
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app =
                    checkNotNull(this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY])
                SettingsSyncthingOptionsViewModel(
                    optionsRepository = optionsRepository,
                    restartService = { api ->
                        api.sendConfig {
                            val intent = Intent(app, SyncthingService::class.java)
                            intent.action = SyncthingService.ACTION_RESTART
                            app.startService(intent)
                        }
                    },
                )
            }
        }
    }
}

private var RestApi.preferences: Preferences
    get() {
        if (!this.isConfigLoaded) return MapPreferences()

        val values = mutableMapOf<String, Any>()
        values[Keys.DEVICE_NAME] = this.localDevice.name
        values[Keys.API_KEY] = this.apiKey
        values[Keys.USAGE_REPORTING] = this.isUsageReportingAccepted

        this.options?.let { options ->
            values[Keys.INCOMING_RATE_LIMIT] = options.maxRecvKbps
            values[Keys.OUTGOING_RATE_LIMIT] = options.maxSendKbps
            values[Keys.NAT_TRAVERSAL] = options.natEnabled
            values[Keys.LOCAL_DISCOVERY] = options.localAnnounceEnabled
            values[Keys.GLOBAL_DISCOVERY] = options.globalAnnounceEnabled
            values[Keys.RELAYING] = options.relaysEnabled
            values[Keys.GLOBAL_SERVERS] = options.globalAnnounceServers.joinToString()
            values[Keys.CRASH_REPORTING] = options.crashReportingEnabled
        }

        this.gui?.let { gui ->
            values[Keys.WEB_GUI_PORT] =
                gui.bindPort.toIntOrNull() ?: Constants.DEFAULT_WEBGUI_TCP_PORT
            values[Keys.WEB_GUI_REMOTE_ACCESS] = gui.bindAddress != BIND_LOCALHOST
            values[Keys.WEB_GUI_USERNAME] = gui.user
            // use password saved in shared preference only
            // values[Keys.WEB_GUI_PASSWORD] = gui.password
        }

        return MapPreferences(values)
    }
    set(value) {
        val splitter = Splitter.on(",").trimResults().omitEmptyStrings()
        val valueMap = value.asMap()

        // update calls that change internal state of RestApi
        valueMap[Keys.USAGE_REPORTING]?.let { this.setUsageReporting(it as Boolean) }

        // assignments to options and gui
        val options = this.options
        val gui = this.gui
        for ((key, mapValue) in valueMap) {
            when (key) {
                Keys.INCOMING_RATE_LIMIT -> {
                    options.maxRecvKbps = mapValue as Int
                }
                Keys.OUTGOING_RATE_LIMIT -> {
                    options.maxSendKbps = mapValue as Int
                }
                Keys.NAT_TRAVERSAL -> {
                    options.natEnabled = mapValue as Boolean
                }
                Keys.LOCAL_DISCOVERY -> {
                    options.localAnnounceEnabled = mapValue as Boolean
                }
                Keys.GLOBAL_DISCOVERY -> {
                    options.globalAnnounceEnabled = mapValue as Boolean
                }
                Keys.RELAYING -> {
                    options.relaysEnabled = mapValue as Boolean
                }
                Keys.GLOBAL_SERVERS -> {
                    val servers = splitter.splitToList(mapValue as String)
                    options.globalAnnounceServers = servers.toTypedArray()
                }
                Keys.CRASH_REPORTING -> {
                    options.crashReportingEnabled = mapValue as Boolean
                }
                Keys.WEB_GUI_REMOTE_ACCESS -> {
                    val address = if (mapValue as Boolean) BIND_ALL else BIND_LOCALHOST
                    val port =
                        (valueMap[Keys.WEB_GUI_PORT] as Int?) ?: Constants.DEFAULT_WEBGUI_TCP_PORT
                    gui.address = "$address:$port"
                }
                Keys.WEB_GUI_PORT -> {
                    /* Ignore here, handled in WEB_GUI_REMOTE_ACCESS */
                }
                Keys.WEB_GUI_USERNAME -> {
                    gui.user = mapValue as String
                }
                Keys.WEB_GUI_PASSWORD -> {
                    val hashed = BCrypt.hashpw(mapValue as String, BCrypt.gensalt(4))
                    gui.password = hashed
                }
            }
        }
        // does not call sendConfig
        this.editSettings(gui, options)

        val localDevice = this.localDevice
        val deviceName = valueMap[Keys.DEVICE_NAME] as String? ?: localDevice.name
        localDevice.name = deviceName
        // this calls the sendConfig method
        this.updateDevice(localDevice)
    }
