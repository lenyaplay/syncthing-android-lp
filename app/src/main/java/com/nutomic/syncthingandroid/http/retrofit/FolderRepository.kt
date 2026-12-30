package com.nutomic.syncthingandroid.http.retrofit

import com.nutomic.syncthingandroid.http.retrofit.data.dto.CreateFolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.SetFolderIgnoresDto
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.util.FileUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class FolderRepository(
    private val clientHolder: SyncthingClientHolder,
    private val localConfig: LocalConfigDataSource,
    private val tildeAbsolutePath: String,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    @Inject
    constructor(
        clientHolder: SyncthingClientHolder,
        localConfig: LocalConfigDataSource,
    ) : this(
        clientHolder = clientHolder,
        localConfig = localConfig,
        tildeAbsolutePath = FileUtils.getSyncthingTildeAbsolutePath(),
        ioDispatcher = Dispatchers.IO,
    )

    /**
     * Adds a new folder via Syncthing REST API (`POST /rest/config/folders`) when available.
     *
     * Falls back to local `config.xml` only when offline (`configApi == null`), avoiding racing
     * against a live Syncthing Core process on transient I/O or 503 errors.
     */
    suspend fun addFolder(folder: CreateFolderConfigDto): Result<Unit> {
        if (folder.id.isBlank()) {
            return Result.failure(IllegalArgumentException("Folder ID is blank"))
        }
        if (folder.path.isBlank()) {
            return Result.failure(IllegalArgumentException("Folder path is blank"))
        }

        val configApi = clientHolder.configApiFlow.value ?: return localConfig.addFolder(folder)

        return executeRestWrite { configApi.addFolder(folder) }
    }

    /**
     * Replaces an existing folder config via Syncthing REST API (`PUT /rest/config/folders/{id}`)
     * when available.
     *
     * Falls back to local `config.xml` only when offline (`configApi == null`), avoiding racing
     * against a live Syncthing Core process on transient I/O or 503 errors.
     */
    suspend fun updateFolder(folder: FolderConfigDto): Result<Unit> {
        if (folder.id.isBlank()) {
            return Result.failure(IllegalArgumentException("Folder ID is blank"))
        }
        if (folder.path.isBlank()) {
            return Result.failure(IllegalArgumentException("Folder path is blank"))
        }

        val configApi = clientHolder.configApiFlow.value ?: return localConfig.updateFolder(folder)

        return executeRestWrite { configApi.replaceFolder(folder.id, folder) }
    }

    /**
     * Removes a folder via Syncthing REST API (`DELETE /rest/config/folders/{id}`) when available.
     *
     * Falls back to local `config.xml` only when offline (`configApi == null`), avoiding racing
     * against a live Syncthing Core process on transient I/O or 503 errors.
     */
    suspend fun deleteFolder(folderId: String): Result<Unit> {
        if (folderId.isBlank()) {
            return Result.failure(IllegalArgumentException("Folder ID is blank"))
        }

        val configApi =
            clientHolder.configApiFlow.value ?: return localConfig.deleteFolder(folderId)

        return executeRestWrite { configApi.deleteFolder(folderId) }
    }

    private suspend fun executeRestWrite(call: suspend () -> Unit): Result<Unit> =
        try {
            call()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    /**
     * Loads all folders via Syncthing REST API when available, falling back to local `config.xml`
     * if offline, on I/O failure, or on HTTP 5xx.
     */
    suspend fun getFolders(): Result<List<FolderConfigDto>> {
        val configApi = clientHolder.configApiFlow.value ?: return readFoldersFromXml()
        return runRestWithFallback(
            restCall = {
                val folders = configApi.getFolders().map { it.normalizePath() }
                Result.success(folders.sortedWith(FOLDERS_COMPARATOR))
            },
            shouldFallbackOnHttp = { it.code() in 500..599 },
            fallback = { readFoldersFromXml() },
        )
    }

    /**
     * Loads a single folder by [folderId] via REST API when available, falling back to local
     * `config.xml` if offline, on I/O failure, or on HTTP 5xx.
     *
     * Returns `Result.success(null)` if the folder does not exist (including HTTP 404).
     */
    suspend fun getFolder(folderId: String): Result<FolderConfigDto?> {
        if (folderId.isBlank()) {
            return Result.success(null)
        }

        val configApi =
            clientHolder.configApiFlow.value
                ?: return readFoldersFromXml().map { folders ->
                    folders.firstOrNull { it.id == folderId }
                }

        return runRestWithFallback(
            restCall = { Result.success(configApi.getFolder(folderId).normalizePath()) },
            onHttpError = { if (it.code() == 404) Result.success(null) else null },
            shouldFallbackOnHttp = { it.code() in 500..599 },
            fallback = {
                readFoldersFromXml().map { folders -> folders.firstOrNull { it.id == folderId } }
            },
        )
    }

    private fun FolderConfigDto.normalizePath(): FolderConfigDto =
        if (path == "~" || path.startsWith("~/")) {
            copy(path = tildeAbsolutePath + path.removePrefix("~"))
        } else {
            this
        }

    private suspend fun readFoldersFromXml(): Result<List<FolderConfigDto>> =
        localConfig.getFolders().map { folders ->
            folders.map { it.normalizePath() }.sortedWith(FOLDERS_COMPARATOR)
        }

    /**
     * Loads the folder's `.stignore` patterns via the Syncthing REST API when available, falling
     * back to reading the local `.stignore` file if offline, on I/O failure, or on HTTP 5xx.
     * Returns an empty list if no ignore file exists.
     */
    suspend fun getFolderIgnoreList(
        folderId: String,
        folderPath: String,
    ): Result<List<String>> {
        val dbApi = clientHolder.dbApiFlow.value ?: return readIgnoreFile(folderPath)
        return runRestWithFallback(
            restCall = {
                val dto = dbApi.getFolderIgnores(folderId = folderId)
                if (!dto.error.isNullOrBlank()) {
                    Result.failure(IllegalStateException(dto.error))
                } else {
                    Result.success(dto.ignore.orEmpty())
                }
            },
            shouldFallbackOnHttp = { it.code() in 500..599 },
            fallback = { readIgnoreFile(folderPath) },
        )
    }

    /**
     * Saves the folder's `.stignore` patterns via the Syncthing REST API when available, falling
     * back to writing the local `.stignore` file if offline, on I/O failure, or on HTTP 503.
     */
    suspend fun saveFolderIgnoreList(
        folderId: String,
        folderPath: String,
        ignoreText: String,
    ): Result<Unit> {
        val lines = if (ignoreText.isEmpty()) emptyList() else ignoreText.lines()
        val dbApi = clientHolder.dbApiFlow.value ?: return writeIgnoreFile(folderPath, lines)
        return runRestWithFallback(
            restCall = {
                val dto =
                    dbApi.postFolderIgnores(
                        folderId = folderId,
                        body = SetFolderIgnoresDto(ignore = lines),
                    )
                if (!dto.error.isNullOrBlank()) {
                    Result.failure(IllegalStateException(dto.error))
                } else {
                    Result.success(Unit)
                }
            },
            shouldFallbackOnHttp = { it.code() == 503 },
            fallback = { writeIgnoreFile(folderPath, lines) },
        )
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
            } catch (e: Exception) {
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
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    companion object {
        private val FOLDERS_COMPARATOR =
            compareBy<FolderConfigDto, String>(String.CASE_INSENSITIVE_ORDER) {
                    it.label.ifEmpty { it.id }
                }
                .thenBy { it.id }
    }
}
