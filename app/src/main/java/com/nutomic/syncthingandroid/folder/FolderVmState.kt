package com.nutomic.syncthingandroid.folder

import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto

data class FolderVmState(
    val isLoading: Boolean = true,
    val isCreateMode: Boolean = false,
    val isExpertMode: Boolean = false,
    val initialDraft: FolderDraft? = null,
    val draft: FolderDraft = FolderDraft(),
    val writeAccess: PathWriteAccess = PathWriteAccess.UNCHECKED,
    val availableDevices: List<DeviceConfigDto> = emptyList(),
    val isSaving: Boolean = false,
    val activeDialog: FolderDialog? = null,
) {
    val isFolderTypeContainerEnabled: Boolean
        get() = initialDraft?.folderType != FolderTypeUi.RECEIVE_ENCRYPTED

    val hasUnsavedChanges: Boolean
        get() {
            val base = initialDraft ?: return false
            return base.id != draft.id ||
                base.label.trim() != draft.label.trim() ||
                base.folderType != draft.folderType ||
                base.path != draft.path ||
                base.fsWatcherEnabled != draft.fsWatcherEnabled ||
                base.pullOrder != draft.pullOrder ||
                base.ignoreDelete != draft.ignoreDelete ||
                base.paused != draft.paused ||
                base.customSyncConditionsEnabled != draft.customSyncConditionsEnabled ||
                base.runScriptEnabled != draft.runScriptEnabled ||
                base.ignoreListText != draft.ignoreListText ||
                base.versioning != draft.versioning ||
                base.sharedDevicesSnapshot() != draft.sharedDevicesSnapshot()
        }

    fun toSavedState(): FolderSavedState? {
        val base = initialDraft ?: return null
        return FolderSavedState(
            initialDraft = base,
            draft = draft,
            activeDialog = activeDialog,
        )
    }

    fun toUiState(): FolderUiState {
        if (isLoading) {
            return FolderUiState.Loading(isCreateMode = isCreateMode)
        }
        return FolderUiState.Content(
            draft = draft,
            isCreateMode = isCreateMode,
            isExpertMode = isExpertMode,
            writeAccess = writeAccess,
            isFolderTypeContainerEnabled = isFolderTypeContainerEnabled,
            devices =
                availableDevices.map { device ->
                    FolderDeviceUi(
                        deviceId = device.deviceID,
                        displayName = device.displayName,
                        isShared = device.deviceID in draft.sharedDeviceIds,
                        encryptionPassword = draft.devicePasswords[device.deviceID].orEmpty(),
                    )
                },
            versioningUi = VersioningUi.fromDraft(draft.versioning),
            isSaving = isSaving,
            activeDialog = activeDialog,
        )
    }
}
