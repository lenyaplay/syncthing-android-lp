package com.nutomic.syncthingandroid.folder

import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.model.Folder
import com.nutomic.syncthingandroid.service.Constants
import java.util.concurrent.TimeUnit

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
        fun fromApiValueOrNull(value: String?): FolderTypeUi? = entries.firstOrNull {
            it.apiValue == value
        }

        fun fromApiValueOrDefault(value: String?): FolderTypeUi =
            fromApiValueOrNull(value)
                ?: run {
                    if (!value.isNullOrEmpty()) {
                        Log.w(
                            "FolderTypeUi",
                            "Unknown folder type '$value', falling back to SEND_RECEIVE",
                        )
                    }
                    SEND_RECEIVE
                }
    }
}

sealed interface VersioningUi {
    data object None : VersioningUi

    data class Simple(val keep: String?) : VersioningUi

    data class Trashcan(val cleanoutDays: String?) : VersioningUi

    data class Staggered(val maxAgeDays: Int, val versionsPath: String?) : VersioningUi

    data class External(val command: String?) : VersioningUi

    companion object {
        fun fromDraft(draft: VersioningDraft): VersioningUi? {
            if (draft.type.isEmpty()) return None
            return when (draft.type) {
                "simple" -> Simple(draft.params["keep"])
                "trashcan" -> Trashcan(draft.params["cleanoutDays"])
                "staggered" -> {
                    val maxAgeSeconds = draft.params["maxAge"]?.toLongOrNull() ?: 0L
                    val maxAgeDays = TimeUnit.SECONDS.toDays(maxAgeSeconds).toInt()
                    Staggered(maxAgeDays, draft.params["versionsPath"])
                }
                "external" -> External(draft.params["command"])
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
        fun fromApiValueOrNull(value: String?): PullOrderUi? = entries.firstOrNull {
            it.apiValue == value
        }

        fun fromApiValueOrDefault(value: String?): PullOrderUi =
            fromApiValueOrNull(value)
                ?: run {
                    if (!value.isNullOrEmpty()) {
                        Log.w(
                            "PullOrderUi",
                            "Unknown order '$value', falling back to RANDOM",
                        )
                    }
                    RANDOM
                }
    }
}

data class AvailableDevice(
    val deviceId: String,
    val displayName: String,
    val introducedBy: String?
)

data class FolderDeviceUi(
    val deviceId: String,
    val displayName: String,
    val isShared: Boolean,
    val encryptionPassword: String,
)

data class FolderDraft(
    val id: String = "",
    // Raw label from user input, no trim()
    val label: String = "",
    val path: String = "",
    val folderType: FolderTypeUi = FolderTypeUi.SEND_RECEIVE,
    val sharedDeviceIds: Set<String> = emptySet(),
    val devicePasswords: Map<String, String> = emptyMap(),
    val fsWatcherEnabled: Boolean = false,
    val versioning: VersioningDraft = VersioningDraft(),
    val pullOrder: PullOrderUi = PullOrderUi.RANDOM,
    val ignoreDelete: Boolean = false,
    val paused: Boolean = false,
    // Stored in SharedPreferences rather than in the Syncthing core folder config
    val runScriptEnabled: Boolean = false,
    val customSyncConditionsEnabled: Boolean = false,
    // Stored in the folder's .stignore file rather than in config.xml
    val ignoreListText: String = "",
) {
    fun sharedDevicesSnapshot(): Map<String, String> =
        sharedDeviceIds.associateWith { devicePasswords[it].orEmpty() }
}

data class VersioningDraft(
    val type: String = "",
    val params: Map<String, String> = emptyMap(),
    val cleanupIntervalS: Int = 3600,
    val fsPath: String = "",
    val fsType: String = "basic",
) {
    fun toModel(): Folder.Versioning =
        Folder.Versioning().also {
            it.type = type
            it.params = if (type.isEmpty()) HashMap() else HashMap(params)
            it.cleanupIntervalS = cleanupIntervalS
            it.fsPath = fsPath
            it.fsType = fsType
        }

    fun toExtras(): Map<String, String> = buildMap {
        putAll(params)
        put("type", type.ifEmpty { "none" })
    }

    companion object {
        fun fromModel(versioning: Folder.Versioning?): VersioningDraft {
            if (versioning == null) return VersioningDraft()
            val type = versioning.type.orEmpty()
            val cleanParams =
                if (type.isEmpty()) emptyMap()
                else
                    buildMap {
                        versioning.params?.forEach { (key, value) ->
                            if (key != null && value != null) {
                                put(key, value)
                            }
                        }
                    }
            return VersioningDraft(
                type = type,
                params = cleanParams,
                cleanupIntervalS = versioning.cleanupIntervalS,
                fsPath = versioning.fsPath.orEmpty(),
                fsType = versioning.fsType.orEmpty().ifEmpty { "basic" },
            )
        }
    }
}

data class FolderUiState(
    val draft: FolderDraft = FolderDraft(),
    val isCreateMode: Boolean = false,
    val isExpertMode: Boolean = false,
    // Indicates the result of the write test to mFolder.path on dialog init or after a path change.
    val canWriteToPath: Boolean = false,
    val activeDialog: FolderDialog? = null,
    // Contains SAF readwrite access URI on API level >= Build.VERSION_CODES.LOLLIPOP (21)
    val folderUri: Uri?,
    val isSaving: Boolean,
    val availableDevices: List<AvailableDevice> = emptyList(),
) {
    val isIdEditable: Boolean
        get() = isCreateMode

    val isPathEditable: Boolean
        get() = isCreateMode

    val isExpertOptionsVisible: Boolean
        get() = isExpertMode

    val isIgnoreListVisible: Boolean
        get() = !isCreateMode

    val isCustomSyncConditionsVisible: Boolean
        get() = !isCreateMode

    val isCustomSyncConditionsDetailsEnabled: Boolean
        get() = isCustomSyncConditionsVisible && draft.customSyncConditionsEnabled

    val isFolderTypeContainerEnabled: Boolean
        get() = draft.folderType != FolderTypeUi.RECEIVE_ENCRYPTED

    val isPullOrderVisible: Boolean
        get() = isExpertMode && draft.folderType != FolderTypeUi.SEND_ONLY

    @get:StringRes
    val accessExplanationRes: Int?
        get() =
            when {
                draft.path.isBlank() -> null
                canWriteToPath -> R.string.folder_path_readwrite
                else -> R.string.folder_path_readonly
            }

    val isFolderTypeViewEnabled: Boolean
        get() = draft.path.isBlank() || canWriteToPath

    val isIgnoreListEnabled: Boolean
        get() = !isCreateMode && (draft.path.isBlank() || canWriteToPath)

    val devices: List<FolderDeviceUi>
        get() = availableDevices.map { device ->
            FolderDeviceUi(
                deviceId = device.deviceId,
                displayName = device.displayName,
                isShared = device.deviceId in draft.sharedDeviceIds,
                encryptionPassword = draft.devicePasswords[device.deviceId].orEmpty(),
            )
        }

    val versioningUi: VersioningUi?
        get() = VersioningUi.fromDraft(draft.versioning)
}

enum class FolderDialog {
    DELETE,
    DISCARD,
}
