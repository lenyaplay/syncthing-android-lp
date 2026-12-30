package com.nutomic.syncthingandroid.device

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import com.nutomic.syncthingandroid.device.components.*
import com.nutomic.syncthingandroid.theme.ApplicationTheme
import com.nutomic.syncthingandroid.ui.components.SavingOverlay
import com.nutomic.syncthingandroid.ui.components.ThemePreviews

@Composable
fun DeviceScreen(
    viewModel: DeviceViewModel,
    showQrScanner: Boolean,
    onScanQrClick: () -> Unit,
    onAddFolderClick: () -> Unit,
    onCustomSyncConditionsDialogClick: (deviceId: String, deviceName: String) -> Unit,
) {
    ApplicationTheme {
        val state by viewModel.uiState.collectAsState()
        when (val currentState = state) {
            is DeviceUiState.Loading -> Box {}
            is DeviceUiState.Content ->
                DeviceScreenContent(
                    state = currentState,
                    showQrScanner = showQrScanner,
                    onBackClick = viewModel::onBackPressed,
                    onSaveClick = viewModel::save,
                    onDeleteClick = viewModel::onDeleteClicked,
                    onDeleteConfirmed = viewModel::onDeleteConfirmed,
                    onDiscardConfirmed = viewModel::onDiscardConfirmed,
                    onDialogDismissed = viewModel::onDialogDismissed,
                    onDeviceIdChanged = viewModel::onDeviceIdChanged,
                    onScanQrClick = onScanQrClick,
                    onShowQrClick = viewModel::onShowDeviceIdQrClick,
                    onRefreshDiscoveredClick = viewModel::refreshDiscoveredDevices,
                    onDiscoveredDeviceSelected = viewModel::onDiscoveredDeviceSelected,
                    onNameChanged = viewModel::onNameChanged,
                    onAddressesChanged = viewModel::onAddressesChanged,
                    onFolderToggled = viewModel::onFolderToggled,
                    onFolderPasswordChanged = viewModel::onFolderEncryptionPasswordChanged,
                    onAddFolderClick = onAddFolderClick,
                    onCompressionClick = viewModel::onCompressionClicked,
                    onCompressionSelected = viewModel::onCompressionSelected,
                    onIntroducerChanged = viewModel::onIntroducerChanged,
                    onAutoAcceptFoldersChanged = viewModel::onAutoAcceptFoldersChanged,
                    onPausedChanged = viewModel::onPausedChanged,
                    onUntrustedChanged = viewModel::onUntrustedChanged,
                    onCustomSyncConditionsChanged = viewModel::onCustomSyncConditionsChanged,
                    onCustomSyncConditionsDialogClick = onCustomSyncConditionsDialogClick,
                    onRefreshConnectionClick = viewModel::refreshConnection,
                )
        }
    }
}

@Composable
fun DeviceScreenContent(
    state: DeviceUiState.Content,
    showQrScanner: Boolean,
    onBackClick: () -> Unit,
    onSaveClick: () -> Unit,
    onDeleteClick: () -> Unit,
    onDeleteConfirmed: () -> Unit,
    onDiscardConfirmed: () -> Unit,
    onDialogDismissed: () -> Unit,
    onDeviceIdChanged: (String) -> Unit,
    onScanQrClick: () -> Unit,
    onShowQrClick: () -> Unit,
    onRefreshDiscoveredClick: () -> Unit,
    onDiscoveredDeviceSelected: (String) -> Unit,
    onNameChanged: (String) -> Unit,
    onAddressesChanged: (String) -> Unit,
    onFolderToggled: (folderId: String, isShared: Boolean) -> Unit,
    onFolderPasswordChanged: (folderId: String, password: String) -> Unit,
    onAddFolderClick: () -> Unit,
    onCompressionClick: () -> Unit,
    onCompressionSelected: (CompressionUi) -> Unit,
    onIntroducerChanged: (Boolean) -> Unit,
    onAutoAcceptFoldersChanged: (Boolean) -> Unit,
    onPausedChanged: (Boolean) -> Unit,
    onUntrustedChanged: (Boolean) -> Unit,
    onCustomSyncConditionsChanged: (Boolean) -> Unit,
    onCustomSyncConditionsDialogClick: (deviceId: String, deviceName: String) -> Unit,
    onRefreshConnectionClick: () -> Unit,
) {
    Box(modifier = Modifier.fillMaxSize()) {
        val scaffoldModifier =
            Modifier
                .focusProperties {
                    if (state.isSaving) {
                        onEnter = { cancelFocusChange() }
                    }
                }
                .focusGroup()
                .let { mod -> if (state.isSaving) mod.clearAndSetSemantics {} else mod }
        Scaffold(
            modifier = scaffoldModifier,
            topBar = {
                DeviceTopAppBar(
                    isCreateMode = state.isCreateMode,
                    isSaving = state.isSaving,
                    onBackClick = onBackClick,
                    onSaveClick = onSaveClick,
                    onDeleteClick = onDeleteClick,
                )
            },
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding)
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 8.dp),
            ) {
                DeviceIdRow(
                    deviceId = state.draft.deviceId,
                    isEditable = state.isDeviceIdEditable,
                    showQrScanner = showQrScanner,
                    onDeviceIdChanged = onDeviceIdChanged,
                    onScanQrClick = { if (!state.isSaving) onScanQrClick() },
                    onShowQrClick = { if (!state.isSaving) onShowQrClick() },
                )
                if (state.isDiscoveredDevicesVisible) {
                    HorizontalDivider()
                    DeviceDiscoveredSection(
                        discoveredDevices = state.discoveredDevices,
                        isLocalDiscoveryEnabled = state.isLocalDiscoveryEnabled,
                        onRefreshClick = { if (!state.isSaving) onRefreshDiscoveredClick() },
                        onDeviceSelected = onDiscoveredDeviceSelected,
                    )
                }
                HorizontalDivider()
                DeviceNameRow(
                    name = state.draft.name,
                    onNameChanged = onNameChanged,
                )
                HorizontalDivider()
                DeviceAddressesRow(
                    addressesText = state.draft.addressesText,
                    onAddressesChanged = onAddressesChanged,
                )
                HorizontalDivider()
                DeviceFoldersHeader()
                DeviceFoldersContent(
                    folders = state.folders,
                    onFolderToggled = onFolderToggled,
                    onPasswordChanged = onFolderPasswordChanged,
                    onAddFolderClick = { if (!state.isSaving) onAddFolderClick() },
                )
                if (state.isCompressionVisible) {
                    HorizontalDivider()
                    DeviceCompressionRow(
                        compression = state.draft.compression,
                        onClick = onCompressionClick,
                    )
                }
                HorizontalDivider()
                DeviceIntroducerRow(
                    checked = state.draft.introducer,
                    onCheckedChange = onIntroducerChanged,
                )
                HorizontalDivider()
                DeviceAutoAcceptFoldersRow(
                    checked = state.draft.autoAcceptFolders,
                    onCheckedChange = onAutoAcceptFoldersChanged,
                )
                HorizontalDivider()
                DevicePausedRow(
                    checked = state.draft.paused,
                    onCheckedChange = onPausedChanged,
                )
                HorizontalDivider()
                DeviceUntrustedRow(
                    checked = state.draft.untrusted,
                    onCheckedChange = onUntrustedChanged,
                )
                if (state.isCustomSyncConditionsVisible) {
                    HorizontalDivider()
                    DeviceCustomSyncConditionsSection(
                        checked = state.draft.customSyncConditionsEnabled,
                        detailsEnabled = state.isCustomSyncConditionsDetailsEnabled,
                        onCheckedChange = onCustomSyncConditionsChanged,
                        onOpenDialogClick = {
                            if (!state.isSaving) {
                                val trimmedId = state.draft.deviceId.trim()
                                val displayName =
                                    state.draft.name.trim().ifEmpty { trimmedId.take(7) }
                                onCustomSyncConditionsDialogClick(trimmedId, displayName)
                            }
                        },
                    )
                }
                val connection = state.connection
                if (state.isConnectionInfoVisible && connection != null) {
                    HorizontalDivider()
                    DeviceConnectionInfoSection(
                        connection = connection,
                        onRefreshClick = { if (!state.isSaving) onRefreshConnectionClick() },
                    )
                }
            }
        }
        SavingOverlay(visible = state.isSaving)
        DeviceDialogs(
            activeDialog = state.activeDialog,
            selectedCompression = state.draft.compression,
            onCompressionSelected = onCompressionSelected,
            onDeleteConfirmed = onDeleteConfirmed,
            onDiscardConfirmed = onDiscardConfirmed,
            onDismiss = onDialogDismissed,
        )
    }
}

@ThemePreviews
@Composable
private fun DeviceScreenEditPreview() {
    ApplicationTheme {
        DeviceScreenContent(
            state = DeviceUiState.Content(
                draft = DeviceDraft(
                    deviceId = "AAAAAAA-BBBBBBB-CCCCCCC-DDDDDDD-EEEEEEE-FFFFFFF-GGGGGGG-HHHHHHH",
                    name = "Work Laptop",
                    addressesText = "dynamic, tcp://192.168.1.42:22000",
                    compression = CompressionUi.METADATA,
                    introducer = true,
                    autoAcceptFolders = false,
                    paused = false,
                    untrusted = false,
                    customSyncConditionsEnabled = true,
                    sharedFolderIds = setOf("camera"),
                    folderEncryptionPasswords = mapOf("camera" to "secret"),
                ),
                isCreateMode = false,
                isExpertMode = true,
                folders = listOf(
                    DeviceFolderUi(
                        folderId = "camera",
                        displayName = "Camera",
                        isShared = true,
                        encryptionPassword = "secret",
                    ),
                    DeviceFolderUi(
                        folderId = "docs",
                        displayName = "Documents",
                        isShared = false,
                        encryptionPassword = "",
                    ),
                ),
                discoveredDevices = emptyList(),
                isLocalDiscoveryEnabled = true,
                connection = DeviceConnectionUi(
                    address = "192.168.1.42:22000",
                    clientVersion = "v2.2.0",
                ),
                isSaving = false,
                activeDialog = null,
            ),
            showQrScanner = true,
            onBackClick = {},
            onSaveClick = {},
            onDeleteClick = {},
            onDeleteConfirmed = {},
            onDiscardConfirmed = {},
            onDialogDismissed = {},
            onDeviceIdChanged = {},
            onScanQrClick = {},
            onShowQrClick = {},
            onRefreshDiscoveredClick = {},
            onDiscoveredDeviceSelected = {},
            onNameChanged = {},
            onAddressesChanged = {},
            onFolderToggled = { _, _ -> },
            onFolderPasswordChanged = { _, _ -> },
            onAddFolderClick = {},
            onCompressionClick = {},
            onCompressionSelected = {},
            onIntroducerChanged = {},
            onAutoAcceptFoldersChanged = {},
            onPausedChanged = {},
            onUntrustedChanged = {},
            onCustomSyncConditionsChanged = {},
            onCustomSyncConditionsDialogClick = { _, _ -> },
            onRefreshConnectionClick = {},
        )
    }
}
