package com.nutomic.syncthingandroid.events.handlers

import android.util.Log
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.events.SyncthingEvent
import com.nutomic.syncthingandroid.events.SyncthingEventHandler
import com.nutomic.syncthingandroid.http.retrofit.DeviceRepository
import com.nutomic.syncthingandroid.http.retrofit.FolderRepository
import com.nutomic.syncthingandroid.service.NotificationHandler
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Step 3 in the event pipeline: displays pending device/folder consent notifications and out-of-
 * disk-space error notifications.
 */
@Singleton
class PendingAndErrorNotificationHandler @Inject constructor(
    private val notificationHandler: NotificationHandler,
    private val deviceRepository: DeviceRepository,
    private val folderRepository: FolderRepository,
) : SyncthingEventHandler {

    override suspend fun handle(event: SyncthingEvent) {
        when (event) {
            is SyncthingEvent.PendingDevicesChanged -> handlePendingDevices(event)
            is SyncthingEvent.PendingFoldersChanged -> handlePendingFolders(event)
            is SyncthingEvent.FolderErrors -> handleFolderErrors(event)
            is SyncthingEvent.ItemFinished -> handleItemFinishedError(event)
            else -> Unit
        }
    }

    private fun handlePendingDevices(event: SyncthingEvent.PendingDevicesChanged) {
        for (entry in event.added) {
            if (entry.name.isEmpty() && entry.deviceId.length < 7) {
                Log.w(TAG, "Skipping pending device with malformed ID: ${entry.deviceId}")
                continue
            }
            Log.d(TAG, "Unknown device '${entry.name}' (${entry.deviceId}) wants to connect")
            notificationHandler.showDeviceConnectNotification(
                entry.deviceId,
                entry.name,
                entry.address,
            )
        }
    }

    private suspend fun handlePendingFolders(event: SyncthingEvent.PendingFoldersChanged) {
        if (event.added.isEmpty()) {
            return
        }
        val devices =
            if (deviceRepository.devices.value == null) {
                deviceRepository.reloadDevices(force = false).getOrNull()
                    ?: deviceRepository.getCachedDevices(false)
            } else {
                deviceRepository.getCachedDevices(false)
            }
        val folders =
            if (folderRepository.folders.value == null) {
                folderRepository.reloadFolders(force = false).getOrNull()
                    ?: folderRepository.getCachedFolders()
            } else {
                folderRepository.getCachedFolders()
            }

        for (entry in event.added) {
            val deviceName =
                devices.firstOrNull { it.deviceID == entry.deviceId }?.displayName
                    ?: entry.deviceId.take(7)
            val isNewFolder = folders.none { it.id == entry.folderId }
            Log.d(
                TAG,
                "Device '${entry.deviceId}' wants to share folder '${entry.folderLabel}' (${entry.folderId})",
            )
            notificationHandler.showFolderShareNotification(
                entry.deviceId,
                deviceName,
                entry.folderId,
                entry.folderLabel,
                entry.receiveEncrypted,
                isNewFolder,
            )
        }
    }

    private fun handleFolderErrors(event: SyncthingEvent.FolderErrors) {
        for (entry in event.errors) {
            if (entry.error.contains(INSUFFICIENT_SPACE_MARKER) && entry.path.isNotEmpty()) {
                notificationHandler.showCrashedNotification(
                    R.string.notification_out_of_disk_space,
                    shortenPath(entry.path),
                )
            }
        }
    }

    private suspend fun handleItemFinishedError(event: SyncthingEvent.ItemFinished) {
        val error = event.error
        if (error.isNullOrEmpty() || !error.contains(NO_SPACE_LEFT_MARKER)) {
            return
        }
        val folder =
            folderRepository.getCachedFolderById(event.folderId)
                ?: if (folderRepository.folders.value == null) {
                    folderRepository.reloadFolders(force = false).getOrNull()
                        ?.firstOrNull { it.id == event.folderId }
                } else {
                    null
                }
        val displayPath =
            if (folder != null && folder.path.isNotBlank() && folder.type.isNotBlank()) {
                folder.path + File.separator + event.item
            } else {
                event.item
            }
        if (displayPath.isNotEmpty()) {
            notificationHandler.showCrashedNotification(
                R.string.notification_out_of_disk_space,
                shortenPath(displayPath),
            )
        }
    }

    private fun shortenPath(path: String): String {
        val segments = path.split(File.separator)
        return if (segments.size < 2) {
            path
        } else {
            segments[segments.size - 2] + File.separator + segments[segments.size - 1]
        }
    }

    companion object {
        private const val TAG = "PendingErrorNotify"
        private const val INSUFFICIENT_SPACE_MARKER = "insufficient space in basic"
        private const val NO_SPACE_LEFT_MARKER = "no space left on device"
    }
}
