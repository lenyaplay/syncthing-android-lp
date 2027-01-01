package com.nutomic.syncthingandroid.http.retrofit

import androidx.core.util.Consumer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import retrofit2.HttpException
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reads and updates Syncthing folder configs and `.stignore` files.
 *
 * - Config reads use REST when [SyncthingConnectionState.Online], fall back to local `config.xml`
 *   when `Offline` (or on I/O / HTTP 5xx while still not `Transitioning`), and fail with
 *   [SyncthingTransitioningException] while `Transitioning`.
 * - Maintains an immutable in-memory [folders] snapshot refreshed on connection transitions,
 *   config replacement, successful writes, and [refreshAsync].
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
    private val rawConfigMutator: RawConfigMutator = RawConfigMutator(clientHolder, appScope),
    observeState: Boolean = true,
) {
    private val _folders = MutableStateFlow<List<FolderConfigDto>?>(null)
    val folders: StateFlow<List<FolderConfigDto>?> = _folders.asStateFlow()

    private class InFlightReload<T>(
        val state: SyncthingConnectionState,
        val gen: Long,
        val version: Long,
        val deferred: Deferred<Result<T>>,
    )

    private val writeMutex = Mutex()
    private val reloadLock = Any()
    private var inFlightFoldersReload: InFlightReload<List<FolderConfigDto>>? = null
    private val writeVersion = AtomicLong(0L)
    private val cacheGeneration = AtomicLong(0L)
    private val foldersReloadSeq = AtomicLong(0L)
    private var lastAppliedFoldersReloadSeq = 0L
    private val inFlightWrites = AtomicInteger(0)

    @Inject
    constructor(
        clientHolder: SyncthingClientHolder,
        localConfig: LocalConfigDataSource,
        rawConfigMutator: RawConfigMutator,
        @ApplicationScope appScope: CoroutineScope,
    ) : this(
        clientHolder = clientHolder,
        localConfig = localConfig,
        appScope = appScope,
        tildeAbsolutePath = FileUtils.getSyncthingTildeAbsolutePath(),
        ioDispatcher = Dispatchers.IO,
        rawConfigMutator = rawConfigMutator,
        observeState = true,
    )

    init {
        if (observeState) {
            appScope.launch {
                clientHolder.connectionState.collectLatest { state ->
                    cacheGeneration.incrementAndGet()
                    if (state is SyncthingConnectionState.Transitioning) {
                        return@collectLatest
                    }
                    reloadFolders()
                }
            }
            appScope.launch {
                localConfig.configReplaced.collectLatest {
                    invalidateCache()
                    if (clientHolder.connectionState.value !is SyncthingConnectionState.Transitioning) {
                        reloadFolders()
                    }
                }
            }
        }
    }

    private suspend fun invalidateCache() {
        writeMutex.withLock {
            writeVersion.incrementAndGet()
            cacheGeneration.incrementAndGet()
            lastAppliedFoldersReloadSeq = foldersReloadSeq.incrementAndGet()
            _folders.value = null
        }
    }

    fun refreshAsync() {
        appScope.launch { reloadFolders() }
    }

    fun getCachedFolders(): List<FolderConfigDto> = _folders.value.orEmpty()

    fun getCachedFolderById(folderId: String): FolderConfigDto? =
        _folders.value?.firstOrNull { it.id == folderId }

    fun getCachedSharedFolders(deviceId: String): List<FolderConfigDto> =
        _folders.value.orEmpty().filter { folder ->
            folder.devices.any { it.deviceID == deviceId }
        }

    fun observeFolders(
        owner: LifecycleOwner,
        onFolders: Consumer<List<FolderConfigDto>>,
    ) {
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                withContext(Dispatchers.Main.immediate) {
                    folders.filterNotNull().collect { list ->
                        onFolders.accept(list)
                    }
                }
            }
        }
    }

    fun loadFolders(
        owner: LifecycleOwner,
        onSuccess: Consumer<List<FolderConfigDto>>,
        onError: Consumer<Throwable>,
    ) {
        owner.lifecycleScope.launch {
            val result = reloadFolders()
            withContext(Dispatchers.Main.immediate) {
                result.fold(
                    onSuccess = { onSuccess.accept(it) },
                    onFailure = { onError.accept(it) },
                )
            }
        }
    }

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
                    val state = clientHolder.connectionState.value
                    if (state is SyncthingConnectionState.Transitioning) {
                        return@withLock Result.failure(SyncthingTransitioningException(state))
                    }
                    inFlightWrites.incrementAndGet()
                    writeVersion.incrementAndGet()
                    try {
                        val result =
                            when (state) {
                                is SyncthingConnectionState.Online ->
                                    rawConfigMutator.withOnlineWriteLock(state) {
                                        addFolderOnlineLocked(state, folder)
                                    }
                                is SyncthingConnectionState.Offline -> localConfig.addFolder(folder)
                            }
                        if (result.isSuccess) {
                            refreshFoldersAfterWriteLocked(state)
                        }
                        result
                    } finally {
                        writeVersion.incrementAndGet()
                        inFlightWrites.decrementAndGet()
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
        if (isPathSegmentSafe(folder.id)) {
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
        } else {
            val exists =
                try {
                    state.configApi.getFolders().any { it.id == folder.id }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return Result.failure(e)
                }
            if (exists) {
                return Result.failure(
                    IllegalStateException("Folder '${folder.id}' already exists"),
                )
            }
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
                    val state = clientHolder.connectionState.value
                    if (state is SyncthingConnectionState.Transitioning) {
                        return@withLock Result.failure(SyncthingTransitioningException(state))
                    }
                    inFlightWrites.incrementAndGet()
                    writeVersion.incrementAndGet()
                    try {
                        val result =
                            when (state) {
                                is SyncthingConnectionState.Online ->
                                    rawConfigMutator.withOnlineWriteLock(state) {
                                        executeRestWrite {
                                            if (isPathSegmentSafe(folder.id)) {
                                                state.configApi.replaceFolder(folder.id, folder)
                                            } else {
                                                state.configApi.upsertFolder(folder)
                                            }
                                        }
                                    }
                                is SyncthingConnectionState.Offline ->
                                    localConfig.updateFolder(folder)
                            }
                        if (result.isSuccess && _folders.value != null && clientHolder.connectionState.value === state) {
                            val normalized = folder.normalizePath()
                            val updated =
                                _folders.value
                                    .orEmpty()
                                    .filterNot { it.id == normalized.id } + normalized
                            _folders.value = updated.sortedWith(FOLDERS_COMPARATOR)
                        }
                        result
                    } finally {
                        writeVersion.incrementAndGet()
                        inFlightWrites.decrementAndGet()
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
                    val state = clientHolder.connectionState.value
                    if (state is SyncthingConnectionState.Transitioning) {
                        return@withLock Result.failure(SyncthingTransitioningException(state))
                    }
                    inFlightWrites.incrementAndGet()
                    writeVersion.incrementAndGet()
                    try {
                        val result =
                            when (state) {
                                is SyncthingConnectionState.Online ->
                                    if (isPathSegmentSafe(folderId)) {
                                        rawConfigMutator.withOnlineWriteLock(state) {
                                            executeRestWrite { state.configApi.deleteFolder(folderId) }
                                        }
                                    } else {
                                        deleteFolderViaReplaceOnlineLocked(folderId)
                                    }
                                is SyncthingConnectionState.Offline ->
                                    localConfig.deleteFolder(folderId)
                            }
                        if (result.isSuccess && _folders.value != null && clientHolder.connectionState.value === state) {
                            _folders.value = _folders.value.orEmpty().filterNot { it.id == folderId }
                        }
                        result
                    } finally {
                        writeVersion.incrementAndGet()
                        inFlightWrites.decrementAndGet()
                    }
                }
            }
            .await()
    }

    private suspend fun deleteFolderViaReplaceOnlineLocked(
        folderId: String,
    ): Result<Unit> =
        // PUT /rest/config/folders calls cfg.SetFolders which only upserts and never deletes.
        // Replace the full raw config JSON via PUT /rest/config so omitted folders are removed
        // while preserving every other field (including `~` paths and hashed `gui.password`).
        rawConfigMutator.mutateOnline { config ->
            val foldersArray =
                config["folders"] as? JsonArray
                    ?: return@mutateOnline Result.failure(
                        IllegalStateException("Config JSON is missing 'folders' array"),
                    )
            val remaining =
                foldersArray.filterNot { element ->
                    val idElement = (element as? JsonObject)?.get("id")
                    idElement is JsonPrimitive && idElement.isString && idElement.content == folderId
                }
            if (remaining.size == foldersArray.size) {
                return@mutateOnline Result.success(null)
            }
            Result.success(JsonObject(config + ("folders" to JsonArray(remaining))))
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

    suspend fun getFolders(): Result<List<FolderConfigDto>> = reloadFolders()

    suspend fun reloadFolders(force: Boolean = false): Result<List<FolderConfigDto>> {
        val stateAtStart = clientHolder.connectionState.value
        if (stateAtStart is SyncthingConnectionState.Transitioning) {
            return Result.failure(SyncthingTransitioningException(stateAtStart))
        }
        val versionBefore = writeVersion.get()
        val genBefore = cacheGeneration.get()
        val entry =
            synchronized(reloadLock) {
                val existing = inFlightFoldersReload
                if (
                    !force &&
                        inFlightWrites.get() == 0 &&
                        existing != null &&
                        existing.deferred.isActive &&
                        existing.state === stateAtStart &&
                        existing.gen == genBefore &&
                        existing.version == versionBefore
                ) {
                    existing
                } else {
                    val seq = foldersReloadSeq.incrementAndGet()
                    val createdDeferred =
                        appScope.async(start = CoroutineStart.LAZY) {
                            fetchAndStoreFolders(stateAtStart, genBefore, versionBefore, seq)
                        }
                    val created =
                        InFlightReload(stateAtStart, genBefore, versionBefore, createdDeferred)
                    inFlightFoldersReload = created
                    createdDeferred.invokeOnCompletion {
                        synchronized(reloadLock) {
                            if (inFlightFoldersReload === created) {
                                inFlightFoldersReload = null
                            }
                        }
                    }
                    created
                }
            }
        entry.deferred.start()
        return entry.deferred.await()
    }

    private suspend fun fetchAndStoreFolders(
        stateAtStart: SyncthingConnectionState,
        genBefore: Long,
        versionBefore: Long,
        seq: Long,
    ): Result<List<FolderConfigDto>> {
        val result = fetchFoldersForState(stateAtStart)
        result.onSuccess { loaded ->
            if (
                clientHolder.connectionState.value === stateAtStart &&
                    cacheGeneration.get() == genBefore &&
                    inFlightWrites.get() == 0 &&
                    writeVersion.get() == versionBefore
            ) {
                writeMutex.withLock {
                    if (
                        seq > lastAppliedFoldersReloadSeq &&
                            clientHolder.connectionState.value === stateAtStart &&
                            cacheGeneration.get() == genBefore &&
                            inFlightWrites.get() == 0 &&
                            writeVersion.get() == versionBefore
                    ) {
                        lastAppliedFoldersReloadSeq = seq
                        _folders.value = loaded
                    }
                }
            }
        }
        return result
    }

    private suspend fun refreshFoldersAfterWriteLocked(state: SyncthingConnectionState) {
        if (clientHolder.connectionState.value !== state) return
        val refreshed = fetchFoldersForState(state)
        refreshed.onSuccess { loaded ->
            if (clientHolder.connectionState.value === state) {
                _folders.value = loaded
            }
        }
    }

    private suspend fun fetchFoldersForState(
        stateAtStart: SyncthingConnectionState,
    ): Result<List<FolderConfigDto>> {
        val configApi =
            when (stateAtStart) {
                is SyncthingConnectionState.Online -> stateAtStart.configApi
                is SyncthingConnectionState.Offline -> return readFoldersFromXml()
                is SyncthingConnectionState.Transitioning ->
                    return Result.failure(SyncthingTransitioningException(stateAtStart))
            }
        return runRestWithFallback(
            restCall = {
                val folders = configApi.getFolders().map { it.normalizePath() }
                Result.success(folders.sortedWith(FOLDERS_COMPARATOR))
            },
            shouldFallbackOnHttp = { it.code() in 500..599 },
            canFallback = {
                val current = clientHolder.connectionState.value
                when {
                    current is SyncthingConnectionState.Transitioning ->
                        SyncthingTransitioningException(current)
                    current !== stateAtStart ->
                        IllegalStateException("Connection state changed")
                    else -> null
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
            restCall = {
                val folder =
                    if (isPathSegmentSafe(folderId)) {
                        configApi.getFolder(folderId).normalizePath()
                    } else {
                        configApi.getFolders().firstOrNull { it.id == folderId }?.normalizePath()
                    }
                Result.success(folder)
            },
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
    ): Result<FolderIgnoreListResult> {
        val dbApi =
            clientHolder.onlineOrNull?.dbApi
                ?: return readIgnoreFile(folderPath).map { FolderIgnoreListResult(it) }
        return runRestWithFallback(
            restCall = {
                val dto = dbApi.getFolderIgnores(folderId = folderId)
                if (!dto.error.isNullOrBlank()) {
                    if (dto.ignore != null) {
                        Result.success(
                            FolderIgnoreListResult(lines = dto.ignore, parseError = dto.error),
                        )
                    } else {
                        Result.failure(IllegalStateException(dto.error))
                    }
                } else {
                    Result.success(FolderIgnoreListResult(lines = dto.ignore.orEmpty()))
                }
            },
            shouldFallbackOnHttp = { it.code() in 500..599 },
            fallback = { readIgnoreFile(folderPath).map { FolderIgnoreListResult(it) } },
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

        /**
         * Returns `false` for folder IDs that would break `/rest/config/folders/{id}` routing
         * (`httprouter` splits `/`, Go `path.Clean` redirects `.`/`..`, and control chars break URLs).
         */
        internal fun isPathSegmentSafe(folderId: String): Boolean =
            folderId.isNotEmpty() &&
                folderId != "." &&
                folderId != ".." &&
                '/' !in folderId &&
                '\\' !in folderId &&
                folderId.none { it < ' ' || it == '\u007F' }
    }
}

data class FolderIgnoreListResult(
    val lines: List<String>,
    val parseError: String? = null,
)
