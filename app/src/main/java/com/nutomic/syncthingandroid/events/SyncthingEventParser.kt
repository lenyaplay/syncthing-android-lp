package com.nutomic.syncthingandroid.events

import android.util.Log
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderStatusDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.SyncthingEventDto
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Converts raw [SyncthingEventDto] payloads into typed [SyncthingEvent] instances without unsafe
 * casts, unescaped `JsonElement.toString()` bugs, or switch fallthrough.
 */
@Singleton
class SyncthingEventParser @Inject constructor(
    private val json: Json,
) {
    fun parse(dto: SyncthingEventDto): SyncthingEvent? =
        when (dto.type) {
            "ConfigSaved" -> SyncthingEvent.ConfigSaved(dto.id, dto.time)
            "DeviceConnected" -> {
                val data = dto.data as? JsonObject ?: return null
                val deviceId = data.stringOrNull("id")?.takeIf { it.isNotBlank() } ?: return null
                SyncthingEvent.DeviceConnected(dto.id, dto.time, deviceId)
            }
            "DeviceDisconnected" -> {
                val data = dto.data as? JsonObject ?: return null
                val deviceId = data.stringOrNull("id")?.takeIf { it.isNotBlank() } ?: return null
                SyncthingEvent.DeviceDisconnected(dto.id, dto.time, deviceId)
            }
            "DevicePaused" -> {
                val data = dto.data as? JsonObject ?: return null
                val deviceId = data.stringOrNull("device")?.takeIf { it.isNotBlank() } ?: return null
                SyncthingEvent.DevicePaused(dto.id, dto.time, deviceId)
            }
            "DeviceResumed" -> {
                val data = dto.data as? JsonObject ?: return null
                val deviceId = data.stringOrNull("device")?.takeIf { it.isNotBlank() } ?: return null
                SyncthingEvent.DeviceResumed(dto.id, dto.time, deviceId)
            }
            "FolderCompletion" -> parseFolderCompletion(dto)
            "FolderErrors" -> parseFolderErrors(dto)
            "FolderPaused" -> {
                val data = dto.data as? JsonObject ?: return null
                val folderId = data.stringOrNull("id")?.takeIf { it.isNotBlank() } ?: return null
                SyncthingEvent.FolderPaused(dto.id, dto.time, folderId)
            }
            "FolderResumed" -> {
                val data = dto.data as? JsonObject ?: return null
                val folderId = data.stringOrNull("id")?.takeIf { it.isNotBlank() } ?: return null
                SyncthingEvent.FolderResumed(dto.id, dto.time, folderId)
            }
            "FolderSummary" -> parseFolderSummary(dto)
            "ItemFinished" -> parseItemFinished(dto)
            "LocalIndexUpdated" -> parseLocalIndexUpdated(dto)
            "PendingDevicesChanged" -> parsePendingDevicesChanged(dto)
            "PendingFoldersChanged" -> parsePendingFoldersChanged(dto)
            "RemoteIndexUpdated" -> parseRemoteIndexUpdated(dto)
            "StateChanged" -> {
                val data = dto.data as? JsonObject ?: return null
                val folderId = data.stringOrNull("folder")?.takeIf { it.isNotBlank() } ?: return null
                val to = data.stringOrNull("to")?.takeIf { it.isNotBlank() } ?: return null
                SyncthingEvent.StateChanged(dto.id, dto.time, folderId, to)
            }
            "DeviceDiscovered",
            "DownloadProgress",
            "FolderScanProgress",
            "FolderWatchStateChanged",
            "ItemStarted",
            "ListenAddressesChanged",
            "LoginAttempt",
            "Ping",
            "RemoteDownloadProgress",
            "Starting",
            "StartupComplete" -> SyncthingEvent.Ignored(dto.id, dto.time, dto.type)
            else -> {
                Log.d(TAG, "Unhandled event type: ${dto.type}")
                SyncthingEvent.Ignored(dto.id, dto.time, dto.type)
            }
        }

    private fun parseFolderCompletion(dto: SyncthingEventDto): SyncthingEvent.FolderCompletion? {
        val data = dto.data as? JsonObject ?: return null
        val deviceId = data.stringOrNull("device")?.takeIf { it.isNotBlank() } ?: return null
        val folderId = data.stringOrNull("folder")?.takeIf { it.isNotBlank() } ?: return null
        val completion = data.doubleOrNull("completion") ?: return null
        val needBytes = data.doubleOrNull("needBytes") ?: 0.0
        return SyncthingEvent.FolderCompletion(
            id = dto.id,
            time = dto.time,
            deviceId = deviceId,
            folderId = folderId,
            needBytes = needBytes,
            completion = completion,
        )
    }

    private fun parseFolderErrors(dto: SyncthingEventDto): SyncthingEvent.FolderErrors? {
        val data = dto.data as? JsonObject ?: return null
        val errorsArray = data["errors"] as? JsonArray ?: return null
        val entries =
            errorsArray.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val error = obj.stringOrNull("error") ?: return@mapNotNull null
                val path = obj.stringOrNull("path") ?: return@mapNotNull null
                SyncthingEvent.FolderErrorEntry(path = path, error = error)
            }
        return SyncthingEvent.FolderErrors(
            id = dto.id,
            time = dto.time,
            folderId = data.stringOrNull("folder"),
            errors = entries,
        )
    }

    private fun parseFolderSummary(dto: SyncthingEventDto): SyncthingEvent.FolderSummary? {
        val data = dto.data as? JsonObject ?: return null
        val folderId = data.stringOrNull("folder")?.takeIf { it.isNotBlank() } ?: return null
        val summaryElement = data["summary"] as? JsonObject ?: return null
        val summary =
            try {
                json.decodeFromJsonElement<FolderStatusDto>(summaryElement)
            } catch (e: SerializationException) {
                Log.e(TAG, "Failed to parse FolderSummary for folder=$folderId", e)
                return null
            } catch (e: IllegalArgumentException) {
                Log.e(TAG, "Invalid FolderSummary payload for folder=$folderId", e)
                return null
            }
        return SyncthingEvent.FolderSummary(dto.id, dto.time, folderId, summary)
    }

    private fun parseItemFinished(dto: SyncthingEventDto): SyncthingEvent.ItemFinished? {
        val data = dto.data as? JsonObject ?: return null
        val action = data.stringOrNull("action").orEmpty()
        val error = data.stringOrNull("error")?.takeIf { it.isNotEmpty() }
        val folderId = data.stringOrNull("folder").orEmpty()
        val item = data.stringOrNull("item").orEmpty()
        return SyncthingEvent.ItemFinished(
            id = dto.id,
            time = dto.time,
            action = action,
            error = error,
            folderId = folderId,
            item = item,
        )
    }

    private fun parseLocalIndexUpdated(dto: SyncthingEventDto): SyncthingEvent.LocalIndexUpdated? {
        val data = dto.data as? JsonObject ?: return null
        val folderId = data.stringOrNull("folder")?.takeIf { it.isNotBlank() } ?: return null
        val filenamesArray = data["filenames"] as? JsonArray ?: return null
        val filenames =
            filenamesArray.mapNotNull { element ->
                (element as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                    ?.takeIf { it.isNotEmpty() }
            }
        return SyncthingEvent.LocalIndexUpdated(dto.id, dto.time, folderId, filenames)
    }

    private fun parsePendingDevicesChanged(
        dto: SyncthingEventDto,
    ): SyncthingEvent.PendingDevicesChanged? {
        val data = dto.data as? JsonObject ?: return null
        val added =
            (data["added"] as? JsonArray)?.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val deviceId =
                    obj.stringOrNull("deviceID")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                SyncthingEvent.PendingDeviceEntry(
                    deviceId = deviceId,
                    name = obj.stringOrNull("name").orEmpty(),
                    address = obj.stringOrNull("address").orEmpty(),
                )
            }.orEmpty()
        val removed =
            (data["removed"] as? JsonArray)?.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                obj.stringOrNull("deviceID")?.takeIf { it.isNotBlank() }
            }.orEmpty()
        if (added.isEmpty() && removed.isEmpty()) {
            return null
        }
        return SyncthingEvent.PendingDevicesChanged(
            id = dto.id,
            time = dto.time,
            added = added,
            removed = removed,
        )
    }

    private fun parsePendingFoldersChanged(
        dto: SyncthingEventDto,
    ): SyncthingEvent.PendingFoldersChanged? {
        val data = dto.data as? JsonObject ?: return null
        val added =
            (data["added"] as? JsonArray)?.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val deviceId =
                    obj.stringOrNull("deviceID")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val folderId =
                    obj.stringOrNull("folderID")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                SyncthingEvent.PendingFolderEntry(
                    deviceId = deviceId,
                    folderId = folderId,
                    folderLabel = obj.stringOrNull("folderLabel").orEmpty(),
                    receiveEncrypted = obj.booleanOrNull("receiveEncrypted") ?: false,
                )
            }.orEmpty()
        val removed =
            (data["removed"] as? JsonArray)?.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val deviceId =
                    obj.stringOrNull("deviceID")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val folderId =
                    obj.stringOrNull("folderID")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                SyncthingEvent.PendingFolderRemovedEntry(
                    deviceId = deviceId,
                    folderId = folderId,
                )
            }.orEmpty()
        if (added.isEmpty() && removed.isEmpty()) {
            return null
        }
        return SyncthingEvent.PendingFoldersChanged(
            id = dto.id,
            time = dto.time,
            added = added,
            removed = removed,
        )
    }

    private fun parseRemoteIndexUpdated(dto: SyncthingEventDto): SyncthingEvent.RemoteIndexUpdated? {
        val data = dto.data as? JsonObject ?: return null
        val deviceId = data.stringOrNull("device")?.takeIf { it.isNotBlank() } ?: return null
        val folderId = data.stringOrNull("folder")?.takeIf { it.isNotBlank() } ?: return null
        val items = data.intOrNull("items") ?: data.doubleOrNull("items")?.toInt() ?: 0
        return SyncthingEvent.RemoteIndexUpdated(dto.id, dto.time, deviceId, folderId, items)
    }

    private fun JsonObject.stringOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun JsonObject.doubleOrNull(key: String): Double? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull

    private fun JsonObject.intOrNull(key: String): Int? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

    private fun JsonObject.booleanOrNull(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

    companion object {
        private const val TAG = "SyncthingEventParser"

        const val SUBSCRIBED_EVENT_TYPES =
            "ConfigSaved," +
                "DeviceConnected," +
                "DeviceDisconnected," +
                "DevicePaused," +
                "DeviceResumed," +
                "FolderCompletion," +
                "FolderErrors," +
                "FolderPaused," +
                "FolderResumed," +
                "FolderSummary," +
                "ItemFinished," +
                "LocalIndexUpdated," +
                "PendingDevicesChanged," +
                "PendingFoldersChanged," +
                "RemoteIndexUpdated," +
                "StateChanged"
    }
}
