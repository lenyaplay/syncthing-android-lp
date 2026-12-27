package com.nutomic.syncthingandroid.folder

import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.util.Consumer
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.model.Device
import com.nutomic.syncthingandroid.model.Folder
import com.nutomic.syncthingandroid.model.SharedWithDevice
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.service.RestApi
import com.nutomic.syncthingandroid.util.ConfigRouter
import com.nutomic.syncthingandroid.util.FileUtils
import com.nutomic.syncthingandroid.util.Util
import java.io.File
import java.io.FileWriter
import java.util.regex.Pattern
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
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
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

private const val FOLDER_ID_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789"

@JvmOverloads
fun generateRandomFolderId(random: Random = Random.Default): String =
    buildString(11) {
        repeat(10) { i ->
            if (i == 5) append('-')
            append(FOLDER_ID_CHARS.random(random))
        }
    }

private const val TAG = "FolderViewModel"
private const val SAVED_STATE_KEY = "folder_saved_state_provider"
private const val KEY_SAVED_STATE_JSON = "folder_saved_state_json"

private val savedStateJson = Json {
    ignoreUnknownKeys = true
}

class FolderViewModel(
    private val savedStateHandle: SavedStateHandle,
    private val sharedPreferences: SharedPreferences,
    private val configRouter: ConfigRouter,
    private val fromTreeUri: (treeUri: Uri) -> DocumentFile?,
    private val safCreateFile:
        (parentFolder: DocumentFile, fileNameAndExtension: String, content: String) -> Unit,
    initialCreateMode: Boolean,
    private val checkCanWriteToPath: (path: String) -> Boolean,
) : ViewModel() {
    private var isInitialized = false
    private val _effects = Channel<FolderUiEffect>(Channel.BUFFERED)
    val effects: Flow<FolderUiEffect> = _effects.receiveAsFlow()
    private val _vmState =
        MutableStateFlow(
            FolderVmState(
                isLoading = true,
                isCreateMode = initialCreateMode,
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

    val isCreateMode: Boolean
        get() = _vmState.value.isCreateMode

    private var folder: Folder = Folder()

    init {
        restoreSavedState()
        savedStateHandle.setSavedStateProvider(SAVED_STATE_KEY) {
            val saved = _vmState.value.toSavedState() ?: return@setSavedStateProvider Bundle.EMPTY
            Bundle(1).apply {
                putString(KEY_SAVED_STATE_JSON, savedStateJson.encodeToString(saved))
            }
        }
    }

    private fun restoreSavedState() {
        val json =
            savedStateHandle.get<Bundle>(SAVED_STATE_KEY)?.getString(KEY_SAVED_STATE_JSON) ?: return
        val restored =
            runCatching { savedStateJson.decodeFromString<FolderSavedState>(json) }
                .onFailure { Log.w(TAG, "Failed to restore FolderSavedState", it) }
                .getOrNull() ?: return

        _vmState.update {
            it.copy(
                hasInitialData = true,
                initialDraft = restored.initialDraft,
                draft = restored.draft,
                activeDialog = restored.activeDialog,
            )
        }
    }

    fun setInitialFolder(folder: Folder) {
        this.folder = folder
        val existingDevices =
            folder.sharedWithDevices.orEmpty().filter { !it.deviceID.isNullOrEmpty() }
        val initialDraft =
            FolderDraft(
                id = folder.id.orEmpty(),
                label = folder.label.orEmpty(),
                fsWatcherEnabled = folder.fsWatcherEnabled,
                folderType = FolderTypeUi.fromApiValueOrDefault(folder.type),
                sharedDeviceIds = existingDevices.map { it.deviceID }.toSet(),
                devicePasswords =
                    existingDevices.associate { it.deviceID to it.encryptionPassword.orEmpty() },
                versioning = VersioningDraft.fromModel(folder.versioning),
                pullOrder = PullOrderUi.fromApiValueOrDefault(folder.order),
                path = folder.path.orEmpty(),
                ignoreDelete = folder.ignoreDelete,
                paused = folder.paused,
                runScriptEnabled =
                    sharedPreferences.getBoolean(
                        Constants.DYN_PREF_OBJECT_FOLDER_RUN_SCRIPT(
                            folder.id,
                        ),
                        false,
                    ),
                customSyncConditionsEnabled =
                    !isCreateMode &&
                        sharedPreferences.getBoolean(
                            Constants.DYN_PREF_OBJECT_CUSTOM_SYNC_CONDITIONS(
                                Constants.PREF_OBJECT_PREFIX_FOLDER + folder.id,
                            ),
                            false,
                        ),
            )
        _vmState.update {
            it.copy(
                initialDraft = initialDraft,
                draft = initialDraft,
                hasInitialData = true
            )
        }
        checkPathWriteAccess()
    }

    fun initialize(
        folderId: String?,
        folderLabel: String?,
        receiveEncrypted: Boolean,
        shareDeviceId: String?,
        restApi: RestApi?,
    ) {
        if (isInitialized) return
        isInitialized = true

        val state = _vmState.value
        // After process death
        if (state.hasInitialData) {
            val baseFolder = if (state.isCreateMode) {
                initFolder(state.initialDraft.id, state.initialDraft.label, receiveEncrypted)
            } else {
                findFolderForEdit(state.initialDraft.id)
            }
            if (baseFolder == null) {
                emitEffect(FolderUiEffect.Finish(AppCompatActivity.RESULT_CANCELED))
                return
            }
            this.folder = baseFolder
            checkPathWriteAccess()
            reloadDevices(restApi)
            _vmState.update { it.copy(isLoading = false) }
            return
        }

        if (_vmState.value.isCreateMode) {
            Log.d(TAG, "Initializing create mode ...")
            val folder = initFolder(folderId, folderLabel, receiveEncrypted)
            setInitialFolder(folder)
        } else {
            Log.d(TAG, "Initializing edit mode: folder.id=$folderId")
            val foundFolder = findFolderForEdit(folderId)
            if (foundFolder == null) {
                Log.w(TAG, "Folder not found in API update, maybe it was deleted?")
                emitEffect(FolderUiEffect.Finish(AppCompatActivity.RESULT_CANCELED))
                return
            }
            setInitialFolder(foundFolder)
            configRouter.getFolderIgnoreList(null, foundFolder) { folderIgnoreList ->
                onIgnoreListLoaded(folderIgnoreList?.ignore?.asList())
            }
        }

        if (!shareDeviceId.isNullOrBlank()) {
            _vmState.update { current ->
                val newSharedDevices = current.draft.sharedDeviceIds + shareDeviceId
                current.copy(draft = current.draft.copy(sharedDeviceIds = newSharedDevices))
            }
        }

        reloadDevices(restApi)
        _vmState.update { it.copy(isLoading = false) }
    }

    fun onIdChanged(rawId: String) {
        _vmState.update { it.copy(draft = it.draft.copy(id = rawId)) }
    }

    fun onLabelChanged(rawLabel: String) {
        _vmState.update { it.copy(draft = it.draft.copy(label = rawLabel)) }
    }

    fun onPathChanged(newPath: String, folderUri: Uri?) {
        _vmState.update {
            it.copy(draft = it.draft.copy(path = newPath, folderUri = folderUri?.toString()))
        }
        checkPathWriteAccess()
    }

    fun onDirectoryPicked(rawPath: String?) {
        val cleanPath = rawPath?.let { FileUtils.cutTrailingSlash(it) }.orEmpty()
        Log.v(TAG, "onDirectoryPicked: Got directory path '$cleanPath'")
        onPathChanged(cleanPath, folderUri = null)
    }

    private fun checkPathWriteAccess() {
        val path = _vmState.value.draft.path
        if (path.isBlank()) {
            _vmState.update { it.copy(canWriteToPath = false) }
            return
        }

        val canWrite = checkCanWriteToPath(path)
        if (!canWrite) {
            _vmState.update {
                it.copy(
                    canWriteToPath = false,
                    draft = it.draft.copy(folderType = FolderTypeUi.SEND_ONLY),
                )
            }
        } else {
            _vmState.update { it.copy(canWriteToPath = true) }
        }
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

    /**
     * After the screen loads, we start loading the ignore list. It is an async operation, so it may
     * finish a bit later.
     *
     * By then, the user might have already edited the list. So we always set the loaded value as
     * the baseline in [_vmState.value.initialDraft].
     *
     * We only update the active draft if the user hasn't typed anything yet, otherwise we would
     * overwrite their changes.
     */
    fun onIgnoreListLoaded(lines: List<String>?) {
        if (lines == null) return
        val text = lines.joinToString("\n")
        _vmState.update { state ->
            val wasPristine = state.draft.ignoreListText == state.initialDraft.ignoreListText
            state.copy(
                initialDraft = state.initialDraft.copy(ignoreListText = text),
                draft = if (wasPristine) state.draft.copy(ignoreListText = text) else state.draft,
            )
        }
    }

    fun onIgnoreListChanged(newText: String) {
        _vmState.update { it.copy(draft = it.draft.copy(ignoreListText = newText)) }
    }

    fun onDevicesLoaded(allDevices: List<Device>) {
        val available = allDevices.map { device ->
            AvailableDevice(
                deviceId = device.deviceID,
                displayName = device.displayName,
            )
        }
        _vmState.update { it.copy(availableDevices = available) }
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

    private fun deleteFolder(restApi: RestApi?) {
        if (_vmState.value.isLoading || _vmState.value.isSaving) return
        val folderId = _vmState.value.initialDraft.id

        configRouter.removeFolder(restApi, folderId)
        if (folderId == Constants.syncthingCameraFolderId) {
            // Remove consent to "Syncthing Camera" feature.
            sharedPreferences.edit {
                putBoolean(Constants.PREF_ENABLE_SYNCTHING_CAMERA, false)
            }
        }
        emitEffect(FolderUiEffect.Finish())
    }

    fun onFolderTypeClicked() {
        if (_vmState.value.isLoading) return
        if (_vmState.value.draft.path.isBlank()) {
            emitEffect(FolderUiEffect.ShowToast(R.string.folder_path_required))
            return
        }
        if (!_vmState.value.canWriteToPath) {
            emitEffect(FolderUiEffect.ShowToast(R.string.folder_path_readonly))
            return
        }
        emitEffect(FolderUiEffect.OpenFolderTypeDialog(_vmState.value.draft.folderType.apiValue))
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

    fun onDeleteConfirmed(restApi: RestApi?) {
        _vmState.update { it.copy(activeDialog = null) }
        deleteFolder(restApi)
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
    fun observeEffects(
        owner: LifecycleOwner,
        onEffect: Consumer<FolderUiEffect>,
    ) {
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                withContext(Dispatchers.Main.immediate) {
                    effects.collect { effect ->
                        onEffect.accept(effect)
                    }
                }
            }
        }
    }

    private fun emitEffect(effect: FolderUiEffect) {
        _effects.trySend(effect)
    }

    @JvmOverloads
    fun initFolder(
        folderId: String?,
        label: String?,
        receiveEncrypted: Boolean = false,
    ): Folder {
        val folder = Folder()
        folder.id = folderId?.takeIf { it.isNotBlank() } ?: generateRandomFolderId()
        folder.label = label?.trim()
        folder.paused = false
        if (receiveEncrypted) {
            folder.type = Constants.FOLDER_TYPE_RECEIVE_ENCRYPTED
        } else {
            // Default for {@link #checkWriteAndUpdateUI}.
            folder.type = Constants.FOLDER_TYPE_SEND_RECEIVE
        }
        folder.minDiskFree = Folder.MinDiskFree()
        folder.versioning =
            VersioningDraft(
                    type = "trashcan",
                    params = mapOf("cleanoutDays" to "14"),
                )
                .toModel()
        return folder
    }

    fun applyDraftToFolder() {
        // Unsupported folder.type or folder.order values from Syncthing core are intentionally
        // coerced to defaults earlier via fromApiValueOrDefault and overwritten here. In the
        // future, the UI will notify the user when values are replaced.
        val draft = _vmState.value.draft
        folder.id = draft.id
        folder.label = draft.label.trim()
        folder.type = draft.folderType.apiValue
        folder.path = draft.path
        folder.fsWatcherEnabled = draft.fsWatcherEnabled
        folder.versioning = draft.versioning.toModel()
        folder.order = draft.pullOrder.apiValue
        folder.ignoreDelete = draft.ignoreDelete
        folder.paused = draft.paused

        applyDevicesToFolder(draft)
    }

    private fun applyDevicesToFolder(draft: FolderDraft) {
        // Toggling a device off removes its ID from draft.sharedDeviceIds
        val removedDevices = _vmState.value.initialDraft.sharedDeviceIds - draft.sharedDeviceIds
        for (deviceId in removedDevices) {
            folder.removeDevice(deviceId)
        }

        for (deviceId in draft.sharedDeviceIds) {
            val password = draft.devicePasswords[deviceId].orEmpty()
            val existingDevice = folder.getDevice(deviceId)
            if (existingDevice != null) {
                // Already shared: only update the encryption password
                existingDevice.encryptionPassword = password
            } else {
                // Newly shared device
                folder.addDevice(
                    SharedWithDevice().apply {
                        deviceID = deviceId
                        encryptionPassword = password
                        introducedBy = ""
                    },
                )
            }
        }
    }

    fun save(restApi: RestApi?) {
        if (_vmState.value.isLoading || _vmState.value.isSaving) return
        // Validate fields.
        val draft = _vmState.value.draft
        if (draft.id.isBlank()) {
            emitEffect(FolderUiEffect.ShowToast(R.string.folder_id_required))
            return
        }
        if (draft.label.isBlank()) {
            emitEffect(FolderUiEffect.ShowToast(R.string.folder_label_required))
            return
        }
        if (draft.path.isBlank()) {
            emitEffect(FolderUiEffect.ShowToast(R.string.folder_path_required))
            return
        }

        if (_vmState.value.isCreateMode) {
            applyDraftToFolder()
            setSavingState(true)
            sharedPreferences.edit {
                putBoolean(
                    Constants.DYN_PREF_OBJECT_FOLDER_RUN_SCRIPT(folder.id),
                    draft.runScriptEnabled,
                )
            }
            Log.v(TAG, "onSave: Adding folder with ID = '${folder.id}'")
            viewModelScope.launch {
                try {
                    preCreateFolderStruct(draft.folderUri?.toUri(), folder.path)
                    addFolderSuspend(restApi, folder)

                    emitEffect(FolderUiEffect.SendSyncTrigger)
                    emitEffect(FolderUiEffect.Finish(AppCompatActivity.RESULT_OK))
                } finally {
                    setSavingState(false)
                }
            }
            return
        }

        // Edit mode.
        if (!hasUnsavedChanges) {
            // We've got nothing to save.
            emitEffect(FolderUiEffect.Finish(AppCompatActivity.RESULT_CANCELED))
            return
        }

        applyDraftToFolder()
        setSavingState(true)
        // Save folder specific preferences.
        Log.v(TAG, "onSave: Updating folder with ID = '${folder.id}'")
        sharedPreferences.edit {
            putBoolean(
                Constants.DYN_PREF_OBJECT_FOLDER_RUN_SCRIPT(folder.id),
                draft.runScriptEnabled,
            )
            putBoolean(
                Constants.DYN_PREF_OBJECT_CUSTOM_SYNC_CONDITIONS(
                    Constants.PREF_OBJECT_PREFIX_FOLDER + folder.id,
                ),
                draft.customSyncConditionsEnabled,
            )
        }

        // Update folder via restApi and send the config to REST endpoint.
        if (_vmState.value.initialDraft.ignoreListText != draft.ignoreListText) {
            // TODO: понять и перевести
            // Pattern.compile("\n").split(...) работает 1-в-1 как Java String.split("\n"):
            // отбрасывает хвостовые пустые строки и возвращает arrayOf("") для пустой строки
            // (в отличие от Kotlin String.split("\n"), который оставляет хвостовые "").
            val ignore = Pattern.compile("\n").split(draft.ignoreListText)
            configRouter.postFolderIgnoreList(restApi, folder, ignore)
        }

        // Update folder using RestApi or ConfigXml.
        configRouter.updateFolder(restApi, folder)
        emitEffect(FolderUiEffect.Finish(AppCompatActivity.RESULT_OK))
    }

    fun setSavingState(isSaving: Boolean) {
        _vmState.update { it.copy(isSaving = isSaving) }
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

    private suspend fun addFolderSuspend(
        restApi: RestApi?,
        folder: Folder,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) =
        withContext(ioDispatcher) {
            configRouter.addFolder(restApi, folder)
        }

    fun reloadDevices(restApi: RestApi?) {
        val devices = configRouter.getDevices(restApi, false)
        onDevicesLoaded(devices)
    }

    fun findFolderForEdit(passedId: String?): Folder? {
        val foundFolder =
            configRouter.getFolders(null).firstOrNull { it.id == passedId } ?: return null
        return foundFolder
    }

    companion object {
        @JvmStatic
        fun factory(
            sharedPreferences: SharedPreferences,
            isCreateMode: Boolean,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app =
                    checkNotNull(this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY])
                FolderViewModel(
                    savedStateHandle = createSavedStateHandle(),
                    sharedPreferences = sharedPreferences,
                    configRouter = ConfigRouter(app),
                    fromTreeUri = { treeUri -> DocumentFile.fromTreeUri(app, treeUri) },
                    safCreateFile = { parent, name, content ->
                        FileUtils.safCreateFile(app, parent, name, content)
                    },
                    initialCreateMode = isCreateMode,
                    checkCanWriteToPath = { path -> Util.nativeBinaryCanWriteToPath(app, path) },
                )
            }
        }
    }
}
