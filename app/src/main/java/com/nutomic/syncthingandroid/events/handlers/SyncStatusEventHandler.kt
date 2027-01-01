package com.nutomic.syncthingandroid.events.handlers

import android.util.Log
import com.nutomic.syncthingandroid.events.SyncthingEvent
import com.nutomic.syncthingandroid.events.SyncthingEventHandler
import com.nutomic.syncthingandroid.http.retrofit.FolderRepository
import com.nutomic.syncthingandroid.http.retrofit.SyncStatusRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Step 2 in the event pipeline: updates [SyncStatusRepository] runtime status caches and triggers
 * [FolderSyncCompletionHandler] when a remote folder finishes syncing.
 */
@Singleton
class SyncStatusEventHandler @Inject constructor(
    private val syncStatusRepository: SyncStatusRepository,
    private val folderRepository: FolderRepository,
    private val folderSyncCompletionHandler: FolderSyncCompletionHandler,
) : SyncthingEventHandler {

    override suspend fun handle(event: SyncthingEvent) {
        when (event) {
            is SyncthingEvent.DeviceConnected ->
                syncStatusRepository.updateRemoteDeviceConnected(event.deviceId, true)
            is SyncthingEvent.DeviceDisconnected ->
                syncStatusRepository.updateRemoteDeviceConnected(event.deviceId, false)
            is SyncthingEvent.DevicePaused ->
                syncStatusRepository.updateRemoteDevicePaused(event.deviceId, true)
            is SyncthingEvent.DeviceResumed ->
                syncStatusRepository.updateRemoteDevicePaused(event.deviceId, false)
            is SyncthingEvent.FolderPaused ->
                syncStatusRepository.updateLocalFolderPause(event.folderId, true)
            is SyncthingEvent.FolderResumed ->
                syncStatusRepository.updateLocalFolderPause(event.folderId, false)
            is SyncthingEvent.FolderSummary ->
                syncStatusRepository.setLocalFolderStatus(
                    event.folderId,
                    SyncStatusRepository.toFolderStatus(event.summary),
                )
            is SyncthingEvent.StateChanged ->
                syncStatusRepository.updateLocalFolderState(event.folderId, event.to)
            is SyncthingEvent.LocalIndexUpdated -> {
                val lastFilename = event.filenames.lastOrNull() ?: return
                syncStatusRepository.setLocalFolderLastItemFinished(
                    folderId = event.folderId,
                    lastItemFinishedAction = "update",
                    lastItemFinishedItem = lastFilename,
                    lastItemFinishedTime = event.time,
                )
            }
            is SyncthingEvent.RemoteIndexUpdated -> {
                if (event.items > 0) {
                    syncStatusRepository.setRemoteIndexUpdated(event.folderId, true)
                }
            }
            is SyncthingEvent.ItemFinished -> handleItemFinished(event)
            is SyncthingEvent.FolderCompletion -> {
                ensureFolderCached(event.folderId)
                val outcome =
                    syncStatusRepository.recordRemoteCompletion(
                        deviceId = event.deviceId,
                        folderId = event.folderId,
                        needBytes = event.needBytes,
                        completion = event.completion,
                    )
                if (outcome != null) {
                    folderSyncCompletionHandler.onCompletion(outcome)
                }
            }
            is SyncthingEvent.ConfigSaved,
            is SyncthingEvent.FolderErrors,
            is SyncthingEvent.PendingDevicesChanged,
            is SyncthingEvent.PendingFoldersChanged,
            is SyncthingEvent.Ignored -> Unit
        }
    }

    private suspend fun handleItemFinished(event: SyncthingEvent.ItemFinished) {
        if (!event.error.isNullOrEmpty()) {
            return
        }
        if (event.action.isBlank() || event.folderId.isBlank() || event.item.isBlank()) {
            return
        }
        val folder = ensureFolderCached(event.folderId)
        if (folder == null || folder.path.isBlank() || folder.type.isBlank()) {
            Log.w(TAG, "ItemFinished: missing folder config for folderId=\"${event.folderId}\"")
            return
        }
        syncStatusRepository.setLocalFolderLastItemFinished(
            folderId = event.folderId,
            lastItemFinishedAction = event.action,
            lastItemFinishedItem = event.item,
            lastItemFinishedTime = event.time,
        )
    }

    private suspend fun ensureFolderCached(folderId: String) =
        folderRepository.getCachedFolderById(folderId)
            ?: if (folderRepository.folders.value == null) {
                folderRepository.reloadFolders(force = false).getOrNull()
                    ?.firstOrNull { it.id == folderId }
            } else {
                null
            }

    companion object {
        private const val TAG = "SyncStatusEventHandler"
    }
}
