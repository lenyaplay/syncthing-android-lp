package com.nutomic.syncthingandroid.activities.folderactivity


import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import android.widget.Toast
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
import com.nutomic.syncthingandroid.model.Folder
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.service.RestApi
import com.nutomic.syncthingandroid.util.ConfigRouter
import com.nutomic.syncthingandroid.util.FileUtils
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
    data class Finish(val resultCode: Int) : FolderUiEffect
}

data class FolderUiState(
    val label: String = "",
    val id: String = "",
    val isCreateMode: Boolean = false,
    val isExpertMode: Boolean = false,
    val canWriteToPath: Boolean = false, // Indicates the result of the write test to mFolder.path on dialog init or after a path change.
) {
    val isIdEditable: Boolean get() = isCreateMode
    val isPathEditable: Boolean get() = isCreateMode
    val isExpertOptionsVisible: Boolean get() = isExpertMode
    val isIgnoreListVisible: Boolean get() = !isCreateMode
    val isCustomSyncConditionsVisible: Boolean get() = !isCreateMode
}

class FolderViewModel(
    private val sharedPreferences: SharedPreferences,
    private val fromTreeUri: (treeUri: Uri) -> DocumentFile?,
    private val safCreateFile: (parentFolder: DocumentFile, fileNameAndExtension: String, content: String) -> Unit,
    initialCreateMode: Boolean,
    var hasUnsavedChanges: Boolean,
    var hasIgnoreListChanges: Boolean,
    // Contains SAF readwrite access URI on API level >= Build.VERSION_CODES.LOLLIPOP (21)
    var folderUri: Uri?,
) : ViewModel() {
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
        )
    )
    val uiState: StateFlow<FolderUiState> = _uiState.asStateFlow()

    // For java
    val isCreateMode: Boolean get() = _uiState.value.isCreateMode
    val isExpertModeEnabled: Boolean get() = _uiState.value.isExpertMode
    val canWriteToPath: Boolean get() = _uiState.value.canWriteToPath

    fun onCanWriteToPathChanged(canWrite: Boolean) {
        if (_uiState.value.canWriteToPath == canWrite) return
        _uiState.update { it.copy(canWriteToPath = canWrite) }
    }

    var folder: Folder = Folder()
        set(value) {
            field = value
            _uiState.update {
                it.copy(
                    label = value.label.orEmpty(),
                    id = value.id.orEmpty(),
                )
            }
        }

    fun onLabelChanged(rawLabel: String) {
        if (_uiState.value.label == rawLabel) return
        folder.label = rawLabel.trim()
        hasUnsavedChanges = true
        _uiState.update { it.copy(label = rawLabel) }
    }

    fun onIdChanged(rawId: String) {
        if (_uiState.value.id == rawId) return
        folder.id = rawId
        hasUnsavedChanges = true
        _uiState.update { it.copy(id = rawId) }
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

    fun save(
        runScriptEnabled: Boolean,
        customSyncConditionsEnabled: Boolean,
        getIgnoreList: () -> List<String>,
        restApi: RestApi?,
        configRouter: ConfigRouter,
    ) {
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
        setSavingState(true)

        sharedPreferences.edit {
            putBoolean(
                Constants.DYN_PREF_OBJECT_FOLDER_RUN_SCRIPT(folder.id), runScriptEnabled
            )
        }

        if (_uiState.value.isCreateMode) {
            Log.v(TAG, "onSave: Adding folder with ID = '" + folder.id + "'")
            viewModelScope.launch {
                try {
                    preCreateFolderStruct(folderUri, folder.path)
                    configRouter.addFolderSuspend(restApi, folder)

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

        // Save folder specific preferences.
        Log.v(TAG, "onSave: Updating folder with ID = \'" + folder.id + "\'")
        sharedPreferences.edit {
            putBoolean(
                Constants.DYN_PREF_OBJECT_CUSTOM_SYNC_CONDITIONS(Constants.PREF_OBJECT_PREFIX_FOLDER + folder.id),
                customSyncConditionsEnabled
            )
        }

        // Update folder via restApi and send the config to REST endpoint.
        if (hasIgnoreListChanges) {
            configRouter.postFolderIgnoreList(restApi, folder, getIgnoreList().toTypedArray())
        }

        // Update folder using RestApi or ConfigXml
        configRouter.updateFolder(restApi, folder)
        emitEffect(FolderUiEffect.Finish(AppCompatActivity.RESULT_OK))
    }

    fun setSavingState(isSaving: Boolean) {
        _isSavingFlow.value = isSaving
    }

    suspend fun preCreateFolderStruct(uriFolderRoot: Uri?, absolutePath: String) {
        withContext(Dispatchers.IO) {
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
                    dfFolderMarkerDir, "$DO_NOT_DELETE_FILE_NAME.txt", DO_NOT_DELETE_FILE_NAME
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


    suspend fun ConfigRouter.addFolderSuspend(
        restApi: RestApi?,
        folder: Folder,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) = withContext(ioDispatcher) {
        addFolder(restApi, folder)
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
                    fromTreeUri = { treeUri -> DocumentFile.fromTreeUri(app, treeUri) },
                    safCreateFile = { parent, name, content ->
                        FileUtils.safCreateFile(app, parent, name, content)
                    },
                    initialCreateMode = isCreateMode,
                    hasUnsavedChanges = false,
                    hasIgnoreListChanges = false,
                    folderUri = null,
                )
            }
        }
    }
}

