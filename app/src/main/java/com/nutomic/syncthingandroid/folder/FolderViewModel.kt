package com.nutomic.syncthingandroid.folder

import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.core.util.Consumer
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

class FolderViewModel(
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
    private val _uiState =
        MutableStateFlow(
            FolderUiState(
                isCreateMode = initialCreateMode,
                isExpertMode = sharedPreferences.getBoolean(Constants.PREF_EXPERT_MODE, false),
                folderUri = null,
                isSaving = false,
                hasLegacyChanges = false,
            ),
        )
    val hasUnsavedChanges: Boolean
        get() {
            val draft = _uiState.value.draft
            return _uiState.value.hasLegacyChanges ||
                initialDraft.id != draft.id ||
                initialDraft.label.trim() != draft.label.trim() ||
                initialDraft.folderType != draft.folderType ||
                initialDraft.path != draft.path ||
                initialDraft.fsWatcherEnabled != draft.fsWatcherEnabled ||
                initialDraft.pullOrder != draft.pullOrder ||
                initialDraft.ignoreDelete != draft.ignoreDelete ||
                initialDraft.paused != draft.paused ||
                initialDraft.customSyncConditionsEnabled != draft.customSyncConditionsEnabled ||
                initialDraft.runScriptEnabled != draft.runScriptEnabled ||
                initialDraft.ignoreListText != draft.ignoreListText
        }

    val uiState: StateFlow<FolderUiState> = _uiState.asStateFlow()
    val isCreateMode: Boolean
        get() = _uiState.value.isCreateMode

    var initialDraft: FolderDraft = FolderDraft()
    var folder: Folder = Folder()

    fun setInitialFolder(folder: Folder) {
        this.folder = folder
        initialDraft =
            FolderDraft(
                id = folder.id.orEmpty(),
                label = folder.label.orEmpty(),
                fsWatcherEnabled = folder.fsWatcherEnabled,
                folderType = FolderTypeUi.fromApiValueOrDefault(folder.type),
                versioning = VersioningUi.fromModel(folder.versioning),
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
        _uiState.update { it.copy(draft = initialDraft) }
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

        if (_uiState.value.isCreateMode) {
            Log.d(TAG, "Initializing create mode ...")
            val folder = initFolder(folderId, folderLabel, receiveEncrypted)
            setInitialFolder(folder)
            _uiState.update { it.copy(hasLegacyChanges = true) }
        } else {
            Log.d(TAG, "Initializing edit mode: folder.id=$folderId")
            val foundFolder = findFolderForEdit(folderId)
            if (foundFolder == null) {
                Log.w(TAG, "Folder not found in API update, maybe it was deleted?")
                emitEffect(FolderUiEffect.Finish(AppCompatActivity.RESULT_CANCELED))
                return
            }
            setInitialFolder(foundFolder)
            _uiState.update { it.copy(hasLegacyChanges = false) }
            configRouter.getFolderIgnoreList(null, foundFolder) { folderIgnoreList ->
                onIgnoreListLoaded(folderIgnoreList?.ignore?.asList())
            }
        }

        if (shareDeviceId != null) {
            val device =
                SharedWithDevice().apply {
                    deviceID = shareDeviceId
                }
            folder.addDevice(device)
            _uiState.update { it.copy(hasLegacyChanges = true) }
        }

        reloadDevices(restApi)
    }

    fun onIdChanged(rawId: String) {
        _uiState.update { it.copy(draft = it.draft.copy(id = rawId)) }
    }

    fun onLabelChanged(rawLabel: String) {
        _uiState.update { it.copy(draft = it.draft.copy(label = rawLabel)) }
    }

    fun onPathChanged(newPath: String) {
        _uiState.update { it.copy(draft = it.draft.copy(path = newPath)) }
        checkPathWriteAccess()
    }

    fun onDirectoryPicked(rawPath: String?) {
        val cleanPath = rawPath?.let { FileUtils.cutTrailingSlash(it) }.orEmpty()
        Log.v(TAG, "onDirectoryPicked: Got directory path '$cleanPath'")
        _uiState.update { it.copy(folderUri = null) }
        onPathChanged(cleanPath)
    }

    private fun checkPathWriteAccess() {
        val path = _uiState.value.draft.path
        if (path.isBlank()) return

        val canWrite = checkCanWriteToPath(path)
        if (!canWrite) {
            _uiState.update {
                it.copy(
                    canWriteToPath = false,
                    draft = it.draft.copy(folderType = FolderTypeUi.SEND_ONLY),
                )
            }
        } else {
            _uiState.update { it.copy(canWriteToPath = true) }
        }
    }

    fun onFsWatcherEnabledChanged(enabled: Boolean) {
        _uiState.update { it.copy(draft = it.draft.copy(fsWatcherEnabled = enabled)) }
    }

    fun onPausedChanged(paused: Boolean) {
        _uiState.update { it.copy(draft = it.draft.copy(paused = paused)) }
    }

    fun onIgnoreDeleteChanged(ignoreDelete: Boolean) {
        _uiState.update { it.copy(draft = it.draft.copy(ignoreDelete = ignoreDelete)) }
    }

    fun onCustomSyncConditionChanged(customSyncConditionsEnabled: Boolean) {
        _uiState.update {
            it.copy(
                draft = it.draft.copy(customSyncConditionsEnabled = customSyncConditionsEnabled),
            )
        }
    }

    fun onRunScriptChanged(runScriptEnabled: Boolean) {
        _uiState.update { it.copy(draft = it.draft.copy(runScriptEnabled = runScriptEnabled)) }
    }

    fun onVersioningChanged(type: String?, params: Map<String, String?>) {
        if (folder.versioning == null) {
            folder.versioning = Folder.Versioning()
        }
        if (type == "none") {
            folder.versioning =
                Folder.Versioning().apply {
                    this.type = ""
                }
        } else {
            params.forEach { (key, value) ->
                folder.versioning.params[key] = value
            }
            folder.versioning.type = type.orEmpty()
        }
        _uiState.update {
            it.copy(
                draft = it.draft.copy(versioning = VersioningUi.fromModel(folder.versioning)),
                hasLegacyChanges = true,
            )
        }
    }

    fun onPullOrderChanged(newOrder: String?) {
        val pullOrder = PullOrderUi.fromApiValueOrNull(newOrder) ?: return
        _uiState.update { it.copy(draft = it.draft.copy(pullOrder = pullOrder)) }
    }

    /**
     * After the screen loads, we start loading the ignore list. It is an async operation, so it may
     * finish a bit later.
     *
     * By then, the user might have already edited the list. So we always set the loaded value as
     * the baseline in [initialDraft].
     *
     * We only update the active draft if the user hasn't typed anything yet, otherwise we would
     * overwrite their changes.
     */
    fun onIgnoreListLoaded(lines: List<String>?) {
        if (lines == null) return
        val wasPristine = _uiState.value.draft.ignoreListText == initialDraft.ignoreListText
        val text = lines.joinToString("\n")
        initialDraft = initialDraft.copy(ignoreListText = text)
        if (wasPristine) {
            _uiState.update { it.copy(draft = it.draft.copy(ignoreListText = text)) }
        }
    }

    fun onIgnoreListChanged(newText: String) {
        _uiState.update { it.copy(draft = it.draft.copy(ignoreListText = newText)) }
    }

    fun onDevicesLoaded(allDevices: List<Device>) {
        val uiDevices = allDevices.map { device ->
            val shared = folder.getDevice(device.deviceID)
            FolderDeviceUi(
                deviceId = device.deviceID,
                displayName = device.displayName,
                introducedBy = device.introducedBy,
                isShared = shared != null,
                encryptionPassword = shared?.encryptionPassword.orEmpty(),
            )
        }
        _uiState.update { it.copy(draft = it.draft.copy(devices = uiDevices)) }
    }

    fun onDeviceToggled(deviceId: String, isShared: Boolean) {
        val current = _uiState.value.draft.devices.firstOrNull { it.deviceId == deviceId } ?: return
        if (current.isShared == isShared) return

        if (isShared) {
            val shared =
                SharedWithDevice().apply {
                    deviceID = current.deviceId
                    introducedBy = current.introducedBy
                    encryptionPassword = current.encryptionPassword
                }
            folder.addDevice(shared)
        } else {
            folder.removeDevice(deviceId)
        }

        _uiState.update { state ->
            state.copy(
                draft =
                    state.draft.copy(
                        devices =
                            state.draft.devices.map {
                                if (it.deviceId == deviceId) it.copy(isShared = isShared) else it
                            },
                    ),
                hasLegacyChanges = true,
            )
        }
    }

    fun onDeviceEncryptionPasswordChanged(deviceId: String, newPassword: String) {
        val shared = folder.getDevice(deviceId) ?: return
        if (shared.encryptionPassword == newPassword) return

        shared.encryptionPassword = newPassword
        _uiState.update { state ->
            state.copy(
                draft =
                    state.draft.copy(
                        devices =
                            state.draft.devices.map {
                                if (it.deviceId == deviceId)
                                    it.copy(encryptionPassword = newPassword)
                                else it
                            },
                    ),
                hasLegacyChanges = true,
            )
        }
    }

    private fun deleteFolder(restApi: RestApi?) {
        if (_uiState.value.isSaving) return
        val folderId = folder.id ?: return

        configRouter.removeFolder(restApi, folderId)
        if (folderId == Constants.syncthingCameraFolderId) {
            // Remove consent to "Syncthing Camera" feature.
            sharedPreferences.edit {
                putBoolean(Constants.PREF_ENABLE_SYNCTHING_CAMERA, false)
            }
        }
        emitEffect(FolderUiEffect.Finish())
    }

    fun getVersioningExtras(): Map<String, String?> {
        val versioning = folder.versioning
        val result = LinkedHashMap<String, String?>()
        versioning?.params?.forEach { (key, value) ->
            result[key] = value
        }
        val type = versioning?.type
        result["type"] = if (type.isNullOrEmpty()) "none" else type
        return result
    }

    fun onFolderTypeClicked() {
        if (_uiState.value.draft.path.isBlank()) {
            emitEffect(FolderUiEffect.ShowToast(R.string.folder_path_required))
            return
        }
        if (!_uiState.value.canWriteToPath) {
            emitEffect(FolderUiEffect.ShowToast(R.string.folder_path_readonly))
            return
        }
        emitEffect(FolderUiEffect.OpenFolderTypeDialog(_uiState.value.draft.folderType.apiValue))
    }

    fun onFolderTypeSelected(newType: String?) {
        val newFolderType = FolderTypeUi.fromApiValueOrNull(newType) ?: return
        if (_uiState.value.draft.folderType == newFolderType) return

        // Disallow switching existing folder's type to receiveEncrypted.
        // SyncthingNative also does this. Posting a wrong config will result in http code 500.
        if (!_uiState.value.isCreateMode && newFolderType == FolderTypeUi.RECEIVE_ENCRYPTED) {
            emitEffect(
                FolderUiEffect.ShowToast(
                    R.string.folder_type_switch_to_receive_encrypted_not_allowed,
                ),
            )
            return
        }
        _uiState.update { it.copy(draft = it.draft.copy(folderType = newFolderType)) }
    }

    fun onSafFolderSelected(uri: Uri?, formattedPath: String?) {
        if (uri == null) return
        if (formattedPath.isNullOrBlank() || formattedPath == File.separator) {
            _uiState.update { it.copy(folderUri = null) }
            onPathChanged("")
            emitEffect(FolderUiEffect.ShowToast(R.string.toast_invalid_folder_selected))
            return
        }
        _uiState.update { it.copy(folderUri = uri) }
        val cleanPath = FileUtils.cutTrailingSlash(formattedPath).orEmpty()
        Log.v(TAG, "onSafFolderSelected: Got directory path '$cleanPath'")
        onPathChanged(cleanPath)
    }

    fun onDeleteClicked() {
        if (_uiState.value.isSaving) return
        _uiState.update { it.copy(activeDialog = FolderDialog.DELETE) }
    }

    fun onDeleteConfirmed(restApi: RestApi?) {
        _uiState.update { it.copy(activeDialog = null) }
        deleteFolder(restApi)
    }

    fun onDiscardConfirmed() {
        _uiState.update { it.copy(activeDialog = null) }
        emitEffect(FolderUiEffect.Finish(AppCompatActivity.RESULT_CANCELED))
    }

    fun onDialogDismissed() {
        if (_uiState.value.activeDialog == null) return
        _uiState.update { it.copy(activeDialog = null) }
    }

    fun onBackPressed() {
        if (_uiState.value.isSaving) return
        if (hasUnsavedChanges) {
            _uiState.update { it.copy(activeDialog = FolderDialog.DISCARD) }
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
        folder.versioning = Folder.Versioning()
        folder.versioning.type = "trashcan"
        folder.versioning.params["cleanoutDays"] = 14.toString()
        folder.versioning.cleanupIntervalS = 0
        folder.versioning.fsPath = ""
        folder.versioning.fsType = "basic"
        return folder
    }

    fun applyDraftToFolder() {
        // Unsupported folder.type or folder.order values from Syncthing core are intentionally
        // coerced to defaults earlier via fromApiValueOrDefault and overwritten here. In the
        // future, the UI will notify the user when values are replaced.
        val draft = _uiState.value.draft
        folder.id = draft.id
        folder.label = draft.label.trim()
        folder.type = draft.folderType.apiValue
        folder.path = draft.path
        folder.fsWatcherEnabled = draft.fsWatcherEnabled
        folder.order = draft.pullOrder.apiValue
        folder.ignoreDelete = draft.ignoreDelete
        folder.paused = draft.paused
    }

    fun save(restApi: RestApi?) {
        if (_uiState.value.isSaving) return
        // Validate fields.
        val draft = _uiState.value.draft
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

        applyDraftToFolder()
        if (_uiState.value.isCreateMode) {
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
                    preCreateFolderStruct(_uiState.value.folderUri, folder.path)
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
        if (initialDraft.ignoreListText != draft.ignoreListText) {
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
        _uiState.update { it.copy(isSaving = isSaving) }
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
