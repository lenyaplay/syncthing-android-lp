package com.nutomic.syncthingandroid.activities.folderactivity


import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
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
import java.io.File
import java.io.FileWriter
import java.util.concurrent.TimeUnit
import kotlin.random.Random

private const val FOLDER_ID_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789"

@JvmOverloads
fun generateRandomFolderId(random: Random = Random.Default): String = buildString(11) {
    repeat(10) { i ->
        if (i == 5) append('-')
        append(FOLDER_ID_CHARS.random(random))
    }
}

private const val TAG = "FolderViewModel"

sealed interface FolderUiEffect {
    data class ShowToast(val resId: Int, val length: Int = Toast.LENGTH_LONG) : FolderUiEffect
    data object SendSyncTrigger : FolderUiEffect
    data class Finish(val resultCode: Int? = null) : FolderUiEffect
    data class OpenFolderTypeDialog(val currentType: String) : FolderUiEffect
    data object NavigateBack : FolderUiEffect
}

enum class FolderTypeUi(
    val apiValue: String,
    @StringRes val titleRes: Int,
    @StringRes val descriptionRes: Int,
    @DrawableRes val iconRes: Int,
) {
    SEND_RECEIVE(
        Constants.FOLDER_TYPE_SEND_RECEIVE,
        R.string.folder_type_sendreceive,
        R.string.folder_type_sendreceive_description,
        R.drawable.baseline_folder_24,
    ),
    SEND_ONLY(
        Constants.FOLDER_TYPE_SEND_ONLY,
        R.string.folder_type_sendonly,
        R.string.folder_type_sendonly_description,
        R.drawable.baseline_upload_24,
    ),
    RECEIVE_ONLY(
        Constants.FOLDER_TYPE_RECEIVE_ONLY,
        R.string.folder_type_receiveonly,
        R.string.folder_type_receiveonly_description,
        R.drawable.baseline_download_24,
    ),
    RECEIVE_ENCRYPTED(
        Constants.FOLDER_TYPE_RECEIVE_ENCRYPTED,
        R.string.folder_type_receive_encrypted,
        R.string.folder_type_receive_encrypted_description,
        R.drawable.outline_lock_24,
    );

    companion object {
        fun fromApiValue(value: String?): FolderTypeUi? = entries.firstOrNull { it.apiValue == value }
    }
}

sealed interface VersioningUi {
    data object None : VersioningUi
    data class Simple(val keep: String?) : VersioningUi
    data class Trashcan(val cleanoutDays: String?) : VersioningUi
    data class Staggered(val maxAgeDays: Int, val versionsPath: String?) : VersioningUi
    data class External(val command: String?) : VersioningUi

    companion object {
        fun fromModel(versioning: Folder.Versioning?): VersioningUi? {
            val type = versioning?.type
            if (type.isNullOrEmpty()) return None
            val params = versioning.params ?: emptyMap()
            return when (type) {
                "simple" -> Simple(params["keep"])
                "trashcan" -> Trashcan(params["cleanoutDays"])
                "staggered" -> {
                    val maxAgeSeconds = params["maxAge"]?.toLongOrNull() ?: 0L
                    val maxAgeDays = TimeUnit.SECONDS
                        .toDays(maxAgeSeconds)
                        .toInt()
                    Staggered(maxAgeDays, params["versionsPath"])
                }

                "external" -> External(params["command"])
                else -> null
            }
        }
    }
}

enum class PullOrderUi(
    val apiValue: String,
    @StringRes val titleRes: Int,
    @StringRes val descriptionRes: Int,
) {
    RANDOM(
        "random",
        R.string.pull_order_type_random,
        R.string.pull_order_type_random_description,
    ),
    ALPHABETIC(
        "alphabetic",
        R.string.pull_order_type_alphabetic,
        R.string.pull_order_type_alphabetic_description,
    ),
    SMALLEST_FIRST(
        "smallestFirst",
        R.string.pull_order_type_smallestFirst,
        R.string.pull_order_type_smallestFirst_description,
    ),
    LARGEST_FIRST(
        "largestFirst",
        R.string.pull_order_type_largestFirst,
        R.string.pull_order_type_largestFirst_description,
    ),
    OLDEST_FIRST(
        "oldestFirst",
        R.string.pull_order_type_oldestFirst,
        R.string.pull_order_type_oldestFirst_description,
    ),
    NEWEST_FIRST(
        "newestFirst",
        R.string.pull_order_type_newestFirst,
        R.string.pull_order_type_newestFirst_description,
    );

    companion object {
        fun fromApiValue(value: String?): PullOrderUi? =
            if (value.isNullOrEmpty()) RANDOM else entries.firstOrNull { it.apiValue == value }
    }
}

data class FolderDeviceUi(
    val deviceId: String,
    val displayName: String,
    val introducedBy: String?,
    val isShared: Boolean,
    val encryptionPassword: String,
)

data class FolderUiState(
    val label: String = "",
    val id: String = "",
    val isCreateMode: Boolean = false,
    val isExpertMode: Boolean = false,
    val path: String = "",
    val canWriteToPath: Boolean = false, // Indicates the result of the write test to mFolder.path on dialog init or after a path change.
    val ignoreListText: String = "",
    val fsWatcherEnabled: Boolean = false,
    val paused: Boolean = false,
    val ignoreDelete: Boolean = false,
    val runScriptEnabled: Boolean = false,
    val customSyncConditionsEnabled: Boolean = false,
    val folderType: FolderTypeUi? = FolderTypeUi.SEND_RECEIVE,
    val versioning: VersioningUi? = VersioningUi.None,
    val pullOrder: PullOrderUi? = PullOrderUi.RANDOM,
    val devices: List<FolderDeviceUi> = emptyList(),
    val activeDialog: FolderDialog? = null,
) {
    val isIdEditable: Boolean get() = isCreateMode
    val isPathEditable: Boolean get() = isCreateMode
    val isExpertOptionsVisible: Boolean get() = isExpertMode
    val isIgnoreListVisible: Boolean get() = !isCreateMode
    val isCustomSyncConditionsVisible: Boolean get() = !isCreateMode
    val isCustomSyncConditionsDetailsEnabled: Boolean
        get() = isCustomSyncConditionsVisible && customSyncConditionsEnabled
    val isFolderTypeContainerEnabled: Boolean
        get() = folderType != FolderTypeUi.RECEIVE_ENCRYPTED
    val isPullOrderVisible: Boolean
        get() = isExpertMode && folderType != FolderTypeUi.SEND_ONLY

    @get:StringRes
    val accessExplanationRes: Int?
        get() = when {
            path.isEmpty() -> null
            canWriteToPath -> R.string.folder_path_readwrite
            else -> R.string.folder_path_readonly
        }

    val isFolderTypeViewEnabled: Boolean
        get() = path.isEmpty() || canWriteToPath

    val isIgnoreListEnabled: Boolean
        get() = !isCreateMode && (path.isEmpty() || canWriteToPath)
}

enum class FolderDialog {
    DELETE, DISCARD,
}

class FolderViewModel(
    private val sharedPreferences: SharedPreferences,
    private val configRouter: ConfigRouter,
    private val fromTreeUri: (treeUri: Uri) -> DocumentFile?,
    private val safCreateFile: (parentFolder: DocumentFile, fileNameAndExtension: String, content: String) -> Unit,
    initialCreateMode: Boolean,
    var hasUnsavedChanges: Boolean,
    var hasIgnoreListChanges: Boolean,
    // Contains SAF readwrite access URI on API level >= Build.VERSION_CODES.LOLLIPOP (21)
    var folderUri: Uri?,
    private val checkCanWriteToPath: (path: String) -> Boolean,
) : ViewModel() {
    private var isInitialized = false
    private val _isSavingFlow = MutableStateFlow(false)
    val savingFlow: StateFlow<Boolean> = _isSavingFlow.asStateFlow()
    val isSaving: Boolean
        get() = _isSavingFlow.value
    private val _effects = Channel<FolderUiEffect>(Channel.BUFFERED)
    val effects: Flow<FolderUiEffect> = _effects.receiveAsFlow()
    private val _uiState = MutableStateFlow(
        FolderUiState(
            isCreateMode = initialCreateMode,
            isExpertMode = sharedPreferences.getBoolean(Constants.PREF_EXPERT_MODE, false),
        ),
    )
    val uiState: StateFlow<FolderUiState> = _uiState.asStateFlow()

    // For java
    val isCreateMode: Boolean get() = _uiState.value.isCreateMode

    var folder: Folder = Folder()
        set(value) {
            field = value
            _uiState.update {
                it.copy(
                    label = value.label.orEmpty(),
                    id = value.id.orEmpty(),
                    fsWatcherEnabled = value.fsWatcherEnabled,
                    paused = value.paused,
                    ignoreDelete = value.ignoreDelete,
                    runScriptEnabled = sharedPreferences.getBoolean(
                        Constants.DYN_PREF_OBJECT_FOLDER_RUN_SCRIPT(
                            folder.id,
                        ),
                        false,
                    ),
                    customSyncConditionsEnabled = !isCreateMode && sharedPreferences.getBoolean(
                        Constants.DYN_PREF_OBJECT_CUSTOM_SYNC_CONDITIONS(
                            Constants.PREF_OBJECT_PREFIX_FOLDER + value.id,
                        ),
                        false,
                    ),
                    folderType = FolderTypeUi.fromApiValue(value.type),
                    versioning = VersioningUi.fromModel(value.versioning),
                    pullOrder = PullOrderUi.fromApiValue(value.order),
                    path = value.path.orEmpty(),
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

        if (_uiState.value.isCreateMode) {
            Log.d(TAG, "Initializing create mode ...")
            folder = initFolder(folderId, folderLabel, receiveEncrypted)
            hasUnsavedChanges = true
        } else {
            Log.d(TAG, "Initializing edit mode: folder.id=$folderId")
            val foundFolder = findFolderForEdit(folderId)
            if (foundFolder == null) {
                Log.w(TAG, "Folder not found in API update, maybe it was deleted?")
                emitEffect(FolderUiEffect.Finish(AppCompatActivity.RESULT_CANCELED))
                return
            }
            folder = foundFolder
            hasUnsavedChanges = false
        }

        if (shareDeviceId != null) {
            val device = SharedWithDevice().apply {
                deviceID = shareDeviceId
            }
            folder.addDevice(device)
            hasUnsavedChanges = true
        }

        reloadDevices(restApi)
    }

    fun onPathChanged(newPath: String, markUnsaved: Boolean) {
        folder.path = newPath
        _uiState.update { it.copy(path = newPath) }
        if (markUnsaved) {
            hasUnsavedChanges = true
        }
        checkPathWriteAccess()
    }

    fun onDirectoryPicked(rawPath: String?) {
        val cleanPath = rawPath
            ?.let { FileUtils.cutTrailingSlash(it) }
            .orEmpty()
        Log.v(TAG, "onDirectoryPicked: Got directory path '$cleanPath'")
        onPathChanged(cleanPath, markUnsaved = true)
    }

    private fun checkPathWriteAccess() {
        val path = folder.path
        if (path.isNullOrEmpty()) return

        val canWrite = checkCanWriteToPath(path)
        if (!canWrite) {
            folder.type = Constants.FOLDER_TYPE_SEND_ONLY
            _uiState.update {
                it.copy(
                    canWriteToPath = false,
                    folderType = FolderTypeUi.SEND_ONLY,
                )
            }
        } else {
            _uiState.update { it.copy(canWriteToPath = true) }
        }
    }

    fun onLabelChanged(rawLabel: String) {
        if (_uiState.value.label == rawLabel) return
        _uiState.update { it.copy(label = rawLabel) }
        folder.label = rawLabel.trim()
        hasUnsavedChanges = true
    }

    fun onIdChanged(rawId: String) {
        if (_uiState.value.id == rawId) return
        _uiState.update { it.copy(id = rawId) }
        folder.id = rawId
        hasUnsavedChanges = true
    }

    fun onFsWatcherEnabledChanged(enabled: Boolean) {
        if (_uiState.value.fsWatcherEnabled == enabled) return
        _uiState.update { it.copy(fsWatcherEnabled = enabled) }
        folder.fsWatcherEnabled = enabled
        hasUnsavedChanges = true
    }

    fun onPausedChanged(paused: Boolean) {
        if (_uiState.value.paused == paused) return
        _uiState.update { it.copy(paused = paused) }
        folder.paused = paused
        hasUnsavedChanges = true
    }

    fun onIgnoreDeleteChanged(ignoreDelete: Boolean) {
        if (_uiState.value.ignoreDelete == ignoreDelete) return
        _uiState.update { it.copy(ignoreDelete = ignoreDelete) }
        folder.ignoreDelete = ignoreDelete
        hasUnsavedChanges = true
    }

    fun onCustomSyncConditionChanged(customSyncConditionsEnabled: Boolean) {
        if (_uiState.value.customSyncConditionsEnabled == customSyncConditionsEnabled) return
        // Will save after save click
        _uiState.update { it.copy(customSyncConditionsEnabled = customSyncConditionsEnabled) }
        hasUnsavedChanges = true
    }

    fun onRunScriptChanged(runScriptEnabled: Boolean) {
        if (_uiState.value.runScriptEnabled == runScriptEnabled) return
        // Will save after save click
        _uiState.update { it.copy(runScriptEnabled = runScriptEnabled) }
        hasUnsavedChanges = true
    }

    fun onVersioningChanged(type: String?, params: Map<String, String?>) {
        if (folder.versioning == null) {
            folder.versioning = Folder.Versioning()
        }
        if (type == "none") {
            folder.versioning = Folder
                .Versioning()
                .apply {
                    this.type = ""
                }
        } else {
            params.forEach { (key, value) ->
                folder.versioning.params[key] = value
            }
            folder.versioning.type = type.orEmpty()
        }
        _uiState.update { it.copy(versioning = VersioningUi.fromModel(folder.versioning)) }
        hasUnsavedChanges = true
    }

    fun onPullOrderChanged(newOrder: String?) {
        if (folder.order == newOrder) return
        folder.order = newOrder
        _uiState.update { it.copy(pullOrder = PullOrderUi.fromApiValue(newOrder)) }
        hasUnsavedChanges = true
    }

    fun onIgnoreListLoaded(lines: List<String>?) {
        if (lines == null) return
        val text = lines.joinToString("\n")
        _uiState.update { it.copy(ignoreListText = text) }
    }

    fun onIgnoreListChanged(newText: String) {
        if (_uiState.value.ignoreListText == newText) return
        _uiState.update { it.copy(ignoreListText = newText) }
        hasIgnoreListChanges = true
        hasUnsavedChanges = true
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
        _uiState.update { it.copy(devices = uiDevices) }
    }

    fun onDeviceToggled(deviceId: String, isShared: Boolean) {
        val current = _uiState.value.devices.firstOrNull { it.deviceId == deviceId } ?: return
        if (current.isShared == isShared) return

        if (isShared) {
            val shared = SharedWithDevice().apply {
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
                devices = state.devices.map {
                    if (it.deviceId == deviceId) it.copy(isShared = isShared) else it
                },
            )
        }
        hasUnsavedChanges = true
    }

    fun onDeviceEncryptionPasswordChanged(deviceId: String, newPassword: String) {
        val shared = folder.getDevice(deviceId) ?: return
        if (shared.encryptionPassword == newPassword) return

        shared.encryptionPassword = newPassword
        _uiState.update { state ->
            state.copy(
                devices = state.devices.map {
                    if (it.deviceId == deviceId) it.copy(encryptionPassword = newPassword) else it
                },
            )
        }
        hasUnsavedChanges = true
    }

    private fun deleteFolder(restApi: RestApi?) {
        if (_isSavingFlow.value) return
        val folderId = folder.id ?: return

        configRouter.removeFolder(restApi, folderId)
        if (folderId == Constants.syncthingCameraFolderId) {
            // Remove consent to "Syncthing Camera" feature.
            sharedPreferences.edit {
                putBoolean(Constants.PREF_ENABLE_SYNCTHING_CAMERA, false)
            }
        }
        hasUnsavedChanges = false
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
        if (_uiState.value.path.isEmpty()) {
            emitEffect(FolderUiEffect.ShowToast(R.string.folder_path_required))
            return
        }
        if (!_uiState.value.canWriteToPath) {
            emitEffect(FolderUiEffect.ShowToast(R.string.folder_path_readonly))
            return
        }
        emitEffect(FolderUiEffect.OpenFolderTypeDialog(folder.type.orEmpty()))
    }

    fun onFolderTypeSelected(newType: String?) {
        if (newType == null) return
        if (!_uiState.value.isCreateMode && newType == Constants.FOLDER_TYPE_RECEIVE_ENCRYPTED) {
            // Disallow switching existing folder's type to receiveEncrypted.
            // SyncthingNative also does this. Posting a wrong config will result in http code 500.
            emitEffect(FolderUiEffect.ShowToast(R.string.folder_type_switch_to_receive_encrypted_not_allowed))
            return
        }
        if (folder.type == newType) return
        folder.type = newType
        _uiState.update { it.copy(folderType = FolderTypeUi.fromApiValue(newType)) }
        hasUnsavedChanges = true
    }

    fun onSafFolderSelected(uri: Uri?, formattedPath: String?) {
        if (uri == null) return
        if (formattedPath.isNullOrEmpty() || formattedPath == File.separator) {
            folderUri = null
            onPathChanged("", markUnsaved = false)
            emitEffect(FolderUiEffect.ShowToast(R.string.toast_invalid_folder_selected))
            return
        }
        folderUri = uri
        val cleanPath = FileUtils.cutTrailingSlash(formattedPath).orEmpty()
        Log.v(TAG, "onSafFolderSelected: Got directory path '$cleanPath'")
        onPathChanged(cleanPath, markUnsaved = true)
    }

    fun onDeleteClicked() {
        if (_isSavingFlow.value) return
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
        if (_isSavingFlow.value) return
        if (hasUnsavedChanges) {
            _uiState.update { it.copy(activeDialog = FolderDialog.DISCARD) }
        } else {
            emitEffect(FolderUiEffect.NavigateBack)
        }
    }

    fun observeUiState(
        owner: LifecycleOwner,
        onState: Consumer<FolderUiState>,
    ) {
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                uiState.collect { onState.accept(it) }
            }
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

    fun save(restApi: RestApi?) {
        if (_isSavingFlow.value) return
        // Validate fields.
        if (folder.id.isNullOrEmpty()) {
            emitEffect(FolderUiEffect.ShowToast(R.string.folder_id_required))
            return
        }
        if (folder.label.isNullOrEmpty()) {
            emitEffect(FolderUiEffect.ShowToast(R.string.folder_label_required))
            return
        }
        if (folder.path.isNullOrEmpty()) {
            emitEffect(FolderUiEffect.ShowToast(R.string.folder_path_required))
            return
        }

        if (_uiState.value.isCreateMode) {
            setSavingState(true)
            sharedPreferences.edit {
                putBoolean(
                    Constants.DYN_PREF_OBJECT_FOLDER_RUN_SCRIPT(folder.id),
                    _uiState.value.runScriptEnabled,
                )
            }
            Log.v(TAG, "onSave: Adding folder with ID = '${folder.id}'")
            viewModelScope.launch {
                try {
                    preCreateFolderStruct(folderUri, folder.path)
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
                _uiState.value.runScriptEnabled,
            )
            putBoolean(
                Constants.DYN_PREF_OBJECT_CUSTOM_SYNC_CONDITIONS(Constants.PREF_OBJECT_PREFIX_FOLDER + folder.id),
                _uiState.value.customSyncConditionsEnabled,
            )
        }

        // Update folder via restApi and send the config to REST endpoint.
        if (hasIgnoreListChanges) {
            // TODO: понять и перевести
            // Pattern.compile("\n").split(...) работает 1-в-1 как Java String.split("\n"):
            // отбрасывает хвостовые пустые строки и возвращает arrayOf("") для пустой строки
            // (в отличие от Kotlin String.split("\n"), который оставляет хвостовые "").
            val ignore = java.util.regex.Pattern
                .compile("\n")
                .split(_uiState.value.ignoreListText)
            configRouter.postFolderIgnoreList(restApi, folder, ignore)
        }

        // Update folder using RestApi or ConfigXml.
        configRouter.updateFolder(restApi, folder)
        emitEffect(FolderUiEffect.Finish(AppCompatActivity.RESULT_OK))
    }

    fun setSavingState(isSaving: Boolean) {
        _isSavingFlow.value = isSaving
    }

    suspend fun preCreateFolderStruct(
        uriFolderRoot: Uri?,
        absolutePath: String,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) {
        withContext(ioDispatcher) {
            /**
             * Normally, syncthing takes care of creating the ".stfolder" marker.
             * This fails on Android 5+ if the syncthing binary only has
             * readonly access on the path and the user tries to configure a
             * sendOnly folder. To fix this, we'll precreate the marker using java code.
             */
            val FOLDER_MARKER_DIR_NAME = Folder().markerName
            val strFolderMarkerPath = absolutePath + File.separator + FOLDER_MARKER_DIR_NAME

            /**
             * Name of the dummy file created within the marker directory.
             * Creating the file is a workaround for issue where manufacturer
             * specific cleaning routines silently wipe out empty directories like
             * the marker directory.
             */
            val DO_NOT_DELETE_FILE_NAME = "DO_NOT_DELETE"
            val strDoNotDeleteFile = strFolderMarkerPath + File.separator + DO_NOT_DELETE_FILE_NAME

            /**
             * Precreate .stversions directory so we can put ".nomedia" in place to keep the gallery clean.
             */
            val strStVersionsPath = absolutePath + File.separator + Constants.FOLDER_NAME_STVERSIONS
            val strStVersionsNoMediaFile = strStVersionsPath + File.separator + ".nomedia"

            // Fall back to classic API if uriFolderRoot is missing. E.g. in case FolderPickerActivity was used which only returns an absolute path.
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
                    dfFolderMarkerDir, "$DO_NOT_DELETE_FILE_NAME.txt", DO_NOT_DELETE_FILE_NAME,
                )
            }

            // Create ".stversions" directory.
            val dfStVersionsDir = FileUtils.safCreateDirectory(dfFolder, Constants.FOLDER_NAME_STVERSIONS)
            if (dfStVersionsDir != null) {
                // Create ".stversions/.nomedia" file.
                safCreateFile(dfStVersionsDir, ".nomedia", "")
            }
        }
    }

    fun observeSavingOverlay(
        owner: LifecycleOwner,
        onChanged: Consumer<Boolean>,
    ) {
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                savingFlow.collect { isSaving ->
                    onChanged.accept(isSaving)
                }
            }
        }
    }

    private suspend fun addFolderSuspend(
        restApi: RestApi?,
        folder: Folder,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) = withContext(ioDispatcher) {
        configRouter.addFolder(restApi, folder)
    }

    fun reloadDevices(restApi: RestApi?) {
        val devices = configRouter.getDevices(restApi, false)
        onDevicesLoaded(devices)
    }

    fun findFolderForEdit(passedId: String?): Folder? {
        val foundFolder = configRouter
            .getFolders(null)
            .firstOrNull { it.id == passedId } ?: return null
        configRouter.getFolderIgnoreList(null, foundFolder) { folderIgnoreList ->
            onIgnoreListLoaded(folderIgnoreList?.ignore?.asList())
        }
        return foundFolder
    }

    companion object {
        @JvmStatic
        fun factory(
            sharedPreferences: SharedPreferences,
            isCreateMode: Boolean,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = checkNotNull(this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY])
                FolderViewModel(
                    sharedPreferences = sharedPreferences,
                    configRouter = ConfigRouter(app),
                    fromTreeUri = { treeUri -> DocumentFile.fromTreeUri(app, treeUri) },
                    safCreateFile = { parent, name, content ->
                        FileUtils.safCreateFile(app, parent, name, content)
                    },
                    initialCreateMode = isCreateMode,
                    hasUnsavedChanges = false,
                    hasIgnoreListChanges = false,
                    folderUri = null,
                    checkCanWriteToPath = { path -> Util.nativeBinaryCanWriteToPath(app, path) },
                )
            }
        }
    }
}

