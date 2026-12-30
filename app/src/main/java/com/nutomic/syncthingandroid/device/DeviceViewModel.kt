package com.nutomic.syncthingandroid.device

import android.content.SharedPreferences
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.http.retrofit.DeviceRepository
import com.nutomic.syncthingandroid.http.retrofit.FolderRepository
import com.nutomic.syncthingandroid.http.retrofit.OptionsRepository
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.service.TestData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val TAG = "DeviceViewModel"

class DeviceViewModel(
    private val savedStateHandle: SavedStateHandle,
    private val sharedPreferences: SharedPreferences,
    private val launchArgs: DeviceLaunchArgs,
    private val deviceRepository: DeviceRepository,
    private val folderRepository: FolderRepository,
    private val optionsRepository: OptionsRepository,
) : ViewModel() {

    private val _effects = Channel<DeviceUiEffect>(Channel.BUFFERED)
    val effects: Flow<DeviceUiEffect> = _effects.receiveAsFlow()

    private val _vmState =
        MutableStateFlow(
            DeviceVmState(
                isLoading = true,
                isCreateMode = launchArgs.isCreateMode,
                isExpertMode = sharedPreferences.getBoolean(Constants.PREF_EXPERT_MODE, false),
                discoveredDevices = deviceRepository.discoveredDevices.value,
                isLocalDiscoveryEnabled =
                    optionsRepository.options.value?.localAnnounceEnabled ?: true,
            ),
        )
    val uiState: StateFlow<DeviceUiState> =
        _vmState
            .map { it.toUiState() }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = _vmState.value.toUiState(),
            )

    val hasUnsavedChanges: Boolean
        get() = _vmState.value.hasUnsavedChanges

    private var initJob: Job? = null
    private var saveJob: Job? = null
    private var reloadFoldersJob: Job? = null
    private var connectionJob: Job? = null
    private var discoveryJob: Job? = null
    private var baseDevice: DeviceConfigDto? = null
    private var baseFolders: List<FolderConfigDto> = emptyList()

    init {
        val restored = DeviceSavedState.restore(savedStateHandle)
        if (restored != null) {
            _vmState.update {
                it.copy(
                    isCreateMode = restored.isCreateMode,
                    initialDraft = restored.initialDraft,
                    draft = restored.draft,
                    activeDialog = restored.activeDialog,
                    hasPersistedChanges = restored.hasPersistedChanges,
                )
            }
        }
        DeviceSavedState.register(savedStateHandle) { _vmState.value.toSavedState() }
        if (_vmState.value.isCreateMode) {
            observeDiscoveryState()
        }
        initJob = loadInitialData(isRestored = restored != null)
    }

    private fun observeDiscoveryState() {
        if (discoveryJob?.isActive == true) return
        discoveryJob = viewModelScope.launch {
            launch {
                deviceRepository.discoveredDevices.collect { discovered ->
                    _vmState.update { it.copy(discoveredDevices = discovered) }
                }
            }
            launch {
                optionsRepository.options.collect { options ->
                    if (options != null) {
                        _vmState.update {
                            it.copy(isLocalDiscoveryEnabled = options.localAnnounceEnabled)
                        }
                    }
                }
            }
            launch {
                deviceRepository.refreshDiscoveredDevices()
            }
        }
    }

    private fun observeConnectionFor(deviceId: String) {
        if (deviceId.isBlank()) return
        connectionJob?.cancel()
        connectionJob = viewModelScope.launch {
            deviceRepository.observeDeviceConnection(deviceId).collect { connection ->
                _vmState.update { it.copy(connection = connection) }
            }
        }
    }

    private fun loadInitialData(isRestored: Boolean) = viewModelScope.launch {
        val effectiveCreateMode = _vmState.value.isCreateMode
        val folders =
            folderRepository.getFolders().getOrElse { e ->
                Log.e(TAG, "Failed to load folders", e)
                emitEffect(DeviceUiEffect.ShowToast(R.string.generic_error))
                emitEffect(DeviceUiEffect.Finish(exitResultCode()))
                return@launch
            }
        baseFolders = folders

        if (effectiveCreateMode) {
            Log.d(TAG, "Initializing create mode ...")
            if (!isRestored) {
                val initialDraft =
                    DeviceDraft(
                        deviceId = launchArgs.deviceId.orEmpty(),
                        name = launchArgs.deviceName.orEmpty(),
                    )
                _vmState.update { it.copy(initialDraft = initialDraft, draft = initialDraft) }
            } else {
                _vmState.update { state ->
                    reconcileRestoredFolders(
                        state = state,
                        serverFolders = folders,
                        targetDeviceId = null,
                    )
                }
            }
        } else {
            val targetId =
                _vmState.value.initialDraft?.deviceId?.takeIf { it.isNotBlank() }
                    ?: launchArgs.deviceId.orEmpty()
            Log.d(TAG, "Initializing edit mode: deviceID=$targetId")
            val foundDevice =
                deviceRepository.getDevice(targetId).getOrElse { e ->
                    Log.e(TAG, "Failed to load device (deviceId='$targetId')", e)
                    emitEffect(DeviceUiEffect.Finish(exitResultCode()))
                    return@launch
                }

            if (foundDevice == null) {
                Log.w(TAG, "Device not found (deviceId='$targetId'), maybe it was deleted")
                emitEffect(DeviceUiEffect.Finish(exitResultCode()))
                return@launch
            }

            baseDevice = foundDevice

            if (!isRestored) {
                val customSyncConditions =
                    sharedPreferences.getBoolean(
                        Constants.DYN_PREF_OBJECT_CUSTOM_SYNC_CONDITIONS(
                            Constants.PREF_OBJECT_PREFIX_DEVICE + foundDevice.deviceID,
                        ),
                        false,
                    )
                val initialDraft =
                    DeviceDraft.fromDto(
                        dto = foundDevice,
                        folders = folders,
                        customSyncConditionsEnabled = customSyncConditions,
                    )
                _vmState.update { it.copy(initialDraft = initialDraft, draft = initialDraft) }
            } else {
                _vmState.update { state ->
                    reconcileRestoredFolders(
                        state = state,
                        serverFolders = folders,
                        targetDeviceId = foundDevice.deviceID,
                    )
                }
            }
            observeConnectionFor(foundDevice.deviceID)
        }

        _vmState.update { it.copy(isLoading = false, availableFolders = folders) }
    }

    fun onDeviceIdChanged(rawId: String) {
        updateDraftIfEditable { state ->
            if (!state.isCreateMode) state
            else state.copy(draft = state.draft.copy(deviceId = rawId))
        }
    }

    fun onQrScanned(scannedDeviceId: String?) {
        if (scannedDeviceId.isNullOrBlank()) return
        val resolvedId = if (Constants.ENABLE_TEST_DATA) TestData.DEVICE_A_ID else scannedDeviceId
        viewModelScope.launch {
            // After process death while the camera activity is open, the result can arrive before
            // loadInitialData() completes.
            initJob?.join()
            updateDraftIfEditable { state ->
                if (!state.isCreateMode) state
                else state.copy(draft = state.draft.copy(deviceId = resolvedId))
            }
        }
    }

    fun onDiscoveredDeviceSelected(deviceId: String) {
        if (deviceId.isBlank()) return
        updateDraftIfEditable { state ->
            if (!state.isCreateMode) state
            else state.copy(draft = state.draft.copy(deviceId = deviceId))
        }
    }

    fun refreshDiscoveredDevices() {
        if (!_vmState.value.isCreateMode) return
        viewModelScope.launch {
            deviceRepository.refreshDiscoveredDevices()
        }
    }

    fun refreshConnection() {
        if (_vmState.value.isCreateMode) return
        deviceRepository.refreshDeviceConnections()
    }

    fun onNameChanged(rawName: String) {
        updateDraftIfEditable { state -> state.copy(draft = state.draft.copy(name = rawName)) }
    }

    fun onAddressesChanged(rawAddresses: String) {
        updateDraftIfEditable { state ->
            state.copy(draft = state.draft.copy(addressesText = rawAddresses))
        }
    }

    fun onCompressionClicked() {
        val state = _vmState.value
        if (state.isLoading || state.isSaving) return
        _vmState.update { it.copy(activeDialog = DeviceDialog.COMPRESSION) }
    }

    fun onCompressionSelected(compression: CompressionUi) {
        updateDraftIfEditable { state ->
            state.copy(
                draft = state.draft.copy(compression = compression),
                activeDialog = null,
            )
        }
    }

    fun onIntroducerChanged(enabled: Boolean) {
        updateDraftIfEditable { state ->
            state.copy(draft = state.draft.copy(introducer = enabled))
        }
    }

    fun onAutoAcceptFoldersChanged(enabled: Boolean) {
        updateDraftIfEditable { state ->
            state.copy(draft = state.draft.copy(autoAcceptFolders = enabled))
        }
    }

    fun onPausedChanged(paused: Boolean) {
        updateDraftIfEditable { state -> state.copy(draft = state.draft.copy(paused = paused)) }
    }

    fun onUntrustedChanged(untrusted: Boolean) {
        updateDraftIfEditable { state ->
            state.copy(draft = state.draft.copy(untrusted = untrusted))
        }
    }

    fun onCustomSyncConditionsChanged(enabled: Boolean) {
        updateDraftIfEditable { state ->
            if (state.isCreateMode) state
            else state.copy(draft = state.draft.copy(customSyncConditionsEnabled = enabled))
        }
    }

    fun onFolderToggled(folderId: String, isShared: Boolean) {
        updateDraftIfEditable { state ->
            val updatedIds =
                if (isShared) state.draft.sharedFolderIds + folderId
                else state.draft.sharedFolderIds - folderId
            state.copy(draft = state.draft.copy(sharedFolderIds = updatedIds))
        }
    }

    fun onFolderEncryptionPasswordChanged(folderId: String, newPassword: String) {
        updateDraftIfEditable { state ->
            val updatedPasswords = state.draft.folderEncryptionPasswords + (folderId to newPassword)
            state.copy(draft = state.draft.copy(folderEncryptionPasswords = updatedPasswords))
        }
    }

    fun onShowDeviceIdQrClick() {
        val state = _vmState.value
        if (state.isLoading || state.isSaving) return
        val deviceId = state.draft.deviceId.trim()
        if (deviceId.isEmpty()) {
            emitEffect(
                DeviceUiEffect.ShowToast(R.string.could_not_access_deviceid, Toast.LENGTH_SHORT),
            )
            return
        }
        val displayName = state.draft.name.trim().ifEmpty { deviceId.take(7) }
        emitEffect(DeviceUiEffect.ShowDeviceIdQr(displayName = displayName, deviceId = deviceId))
    }

    fun onDeleteClicked() {
        val state = _vmState.value
        if (state.isLoading || state.isSaving || state.isCreateMode) return
        _vmState.update { it.copy(activeDialog = DeviceDialog.DELETE) }
    }

    fun onDeleteConfirmed() {
        _vmState.update { it.copy(activeDialog = null) }
        deleteDevice()
    }

    fun onDiscardConfirmed() {
        val state = _vmState.value
        if (state.isSaving) return
        _vmState.update { it.copy(activeDialog = null) }
        emitEffect(DeviceUiEffect.Finish(exitResultCode(state.hasPersistedChanges)))
    }

    fun onDialogDismissed() {
        if (_vmState.value.activeDialog == null) return
        _vmState.update { it.copy(activeDialog = null) }
    }

    fun onBackPressed() {
        val state = _vmState.value
        if (state.isSaving) return
        if (state.isLoading) {
            if (state.hasPersistedChanges) {
                emitEffect(DeviceUiEffect.Finish(AppCompatActivity.RESULT_OK))
            } else {
                emitEffect(DeviceUiEffect.NavigateBack)
            }
            return
        }
        if (state.hasUnsavedChanges) {
            _vmState.update { it.copy(activeDialog = DeviceDialog.DISCARD) }
        } else if (state.hasPersistedChanges) {
            emitEffect(DeviceUiEffect.Finish(AppCompatActivity.RESULT_OK))
        } else {
            emitEffect(DeviceUiEffect.NavigateBack)
        }
    }

    fun reloadFolders() {
        reloadFoldersJob?.cancel()
        reloadFoldersJob = viewModelScope.launch {
            initJob?.join()
            val preState = _vmState.value
            if (preState.isLoading || preState.isSaving || saveJob?.isActive == true) {
                return@launch
            }

            val reloaded =
                folderRepository.getFolders().getOrElse { e ->
                    Log.e(TAG, "Failed to reload folders", e)
                    emitEffect(DeviceUiEffect.ShowToast(R.string.generic_error))
                    return@launch
                }

            val postState = _vmState.value
            if (postState.isLoading || postState.isSaving || saveJob?.isActive == true) {
                return@launch
            }

            baseFolders = reloaded
            _vmState.update { state ->
                val targetDeviceId = if (state.isCreateMode) null else baseDevice?.deviceID
                reconcileRestoredFolders(
                    state = state.copy(availableFolders = reloaded),
                    serverFolders = reloaded,
                    targetDeviceId = targetDeviceId,
                )
            }
        }
    }

    fun save() {
        val current = _vmState.value
        if (current.isLoading || current.isSaving || saveJob?.isActive == true) return

        val trimmedDeviceId = current.draft.deviceId.trim()
        if (trimmedDeviceId.isEmpty()) {
            emitEffect(DeviceUiEffect.ShowToast(R.string.device_id_required))
            return
        }
        val canonicalDeviceId =
            DeviceValidator.normalizeDeviceId(trimmedDeviceId)
                ?: run {
                    emitEffect(DeviceUiEffect.ShowToast(R.string.device_id_invalid))
                    return
                }
        val parsedAddresses = parseDeviceAddresses(current.draft.addressesText)
        if (!DeviceValidator.areValidDeviceAddresses(parsedAddresses)) {
            emitEffect(DeviceUiEffect.ShowToast(R.string.device_addresses_invalid))
            return
        }

        val hasChangesToSave = current.isCreateMode || current.hasUnsavedChanges
        if (!hasChangesToSave) {
            emitEffect(DeviceUiEffect.Finish(exitResultCode(current.hasPersistedChanges)))
            return
        }

        reloadFoldersJob?.cancel()
        setSavingState(true)
        saveJob = viewModelScope.launch {
            var didFinish = false
            try {
                val draft = current.draft
                var effectiveDeviceId =
                    if (current.isCreateMode) canonicalDeviceId
                    else baseDevice?.deviceID ?: canonicalDeviceId

                if (current.isCreateMode) {
                    val createDto = draft.toCreateDeviceConfigDto(canonicalDeviceId)
                    val addResult = deviceRepository.addDevice(createDto)
                    if (addResult.isFailure) {
                        Log.e(
                            TAG,
                            "Failed to add device (deviceId='$canonicalDeviceId')",
                            addResult.exceptionOrNull(),
                        )
                        emitEffect(DeviceUiEffect.ShowToast(R.string.generic_error))
                        return@launch
                    }

                    // Device is now persisted. Promote baseline to edit mode so a retry after a
                    // partial folder-save failure will not re-invoke addDevice().
                    val createdDevice =
                        deviceRepository.getDevice(canonicalDeviceId).getOrNull()
                            ?: draft.toFallbackDeviceConfigDto(canonicalDeviceId)
                    effectiveDeviceId = createdDevice.deviceID
                    commitCreatedDeviceBaseline(createdDevice, draft)
                } else {
                    val base = baseDevice ?: return@launch
                    if (current.hasDeviceConfigChanges) {
                        val updatedDevice = draft.applyTo(base)
                        val updateResult = deviceRepository.updateDevice(updatedDevice)
                        if (updateResult.isFailure) {
                            Log.e(
                                TAG,
                                "Failed to update device (deviceId='$effectiveDeviceId')",
                                updateResult.exceptionOrNull(),
                            )
                            emitEffect(DeviceUiEffect.ShowToast(R.string.generic_error))
                            return@launch
                        }
                        commitSavedDeviceConfig(updatedDevice, draft)
                    }
                    if (current.hasCustomSyncConditionsChanges) {
                        saveCustomSyncConditionsPref(
                            effectiveDeviceId,
                            draft.customSyncConditionsEnabled,
                        )
                        commitSavedCustomSyncConditions(draft.customSyncConditionsEnabled)
                    }
                }

                // Persist only folders whose sharing status or encryption password changed.
                if (!persistChangedFolderSharing(effectiveDeviceId, draft)) {
                    emitEffect(DeviceUiEffect.ShowToast(R.string.generic_error))
                    return@launch
                }

                emitEffect(DeviceUiEffect.Finish(AppCompatActivity.RESULT_OK))
                didFinish = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save device", e)
                emitEffect(DeviceUiEffect.ShowToast(R.string.generic_error))
            } finally {
                if (!didFinish) {
                    setSavingState(false)
                }
            }
        }
    }

    private suspend fun persistChangedFolderSharing(
        deviceId: String,
        draft: DeviceDraft,
    ): Boolean {
        val currentFolders = baseFolders.toMutableList()
        var allSucceeded = true

        for (index in currentFolders.indices) {
            val folder = currentFolders[index]
            val isShared = folder.id in draft.sharedFolderIds
            val password = draft.folderEncryptionPasswords[folder.id].orEmpty()
            val updatedFolder =
                folder.applyDeviceSharingOrNull(
                    deviceId = deviceId,
                    isShared = isShared,
                    encryptionPassword = password,
                ) ?: continue

            val result = folderRepository.updateFolder(updatedFolder)
            if (result.isFailure) {
                Log.e(
                    TAG,
                    "Failed to update folder sharing (folderId='${folder.id}', deviceId='$deviceId')",
                    result.exceptionOrNull(),
                )
                allSucceeded = false
                break
            }

            currentFolders[index] = updatedFolder
            commitSavedFolderSharing(folder.id, isShared, password, currentFolders.toList())
        }

        return allSucceeded
    }

    private fun deleteDevice() {
        val state = _vmState.value
        if (state.isLoading || state.isSaving || state.isCreateMode || saveJob?.isActive == true) {
            return
        }
        val deviceId =
            baseDevice?.deviceID?.takeIf { it.isNotBlank() }
                ?: state.initialDraft?.deviceId?.trim()?.takeIf { it.isNotBlank() }
                ?: return
        reloadFoldersJob?.cancel()
        setSavingState(true)

        saveJob = viewModelScope.launch {
            var didFinish = false
            try {
                val deleteResult = deviceRepository.deleteDevice(deviceId)
                if (deleteResult.isFailure) {
                    Log.e(
                        TAG,
                        "Failed to delete device (deviceId='$deviceId')",
                        deleteResult.exceptionOrNull(),
                    )
                    emitEffect(DeviceUiEffect.ShowToast(R.string.generic_error))
                    return@launch
                }
                clearDevicePrefs(deviceId)
                emitEffect(DeviceUiEffect.Finish(AppCompatActivity.RESULT_OK))
                didFinish = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to delete device (deviceId='$deviceId')", e)
                emitEffect(DeviceUiEffect.ShowToast(R.string.generic_error))
            } finally {
                if (!didFinish) {
                    setSavingState(false)
                }
            }
        }
    }

    private fun saveCustomSyncConditionsPref(deviceId: String, enabled: Boolean) {
        sharedPreferences.edit {
            putBoolean(
                Constants.DYN_PREF_OBJECT_CUSTOM_SYNC_CONDITIONS(
                    Constants.PREF_OBJECT_PREFIX_DEVICE + deviceId,
                ),
                enabled,
            )
        }
    }

    private fun clearDevicePrefs(deviceId: String) {
        val objectPrefixAndId = Constants.PREF_OBJECT_PREFIX_DEVICE + deviceId
        sharedPreferences.edit {
            remove(Constants.DYN_PREF_OBJECT_CUSTOM_SYNC_CONDITIONS(objectPrefixAndId))
            remove(Constants.DYN_PREF_OBJECT_SYNC_ON_WIFI(objectPrefixAndId))
            remove(Constants.DYN_PREF_OBJECT_USE_WIFI_SSID_WHITELIST(objectPrefixAndId))
            remove(Constants.DYN_PREF_OBJECT_SELECTED_WHITELIST_SSID(objectPrefixAndId))
            remove(Constants.DYN_PREF_OBJECT_SYNC_ON_METERED_WIFI(objectPrefixAndId))
            remove(Constants.DYN_PREF_OBJECT_SYNC_ON_MOBILE_DATA(objectPrefixAndId))
            remove(Constants.DYN_PREF_OBJECT_SYNC_ON_POWER_SOURCE(objectPrefixAndId))
            remove(Constants.PREF_CACHE_DEVICE_LASTSEEN_PREFIX + deviceId)
        }
    }

    /**
     * Reconciles restored or reloaded [serverFolders] against `initialDraft` and `draft`:
     * - Prunes folder IDs that no longer exist on the server from both drafts.
     * - In edit mode (`targetDeviceId != null`), updates `initialDraft` to match the latest server
     *   sharing state for every folder, and also updates `draft` for any folder the user has NOT
     *   locally modified (preserving unsaved local edits while preventing silent reversion of
     *   external changes).
     */
    private fun reconcileRestoredFolders(
        state: DeviceVmState,
        serverFolders: List<FolderConfigDto>,
        targetDeviceId: String?,
    ): DeviceVmState {
        val validIds = serverFolders.mapTo(HashSet()) { it.id }
        var updatedInitial = state.initialDraft?.retainFolders(validIds)
        var updatedDraft = state.draft.retainFolders(validIds)

        if (!targetDeviceId.isNullOrBlank() && updatedInitial != null) {
            var reconciledInitial: DeviceDraft = updatedInitial
            for (folder in serverFolders) {
                val folderId = folder.id
                val serverShared = folder.devices.firstOrNull { it.deviceID == targetDeviceId }
                val initialShared = folderId in reconciledInitial.sharedFolderIds
                val draftShared = folderId in updatedDraft.sharedFolderIds
                val initialPassword = reconciledInitial.folderEncryptionPasswords[folderId].orEmpty()
                val draftPassword = updatedDraft.folderEncryptionPasswords[folderId].orEmpty()
                val hasLocalEdit =
                    initialShared != draftShared ||
                        (draftShared && initialPassword != draftPassword)

                reconciledInitial =
                    if (serverShared != null) {
                        reconciledInitial.addSharedFolder(folderId, serverShared.encryptionPassword)
                    } else {
                        reconciledInitial.removeSharedFolder(folderId)
                    }

                if (!hasLocalEdit) {
                    updatedDraft =
                        if (serverShared != null) {
                            updatedDraft.addSharedFolder(folderId, serverShared.encryptionPassword)
                        } else {
                            updatedDraft.removeSharedFolder(folderId)
                        }
                }
            }
            updatedInitial = reconciledInitial
        }

        return state.copy(initialDraft = updatedInitial, draft = updatedDraft)
    }

    private fun commitCreatedDeviceBaseline(
        createdDevice: DeviceConfigDto,
        submittedDraft: DeviceDraft,
    ) {
        baseDevice = createdDevice
        discoveryJob?.cancel()
        discoveryJob = null
        _vmState.update { state ->
            val persistedFolders = state.initialDraft?.sharedFolderIds.orEmpty()
            val persistedPasswords = state.initialDraft?.folderEncryptionPasswords.orEmpty()
            val newBaseline =
                submittedDraft.copy(
                    deviceId = createdDevice.deviceID,
                    addressesText = formatDeviceAddresses(createdDevice.addresses),
                    customSyncConditionsEnabled = false,
                    sharedFolderIds = persistedFolders,
                    folderEncryptionPasswords = persistedPasswords,
                )
            state.copy(
                isCreateMode = false,
                hasPersistedChanges = true,
                initialDraft = newBaseline,
                draft = state.draft.copy(deviceId = createdDevice.deviceID),
            )
        }
        observeConnectionFor(createdDevice.deviceID)
    }

    private fun commitSavedDeviceConfig(
        updatedDevice: DeviceConfigDto,
        submittedDraft: DeviceDraft,
    ) {
        baseDevice = updatedDevice
        _vmState.update { state ->
            val previousBaseline = state.initialDraft ?: submittedDraft
            val newBaseline =
                previousBaseline.copy(
                    deviceId = updatedDevice.deviceID,
                    name = submittedDraft.name,
                    addressesText = formatDeviceAddresses(updatedDevice.addresses),
                    compression = submittedDraft.compression,
                    introducer = submittedDraft.introducer,
                    autoAcceptFolders = submittedDraft.autoAcceptFolders,
                    paused = submittedDraft.paused,
                    untrusted = submittedDraft.untrusted,
                )
            state.copy(initialDraft = newBaseline, hasPersistedChanges = true)
        }
    }

    private fun commitSavedCustomSyncConditions(enabled: Boolean) {
        _vmState.update { state ->
            val previousBaseline = state.initialDraft ?: return@update state
            state.copy(
                initialDraft = previousBaseline.copy(customSyncConditionsEnabled = enabled),
                hasPersistedChanges = true,
            )
        }
    }

    private fun commitSavedFolderSharing(
        folderId: String,
        isShared: Boolean,
        password: String,
        updatedFolders: List<FolderConfigDto>,
    ) {
        baseFolders = updatedFolders
        _vmState.update { state ->
            val previousBaseline = state.initialDraft ?: return@update state
            val nextBaseline =
                if (isShared) {
                    previousBaseline.addSharedFolder(folderId, password)
                } else {
                    previousBaseline.removeSharedFolder(folderId)
                }
            state.copy(
                availableFolders = updatedFolders,
                initialDraft = nextBaseline,
                hasPersistedChanges = true,
            )
        }
    }

    private inline fun updateDraftIfEditable(transform: (DeviceVmState) -> DeviceVmState) {
        _vmState.update { state ->
            if (state.isLoading || state.isSaving) state else transform(state)
        }
    }

    private fun exitResultCode(
        hasPersistedChanges: Boolean = _vmState.value.hasPersistedChanges,
    ): Int =
        if (hasPersistedChanges) AppCompatActivity.RESULT_OK
        else AppCompatActivity.RESULT_CANCELED

    private fun setSavingState(isSaving: Boolean) {
        _vmState.update { it.copy(isSaving = isSaving) }
    }

    private fun emitEffect(effect: DeviceUiEffect) {
        _effects.trySend(effect)
    }

    companion object {
        fun factory(
            sharedPreferences: SharedPreferences,
            launchArgs: DeviceLaunchArgs,
            deviceRepository: DeviceRepository,
            folderRepository: FolderRepository,
            optionsRepository: OptionsRepository,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                DeviceViewModel(
                    savedStateHandle = createSavedStateHandle(),
                    sharedPreferences = sharedPreferences,
                    launchArgs = launchArgs,
                    deviceRepository = deviceRepository,
                    folderRepository = folderRepository,
                    optionsRepository = optionsRepository,
                )
            }
        }
    }
}

private fun DeviceDraft.addSharedFolder(folderId: String, password: String): DeviceDraft =
    copy(
        sharedFolderIds = sharedFolderIds + folderId,
        folderEncryptionPasswords = folderEncryptionPasswords + (folderId to password),
    )

private fun DeviceDraft.removeSharedFolder(folderId: String): DeviceDraft =
    copy(
        sharedFolderIds = sharedFolderIds - folderId,
        folderEncryptionPasswords = folderEncryptionPasswords - folderId,
    )

private fun DeviceDraft.retainFolders(validIds: Set<String>): DeviceDraft =
    copy(
        sharedFolderIds = sharedFolderIds.filterTo(LinkedHashSet()) { it in validIds },
        folderEncryptionPasswords = folderEncryptionPasswords.filterKeys { it in validIds },
    )
