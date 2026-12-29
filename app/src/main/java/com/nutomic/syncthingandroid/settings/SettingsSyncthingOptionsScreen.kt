package com.nutomic.syncthingandroid.settings

import android.content.ClipData
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.isSensitiveData
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.EntryProviderScope
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.http.retrofit.data.dto.GuiConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.OptionsConfigDto
import com.nutomic.syncthingandroid.model.Folder
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.service.SyncthingService
import com.nutomic.syncthingandroid.settings.syncthingoptions.SettingsSyncthingOptionsEffect
import com.nutomic.syncthingandroid.settings.syncthingoptions.SettingsSyncthingOptionsViewModel
import com.nutomic.syncthingandroid.util.FileUtils
import com.nutomic.syncthingandroid.util.LocalActivityScope
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.compose.preference.Preference
import me.zhanghai.compose.preference.PreferenceCategory
import me.zhanghai.compose.preference.ProvidePreferenceFlow
import me.zhanghai.compose.preference.SwitchPreference
import me.zhanghai.compose.preference.TextFieldPreference
import me.zhanghai.compose.preference.rememberPreferenceState

private const val TAG = "SettingsSyncthingOptionsScreen"

fun EntryProviderScope<SettingsRoute>.settingsSyncthingOptionsEntry(
    settingsSyncthingOptionsViewModel: () -> SettingsSyncthingOptionsViewModel,
) {
    entry<SettingsRoute.SyncthingOptions> {
        val vm = remember { settingsSyncthingOptionsViewModel() }
        SettingsSyncthingOptionsScreen(vm = vm)
    }
}

internal object Keys {
    const val DEVICE_NAME = "device_name"
}

@Composable
fun SettingsSyncthingOptionsScreen(
    vm: SettingsSyncthingOptionsViewModel,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val stService = LocalSyncthingService.current
    val stServiceTick = LocalServiceUpdateTick.current
    val scope = LocalActivityScope.current
    val navigator = LocalSettingsNavigator.current

    val isStServiceActive by
        remember(stService, stServiceTick) {
            derivedStateOf {
                stService?.currentState == SyncthingService.State.ACTIVE &&
                    stService.api?.isConfigLoaded == true
            }
        }

    val loadedOptions by vm.options.collectAsStateWithLifecycle()
    val isLoaded = loadedOptions != null
    val options = loadedOptions ?: OptionsConfigDto()

    val urVersionMax by vm.urVersionMax.collectAsStateWithLifecycle()
    val isUsageReportingAccepted = loadedOptions?.isUsageReportingAccepted(urVersionMax) == true

    val loadedGui by vm.gui.collectAsStateWithLifecycle()
    val isGuiLoaded = loadedGui != null
    val gui = loadedGui ?: GuiConfigDto()
    val webGuiPassword by vm.webGuiPassword.collectAsStateWithLifecycle()

    LaunchedEffect(stService?.api, isStServiceActive) {
        vm.onRestApiChanged(if (isStServiceActive) stService?.api else null)
    }

    val resources = LocalResources.current
    LaunchedEffect(vm) {
        vm.effects.collect { effect ->
            when (effect) {
                is SettingsSyncthingOptionsEffect.ShowError -> {
                    val text = effect.message ?: resources.getString(R.string.generic_error)
                    Toast.makeText(context, text, Toast.LENGTH_LONG).show()
                }
                is SettingsSyncthingOptionsEffect.ShowInvalidInteger -> {
                    val text =
                        resources.getString(R.string.invalid_integer_value, effect.min, effect.max)
                    Toast.makeText(context, text, Toast.LENGTH_LONG).show()
                }
                is SettingsSyncthingOptionsEffect.ShowInvalidPort -> {
                    val text =
                        resources.getString(R.string.invalid_port_number, effect.min, effect.max)
                    Toast.makeText(context, text, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    ProvidePreferenceFlow(vm.apiPrefFlow) {
        val deviceName = rememberPreferenceState(Keys.DEVICE_NAME, "")
        val apiKey = gui.apiKey

        SettingsScaffold(
            title = stringResource(R.string.category_syncthing_options),
            description = stringResource(R.string.category_syncthing_options_summary),
        ) {
            item {
                PreferenceCategory(
                    title = { Text(stringResource(R.string.category_general)) },
                )
            }
            item {
                TextFieldPreference(
                    title = { Text(stringResource(R.string.device_name)) },
                    summary = { Text(deviceName.value) },
                    state = deviceName,
                    textToValue = { it },
                    enabled = isStServiceActive,
                )
            }
            item {
                val apiKeyTitle = stringResource(R.string.syncthing_api_key)
                Preference(
                    title = { Text(apiKeyTitle) },
                    summary = { Text(apiKey) },
                    modifier =
                        Modifier.semantics(true) {
                            isSensitiveData = true
                            password()
                        },
                    onClick = {
                        val clipData = ClipData.newPlainText(apiKeyTitle, apiKey).toClipEntry()
                        scope.launch {
                            clipboard.setClipEntry(clipData)
                            // Android 13+ shows a system confirmation automatically
                            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                                Toast.makeText(
                                        context,
                                        R.string.api_key_copied_to_clipboard,
                                        Toast.LENGTH_LONG,
                                    )
                                    .show()
                            }
                        }
                    },
                    enabled = isGuiLoaded,
                )
            }
            item {
                SwitchPreference(
                    title = { Text(stringResource(R.string.usage_reporting)) },
                    value = isUsageReportingAccepted,
                    onValueChange = vm::onUsageReportingChanged,
                    enabled = isLoaded,
                )
            }

            item {
                PreferenceCategory(
                    title = { Text(stringResource(R.string.category_connections)) },
                )
            }
            item {
                TextFieldPreference(
                    title = { Text(stringResource(R.string.listen_address)) },
                    summary = { Text(options.listenAddresses.joinToString()) },
                    value = options.listenAddresses.joinToString(),
                    onValueChange = vm::onListenAddressesChanged,
                    textToValue = { it },
                    enabled = isLoaded,
                )
            }
            item {
                TextFieldPreference(
                    title = { Text(stringResource(R.string.max_recv_kbps)) },
                    summary = { Text(options.maxRecvKbps.toString()) },
                    value = options.maxRecvKbps,
                    onValueChange = vm::onIncomingRateLimitChanged,
                    textToValue = vm::parseRateLimit,
                    enabled = isLoaded,
                )
            }
            item {
                TextFieldPreference(
                    title = { Text(stringResource(R.string.max_send_kbps)) },
                    summary = { Text(options.maxSendKbps.toString()) },
                    value = options.maxSendKbps,
                    onValueChange = vm::onOutgoingRateLimitChanged,
                    textToValue = vm::parseRateLimit,
                    enabled = isLoaded,
                )
            }
            item {
                SwitchPreference(
                    title = { Text(stringResource(R.string.enable_nat_traversal)) },
                    value = options.natEnabled,
                    onValueChange = vm::onNatTraversalChanged,
                    enabled = isLoaded,
                )
            }
            item {
                SwitchPreference(
                    title = { Text(stringResource(R.string.local_announce_enabled)) },
                    value = options.localAnnounceEnabled,
                    onValueChange = vm::onLocalDiscoveryChanged,
                    enabled = isLoaded,
                )
            }
            item {
                SwitchPreference(
                    title = { Text(stringResource(R.string.global_announce_enabled)) },
                    value = options.globalAnnounceEnabled,
                    onValueChange = vm::onGlobalDiscoveryChanged,
                    enabled = isLoaded,
                )
            }
            item {
                SwitchPreference(
                    title = { Text(stringResource(R.string.enable_relaying)) },
                    value = options.relaysEnabled,
                    onValueChange = vm::onRelayingChanged,
                    enabled = isLoaded,
                )
            }
            item {
                TextFieldPreference(
                    title = { Text(stringResource(R.string.global_announce_server)) },
                    summary = { Text(options.globalAnnounceServers.joinToString()) },
                    value = options.globalAnnounceServers.joinToString(),
                    onValueChange = vm::onGlobalAnnounceServersChanged,
                    textToValue = { it },
                    enabled = isLoaded,
                )
            }

            item {
                PreferenceCategory(
                    title = { Text(stringResource(R.string.web_gui_title)) },
                )
            }
            item {
                TextFieldPreference(
                    title = { Text(stringResource(R.string.webui_tcp_port_title)) },
                    summary = { Text(gui.bindPort.toString()) },
                    value = gui.bindPort,
                    onValueChange = vm::onWebGuiPortChanged,
                    textToValue = vm::parseWebGuiPort,
                    enabled = isGuiLoaded,
                )
            }
            item {
                SwitchPreference(
                    title = { Text(stringResource(R.string.webui_remote_access_title)) },
                    summary = { Text(stringResource(R.string.webui_remote_access_summary)) },
                    value = gui.isRemoteAccess,
                    onValueChange = vm::onWebGuiRemoteAccessChanged,
                    enabled = isGuiLoaded,
                )
            }
            item {
                TextFieldPreference(
                    title = { Text(stringResource(R.string.webui_username_title)) },
                    summary = { Text(gui.user) },
                    value = gui.user,
                    onValueChange = vm::onWebGuiUsernameChanged,
                    textToValue = { it },
                    enabled = isGuiLoaded,
                )
            }
            item {
                TextFieldPreference(
                    title = { Text(stringResource(R.string.webui_password_title)) },
                    value = webGuiPassword,
                    onValueChange = vm::onWebGuiPasswordChanged,
                    textToValue = { it },
                    enabled = isGuiLoaded,
                )
            }

            item {
                PreferenceCategory(
                    title = { Text(stringResource(R.string.category_advanced)) },
                )
            }
            item {
                SwitchPreference(
                    title = { Text(stringResource(R.string.crash_reporting)) },
                    value = options.crashReportingEnabled,
                    onValueChange = vm::onCrashReportingChanged,
                    enabled = isLoaded,
                )
            }
            item {
                Preference(
                    title = { Text(stringResource(R.string.webui_custom_cert_title)) },
                    summary = { Text(stringResource(R.string.webui_custom_cert_summary)) },
                    onClick = { navigator.navigateTo(SettingsRoute.CustomCertificate) },
                    // The custom certificate only matters when the GUI is served over HTTPS.
                    enabled = stService != null && Constants.osSupportsTLS12(),
                )
            }
            item {
                ClearStVersionPreference(
                    stService = stService,
                    enabled = isStServiceActive,
                )
            }
            item {
                SupportBundlePreference(
                    stService = stService,
                    enabled = isStServiceActive,
                )
            }
            item {
                UndoIgnoredDevicesFoldersPreference(
                    stService = stService,
                    enabled = isStServiceActive,
                )
            }
        }
    }
}

@Composable
private fun ClearStVersionPreference(
    stService: SyncthingService?,
    enabled: Boolean,
) {
    val context = LocalContext.current
    val scope = LocalActivityScope.current
    var showAlert by rememberSaveable { mutableStateOf(false) }

    Preference(
        title = { Text(stringResource(R.string.clear_stversions_title)) },
        summary = { Text(stringResource(R.string.clear_stversions_summary)) },
        onClick = { showAlert = true },
        enabled = enabled,
    )
    if (showAlert) {
        AlertDialog(
            onDismissRequest = { showAlert = false },
            title = { Text(stringResource(R.string.clear_stversions_title)) },
            text = { Text(stringResource(R.string.clear_stversions_question)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        stService?.api?.let { api ->
                            scope.launch(Dispatchers.IO) {
                                val folders = api.folders
                                if (clearStVersions(folders)) {
                                    withContext(Dispatchers.Main) {
                                        Toast.makeText(
                                                context,
                                                R.string.clear_stversions_done,
                                                Toast.LENGTH_LONG,
                                            )
                                            .show()
                                    }
                                }
                                showAlert = false
                            }
                        }
                    },
                ) {
                    Text(stringResource(android.R.string.ok))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showAlert = false },
                ) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun UndoIgnoredDevicesFoldersPreference(
    stService: SyncthingService?,
    enabled: Boolean,
) {
    val context = LocalContext.current
    val scope = LocalActivityScope.current
    var showAlert by rememberSaveable { mutableStateOf(false) }

    Preference(
        title = { Text(stringResource(R.string.undo_ignored_devices_folders_title)) },
        onClick = { showAlert = true },
        enabled = enabled,
    )
    if (showAlert) {
        AlertDialog(
            onDismissRequest = { showAlert = false },
            title = { Text(stringResource(R.string.undo_ignored_devices_folders_title)) },
            text = { Text(stringResource(R.string.undo_ignored_devices_folders_question)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        stService?.api?.let { api ->
                            scope.launch(Dispatchers.IO) {
                                api.undoIgnoredDevicesAndFolders()
                                api.sendConfig()
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(
                                            context,
                                            R.string.undo_ignored_devices_folders_done,
                                            Toast.LENGTH_LONG,
                                        )
                                        .show()
                                }
                                showAlert = false
                            }
                        }
                    },
                ) {
                    Text(stringResource(android.R.string.ok))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showAlert = false },
                ) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun SupportBundlePreference(
    stService: SyncthingService?,
    enabled: Boolean,
) {
    val scope = LocalActivityScope.current
    var supportBundleState by remember { mutableStateOf(SupportBundleDownloadState.INIT) }
    var supportBundleFileName by remember { mutableStateOf("") }

    Preference(
        title = { Text(stringResource(R.string.download_support_bundle_title)) },
        summary = {
            when (supportBundleState) {
                SupportBundleDownloadState.INIT -> {}
                SupportBundleDownloadState.DOWNLOADING -> {
                    Text(stringResource(R.string.download_support_bundle_in_progress))
                }
                SupportBundleDownloadState.SUCCESS -> {
                    Text(
                        stringResource(
                            R.string.download_support_bundle_succeeded,
                            supportBundleFileName,
                        ),
                    )
                }
                SupportBundleDownloadState.FAILED -> {
                    Text(stringResource(R.string.download_support_bundle_failed))
                }
            }
        },
        onClick = {
            stService?.api?.let { api ->
                supportBundleState = SupportBundleDownloadState.DOWNLOADING
                scope.launch(Dispatchers.IO) {
                    val deviceName = api.localDevice.displayName
                    val downloadDir = FileUtils.getExternalStorageDownloadsDirectory()
                    val targetFileName = "$downloadDir/syncthing-support-bundle_$deviceName.zip"
                    supportBundleFileName = targetFileName
                    val targetFile = File(targetFileName)
                    api.downloadSupportBundle(targetFile) { success ->
                        supportBundleState =
                            if (success) SupportBundleDownloadState.SUCCESS
                            else SupportBundleDownloadState.FAILED
                    }
                }
            }
        },
        enabled = enabled && supportBundleState != SupportBundleDownloadState.DOWNLOADING,
    )
}

private enum class SupportBundleDownloadState {
    INIT,
    DOWNLOADING,
    SUCCESS,
    FAILED,
}

private fun clearStVersions(folders: List<Folder>): Boolean {
    for (folder in folders) {
        val dir = File(folder.path + "/" + Constants.FOLDER_NAME_STVERSIONS)
        if (dir.exists() && dir.isDirectory) {
            Log.d(TAG, "Delete dir: $dir")
            deleteContents(dir)
        }
    }
    return true
}

private fun deleteContents(dir: File) {
    val files = dir.listFiles()
    files?.let {
        for (file in it) {
            if (file.isDirectory) {
                deleteContents(file)
            }
            file.delete()
        }
    }
}
