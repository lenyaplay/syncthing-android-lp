package com.nutomic.syncthingandroid.http.retrofit

import android.util.Log
import com.nutomic.syncthingandroid.http.retrofit.data.dto.SetFolderIgnoresDto
import com.nutomic.syncthingandroid.service.Constants
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Singleton
class FolderRepository(
    private val clientHolder: SyncthingClientHolder,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    @Inject constructor(clientHolder: SyncthingClientHolder) : this(clientHolder, Dispatchers.IO)

    /**
     * Loads the folder's `.stignore` patterns via the Syncthing REST API when available, falling
     * back to reading the local `.stignore` file if offline or on I/O failure. Returns an empty
     * list if no ignore file exists.
     */
    suspend fun getFolderIgnoreList(
        folderId: String,
        folderPath: String,
    ): Result<List<String>> {
        val dbApi = clientHolder.dbApiFlow.value
        if (dbApi != null) {
            try {
                val dto = dbApi.getFolderIgnores(folderId = folderId)
                if (!dto.error.isNullOrBlank()) {
                    return Result.failure(IllegalStateException(dto.error))
                }
                return Result.success(dto.ignore.orEmpty())
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                Log.w(TAG, "getFolderIgnoreList: REST failed, falling back to local file", e)
            } catch (e: Exception) {
                return Result.failure(e)
            }
        }

        return readIgnoreFile(folderPath)
    }

    /**
     * Saves the folder's `.stignore` patterns via the Syncthing REST API when available, falling
     * back to writing the local `.stignore` file if offline or on I/O failure.
     */
    suspend fun saveFolderIgnoreList(
        folderId: String,
        folderPath: String,
        ignoreText: String,
    ): Result<Unit> {
        val lines = if (ignoreText.isEmpty()) emptyList() else ignoreText.lines()
        val dbApi = clientHolder.dbApiFlow.value
        if (dbApi != null) {
            try {
                val dto =
                    dbApi.postFolderIgnores(
                        folderId = folderId,
                        body = SetFolderIgnoresDto(ignore = lines),
                    )
                if (!dto.error.isNullOrBlank()) {
                    return Result.failure(IllegalStateException(dto.error))
                }
                return Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                Log.w(TAG, "saveFolderIgnoreList: REST failed, falling back to local file", e)
            } catch (e: Exception) {
                return Result.failure(e)
            }
        }

        return writeIgnoreFile(folderPath, lines)
    }

    private suspend fun readIgnoreFile(folderPath: String): Result<List<String>> =
        withContext(ioDispatcher) {
            if (folderPath.isBlank()) {
                return@withContext Result.success(emptyList())
            }
            try {
                val file = File(folderPath, Constants.FILENAME_STIGNORE)
                if (!file.exists()) {
                    Result.success(emptyList())
                } else {
                    Result.success(file.readLines(Charsets.UTF_8))
                }
            } catch (e: IOException) {
                Log.e(
                    TAG,
                    "readIgnoreFile: Failed to read '$folderPath/${Constants.FILENAME_STIGNORE}'",
                    e,
                )
                Result.failure(e)
            }
        }

    private suspend fun writeIgnoreFile(
        folderPath: String,
        lines: List<String>,
    ): Result<Unit> =
        withContext(ioDispatcher) {
            if (folderPath.isBlank()) {
                return@withContext Result.failure(IllegalArgumentException("Folder path is blank"))
            }
            try {
                val file = File(folderPath, Constants.FILENAME_STIGNORE)
                file.writeText(lines.joinToString("\n"), Charsets.UTF_8)
                Result.success(Unit)
            } catch (e: IOException) {
                Log.w(
                    TAG,
                    "writeIgnoreFile: Failed to write '$folderPath/${Constants.FILENAME_STIGNORE}'",
                    e,
                )
                Result.failure(e)
            }
        }

    companion object {
        private const val TAG = "FolderRepository"
    }
}
