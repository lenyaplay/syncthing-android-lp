package com.nutomic.syncthingandroid.events.handlers

import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.events.SyncthingEvent
import com.nutomic.syncthingandroid.events.SyncthingEventHandler
import com.nutomic.syncthingandroid.http.retrofit.FolderRepository
import com.nutomic.syncthingandroid.service.NotificationHandler
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Step 4 in the event pipeline: shows out-of-disk-space error notifications from `FolderErrors`
 * and failed `ItemFinished` events.
 */
@Singleton
class DiskSpaceErrorNotificationHandler @Inject constructor(
    private val notificationHandler: NotificationHandler,
    private val folderRepository: FolderRepository,
) : SyncthingEventHandler {

    override suspend fun handle(event: SyncthingEvent) {
        when (event) {
            is SyncthingEvent.FolderErrors -> handleFolderErrors(event)
            is SyncthingEvent.ItemFinished -> handleItemFinishedError(event)
            else -> Unit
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
            if (folder != null && folder.path.isNotBlank()) {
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
        private const val INSUFFICIENT_SPACE_MARKER = "insufficient space in basic"
        private const val NO_SPACE_LEFT_MARKER = "no space left on device"
    }
}
