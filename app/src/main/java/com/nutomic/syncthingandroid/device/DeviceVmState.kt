package com.nutomic.syncthingandroid.device

import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConnectionDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DiscoveredDeviceDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto

data class DeviceVmState(
    val isLoading: Boolean = true,
    val isCreateMode: Boolean = false,
    val isExpertMode: Boolean = false,
    val initialDraft: DeviceDraft? = null,
    val draft: DeviceDraft = DeviceDraft(),
    val availableFolders: List<FolderConfigDto> = emptyList(),
    val discoveredDevices: Map<String, DiscoveredDeviceDto> = emptyMap(),
    val isLocalDiscoveryEnabled: Boolean = true,
    val connection: DeviceConnectionDto? = null,
    val isSaving: Boolean = false,
    val hasPersistedChanges: Boolean = false,
    val activeDialog: DeviceDialog? = null,
) {
    val hasDeviceConfigChanges: Boolean
        get() {
            val base = initialDraft ?: return false
            return base.deviceId.trim() != draft.deviceId.trim() ||
                base.name != draft.name ||
                parseDeviceAddresses(base.addressesText) != parseDeviceAddresses(draft.addressesText) ||
                base.compression != draft.compression ||
                base.introducer != draft.introducer ||
                base.autoAcceptFolders != draft.autoAcceptFolders ||
                base.paused != draft.paused ||
                base.untrusted != draft.untrusted
        }

    val hasFolderSharingChanges: Boolean
        get() {
            val base = initialDraft ?: return false
            return base.sharedFoldersSnapshot() != draft.sharedFoldersSnapshot()
        }

    val hasCustomSyncConditionsChanges: Boolean
        get() {
            val base = initialDraft ?: return false
            return !isCreateMode &&
                base.customSyncConditionsEnabled != draft.customSyncConditionsEnabled
        }

    val hasUnsavedChanges: Boolean
        get() =
            hasDeviceConfigChanges || hasFolderSharingChanges || hasCustomSyncConditionsChanges

    fun toSavedState(): DeviceSavedState? {
        val base = initialDraft ?: return null
        return DeviceSavedState(
            isCreateMode = isCreateMode,
            initialDraft = base,
            draft = draft,
            activeDialog = activeDialog,
            hasPersistedChanges = hasPersistedChanges,
        )
    }

    fun toUiState(): DeviceUiState {
        if (isLoading) {
            return DeviceUiState.Loading(isCreateMode = isCreateMode)
        }
        val connectionUi =
            connection
                ?.takeIf { it.address.isNotBlank() || it.clientVersion.isNotBlank() }
                ?.let { DeviceConnectionUi(address = it.address, clientVersion = it.clientVersion) }

        return DeviceUiState.Content(
            draft = draft,
            isCreateMode = isCreateMode,
            isExpertMode = isExpertMode,
            folders =
                availableFolders.map { folder ->
                    DeviceFolderUi(
                        folderId = folder.id,
                        displayName = folder.label.ifEmpty { folder.id },
                        isShared = folder.id in draft.sharedFolderIds,
                        encryptionPassword = draft.folderEncryptionPasswords[folder.id].orEmpty(),
                    )
                },
            discoveredDevices =
                discoveredDevices.entries
                    .sortedBy { it.key }
                    .map { (id, dto) ->
                        DiscoveredDeviceUi(deviceId = id, addresses = dto.addresses)
                    },
            isLocalDiscoveryEnabled = isLocalDiscoveryEnabled,
            connection = connectionUi,
            isSaving = isSaving,
            activeDialog = activeDialog,
        )
    }
}
