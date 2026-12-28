package com.nutomic.syncthingandroid.http.retrofit

import android.content.Context
import com.nutomic.syncthingandroid.http.retrofit.data.dto.CreateFolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.SetFolderIgnoresDto
import com.nutomic.syncthingandroid.http.retrofit.data.mapper.toFolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.mapper.toLegacyFolder
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.util.ConfigXml
import com.nutomic.syncthingandroid.util.FileUtils
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@Singleton
class FolderRepository(
    private val clientHolder: SyncthingClientHolder,
    private val readLocalFolders: () -> List<FolderConfigDto>,
    private val writeLocalAddFolder: (CreateFolderConfigDto) -> Unit,
    private val writeLocalUpdateFolder: (FolderConfigDto) -> Unit,
    private val writeLocalDeleteFolder: (String) -> Unit,
    private val tildeAbsolutePath: String,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val xmlWriteMutex = Mutex()

    @Inject
    constructor(
        clientHolder: SyncthingClientHolder,
        context: Context,
    ) : this(
        clientHolder = clientHolder,
        readLocalFolders = {
            val configXml = ConfigXml(context)
            configXml.loadConfig()
            configXml.folders.map { it.toFolderConfigDto() }
        },
        writeLocalAddFolder = { folder ->
            val configXml = ConfigXml(context)
            configXml.loadConfig()
            if (configXml.folders.any { it.id == folder.id }) {
                throw IllegalStateException("Folder '${folder.id}' already exists")
            }
            configXml.addFolder(folder.toLegacyFolder())
            configXml.saveChanges()
        },
        writeLocalUpdateFolder = { folder ->
            val configXml = ConfigXml(context)
            configXml.loadConfig()
            if (configXml.folders.none { it.id == folder.id }) {
                throw NoSuchElementException("Folder '${folder.id}' not found")
            }
            configXml.updateFolder(folder.toLegacyFolder())
            configXml.saveChanges()
        },
        writeLocalDeleteFolder = { folderId ->
            val configXml = ConfigXml(context)
            configXml.loadConfig()
            configXml.removeFolder(folderId)
            configXml.saveChanges()
        },
        tildeAbsolutePath = FileUtils.getSyncthingTildeAbsolutePath(),
        ioDispatcher = Dispatchers.IO,
    )

    /**
     * Adds a new folder via Syncthing REST API (`POST /rest/config/folders`) when available,
     * falling back to local `config.xml` if offline, on I/O failure, or on HTTP 503.
     */
    suspend fun addFolder(folder: CreateFolderConfigDto): Result<Unit> {
        if (folder.id.isBlank()) {
            return Result.failure(IllegalArgumentException("Folder ID is blank"))
        }
        if (folder.path.isBlank()) {
            return Result.failure(IllegalArgumentException("Folder path is blank"))
        }

        val configApi =
            clientHolder.configApiFlow.value
                ?: return mutateConfigXml { writeLocalAddFolder(folder) }

        return runRestWithFallback(
            restCall = {
                configApi.addFolder(folder)
                Result.success(Unit)
            },
            shouldFallbackOnHttp = { it.code() == 503 },
            fallback = { mutateConfigXml { writeLocalAddFolder(folder) } },
        )
    }

    /**
     * Replaces an existing folder config via Syncthing REST API (`PUT /rest/config/folders/{id}`)
     * when available, falling back to local `config.xml` if offline, on I/O failure, or on
     * HTTP 503.
     */
    suspend fun updateFolder(folder: FolderConfigDto): Result<Unit> {
        if (folder.id.isBlank()) {
            return Result.failure(IllegalArgumentException("Folder ID is blank"))
        }
        if (folder.path.isBlank()) {
            return Result.failure(IllegalArgumentException("Folder path is blank"))
        }

        val configApi =
            clientHolder.configApiFlow.value
                ?: return mutateConfigXml { writeLocalUpdateFolder(folder) }

        return runRestWithFallback(
            restCall = {
                configApi.replaceFolder(folder.id, folder)
                Result.success(Unit)
            },
            shouldFallbackOnHttp = { it.code() == 503 },
            fallback = { mutateConfigXml { writeLocalUpdateFolder(folder) } },
        )
    }

    private suspend fun mutateConfigXml(action: () -> Unit): Result<Unit> =
        withContext(ioDispatcher) {
            xmlWriteMutex.withLock {
                try {
                    action()
                    Result.success(Unit)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
        }

    /**
     * Removes a folder via Syncthing REST API (`DELETE /rest/config/folders/{id}`) when available,
     * falling back to local `config.xml` if offline, on I/O failure, or on HTTP 503.
     */
    suspend fun deleteFolder(folderId: String): Result<Unit> {
        if (folderId.isBlank()) {
            return Result.failure(IllegalArgumentException("Folder ID is blank"))
        }

        val configApi =
            clientHolder.configApiFlow.value
                ?: return mutateConfigXml { writeLocalDeleteFolder(folderId) }

        return runRestWithFallback(
            restCall = {
                configApi.deleteFolder(folderId)
                Result.success(Unit)
            },
            shouldFallbackOnHttp = { it.code() == 503 },
            fallback = { mutateConfigXml { writeLocalDeleteFolder(folderId) } },
        )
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
        withContext(ioDispatcher) {
            try {
                val folders = readLocalFolders().map { it.normalizePath() }
                Result.success(folders.sortedWith(FOLDERS_COMPARATOR))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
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
