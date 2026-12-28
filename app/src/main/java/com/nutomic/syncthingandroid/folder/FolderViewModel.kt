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
import java.io.File
import java.io.FileWriter
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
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
    private val writeCheckMutex = Mutex()
    private var baseFolder: FolderConfigDto? = null

    init {
        val restored = FolderSavedState.restore(savedStateHandle)
        if (restored != null) {
            _vmState.update {
                it.copy(
                    initialDraft = restored.initialDraft,
                    draft = restored.draft,
                    activeDialog = restored.activeDialog,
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
                    emitEffect(FolderUiEffect.Finish(AppCompatActivity.RESULT_CANCELED))
                    return@launch
                }

            if (foundFolder == null) {
                Log.w(TAG, "Folder not found (folderId='$targetId'), maybe it was deleted")
                emitEffect(FolderUiEffect.Finish(AppCompatActivity.RESULT_CANCELED))
                return@launch
            }

            baseFolder = foundFolder

            if (!isRestored) {
                val ignoreListText = loadIgnoreListText(foundFolder.id, foundFolder.path)
                val initialDraft =
                    buildInitialDraft(foundFolder).copy(ignoreListText = ignoreListText)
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
        }

        val availableDevices =
            deviceRepository.getRemoteDevices().getOrElse { e ->
                Log.e(TAG, "Failed to load remote devices", e)
                // TODO: Change the general error to a more specific one
                emitEffect(FolderUiEffect.ShowToast(R.string.generic_error))
                emitEffect(FolderUiEffect.Finish(AppCompatActivity.RESULT_CANCELED))
                return@launch
            }

        val path = _vmState.value.draft.path
        val writeAccess =
            when {
                path.isBlank() -> PathWriteAccess.UNCHECKED
                checkCanWrite(path) -> PathWriteAccess.READ_WRITE
                else -> PathWriteAccess.READ_ONLY
            }
        _vmState.update { current ->
            val effectiveDraft =
                if (writeAccess == PathWriteAccess.READ_ONLY) {
                    current.draft.copy(folderType = FolderTypeUi.SEND_ONLY)
                } else {
                    current.draft
                }
            current.copy(
                isLoading = false,
                draft = effectiveDraft,
                writeAccess = writeAccess,
                availableDevices = availableDevices,
            )
        }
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

    private suspend fun loadIgnoreListText(folderId: String, folderPath: String): String {
        return folderRepository
            .getFolderIgnoreList(folderId, folderPath)
            .onFailure { e ->
                // TODO: disable ignore list field / show error state in UI
                Log.e(
                    TAG,
                    "Failed to load ignore list (folderId='$folderId', path='$folderPath')",
                    e,
                )
            }
            .getOrNull()
            ?.joinToString("\n")
            .orEmpty()
    }

    fun onIdChanged(rawId: String) {
        _vmState.update { it.copy(draft = it.draft.copy(id = rawId)) }
    }

    fun onLabelChanged(rawLabel: String) {
        _vmState.update { it.copy(draft = it.draft.copy(label = rawLabel)) }
    }

    fun onPathChanged(newPath: String, folderUri: Uri?) {
        checkWriteJob?.cancel()
        checkWriteJob = viewModelScope.launch {
            // After process death while in the folder picker, the activity result can arrive
            // before loadInitialData() finishes.
            initJob?.join()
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
                    current.copy(
                        writeAccess = PathWriteAccess.READ_ONLY,
                        draft = current.draft.copy(folderType = FolderTypeUi.SEND_ONLY),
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
        _vmState.update { it.copy(draft = it.draft.copy(fsWatcherEnabled = enabled)) }
    }

    fun onPausedChanged(paused: Boolean) {
        _vmState.update { it.copy(draft = it.draft.copy(paused = paused)) }
    }

    fun onIgnoreDeleteChanged(ignoreDelete: Boolean) {
        _vmState.update { it.copy(draft = it.draft.copy(ignoreDelete = ignoreDelete)) }
    }

    fun onCustomSyncConditionChanged(customSyncConditionsEnabled: Boolean) {
        _vmState.update {
            it.copy(
                draft = it.draft.copy(customSyncConditionsEnabled = customSyncConditionsEnabled),
            )
        }
    }

    fun onRunScriptChanged(runScriptEnabled: Boolean) {
        _vmState.update { it.copy(draft = it.draft.copy(runScriptEnabled = runScriptEnabled)) }
    }

    fun onVersioningChanged(type: String?, params: Map<String, String?>) {
        _vmState.update { state ->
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

    fun onPullOrderChanged(newOrder: String?) {
        val pullOrder = PullOrderUi.fromApiValueOrNull(newOrder) ?: return
        _vmState.update { it.copy(draft = it.draft.copy(pullOrder = pullOrder)) }
    }

    fun onIgnoreListChanged(newText: String) {
        _vmState.update { it.copy(draft = it.draft.copy(ignoreListText = newText)) }
    }

    fun onDeviceToggled(deviceId: String, isShared: Boolean) {
        _vmState.update { state ->
            val updatedIds =
                if (isShared) state.draft.sharedDeviceIds + deviceId
                else state.draft.sharedDeviceIds - deviceId
            state.copy(draft = state.draft.copy(sharedDeviceIds = updatedIds))
        }
    }

    fun onDeviceEncryptionPasswordChanged(deviceId: String, newPassword: String) {
        _vmState.update { state ->
            val newDevicePasswords = state.draft.devicePasswords + (deviceId to newPassword)
            state.copy(draft = state.draft.copy(devicePasswords = newDevicePasswords))
        }
    }

    private fun deleteFolder() {
        if (_vmState.value.isLoading || _vmState.value.isSaving || saveJob?.isActive == true) return
        val folderId = _vmState.value.initialDraft?.id?.takeIf { it.isNotBlank() } ?: return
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
                emitEffect(FolderUiEffect.Finish())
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
        if (state.isLoading || state.writeAccess == PathWriteAccess.CHECKING) return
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
        if (_vmState.value.draft.folderType == newFolderType) return

        // Disallow switching existing folder's type to receiveEncrypted.
        // SyncthingNative also does this. Posting a wrong config will result in http code 500.
        if (!_vmState.value.isCreateMode && newFolderType == FolderTypeUi.RECEIVE_ENCRYPTED) {
            emitEffect(
                FolderUiEffect.ShowToast(
                    R.string.folder_type_switch_to_receive_encrypted_not_allowed,
                ),
            )
            return
        }
        _vmState.update { it.copy(draft = it.draft.copy(folderType = newFolderType)) }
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
        if (_vmState.value.isLoading || _vmState.value.isSaving) return
        _vmState.update { it.copy(activeDialog = FolderDialog.DELETE) }
    }

    fun onDeleteConfirmed() {
        _vmState.update { it.copy(activeDialog = null) }
        deleteFolder()
    }

    fun onDiscardConfirmed() {
        _vmState.update { it.copy(activeDialog = null) }
        emitEffect(FolderUiEffect.Finish(AppCompatActivity.RESULT_CANCELED))
    }

    fun onDialogDismissed() {
        if (_vmState.value.activeDialog == null) return
        _vmState.update { it.copy(activeDialog = null) }
    }

    fun onBackPressed() {
        if (_vmState.value.isSaving) return
        if (_vmState.value.isLoading) {
            emitEffect(FolderUiEffect.NavigateBack)
            return
        }
        if (hasUnsavedChanges) {
            _vmState.update { it.copy(activeDialog = FolderDialog.DISCARD) }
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
            emitEffect(FolderUiEffect.Finish(AppCompatActivity.RESULT_CANCELED))
            return
        }
        if (checkWriteJob?.isActive != true && current.draft.path.isBlank()) {
            emitEffect(FolderUiEffect.ShowToast(R.string.folder_path_required))
            return
        }

        setSavingState(true)
        saveJob = viewModelScope.launch {
            var didFinish = false
            try {
                checkWriteJob?.join()
                val draft = _vmState.value.draft
                if (draft.path.isBlank()) {
                    emitEffect(FolderUiEffect.ShowToast(R.string.folder_path_required))
                    return@launch
                }

                if (_vmState.value.isCreateMode) {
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
                val updatedDto = draft.applyTo(base)
                val hasIgnoreListChanges =
                    _vmState.value.initialDraft?.ignoreListText != draft.ignoreListText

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
                saveEditPrefs(draft)

                if (!hasIgnoreListChanges) {
                    emitEffect(FolderUiEffect.Finish(AppCompatActivity.RESULT_OK))
                    didFinish = true
                    return@launch
                }

                // We have changes in ignoreList
                val ignoreResult =
                    folderRepository.saveFolderIgnoreList(
                        draft.id,
                        draft.path,
                        draft.ignoreListText,
                    )
                if (ignoreResult.isFailure) {
                    Log.e(
                        TAG,
                        "Failed to save ignore list (folderId='${draft.id}', path='${draft.path}')",
                        ignoreResult.exceptionOrNull(),
                    )
                    commitSavedFolderConfig(updatedDto, draft)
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

    private fun saveEditPrefs(draft: FolderDraft) {
        sharedPreferences.edit {
            putBoolean(
                Constants.DYN_PREF_OBJECT_FOLDER_RUN_SCRIPT(draft.id),
                draft.runScriptEnabled,
            )
            putBoolean(
                Constants.DYN_PREF_OBJECT_CUSTOM_SYNC_CONDITIONS(
                    Constants.PREF_OBJECT_PREFIX_FOLDER + draft.id,
                ),
                draft.customSyncConditionsEnabled,
            )
        }
    }

    /**
     * Moves [submittedDraft] into [FolderVmState.initialDraft] while keeping the previous
     * `ignoreListText`, since the folder config was saved but `.stignore` was not.
     */
    private fun commitSavedFolderConfig(
        updatedFolder: FolderConfigDto,
        submittedDraft: FolderDraft,
    ) {
        baseFolder = updatedFolder
        _vmState.update { state ->
            val persistedIgnoreList = state.initialDraft?.ignoreListText.orEmpty()
            val newBaseline = submittedDraft.copy(ignoreListText = persistedIgnoreList)
            state.copy(initialDraft = newBaseline)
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

            // Fall back to classic API if uriFolderRoot is missing. E.g. in case
            // FolderPickerActivity was used which only returns an absolute path.
            if (uriFolderRoot == null) {
                Log.w(TAG, "preCreateFolderStruct: uriFolderRoot == null. Using absolute path.")
                try {
                    // ".stfolder"
                    File(strFolderMarkerPath).mkdirs()
                    if (File(strDoNotDeleteFile).createNewFile()) {
                        val writer = FileWriter(strDoNotDeleteFile)
                        writer.write(DO_NOT_DELETE_FILE_NAME)
                        writer.close()
                    }

                    // ".stversions"
                    File(strStVersionsPath).mkdirs()
                    File(strStVersionsNoMediaFile).createNewFile()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "preCreateFolderStruct: Failed to create using absolute path.", e)
                }
                return@withContext
            }

            // Derive DocumentFile handle from SAF tree Uri where we have write access.
            val dfFolder = fromTreeUri(uriFolderRoot)

            // Create ".stfolder" directory.
            val dfFolderMarkerDir = FileUtils.safCreateDirectory(dfFolder, FOLDER_MARKER_DIR_NAME)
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
        }
    }

    fun reloadDevices() {
        viewModelScope.launch {
            initJob?.join()
            val devices =
                deviceRepository.getRemoteDevices().getOrElse { e ->
                    // TODO: Change the general error to a more specific one
                    Log.e(TAG, "Failed to reload remote devices", e)
                    emitEffect(FolderUiEffect.ShowToast(R.string.generic_error))
                    return@launch
                }
            _vmState.update { it.copy(availableDevices = devices) }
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
