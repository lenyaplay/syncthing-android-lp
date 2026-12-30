package com.nutomic.syncthingandroid.device

import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import com.nutomic.syncthingandroid.R
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

sealed interface DeviceUiEffect {
    data class ShowToast(
        @param:StringRes val resId: Int,
        val length: Int = Toast.LENGTH_LONG,
    ) : DeviceUiEffect

    data class Finish(val resultCode: Int? = null) : DeviceUiEffect

    data object NavigateBack : DeviceUiEffect

    data class ShowDeviceIdQr(
        val displayName: String,
        val deviceId: String,
    ) : DeviceUiEffect
}

@Serializable
enum class CompressionUi(
    val apiValue: String,
    @param:StringRes val titleRes: Int,
) {
    NONE("never", R.string.compress_never),
    METADATA("metadata", R.string.compress_metadata),
    ALWAYS("always", R.string.compress_always);

    companion object {
        fun fromApiValueOrNull(value: String?): CompressionUi? =
            entries.firstOrNull { it.apiValue == value }

        fun fromApiValueOrDefault(value: String?): CompressionUi =
            fromApiValueOrNull(value)
                ?: run {
                    if (!value.isNullOrBlank()) {
                        Log.w(
                            "CompressionUi",
                            "Unknown compression '$value', falling back to METADATA",
                        )
                    }
                    METADATA
                }
    }
}

data class DeviceFolderUi(
    val folderId: String,
    val displayName: String,
    val isShared: Boolean,
    val encryptionPassword: String,
)

data class DiscoveredDeviceUi(
    val deviceId: String,
    val addresses: List<String>,
)

data class DeviceConnectionUi(
    val address: String,
    val clientVersion: String,
)

@Serializable
data class DeviceDraft(
    val deviceId: String = "",
    val name: String = "",
    val addressesText: String = DEFAULT_ADDRESS,
    val compression: CompressionUi = CompressionUi.METADATA,
    val introducer: Boolean = false,
    val autoAcceptFolders: Boolean = false,
    val paused: Boolean = false,
    val untrusted: Boolean = false,
    // Stored in SharedPreferences rather than in the Syncthing core device config
    val customSyncConditionsEnabled: Boolean = false,
    val sharedFolderIds: Set<String> = emptySet(),
    val folderEncryptionPasswords: Map<String, String> = emptyMap(),
) {
    fun sharedFoldersSnapshot(): Map<String, String> =
        sharedFolderIds.associateWith { folderEncryptionPasswords[it].orEmpty() }

    companion object {
        const val DEFAULT_ADDRESS = "dynamic"
    }
}

@Serializable
data class DeviceSavedState(
    val isCreateMode: Boolean,
    val initialDraft: DeviceDraft,
    val draft: DeviceDraft,
    val activeDialog: DeviceDialog? = null,
    val hasPersistedChanges: Boolean = false,
) {
    fun toBundle(): Bundle =
        Bundle(1).apply {
            putString(KEY_JSON, json.encodeToString(this@DeviceSavedState))
        }

    companion object {
        private const val TAG = "DeviceSavedState"
        internal const val PROVIDER_KEY = "device_saved_state_provider"
        internal const val KEY_JSON = "device_saved_state_json"

        private val json = Json {
            ignoreUnknownKeys = true
        }

        fun restore(savedStateHandle: SavedStateHandle): DeviceSavedState? {
            val raw = savedStateHandle.get<Bundle>(PROVIDER_KEY)?.getString(KEY_JSON) ?: return null
            return try {
                json.decodeFromString<DeviceSavedState>(raw)
            } catch (e: SerializationException) {
                Log.w(TAG, "Failed to restore DeviceSavedState", e)
                null
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Failed to restore DeviceSavedState", e)
                null
            }
        }

        fun register(
            savedStateHandle: SavedStateHandle,
            provider: () -> DeviceSavedState?,
        ) {
            savedStateHandle.setSavedStateProvider(PROVIDER_KEY) {
                provider()?.toBundle() ?: Bundle.EMPTY
            }
        }
    }
}

sealed interface DeviceUiState {
    val isCreateMode: Boolean

    data class Loading(
        override val isCreateMode: Boolean,
    ) : DeviceUiState

    data class Content(
        val draft: DeviceDraft,
        override val isCreateMode: Boolean,
        val isExpertMode: Boolean,
        val folders: List<DeviceFolderUi>,
        val discoveredDevices: List<DiscoveredDeviceUi>,
        val isLocalDiscoveryEnabled: Boolean,
        val connection: DeviceConnectionUi?,
        val isSaving: Boolean,
        val activeDialog: DeviceDialog?,
    ) : DeviceUiState {
        val isDeviceIdEditable: Boolean
            get() = isCreateMode

        val isDeleteVisible: Boolean
            get() = !isCreateMode

        val isCompressionVisible: Boolean
            get() = isExpertMode

        val isDiscoveredDevicesVisible: Boolean
            get() = isCreateMode && draft.deviceId.isBlank()

        val isCustomSyncConditionsVisible: Boolean
            get() = !isCreateMode

        val isCustomSyncConditionsDetailsEnabled: Boolean
            get() = isCustomSyncConditionsVisible && draft.customSyncConditionsEnabled

        val isConnectionInfoVisible: Boolean
            get() = !isCreateMode && connection != null
    }
}

@Serializable
enum class DeviceDialog {
    COMPRESSION,
    DELETE,
    DISCARD,
}

data class DeviceLaunchArgs(
    val isCreateMode: Boolean = false,
    val deviceId: String? = null,
    val deviceName: String? = null,
)
