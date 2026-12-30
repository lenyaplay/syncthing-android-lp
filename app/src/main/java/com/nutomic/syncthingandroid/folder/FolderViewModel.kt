package com.nutomic.syncthingandroid.folder

import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.activities.ShareActivity
import com.nutomic.syncthingandroid.http.retrofit.DeviceRepository
import com.nutomic.syncthingandroid.http.retrofit.FolderRepository
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.model.Folder
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.util.FileUtils
import com.nutomic.syncthingandroid.util.Util
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileWriter
import kotlin.random.Random

private const val FOLDER_ID_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789"

fun generateRandomFolderId(random: Random = Random.Default): String =
    buildString(11) {
        repeat(10) { i ->
            if (i == 5) append('-')
            append(FOLDER_ID_CHARS.random(random))
        }
    }

private const val TAG = "FolderViewModel"

class FolderViewModel(
    private val savedStateHandle: SavedStateHandle,
    private val sharedPreferences: SharedPreferences,
    private val fromTreeUri: (treeUri: Uri) -> DocumentFile?,
    private val safCreateFile:
        (parentFolder: DocumentFile, fileNameAndExtension: String, content: String) -> Unit,
    private val launchArgs: FolderLaunchArgs,
    private val checkCanWriteToPath: suspend (path: String) -> Boolean,
    private val folderRepository: FolderRepository,
    private val deviceRepository: DeviceRepository,
) : ViewModel() {
    private val _effects = Channel<FolderUiEffect>(Channel.BUFFERED)
    val effects: Flow<FolderUiEffect> = _effects.receiveAsFlow()
    private val _vmState =
        MutableStateFlow(
            FolderVmState(
                isLoading = true,
                isCreateMode = launchArgs.isCreateMode,
                isExpertMode = sharedPreferences.getBoolean(Constants.PREF_EXPERT_MODE, false),
            ),
        )
    val uiState: StateFlow<FolderUiState> =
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
    private var checkWriteJob: Job? = null
    private var reloadDevicesJob: Job? = null
    private val writeCheckMutex = Mutex()
    private var baseFolder: FolderConfigDto? = null
    private var localDeviceId: String? = null
    private var knownRemoteDeviceIds: Set<String> = emptySet()

    init {
        val restored = FolderSavedState.restore(savedStateHandle)
        if (restored != null) {
            _vmState.update {
                it.copy(
                    initialDraft = restored.initialDraft,
                    draft = restored.draft,
                    activeDialog = restored.activeDialog,
                    hasPersistedChanges = restored.hasPersistedChanges,
                    isIgnoreListLoadFailed = restored.isIgnoreListLoadFailed,
                    ignoreListError = restored.ignoreListError,
                )
            }
        }
        FolderSavedState.register(savedStateHandle) { _vmState.value.toSavedState() }
        initJob = loadInitialData(isRestored = restored != null)
    }

    private fun loadInitialData(isRestored: Boolean) = viewModelScope.launch {
        val restoredInitial = _vmState.value.initialDraft
        val isCreateMode = launchArgs.isCreateMode
        val shareDeviceId = launchArgs.shareDeviceId

        if (isCreateMode) {
            Log.d(TAG, "Initializing create mode ...")
            if (!isRestored) {
                val initialDraft = createInitialDraft(launchArgs)
                val draft =
                    if (!shareDeviceId.isNullOrBlank()) {
                        initialDraft.copy(
                            sharedDeviceIds = initialDraft.sharedDeviceIds + shareDeviceId,
                        )
                    } else {
                        initialDraft
                    }
                _vmState.update { it.copy(initialDraft = initialDraft, draft = draft) }
            }
        } else {
            val targetId = restoredInitial?.id ?: launchArgs.folderId.orEmpty()
            Log.d(TAG, "Initializing edit mode: folder.id=$targetId")
            val foundFolder =
                folderRepository.getFolder(targetId).getOrElse { e ->
                    Log.e(TAG, "Failed to load folder (folderId='$targetId')", e)
                    emitEffect(FolderUiEffect.Finish(exitResultCode()))
                    return@launch
                }

            if (foundFolder == null) {
                Log.w(TAG, "Folder not found (folderId='$targetId'), maybe it was deleted")
                emitEffect(FolderUiEffect.Finish(exitResultCode()))
                return@launch
            }

            baseFolder = foundFolder
            localDeviceId =
                deviceRepository.getLocalDeviceId().getOrNull()?.takeIf { it.isNotBlank() }

            if (!isRestored) {
                val loadedIgnore = loadIgnoreListText(foundFolder.id, foundFolder.path)
                val initialDraft =
                    buildInitialDraft(foundFolder).copy(ignoreListText = loadedIgnore.text)
                val draft =
                    if (!shareDeviceId.isNullOrBlank()) {
                        initialDraft.copy(
                            sharedDeviceIds = initialDraft.sharedDeviceIds + shareDeviceId,
                        )
                    } else {
                        initialDraft
                    }
                _vmState.update {
                    it.copy(
                        initialDraft = initialDraft,
                        draft = draft,
                        isIgnoreListLoadFailed = loadedIgnore.loadFailed,
                        ignoreListError = loadedIgnore.error,
                    )
                }
            }
        }

        val availableDevices =
            deviceRepository.getRemoteDevices().getOrElse { e ->
                Log.e(TAG, "Failed to load remote devices", e)
                // TODO: Change the general error to a more specific one
                emitEffect(FolderUiEffect.ShowToast(R.string.generic_error))
                emitEffect(FolderUiEffect.Finish(exitResultCode()))
                return@launch
            }

        val path = _vmState.value.draft.path
        knownRemoteDeviceIds = availableDevices.map { it.deviceID }.toSet()
        val writeAccess =
            when {
                path.isBlank() -> PathWriteAccess.UNCHECKED
                checkCanWrite(path) -> PathWriteAccess.READ_WRITE
                else -> PathWriteAccess.READ_ONLY
            }
        var coercedToSendOnly = false
        _vmState.update { current ->
            val reconciled =
                if (isRestored && !isCreateMode && baseFolder != null) {
                    reconcileRestoredDevices(current, baseFolder!!, availableDevices)
                } else {
                    current
                }
            val effectiveDraft =
                if (
                    writeAccess == PathWriteAccess.READ_ONLY &&
                        reconciled.isFolderTypeContainerEnabled
                ) {
                    coercedToSendOnly = reconciled.draft.folderType != FolderTypeUi.SEND_ONLY
                    reconciled.draft.copy(folderType = FolderTypeUi.SEND_ONLY)
                } else {
                    coercedToSendOnly = false
                    reconciled.draft
                }
            reconciled.copy(
                isLoading = false,
                draft = effectiveDraft,
                writeAccess = writeAccess,
                availableDevices = availableDevices,
            )
        }
        if (!isCreateMode && coercedToSendOnly) {
            emitEffect(FolderUiEffect.ShowToast(R.string.folder_path_readonly))
        }
    }

    private fun reconcileRestoredDevices(
        state: FolderVmState,
        serverFolder: FolderConfigDto,
        availableRemoteDevices: List<com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto>,
    ): FolderVmState {
        val initial = state.initialDraft ?: return state
        val draft = state.draft
        val remoteIds = availableRemoteDevices.map { it.deviceID }.toSet()
        val serverById =
            serverFolder.devices
                .filter { it.deviceID.isNotEmpty() }
                .associateBy { it.deviceID }
        // Prefer the explicit localDeviceId when available; fall back to serverFolder.devices only
        // if DeviceRepository could not resolve it so the local device entry is never dropped.
        val validIds = localDeviceId?.let { remoteIds + it } ?: (remoteIds + serverById.keys)

        var updatedInitialIds = initial.sharedDeviceIds.intersect(validIds)
        var updatedInitialPasswords = initial.devicePasswords.filterKeys { it in validIds }
        var updatedDraftIds = draft.sharedDeviceIds.intersect(validIds)
        var updatedDraftPasswords = draft.devicePasswords.filterKeys { it in validIds }

        val remoteCandidateIds = (remoteIds + updatedInitialIds + updatedDraftIds)
        for (deviceId in remoteCandidateIds) {
            if (deviceId !in validIds) continue
            val serverShared = serverById[deviceId]
            val initialShared = deviceId in initial.sharedDeviceIds
            val draftShared = deviceId in draft.sharedDeviceIds
            val initialPassword = initial.devicePasswords[deviceId].orEmpty()
            val draftPassword = draft.devicePasswords[deviceId].orEmpty()
            val hasLocalEdit =
                initialShared != draftShared || (draftShared && initialPassword != draftPassword)

            if (serverShared != null) {
                updatedInitialIds = updatedInitialIds + deviceId
                updatedInitialPasswords =
                    updatedInitialPasswords + (deviceId to serverShared.encryptionPassword)
            } else {
                updatedInitialIds = updatedInitialIds - deviceId
                updatedInitialPasswords = updatedInitialPasswords - deviceId
            }

            if (!hasLocalEdit) {
                if (serverShared != null) {
                    updatedDraftIds = updatedDraftIds + deviceId
                    updatedDraftPasswords =
                        updatedDraftPasswords + (deviceId to serverShared.encryptionPassword)
                } else {
                    updatedDraftIds = updatedDraftIds - deviceId
                    updatedDraftPasswords = updatedDraftPasswords - deviceId
                }
            }
        }

        return state.copy(
            initialDraft =
                initial.copy(
                    sharedDeviceIds = updatedInitialIds,
                    devicePasswords = updatedInitialPasswords,
                ),
            draft =
                draft.copy(
                    sharedDeviceIds = updatedDraftIds,
                    devicePasswords = updatedDraftPasswords,
                ),
        )
    }

    private fun createInitialDraft(args: FolderLaunchArgs): FolderDraft {
        val id = args.folderId?.takeIf { it.isNotBlank() } ?: generateRandomFolderId()
        return FolderDraft(
            id = id,
            label = args.folderLabel?.trim().orEmpty(),
            folderType =
                if (args.receiveEncrypted) FolderTypeUi.RECEIVE_ENCRYPTED
                else FolderTypeUi.SEND_RECEIVE,
            fsWatcherEnabled = true,
            paused = false,
            versioning = VersioningDraft(type = "trashcan", params = mapOf("cleanoutDays" to "14")),
            runScriptEnabled =
                sharedPreferences.getBoolean(
                    Constants.DYN_PREF_OBJECT_FOLDER_RUN_SCRIPT(id),
                    false,
                ),
            customSyncConditionsEnabled = false,
        )
    }

    private fun buildInitialDraft(dto: FolderConfigDto): FolderDraft =
        FolderDraft.fromDto(
            dto = dto,
            runScriptEnabled =
                sharedPreferences.getBoolean(
                    Constants.DYN_PREF_OBJECT_FOLDER_RUN_SCRIPT(dto.id),
                    false,
                ),
            customSyncConditionsEnabled =
                !launchArgs.isCreateMode &&
                    sharedPreferences.getBoolean(
                        Constants.DYN_PREF_OBJECT_CUSTOM_SYNC_CONDITIONS(
                            Constants.PREF_OBJECT_PREFIX_FOLDER + dto.id,
                        ),
                        false,
                    ),
        )

    private data class LoadedIgnoreList(
        val text: String,
        val loadFailed: Boolean,
        val error: String?,
    )

    private suspend fun loadIgnoreListText(
        folderId: String,
        folderPath: String,
    ): LoadedIgnoreList {
        val result = folderRepository.getFolderIgnoreList(folderId, folderPath)
        result.onFailure { e ->
            Log.e(
                TAG,
                "Failed to load ignore list (folderId='$folderId', path='$folderPath')",
                e,
            )
        }
        return if (result.isFailure) {
            LoadedIgnoreList(text = "", loadFailed = true, error = null)
        } else {
            val loaded = result.getOrNull()
            LoadedIgnoreList(
                text = loaded?.lines?.joinToString("\n").orEmpty(),
                loadFailed = false,
                error = loaded?.parseError,
            )
        }
    }

    private inline fun updateDraftIfEditable(transform: (FolderVmState) -> FolderVmState) {
        _vmState.update { state ->
            if (state.isLoading || state.isSaving) state else transform(state)
        }
    }

    private fun exitResultCode(
        hasPersistedChanges: Boolean = _vmState.value.hasPersistedChanges,
    ): Int =
        if (hasPersistedChanges) AppCompatActivity.RESULT_OK
        else AppCompatActivity.RESULT_CANCELED

    fun onIdChanged(rawId: String) {
        updateDraftIfEditable { state ->
            if (!state.isCreateMode) state else state.copy(draft = state.draft.copy(id = rawId))
        }
    }

    fun onLabelChanged(rawLabel: String) {
        updateDraftIfEditable { it.copy(draft = it.draft.copy(label = rawLabel)) }
    }

    fun onPathChanged(newPath: String, folderUri: Uri?) {
        checkWriteJob?.cancel()
        checkWriteJob = viewModelScope.launch {
            // After process death while in the folder picker, the activity result can arrive
            // before loadInitialData() finishes.
            initJob?.join()
            val currentBefore = _vmState.value
            if (currentBefore.isLoading || currentBefore.isSaving || !currentBefore.isCreateMode) {
                return@launch
            }
            _vmState.update {
                it.copy(
                    draft = it.draft.copy(path = newPath, folderUri = folderUri?.toString()),
                    writeAccess =
                        if (newPath.isBlank()) PathWriteAccess.UNCHECKED
                        else PathWriteAccess.CHECKING,
                )
            }
            if (newPath.isBlank()) return@launch

            val canWrite = checkCanWrite(newPath)
            _vmState.update { current ->
                if (current.draft.path != newPath) return@update current
                if (!canWrite) {
                    val nextDraft =
                        if (current.isFolderTypeContainerEnabled) {
                            current.draft.copy(folderType = FolderTypeUi.SEND_ONLY)
                        } else {
                            current.draft
                        }
                    current.copy(
                        writeAccess = PathWriteAccess.READ_ONLY,
                        draft = nextDraft,
                    )
                } else {
                    current.copy(writeAccess = PathWriteAccess.READ_WRITE)
                }
            }
        }
    }

    private suspend fun checkCanWrite(path: String): Boolean =
        path.isNotBlank() && writeCheckMutex.withLock { checkCanWriteToPath(path) }

    fun onDirectoryPicked(rawPath: String?) {
        val cleanPath = rawPath?.let { FileUtils.cutTrailingSlash(it) }.orEmpty()
        Log.v(TAG, "onDirectoryPicked: Got directory path '$cleanPath'")
        onPathChanged(cleanPath, folderUri = null)
    }

    fun onFsWatcherEnabledChanged(enabled: Boolean) {
        updateDraftIfEditable { it.copy(draft = it.draft.copy(fsWatcherEnabled = enabled)) }
    }

    fun onPausedChanged(paused: Boolean) {
        updateDraftIfEditable { it.copy(draft = it.draft.copy(paused = paused)) }
    }

    fun onIgnoreDeleteChanged(ignoreDelete: Boolean) {
        updateDraftIfEditable { it.copy(draft = it.draft.copy(ignoreDelete = ignoreDelete)) }
    }

    fun onCustomSyncConditionChanged(customSyncConditionsEnabled: Boolean) {
        updateDraftIfEditable {
            it.copy(
                draft = it.draft.copy(customSyncConditionsEnabled = customSyncConditionsEnabled),
            )
        }
    }

    fun onRunScriptChanged(runScriptEnabled: Boolean) {
        updateDraftIfEditable { it.copy(draft = it.draft.copy(runScriptEnabled = runScriptEnabled)) }
    }

    fun onVersioningChanged(type: String?, params: Map<String, String?>) {
        viewModelScope.launch {
            initJob?.join()
            updateDraftIfEditable { state ->
                val current = state.draft.versioning
                val updated =
                    if (type == "none" || type.isNullOrEmpty()) {
                        current.copy(type = "", params = emptyMap())
                    } else {
                        val cleanParams = buildMap {
                            params.forEach { (key, value) ->
                                if (value != null) put(key, value)
                            }
                        }
                        current.copy(type = type, params = cleanParams)
                    }
                state.copy(draft = state.draft.copy(versioning = updated))
            }
        }
    }

    fun onPullOrderChanged(newOrder: String?) {
        val pullOrder = PullOrderUi.fromApiValueOrNull(newOrder) ?: return
        viewModelScope.launch {
            initJob?.join()
            updateDraftIfEditable { it.copy(draft = it.draft.copy(pullOrder = pullOrder)) }
        }
    }

    fun onIgnoreListChanged(newText: String) {
        updateDraftIfEditable { state ->
            if (state.isIgnoreListLoadFailed) state
            else state.copy(draft = state.draft.copy(ignoreListText = newText))
        }
    }

    fun onDeviceToggled(deviceId: String, isShared: Boolean) {
        updateDraftIfEditable { state ->
            val updatedIds =
                if (isShared) state.draft.sharedDeviceIds + deviceId
                else state.draft.sharedDeviceIds - deviceId
            state.copy(draft = state.draft.copy(sharedDeviceIds = updatedIds))
        }
    }

    fun onDeviceEncryptionPasswordChanged(deviceId: String, newPassword: String) {
        updateDraftIfEditable { state ->
            val newDevicePasswords = state.draft.devicePasswords + (deviceId to newPassword)
            state.copy(draft = state.draft.copy(devicePasswords = newDevicePasswords))
        }
    }

    private fun deleteFolder() {
        val state = _vmState.value
        if (state.isCreateMode || state.isLoading || state.isSaving || saveJob?.isActive == true) {
            return
        }
        val folderId = state.initialDraft?.id?.takeIf { it.isNotBlank() } ?: return
        reloadDevicesJob?.cancel()
        setSavingState(true)

        saveJob = viewModelScope.launch {
            var didFinish = false
            try {
                val deleteResult = folderRepository.deleteFolder(folderId)
                if (deleteResult.isFailure) {
                    Log.e(
                        TAG,
                        "Failed to delete folder (folderId='$folderId')",
                        deleteResult.exceptionOrNull(),
                    )
                    // TODO: Change the general error to a more specific one
                    emitEffect(FolderUiEffect.ShowToast(R.string.generic_error))
                    return@launch
                }
                clearFolderPrefs(folderId)
                emitEffect(FolderUiEffect.Finish(AppCompatActivity.RESULT_OK))
                didFinish = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to delete folder (folderId='$folderId')", e)
                emitEffect(FolderUiEffect.ShowToast(R.string.generic_error))
            } finally {
                if (!didFinish) {
                    setSavingState(false)
                }
            }
        }
    }

    private fun clearFolderPrefs(folderId: String) {
        val objectPrefixAndId = Constants.PREF_OBJECT_PREFIX_FOLDER + folderId
        sharedPreferences.edit {
            remove(ShareActivity.PREF_FOLDER_SAVED_SUBDIRECTORY + folderId)
            remove(Constants.DYN_PREF_OBJECT_FOLDER_RUN_SCRIPT(folderId))
            remove(Constants.DYN_PREF_OBJECT_CUSTOM_SYNC_CONDITIONS(objectPrefixAndId))
            remove(Constants.DYN_PREF_OBJECT_SYNC_ON_WIFI(objectPrefixAndId))
            remove(Constants.DYN_PREF_OBJECT_USE_WIFI_SSID_WHITELIST(objectPrefixAndId))
            remove(Constants.DYN_PREF_OBJECT_SELECTED_WHITELIST_SSID(objectPrefixAndId))
            remove(Constants.DYN_PREF_OBJECT_SYNC_ON_METERED_WIFI(objectPrefixAndId))
            remove(Constants.DYN_PREF_OBJECT_SYNC_ON_MOBILE_DATA(objectPrefixAndId))
            remove(Constants.DYN_PREF_OBJECT_SYNC_ON_POWER_SOURCE(objectPrefixAndId))
            if (folderId == Constants.syncthingCameraFolderId) {
                // Remove consent to "Syncthing Camera" feature.
                putBoolean(Constants.PREF_ENABLE_SYNCTHING_CAMERA, false)
            }
        }
    }

    fun onFolderTypeClicked() {
        val state = _vmState.value
        if (state.isLoading || state.isSaving || state.writeAccess == PathWriteAccess.CHECKING) return
        if (!state.isFolderTypeContainerEnabled) return
        if (state.draft.path.isBlank()) {
            emitEffect(FolderUiEffect.ShowToast(R.string.folder_path_required))
            return
        }
        if (state.writeAccess == PathWriteAccess.READ_ONLY) {
            emitEffect(FolderUiEffect.ShowToast(R.string.folder_path_readonly))
            return
        }
        emitEffect(FolderUiEffect.OpenFolderTypeDialog(state.draft.folderType.apiValue))
    }

    fun onFolderTypeSelected(newType: String?) {
        val newFolderType = FolderTypeUi.fromApiValueOrNull(newType) ?: return
        viewModelScope.launch {
            initJob?.join()
            checkWriteJob?.join()
            val state = _vmState.value
            if (
                state.isLoading ||
                    state.isSaving ||
                    state.writeAccess == PathWriteAccess.CHECKING ||
                    !state.isFolderTypeContainerEnabled
            ) {
                return@launch
            }
            if (
                state.writeAccess == PathWriteAccess.READ_ONLY &&
                    newFolderType != FolderTypeUi.SEND_ONLY
            ) {
                emitEffect(FolderUiEffect.ShowToast(R.string.folder_path_readonly))
                return@launch
            }
            if (state.draft.folderType == newFolderType) return@launch

            // Disallow switching existing folder's type to receiveEncrypted.
            // SyncthingNative also does this. Posting a wrong config will result in http code 500.
            if (!state.isCreateMode && newFolderType == FolderTypeUi.RECEIVE_ENCRYPTED) {
                emitEffect(
                    FolderUiEffect.ShowToast(
                        R.string.folder_type_switch_to_receive_encrypted_not_allowed,
                    ),
                )
                return@launch
            }
            updateDraftIfEditable { it.copy(draft = it.draft.copy(folderType = newFolderType)) }
        }
    }

    fun onSafFolderSelected(uri: Uri?, formattedPath: String?) {
        if (uri == null) return
        if (formattedPath.isNullOrBlank() || formattedPath == File.separator) {
            onPathChanged("", folderUri = null)
            emitEffect(FolderUiEffect.ShowToast(R.string.toast_invalid_folder_selected))
            return
        }
        val cleanPath = FileUtils.cutTrailingSlash(formattedPath).orEmpty()
        Log.v(TAG, "onSafFolderSelected: Got directory path '$cleanPath'")
        onPathChanged(cleanPath, folderUri = uri)
    }

    fun onDeleteClicked() {
        val state = _vmState.value
        if (state.isCreateMode || state.isLoading || state.isSaving) return
        _vmState.update { it.copy(activeDialog = FolderDialog.DELETE) }
    }

    fun onDeleteConfirmed() {
        if (_vmState.value.isSaving) return
        _vmState.update { it.copy(activeDialog = null) }
        deleteFolder()
    }

    fun onDiscardConfirmed() {
        if (_vmState.value.isSaving) return
        _vmState.update { it.copy(activeDialog = null) }
        emitEffect(FolderUiEffect.Finish(exitResultCode()))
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
                emitEffect(FolderUiEffect.Finish(AppCompatActivity.RESULT_OK))
            } else {
                emitEffect(FolderUiEffect.NavigateBack)
            }
            return
        }
        if (state.hasUnsavedChanges) {
            _vmState.update { it.copy(activeDialog = FolderDialog.DISCARD) }
        } else if (state.hasPersistedChanges) {
            emitEffect(FolderUiEffect.Finish(AppCompatActivity.RESULT_OK))
        } else {
            emitEffect(FolderUiEffect.NavigateBack)
        }
    }

    private fun emitEffect(effect: FolderUiEffect) {
        _effects.trySend(effect)
    }

    fun save() {
        val current = _vmState.value
        if (current.isLoading || current.isSaving || saveJob?.isActive == true) return

        if (current.draft.id.isBlank()) {
            emitEffect(FolderUiEffect.ShowToast(R.string.folder_id_required))
            return
        }
        if (current.draft.label.isBlank()) {
            emitEffect(FolderUiEffect.ShowToast(R.string.folder_label_required))
            return
        }
        val hasChangesToSave = current.isCreateMode || current.hasUnsavedChanges
        if (!hasChangesToSave) {
            emitEffect(FolderUiEffect.Finish(exitResultCode()))
            return
        }
        if (checkWriteJob?.isActive != true && current.draft.path.isBlank()) {
            emitEffect(FolderUiEffect.ShowToast(R.string.folder_path_required))
            return
        }

        val writeCheckWasActive = checkWriteJob?.isActive == true
        val folderTypeBeforeWriteCheck = current.draft.folderType
        reloadDevicesJob?.cancel()
        setSavingState(true)
        saveJob = viewModelScope.launch {
            var didFinish = false
            try {
                checkWriteJob?.join()
                val snapshot = _vmState.value
                val draft = snapshot.draft
                if (
                    writeCheckWasActive &&
                        snapshot.isCreateMode &&
                        snapshot.writeAccess == PathWriteAccess.READ_ONLY &&
                        snapshot.isFolderTypeContainerEnabled &&
                        folderTypeBeforeWriteCheck != FolderTypeUi.SEND_ONLY
                ) {
                    emitEffect(FolderUiEffect.ShowToast(R.string.folder_path_readonly))
                    return@launch
                }
                if (draft.id.isBlank()) {
                    emitEffect(FolderUiEffect.ShowToast(R.string.folder_id_required))
                    return@launch
                }
                if (draft.label.isBlank()) {
                    emitEffect(FolderUiEffect.ShowToast(R.string.folder_label_required))
                    return@launch
                }
                if (draft.path.isBlank()) {
                    emitEffect(FolderUiEffect.ShowToast(R.string.folder_path_required))
                    return@launch
                }

                if (snapshot.isCreateMode) {
                    preCreateFolderStruct(draft.folderUri?.toUri(), draft.path)
                    val addResult = folderRepository.addFolder(draft.toCreateFolderConfigDto())
                    if (addResult.isFailure) {
                        Log.e(
                            TAG,
                            "Failed to add folder (folderId='${draft.id}')",
                            addResult.exceptionOrNull(),
                        )
                        // TODO: Change the general error to a more specific one
                        emitEffect(FolderUiEffect.ShowToast(R.string.generic_error))
                        return@launch
                    }
                    saveRunScriptPref(draft)

                    emitEffect(FolderUiEffect.SendSyncTrigger)
                    emitEffect(FolderUiEffect.Finish(AppCompatActivity.RESULT_OK))
                    didFinish = true
                    return@launch
                }

                // Edit mode
                val base = baseFolder ?: return@launch
                val needConfigUpdate = snapshot.hasFolderConfigChanges
                val needPrefsUpdate = snapshot.hasFolderPrefsChanges
                val needIgnoreUpdate = snapshot.hasIgnoreListChanges

                if (needConfigUpdate) {
                    val updatedDto = draft.applyTo(base)
                    val updateResult = folderRepository.updateFolder(updatedDto)
                    if (updateResult.isFailure) {
                        Log.e(
                            TAG,
                            "Failed to update folder (folderId='${draft.id}')",
                            updateResult.exceptionOrNull(),
                        )
                        // TODO: Change the general error to a more specific one
                        emitEffect(FolderUiEffect.ShowToast(R.string.generic_error))
                        return@launch
                    }
                    commitSavedFolderConfig(updatedDto, draft)
                }

                if (needPrefsUpdate) {
                    saveEditPrefs(base.id, draft)
                    commitSavedPrefs(draft)
                }

                if (!needIgnoreUpdate) {
                    emitEffect(FolderUiEffect.Finish(AppCompatActivity.RESULT_OK))
                    didFinish = true
                    return@launch
                }

                // We have changes in ignoreList
                val ignoreResult =
                    folderRepository.saveFolderIgnoreList(
                        base.id,
                        draft.path,
                        draft.ignoreListText,
                    )
                if (ignoreResult.isFailure) {
                    Log.e(
                        TAG,
                        "Failed to save ignore list (folderId='${base.id}', path='${draft.path}')",
                        ignoreResult.exceptionOrNull(),
                    )
                    // TODO: Change the general error to a more specific one (e.g.
                    // folder_ignore_list_save_failed)
                    emitEffect(FolderUiEffect.ShowToast(R.string.generic_error))
                    return@launch
                }

                emitEffect(FolderUiEffect.Finish(AppCompatActivity.RESULT_OK))
                didFinish = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save folder", e)
                emitEffect(FolderUiEffect.ShowToast(R.string.generic_error))
            } finally {
                if (!didFinish) {
                    setSavingState(false)
                }
            }
        }
    }

    fun setSavingState(isSaving: Boolean) {
        _vmState.update { it.copy(isSaving = isSaving) }
    }

    private fun saveRunScriptPref(draft: FolderDraft) {
        sharedPreferences.edit {
            putBoolean(
                Constants.DYN_PREF_OBJECT_FOLDER_RUN_SCRIPT(draft.id),
                draft.runScriptEnabled,
            )
        }
    }

    private fun saveEditPrefs(folderId: String, draft: FolderDraft) {
        sharedPreferences.edit {
            putBoolean(
                Constants.DYN_PREF_OBJECT_FOLDER_RUN_SCRIPT(folderId),
                draft.runScriptEnabled,
            )
            putBoolean(
                Constants.DYN_PREF_OBJECT_CUSTOM_SYNC_CONDITIONS(
                    Constants.PREF_OBJECT_PREFIX_FOLDER + folderId,
                ),
                draft.customSyncConditionsEnabled,
            )
        }
    }

    /**
     * Moves [submittedDraft] config fields into [FolderVmState.initialDraft] while keeping the
     * previous prefs and `ignoreListText` baseline, since only the folder config was saved so far.
     */
    private fun commitSavedFolderConfig(
        updatedFolder: FolderConfigDto,
        submittedDraft: FolderDraft,
    ) {
        baseFolder = updatedFolder
        _vmState.update { state ->
            val previousBaseline = state.initialDraft ?: submittedDraft
            val newBaseline =
                submittedDraft.copy(
                    runScriptEnabled = previousBaseline.runScriptEnabled,
                    customSyncConditionsEnabled = previousBaseline.customSyncConditionsEnabled,
                    ignoreListText = previousBaseline.ignoreListText,
                )
            state.copy(initialDraft = newBaseline, hasPersistedChanges = true)
        }
    }

    private fun commitSavedPrefs(submittedDraft: FolderDraft) {
        _vmState.update { state ->
            val previousBaseline = state.initialDraft ?: return@update state
            state.copy(
                initialDraft =
                    previousBaseline.copy(
                        runScriptEnabled = submittedDraft.runScriptEnabled,
                        customSyncConditionsEnabled = submittedDraft.customSyncConditionsEnabled,
                    ),
                hasPersistedChanges = true,
            )
        }
    }

    suspend fun preCreateFolderStruct(
        uriFolderRoot: Uri?,
        absolutePath: String,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) {
        withContext(ioDispatcher) {
            /**
             * Normally, syncthing takes care of creating the ".stfolder" marker. This fails on
             * Android 5+ if the syncthing binary only has readonly access on the path and the user
             * tries to configure a sendOnly folder. To fix this, we'll precreate the marker using
             * java code.
             */
            val FOLDER_MARKER_DIR_NAME = Folder().markerName
            val strFolderMarkerPath = absolutePath + File.separator + FOLDER_MARKER_DIR_NAME

            /**
             * Name of the dummy file created within the marker directory. Creating the file is a
             * workaround for issue where manufacturer specific cleaning routines silently wipe out
             * empty directories like the marker directory.
             */
            val DO_NOT_DELETE_FILE_NAME = "DO_NOT_DELETE"
            val strDoNotDeleteFile = strFolderMarkerPath + File.separator + DO_NOT_DELETE_FILE_NAME

            /**
             * Precreate .stversions directory so we can put ".nomedia" in place to keep the gallery
             * clean.
             */
            val strStVersionsPath = absolutePath + File.separator + Constants.FOLDER_NAME_STVERSIONS
            val strStVersionsNoMediaFile = strStVersionsPath + File.separator + ".nomedia"

            if (uriFolderRoot != null) {
                try {
                    // Derive DocumentFile handle from SAF tree Uri where we have write access.
                    val dfFolder = fromTreeUri(uriFolderRoot)
                    if (dfFolder != null) {
                        // Create ".stfolder" directory.
                        val dfFolderMarkerDir =
                            FileUtils.safCreateDirectory(dfFolder, FOLDER_MARKER_DIR_NAME)
                        if (dfFolderMarkerDir != null) {
                            // Create ".stfolder/DO_NOT_DELETE.txt" file.
                            safCreateFile(
                                dfFolderMarkerDir,
                                "$DO_NOT_DELETE_FILE_NAME.txt",
                                DO_NOT_DELETE_FILE_NAME,
                            )
                        }

                        // Create ".stversions" directory.
                        val dfStVersionsDir =
                            FileUtils.safCreateDirectory(dfFolder, Constants.FOLDER_NAME_STVERSIONS)
                        if (dfStVersionsDir != null) {
                            // Create ".stversions/.nomedia" file.
                            safCreateFile(dfStVersionsDir, ".nomedia", "")
                        }
                        return@withContext
                    }
                    Log.w(
                        TAG,
                        "preCreateFolderStruct: fromTreeUri returned null; falling back to absolute path.",
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Transient SAF grant can be lost after process death; fall back to File API.
                    Log.e(
                        TAG,
                        "preCreateFolderStruct: SAF creation failed; falling back to absolute path.",
                        e,
                    )
                }
            } else {
                Log.w(TAG, "preCreateFolderStruct: uriFolderRoot == null. Using absolute path.")
            }

            try {
                // ".stfolder"
                File(strFolderMarkerPath).mkdirs()
                if (File(strDoNotDeleteFile).createNewFile()) {
                    FileWriter(strDoNotDeleteFile).use { writer ->
                        writer.write(DO_NOT_DELETE_FILE_NAME)
                    }
                }

                // ".stversions"
                File(strStVersionsPath).mkdirs()
                File(strStVersionsNoMediaFile).createNewFile()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "preCreateFolderStruct: Failed to create using absolute path.", e)
            }
        }
    }

    fun reloadDevices() {
        reloadDevicesJob?.cancel()
        reloadDevicesJob = viewModelScope.launch {
            initJob?.join()
            val state = _vmState.value
            if (state.isLoading || state.isSaving || saveJob?.isActive == true) {
                return@launch
            }
            val devices =
                deviceRepository.getRemoteDevices().getOrElse { e ->
                    // TODO: Change the general error to a more specific one
                    Log.e(TAG, "Failed to reload remote devices", e)
                    emitEffect(FolderUiEffect.ShowToast(R.string.generic_error))
                    return@launch
                }
            val postState = _vmState.value
            if (postState.isLoading || postState.isSaving || saveJob?.isActive == true) {
                return@launch
            }
            val remoteIds = devices.map { it.deviceID }.toSet()
            val deletedRemoteIds = knownRemoteDeviceIds - remoteIds
            knownRemoteDeviceIds = remoteIds
            _vmState.update { current ->
                val keptIds =
                    if (current.isCreateMode) {
                        remoteIds
                    } else {
                        localDeviceId?.let { remoteIds + it }
                            ?: run {
                                val localOrServerIds =
                                    baseFolder?.devices
                                        ?.map { it.deviceID }
                                        ?.filter { it.isNotEmpty() }
                                        ?.toSet()
                                        .orEmpty()
                                (remoteIds + localOrServerIds) - deletedRemoteIds
                            }
                    }
                val updatedInitial =
                    current.initialDraft?.let { initial ->
                        initial.copy(
                            sharedDeviceIds = initial.sharedDeviceIds.intersect(keptIds),
                            devicePasswords = initial.devicePasswords.filterKeys { it in keptIds },
                        )
                    }
                val updatedDraft =
                    current.draft.copy(
                        sharedDeviceIds = current.draft.sharedDeviceIds.intersect(keptIds),
                        devicePasswords = current.draft.devicePasswords.filterKeys { it in keptIds },
                    )
                current.copy(
                    availableDevices = devices,
                    initialDraft = updatedInitial,
                    draft = updatedDraft,
                )
            }
        }
    }

    companion object {
        fun factory(
            sharedPreferences: SharedPreferences,
            launchArgs: FolderLaunchArgs,
            folderRepository: FolderRepository,
            deviceRepository: DeviceRepository,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app =
                    checkNotNull(this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY])
                FolderViewModel(
                    savedStateHandle = createSavedStateHandle(),
                    sharedPreferences = sharedPreferences,
                    fromTreeUri = { treeUri -> DocumentFile.fromTreeUri(app, treeUri) },
                    safCreateFile = { parent, name, content ->
                        FileUtils.safCreateFile(app, parent, name, content)
                    },
                    launchArgs = launchArgs,
                    checkCanWriteToPath = { path ->
                        withContext(Dispatchers.IO) { Util.nativeBinaryCanWriteToPath(app, path) }
                    },
                    folderRepository = folderRepository,
                    deviceRepository = deviceRepository,
                )
            }
        }
    }
}
