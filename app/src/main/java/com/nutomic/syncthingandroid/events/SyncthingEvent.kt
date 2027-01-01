package com.nutomic.syncthingandroid.events

import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderStatusDto

/**
 * Strongly-typed representation of Syncthing `/rest/events` entries handled by the app.
 */
sealed interface SyncthingEvent {
    val id: Long
    val time: String

    data class ConfigSaved(
        override val id: Long,
        override val time: String,
    ) : SyncthingEvent

    data class DeviceConnected(
        override val id: Long,
        override val time: String,
        val deviceId: String,
    ) : SyncthingEvent

    data class DeviceDisconnected(
        override val id: Long,
        override val time: String,
        val deviceId: String,
    ) : SyncthingEvent

    data class DevicePaused(
        override val id: Long,
        override val time: String,
        val deviceId: String,
    ) : SyncthingEvent

    data class DeviceResumed(
        override val id: Long,
        override val time: String,
        val deviceId: String,
    ) : SyncthingEvent

    data class FolderCompletion(
        override val id: Long,
        override val time: String,
        val deviceId: String,
        val folderId: String,
        val needBytes: Double,
        val completion: Double,
    ) : SyncthingEvent

    data class FolderErrorEntry(
        val path: String,
        val error: String,
    )

    data class FolderErrors(
        override val id: Long,
        override val time: String,
        val folderId: String?,
        val errors: List<FolderErrorEntry>,
    ) : SyncthingEvent

    data class FolderPaused(
        override val id: Long,
        override val time: String,
        val folderId: String,
    ) : SyncthingEvent

    data class FolderResumed(
        override val id: Long,
        override val time: String,
        val folderId: String,
    ) : SyncthingEvent

    data class FolderSummary(
        override val id: Long,
        override val time: String,
        val folderId: String,
        val summary: FolderStatusDto,
    ) : SyncthingEvent

    data class ItemFinished(
        override val id: Long,
        override val time: String,
        val action: String,
        val error: String?,
        val folderId: String,
        val item: String,
    ) : SyncthingEvent

    data class LocalIndexUpdated(
        override val id: Long,
        override val time: String,
        val folderId: String,
        val filenames: List<String>,
    ) : SyncthingEvent

    data class PendingDeviceEntry(
        val deviceId: String,
        val name: String,
        val address: String,
    )

    data class PendingDevicesChanged(
        override val id: Long,
        override val time: String,
        val added: List<PendingDeviceEntry> = emptyList(),
        val removed: List<String> = emptyList(),
    ) : SyncthingEvent

    data class PendingFolderEntry(
        val deviceId: String,
        val folderId: String,
        val folderLabel: String,
        val receiveEncrypted: Boolean,
    )

    data class PendingFolderRemovedEntry(
        val deviceId: String,
        val folderId: String,
    )

    data class PendingFoldersChanged(
        override val id: Long,
        override val time: String,
        val added: List<PendingFolderEntry> = emptyList(),
        val removed: List<PendingFolderRemovedEntry> = emptyList(),
    ) : SyncthingEvent

    data class RemoteIndexUpdated(
        override val id: Long,
        override val time: String,
        val deviceId: String,
        val folderId: String,
        val items: Int,
    ) : SyncthingEvent

    data class StateChanged(
        override val id: Long,
        override val time: String,
        val folderId: String,
        val to: String,
    ) : SyncthingEvent

    data class Ignored(
        override val id: Long,
        override val time: String,
        val type: String,
    ) : SyncthingEvent
}
