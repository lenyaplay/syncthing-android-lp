package com.nutomic.syncthingandroid.events.handlers

import android.content.Context
import android.media.MediaScannerConnection
import android.provider.MediaStore
import android.util.Log
import com.nutomic.syncthingandroid.events.SyncthingEvent
import com.nutomic.syncthingandroid.events.SyncthingEventHandler
import com.nutomic.syncthingandroid.http.retrofit.FolderRepository
import com.nutomic.syncthingandroid.service.Constants
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Step 4 in the event pipeline: updates Android `MediaStore` / `MediaScanner` off the main thread
 * when files are created, updated, or deleted.
 */
@Singleton
class MediaStoreEventHandler(
    private val folderRepository: FolderRepository,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val fileExists: (String) -> Boolean = { File(it).exists() },
    private val deleteFromMediaStore: (String) -> Int,
    private val scanFile: (String) -> Unit,
) : SyncthingEventHandler {

    @Inject
    constructor(
        context: Context,
        folderRepository: FolderRepository,
    ) : this(
        folderRepository = folderRepository,
        ioDispatcher = Dispatchers.IO,
        fileExists = { File(it).exists() },
        deleteFromMediaStore = { fullFilePath ->
            val contentUri = MediaStore.Files.getContentUri("external")
            context.contentResolver.delete(
                contentUri,
                MediaStore.MediaColumns.DATA + " = ?",
                arrayOf(fullFilePath),
            )
        },
        scanFile = { fullFilePath ->
            MediaScannerConnection.scanFile(
                context.applicationContext,
                arrayOf(fullFilePath),
                null,
                null,
            )
        },
    )

    override suspend fun handle(event: SyncthingEvent) {
        if (event !is SyncthingEvent.ItemFinished) {
            return
        }
        if (!event.error.isNullOrEmpty()) {
            return
        }
        if (event.action.isBlank() || event.folderId.isBlank() || event.item.isBlank()) {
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
        // Require BOTH path and type to be non-blank (fixes legacy `||` NPE / "null/..." path bug).
        if (folder == null || folder.path.isBlank() || folder.type.isBlank()) {
            Log.w(TAG, "Skipping MediaStore update: missing folder config for ${event.folderId}")
            return
        }
        if (folder.type == Constants.FOLDER_TYPE_RECEIVE_ENCRYPTED) {
            return
        }

        val fullFilePath = folder.path + File.separator + event.item
        withContext(ioDispatcher) {
            when (event.action) {
                "delete" -> handleDelete(fullFilePath)
                "update" -> {
                    Log.i(TAG, "MediaScanner: rescanning file: $fullFilePath")
                    scanFile(fullFilePath)
                }
                "metadata" -> Log.i(TAG, "MediaScanner: skipping metadata-only change: $fullFilePath")
                else -> Log.w(TAG, "Unhandled ItemFinished action: \"${event.action}\"")
            }
        }
    }

    private fun handleDelete(fullFilePath: String) {
        if (fileExists(fullFilePath)) {
            Log.i(TAG, "MediaStore: skip deletion because file still exists: $fullFilePath")
            return
        }
        val deletedRows =
            try {
                deleteFromMediaStore(fullFilePath)
            } catch (e: SecurityException) {
                Log.w(TAG, "MediaStore: delete denied for $fullFilePath", e)
                0
            } catch (e: Exception) {
                Log.w(TAG, "MediaStore: delete failed for $fullFilePath", e)
                0
            }
        if (deletedRows <= 0) {
            scanFile(fullFilePath)
        }
    }

    companion object {
        private const val TAG = "MediaStoreEventHandler"
    }
}
