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
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.GuiConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.OptionsConfigDto
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.service.SyncthingService
import com.nutomic.syncthingandroid.settings.syncthingoptions.SettingsSyncthingOptionsEffect
import com.nutomic.syncthingandroid.settings.syncthingoptions.SettingsSyncthingOptionsViewModel
import com.nutomic.syncthingandroid.util.FileUtils
import com.nutomic.syncthingandroid.util.LocalActivityScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.compose.preference.Preference
import me.zhanghai.compose.preference.PreferenceCategory
import me.zhanghai.compose.preference.SwitchPreference
import me.zhanghai.compose.preference.TextFieldPreference
import java.io.File

private const val TAG = "SettingsSyncthingOptionsScreen"

fun EntryProviderScope<SettingsRoute>.settingsSyncthingOptionsEntry(
    settingsSyncthingOptionsViewModel: () -> SettingsSyncthingOptionsViewModel,
) {
    entry<SettingsRoute.SyncthingOptions> {
        val vm = remember { settingsSyncthingOptionsViewModel() }
        SettingsSyncthingOptionsScreen(vm = vm)
    }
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

    val isTransitioning by vm.isTransitioning.collectAsStateWithLifecycle()
    val isOnline by vm.isOnline.collectAsStateWithLifecycle()
    val isUndoingIgnored by vm.isUndoingIgnored.collectAsStateWithLifecycle()

    val isStServiceActive by
        remember(stService, stServiceTick, isOnline) {
            derivedStateOf {
                stService?.currentState == SyncthingService.State.ACTIVE && isOnline
            }
        }

    val loadedLocalDevice by vm.localDevice.collectAsStateWithLifecycle()
    val canEditLocalDevice = loadedLocalDevice != null && !isTransitioning
    val deviceName = loadedLocalDevice?.name.orEmpty()

    val loadedOptions by vm.options.collectAsStateWithLifecycle()
    val canEditOptions = loadedOptions != null && !isTransitioning
    val options = loadedOptions ?: OptionsConfigDto()

    val urVersionMax by vm.urVersionMax.collectAsStateWithLifecycle()
    val isUsageReportingAccepted = loadedOptions?.isUsageReportingAccepted(urVersionMax) == true

    val loadedGui by vm.gui.collectAsStateWithLifecycle()
    val isGuiLoaded = loadedGui != null
    val canEditGui = isGuiLoaded && !isTransitioning
    val gui = loadedGui ?: GuiConfigDto()
    val apiKey = gui.apiKey
    val webGuiPassword by vm.webGuiPassword.collectAsStateWithLifecycle()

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
                SettingsSyncthingOptionsEffect.UndoIgnoredDone -> {
                    Toast.makeText(
                            context,
                            R.string.undo_ignored_devices_folders_done,
                            Toast.LENGTH_LONG,
                        )
                        .show()
                }
            }
        }
    }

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
                summary = { Text(deviceName) },
                value = deviceName,
                onValueChange = vm::onDeviceNameChanged,
                textToValue = { it },
                enabled = canEditLocalDevice,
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
                enabled = canEditOptions,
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
                enabled = canEditOptions,
            )
        }
        item {
            TextFieldPreference(
                title = { Text(stringResource(R.string.max_recv_kbps)) },
                summary = { Text(options.maxRecvKbps.toString()) },
                value = options.maxRecvKbps,
                onValueChange = vm::onIncomingRateLimitChanged,
                textToValue = vm::parseRateLimit,
                enabled = canEditOptions,
            )
        }
        item {
            TextFieldPreference(
                title = { Text(stringResource(R.string.max_send_kbps)) },
                summary = { Text(options.maxSendKbps.toString()) },
                value = options.maxSendKbps,
                onValueChange = vm::onOutgoingRateLimitChanged,
                textToValue = vm::parseRateLimit,
                enabled = canEditOptions,
            )
        }
        item {
            SwitchPreference(
                title = { Text(stringResource(R.string.enable_nat_traversal)) },
                value = options.natEnabled,
                onValueChange = vm::onNatTraversalChanged,
                enabled = canEditOptions,
            )
        }
        item {
            SwitchPreference(
                title = { Text(stringResource(R.string.local_announce_enabled)) },
                value = options.localAnnounceEnabled,
                onValueChange = vm::onLocalDiscoveryChanged,
                enabled = canEditOptions,
            )
        }
        item {
            SwitchPreference(
                title = { Text(stringResource(R.string.global_announce_enabled)) },
                value = options.globalAnnounceEnabled,
                onValueChange = vm::onGlobalDiscoveryChanged,
                enabled = canEditOptions,
            )
        }
        item {
            SwitchPreference(
                title = { Text(stringResource(R.string.enable_relaying)) },
                value = options.relaysEnabled,
                onValueChange = vm::onRelayingChanged,
                enabled = canEditOptions,
            )
        }
        item {
            TextFieldPreference(
                title = { Text(stringResource(R.string.global_announce_server)) },
                summary = { Text(options.globalAnnounceServers.joinToString()) },
                value = options.globalAnnounceServers.joinToString(),
                onValueChange = vm::onGlobalAnnounceServersChanged,
                textToValue = { it },
                enabled = canEditOptions,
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
                enabled = canEditGui,
            )
        }
        item {
            SwitchPreference(
                title = { Text(stringResource(R.string.webui_remote_access_title)) },
                summary = { Text(stringResource(R.string.webui_remote_access_summary)) },
                value = gui.isRemoteAccess,
                onValueChange = vm::onWebGuiRemoteAccessChanged,
                enabled = canEditGui,
            )
        }
        item {
            TextFieldPreference(
                title = { Text(stringResource(R.string.webui_username_title)) },
                summary = { Text(gui.user) },
                value = gui.user,
                onValueChange = vm::onWebGuiUsernameChanged,
                textToValue = { it },
                enabled = canEditGui,
            )
        }
        item {
            TextFieldPreference(
                title = { Text(stringResource(R.string.webui_password_title)) },
                value = webGuiPassword,
                onValueChange = vm::onWebGuiPasswordChanged,
                textToValue = { it },
                enabled = canEditGui,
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
                enabled = canEditOptions,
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
                loadFolders = vm::getFoldersForVersionsCleanup,
                enabled = isStServiceActive,
            )
        }
        item {
            SupportBundlePreference(
                onDownload = vm::downloadSupportBundle,
                resolveDeviceName = {
                    loadedLocalDevice?.displayName ?: vm.getLocalDeviceDisplayName()
                },
                enabled = isStServiceActive,
            )
        }
        item {
            UndoIgnoredDevicesFoldersPreference(
                enabled = isOnline && !isUndoingIgnored,
                onConfirm = vm::onUndoIgnoredDevicesAndFolders,
            )
        }
    }
}

@Composable
private fun ClearStVersionPreference(
    loadFolders: suspend () -> Result<List<FolderConfigDto>>,
    enabled: Boolean,
) {
    val context = LocalContext.current
    val scope = LocalActivityScope.current
    var showAlert by rememberSaveable { mutableStateOf(false) }
    var isClearing by remember { mutableStateOf(false) }

    Preference(
        title = { Text(stringResource(R.string.clear_stversions_title)) },
        summary = { Text(stringResource(R.string.clear_stversions_summary)) },
        onClick = { showAlert = true },
        enabled = enabled && !isClearing,
    )
    if (showAlert) {
        AlertDialog(
            onDismissRequest = { showAlert = false },
            title = { Text(stringResource(R.string.clear_stversions_title)) },
            text = { Text(stringResource(R.string.clear_stversions_question)) },
            confirmButton = {
                TextButton(
                    enabled = !isClearing,
                    onClick = {
                        if (isClearing) return@TextButton
                        isClearing = true
                        showAlert = false
                        scope.launch(Dispatchers.IO) {
                            try {
                                val folders =
                                    loadFolders().getOrElse { error ->
                                        Log.w(TAG, "Failed to load folders for versions cleanup", error)
                                        withContext(Dispatchers.Main) {
                                            Toast.makeText(
                                                    context,
                                                    R.string.generic_error,
                                                    Toast.LENGTH_LONG,
                                                )
                                                .show()
                                        }
                                        return@launch
                                    }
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
                            } finally {
                                withContext(Dispatchers.Main) {
                                    isClearing = false
                                }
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
    enabled: Boolean,
    onConfirm: () -> Unit,
) {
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
                    enabled = enabled,
                    onClick = {
                        showAlert = false
                        onConfirm()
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
    onDownload: suspend (File) -> Boolean,
    resolveDeviceName: suspend () -> String,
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
            supportBundleState = SupportBundleDownloadState.DOWNLOADING
            scope.launch {
                val success =
                    try {
                        val deviceName = resolveDeviceName()
                        val downloadDir = FileUtils.getExternalStorageDownloadsDirectory()
                        val targetFileName = "$downloadDir/syncthing-support-bundle_$deviceName.zip"
                        supportBundleFileName = targetFileName
                        onDownload(File(targetFileName))
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Support bundle download failed", e)
                        false
                    }
                supportBundleState =
                    if (success) SupportBundleDownloadState.SUCCESS
                    else SupportBundleDownloadState.FAILED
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

private fun clearStVersions(folders: List<FolderConfigDto>): Boolean {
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
