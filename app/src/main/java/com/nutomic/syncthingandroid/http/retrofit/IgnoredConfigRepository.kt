package com.nutomic.syncthingandroid.http.retrofit

import android.util.Log
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.data.dto.IgnoredFolderDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchDeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.RemoteIgnoredDeviceDto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages ignored devices (`remoteIgnoredDevices`) and ignored folder share requests.
 *
 * Uses [RawConfigMutator.mutateOnline] for `remoteIgnoredDevices` and full undo because Syncthing
 * has no dedicated REST endpoint for `remoteIgnoredDevices`, and
 * [RawConfigMutator.withOnlineReadModifyWrite] for single-folder ignore
 * (`GET /rest/config/devices/{id}` + `PATCH /rest/config/devices/{id}`).
 */
@Singleton
class IgnoredConfigRepository(
    private val rawConfigMutator: RawConfigMutator,
    private val json: Json,
    private val appScope: CoroutineScope,
    private val nowIso: () -> String = { currentUtcIsoTimestamp() },
) {
    @Inject
    constructor(
        rawConfigMutator: RawConfigMutator,
        json: Json,
        @ApplicationScope appScope: CoroutineScope,
    ) : this(
        rawConfigMutator = rawConfigMutator,
        json = json,
        appScope = appScope,
        nowIso = { currentUtcIsoTimestamp() },
    )

    suspend fun ignoreDevice(
        deviceId: String,
        deviceName: String,
        deviceAddress: String,
    ): Result<Unit> {
        if (deviceId.isBlank()) {
            return Result.failure(IllegalArgumentException("Device ID is blank"))
        }
        return rawConfigMutator.mutateOnline { config ->
            addRemoteIgnoredDeviceInConfig(
                config = config,
                deviceId = deviceId,
                deviceName = deviceName,
                deviceAddress = deviceAddress,
                time = nowIso(),
                json = json,
            )
        }
    }

    /**
     * Permanently ignores a folder share request from [deviceId] by appending an [IgnoredFolderDto]
     * via `PATCH /rest/config/devices/{id}`. Online-only: fails if Syncthing is offline or
     * transitioning.
     */
    suspend fun ignoreFolder(
        deviceId: String,
        folderId: String,
        folderLabel: String,
    ): Result<Unit> {
        if (deviceId.isBlank()) {
            return Result.failure(IllegalArgumentException("Device ID is blank"))
        }
        if (folderId.isBlank()) {
            return Result.failure(IllegalArgumentException("Folder ID is blank"))
        }
        return rawConfigMutator.withOnlineReadModifyWrite(
            read = { state -> state.configApi.getDevice(deviceId) },
            write = { state, device ->
                if (device.ignoredFolders.any { it.id == folderId }) {
                    return@withOnlineReadModifyWrite Result.success(Unit)
                }

                val patch =
                    PatchDeviceConfigDto(
                        ignoredFolders =
                            device.ignoredFolders +
                                IgnoredFolderDto(
                                    id = folderId,
                                    label = folderLabel,
                                    time = nowIso(),
                                ),
                    )
                try {
                    state.configApi.patchDevice(deviceId, patch)
                    Result.success(Unit)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            },
        )
    }

    suspend fun undoIgnoredDevicesAndFolders(): Result<Unit> =
        rawConfigMutator.mutateOnline { config ->
            clearAllIgnoredInConfig(config)
        }

    fun ignoreDeviceAsync(
        deviceId: String?,
        deviceName: String?,
        deviceAddress: String?,
    ) {
        if (deviceId.isNullOrBlank()) {
            Log.w(TAG, "ignoreDeviceAsync called with blank deviceId")
            return
        }
        appScope.launch {
            ignoreDevice(
                deviceId = deviceId,
                deviceName = deviceName.orEmpty(),
                deviceAddress = deviceAddress.orEmpty(),
            ).onFailure { error ->
                Log.w(TAG, "Failed to ignore device [$deviceId]", error)
            }
        }
    }

    fun ignoreFolderAsync(
        deviceId: String?,
        folderId: String?,
        folderLabel: String?,
    ) {
        if (deviceId.isNullOrBlank() || folderId.isNullOrBlank()) {
            Log.w(TAG, "ignoreFolderAsync called with blank deviceId or folderId")
            return
        }
        appScope.launch {
            ignoreFolder(
                deviceId = deviceId,
                folderId = folderId,
                folderLabel = folderLabel.orEmpty(),
            ).onFailure { error ->
                Log.w(TAG, "Failed to ignore folder [$folderId] on device [$deviceId]", error)
            }
        }
    }

    companion object {
        private const val TAG = "IgnoredConfigRepository"
    }
}

internal fun addRemoteIgnoredDeviceInConfig(
    config: JsonObject,
    deviceId: String,
    deviceName: String,
    deviceAddress: String,
    time: String,
    json: Json,
): Result<JsonObject?> {
    val existingElements =
        when (val raw = config["remoteIgnoredDevices"]) {
            null, is JsonNull -> emptyList()
            is JsonArray -> raw
            else ->
                return Result.failure(
                    IllegalStateException("Config JSON field 'remoteIgnoredDevices' is not an array"),
                )
        }

    val alreadyIgnored =
        existingElements.any { element ->
            val idElement = (element as? JsonObject)?.get("deviceID")
            idElement is JsonPrimitive && idElement.isString && idElement.content == deviceId
        }
    if (alreadyIgnored) {
        return Result.success(null)
    }

    val newEntry =
        json.encodeToJsonElement(
            RemoteIgnoredDeviceDto(
                deviceID = deviceId,
                time = time,
                name = deviceName,
                address = deviceAddress,
            ),
        )
    return Result.success(
        JsonObject(
            config + ("remoteIgnoredDevices" to JsonArray(existingElements + newEntry)),
        ),
    )
}

internal fun clearAllIgnoredInConfig(config: JsonObject): Result<JsonObject?> {
    val rawRemoteIgnored = config["remoteIgnoredDevices"]
    val hasRemoteIgnored =
        when (rawRemoteIgnored) {
            null, is JsonNull -> false
            is JsonArray -> rawRemoteIgnored.isNotEmpty()
            else ->
                return Result.failure(
                    IllegalStateException("Config JSON field 'remoteIgnoredDevices' is not an array"),
                )
        }

    val devicesArray =
        config["devices"] as? JsonArray
            ?: return Result.failure(
                IllegalStateException("Config JSON is missing 'devices' array"),
            )

    var hasIgnoredFolders = false
    val updatedDevices =
        devicesArray.map { element ->
            val deviceObj =
                element as? JsonObject
                    ?: return Result.failure(
                        IllegalStateException("Config JSON 'devices' entry is not an object"),
                    )
            val rawIgnoredFolders = deviceObj["ignoredFolders"]
            when (rawIgnoredFolders) {
                null, is JsonNull -> deviceObj
                is JsonArray -> {
                    if (rawIgnoredFolders.isEmpty()) {
                        deviceObj
                    } else {
                        hasIgnoredFolders = true
                        JsonObject(deviceObj + ("ignoredFolders" to JsonArray(emptyList())))
                    }
                }
                else ->
                    return Result.failure(
                        IllegalStateException(
                            "Config JSON device field 'ignoredFolders' is not an array",
                        ),
                    )
            }
        }

    if (!hasRemoteIgnored && !hasIgnoredFolders) {
        return Result.success(null)
    }

    val updates = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
    if (hasRemoteIgnored) {
        updates["remoteIgnoredDevices"] = JsonArray(emptyList())
    }
    if (hasIgnoredFolders) {
        updates["devices"] = JsonArray(updatedDevices)
    }
    return Result.success(JsonObject(config + updates))
}

internal fun currentUtcIsoTimestamp(): String =
    SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }
        .format(Date())
