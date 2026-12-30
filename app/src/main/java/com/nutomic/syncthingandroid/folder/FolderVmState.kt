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
    val isIgnoreListLoadFailed: Boolean = false,
    val ignoreListError: String? = null,
    val hasPersistedChanges: Boolean = false,
) {
    val isFolderTypeContainerEnabled: Boolean
        get() = initialDraft?.folderType != FolderTypeUi.RECEIVE_ENCRYPTED

    val hasFolderConfigChanges: Boolean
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
                base.versioning != draft.versioning ||
                base.sharedDevicesSnapshot() != draft.sharedDevicesSnapshot()
        }

    val hasFolderPrefsChanges: Boolean
        get() {
            val base = initialDraft ?: return false
            return base.runScriptEnabled != draft.runScriptEnabled ||
                (!isCreateMode && base.customSyncConditionsEnabled != draft.customSyncConditionsEnabled)
        }

    val hasIgnoreListChanges: Boolean
        get() {
            if (isCreateMode || isIgnoreListLoadFailed) return false
            val base = initialDraft ?: return false
            return base.ignoreListText != draft.ignoreListText
        }

    val hasUnsavedChanges: Boolean
        get() = hasFolderConfigChanges || hasFolderPrefsChanges || hasIgnoreListChanges

    fun toSavedState(): FolderSavedState? {
        val base = initialDraft ?: return null
        return FolderSavedState(
            initialDraft = base,
            draft = draft,
            activeDialog = activeDialog,
            hasPersistedChanges = hasPersistedChanges,
            isIgnoreListLoadFailed = isIgnoreListLoadFailed,
            ignoreListError = ignoreListError,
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
            isIgnoreListLoadFailed = isIgnoreListLoadFailed,
            ignoreListError = ignoreListError,
        )
    }
}
