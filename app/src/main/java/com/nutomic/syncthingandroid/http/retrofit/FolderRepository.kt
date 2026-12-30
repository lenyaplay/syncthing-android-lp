package com.nutomic.syncthingandroid.http.retrofit

import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.data.dto.CreateFolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.SetFolderIgnoresDto
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.util.FileUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import retrofit2.HttpException
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reads and updates Syncthing folder configs and `.stignore` files.
 *
 * - Config reads use REST when [SyncthingConnectionState.Online], fall back to local `config.xml`
 *   when `Offline` (or on I/O / HTTP 5xx while still not `Transitioning`), and fail with
 *   [SyncthingTransitioningException] while `Transitioning`.
 * - Config writes (`addFolder`, `updateFolder`, `deleteFolder`) are serialized via [writeMutex] on
 *   [appScope]: they go via REST when `Online`, directly to `config.xml` when `Offline`, and fail
 *   with [SyncthingTransitioningException] while `Transitioning`.
 */
@Singleton
class FolderRepository(
    private val clientHolder: SyncthingClientHolder,
    private val localConfig: LocalConfigDataSource,
    private val appScope: CoroutineScope,
    private val tildeAbsolutePath: String,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val writeMutex = Mutex()

    @Inject
    constructor(
        clientHolder: SyncthingClientHolder,
        localConfig: LocalConfigDataSource,
        @ApplicationScope appScope: CoroutineScope,
    ) : this(
        clientHolder = clientHolder,
        localConfig = localConfig,
        appScope = appScope,
        tildeAbsolutePath = FileUtils.getSyncthingTildeAbsolutePath(),
        ioDispatcher = Dispatchers.IO,
    )

    suspend fun addFolder(folder: CreateFolderConfigDto): Result<Unit> {
        if (folder.id.isBlank()) {
            return Result.failure(IllegalArgumentException("Folder ID is blank"))
        }
        if (folder.path.isBlank()) {
            return Result.failure(IllegalArgumentException("Folder path is blank"))
        }

        return appScope
            .async {
                writeMutex.withLock {
                    when (val state = clientHolder.connectionState.value) {
                        is SyncthingConnectionState.Online -> addFolderOnlineLocked(state, folder)
                        is SyncthingConnectionState.Offline -> localConfig.addFolder(folder)
                        is SyncthingConnectionState.Transitioning ->
                            Result.failure(SyncthingTransitioningException(state))
                    }
                }
            }
            .await()
    }

    private suspend fun addFolderOnlineLocked(
        state: SyncthingConnectionState.Online,
        folder: CreateFolderConfigDto,
    ): Result<Unit> {
        // Syncthing's POST /rest/config/folders is an upsert (cfg.SetFolder). Check existence first
        // to match offline ConfigXmlDataSource.addFolder() duplicate-ID rejection.
        try {
            state.configApi.getFolder(folder.id)
            return Result.failure(
                IllegalStateException("Folder '${folder.id}' already exists"),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpException) {
            if (e.code() != 404) {
                return Result.failure(e)
            }
        } catch (e: Exception) {
            return Result.failure(e)
        }

        val currentState = clientHolder.connectionState.value
        if (currentState is SyncthingConnectionState.Transitioning) {
            return Result.failure(SyncthingTransitioningException(currentState))
        }
        if (currentState !== state) {
            return Result.failure(IllegalStateException("Syncthing connection state changed"))
        }

        return executeRestWrite { state.configApi.addFolder(folder) }
    }

    suspend fun updateFolder(folder: FolderConfigDto): Result<Unit> {
        if (folder.id.isBlank()) {
            return Result.failure(IllegalArgumentException("Folder ID is blank"))
        }
        if (folder.path.isBlank()) {
            return Result.failure(IllegalArgumentException("Folder path is blank"))
        }

        return appScope
            .async {
                writeMutex.withLock {
                    when (val state = clientHolder.connectionState.value) {
                        is SyncthingConnectionState.Online ->
                            executeRestWrite { state.configApi.replaceFolder(folder.id, folder) }
                        is SyncthingConnectionState.Offline -> localConfig.updateFolder(folder)
                        is SyncthingConnectionState.Transitioning ->
                            Result.failure(SyncthingTransitioningException(state))
                    }
                }
            }
            .await()
    }

    suspend fun deleteFolder(folderId: String): Result<Unit> {
        if (folderId.isBlank()) {
            return Result.failure(IllegalArgumentException("Folder ID is blank"))
        }

        return appScope
            .async {
                writeMutex.withLock {
                    when (val state = clientHolder.connectionState.value) {
                        is SyncthingConnectionState.Online ->
                            executeRestWrite { state.configApi.deleteFolder(folderId) }
                        is SyncthingConnectionState.Offline -> localConfig.deleteFolder(folderId)
                        is SyncthingConnectionState.Transitioning ->
                            Result.failure(SyncthingTransitioningException(state))
                    }
                }
            }
            .await()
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

    suspend fun getFolders(): Result<List<FolderConfigDto>> {
        val configApi =
            when (val state = clientHolder.connectionState.value) {
                is SyncthingConnectionState.Online -> state.configApi
                is SyncthingConnectionState.Offline -> return readFoldersFromXml()
                is SyncthingConnectionState.Transitioning ->
                    return Result.failure(SyncthingTransitioningException(state))
            }
        return runRestWithFallback(
            restCall = {
                val folders = configApi.getFolders().map { it.normalizePath() }
                Result.success(folders.sortedWith(FOLDERS_COMPARATOR))
            },
            shouldFallbackOnHttp = { it.code() in 500..599 },
            canFallback = {
                val current = clientHolder.connectionState.value
                if (current is SyncthingConnectionState.Transitioning) {
                    SyncthingTransitioningException(current)
                } else {
                    null
                }
            },
            fallback = { readFoldersFromXml() },
        )
    }

    /**
     * Returns `Result.success(null)` if the folder does not exist (including HTTP 404), or
     * `Result.failure(IllegalArgumentException)` if [folderId] is blank.
     */
    suspend fun getFolder(folderId: String): Result<FolderConfigDto?> {
        if (folderId.isBlank()) {
            return Result.failure(IllegalArgumentException("Folder ID is blank"))
        }

        val configApi =
            when (val state = clientHolder.connectionState.value) {
                is SyncthingConnectionState.Online -> state.configApi
                is SyncthingConnectionState.Offline ->
                    return readFoldersFromXml().map { folders ->
                        folders.firstOrNull { it.id == folderId }
                    }
                is SyncthingConnectionState.Transitioning ->
                    return Result.failure(SyncthingTransitioningException(state))
            }

        return runRestWithFallback(
            restCall = { Result.success(configApi.getFolder(folderId).normalizePath()) },
            onHttpError = { if (it.code() == 404) Result.success(null) else null },
            shouldFallbackOnHttp = { it.code() in 500..599 },
            canFallback = {
                val current = clientHolder.connectionState.value
                if (current is SyncthingConnectionState.Transitioning) {
                    SyncthingTransitioningException(current)
                } else {
                    null
                }
            },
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
     * Reads `.stignore` patterns via REST when online, falling back to the local `.stignore` file
     * otherwise (or on I/O / HTTP 5xx). Returns an empty list if no ignore file exists.
     */
    suspend fun getFolderIgnoreList(
        folderId: String,
        folderPath: String,
    ): Result<List<String>> {
        val dbApi = clientHolder.onlineOrNull?.dbApi ?: return readIgnoreFile(folderPath)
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
     * Writes `.stignore` patterns via REST when online, falling back to the local `.stignore` file
     * when not online, on I/O failure, or on HTTP 503 (unlike `config.xml` mutations, `.stignore`
     * is not blocked during [SyncthingConnectionState.Transitioning]).
     */
    suspend fun saveFolderIgnoreList(
        folderId: String,
        folderPath: String,
        ignoreText: String,
    ): Result<Unit> {
        val lines = if (ignoreText.isEmpty()) emptyList() else ignoreText.lines()
        val dbApi = clientHolder.onlineOrNull?.dbApi ?: return writeIgnoreFile(folderPath, lines)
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
