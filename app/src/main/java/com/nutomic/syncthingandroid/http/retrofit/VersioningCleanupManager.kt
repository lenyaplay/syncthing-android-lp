package com.nutomic.syncthingandroid.http.retrofit

import android.content.SharedPreferences
import android.util.Log
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchFolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchVersioningDto
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource
import com.nutomic.syncthingandroid.service.Constants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Periodically lowers `versioning.cleanupIntervalS` to [tempCleanupIntervalS] on every N-th online
 * startup so short Syncthing sessions still run file-versioning cleanup, while persisting the
 * original per-folder intervals in [SharedPreferences] so they are restored reliably after
 * [cleanupWindowMs], on shutdown/offline transition, before `exportConfig`, or after process death.
 *
 * Lock ordering rule: always acquire [mutex] BEFORE [rawConfigMutator] or [localConfig]; never
 * hold [mutex] across [delay].
 */
@Singleton
class VersioningCleanupManager(
    private val clientHolder: SyncthingClientHolder,
    private val localConfig: LocalConfigDataSource,
    private val rawConfigMutator: RawConfigMutator,
    private val sharedPreferences: SharedPreferences,
    private val json: Json,
    private val appScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val cleanupWindowMs: Long = DEFAULT_CLEANUP_WINDOW_MS,
    private val cleanupEveryNStarts: Int = DEFAULT_CLEANUP_EVERY_N_STARTS,
    private val tempCleanupIntervalS: Int = DEFAULT_TEMP_CLEANUP_INTERVAL_S,
    observeState: Boolean = true,
) {
    private val mutex = Mutex()
    private val timerLock = Any()
    private var restoreTimerJob: Job? = null
    private var lastHandledOnline: SyncthingConnectionState.Online? = null
    private val configEpoch = AtomicLong(0L)

    @Inject
    constructor(
        clientHolder: SyncthingClientHolder,
        localConfig: LocalConfigDataSource,
        rawConfigMutator: RawConfigMutator,
        sharedPreferences: SharedPreferences,
        json: Json,
        @ApplicationScope appScope: CoroutineScope,
    ) : this(
        clientHolder = clientHolder,
        localConfig = localConfig,
        rawConfigMutator = rawConfigMutator,
        sharedPreferences = sharedPreferences,
        json = json,
        appScope = appScope,
        ioDispatcher = Dispatchers.IO,
        cleanupWindowMs = DEFAULT_CLEANUP_WINDOW_MS,
        cleanupEveryNStarts = DEFAULT_CLEANUP_EVERY_N_STARTS,
        tempCleanupIntervalS = DEFAULT_TEMP_CLEANUP_INTERVAL_S,
        observeState = true,
    )

    init {
        if (observeState) {
            // Do NOT collect localConfig.configReplaced here: SyncthingService.extractImportedConfig()
            // calls invalidatePendingForReplacedConfig() synchronously before notifyConfigReplaced().
            // Collecting the async Flow too could process a stale emission after a new online session
            // has already lowered cleanupIntervalS, wiping its pending restore map and timer.
            appScope.launch {
                clientHolder.connectionState.collect { state ->
                    when (state) {
                        is SyncthingConnectionState.Transitioning -> {
                            clearLastHandledOnline()
                            cancelPendingTimer()
                        }
                        is SyncthingConnectionState.Offline -> {
                            clearLastHandledOnline()
                            cancelPendingTimer()
                            mutex.withLock {
                                restorePendingOfflineLocked()
                            }
                        }
                        is SyncthingConnectionState.Online -> {
                            val shouldHandle =
                                synchronized(timerLock) {
                                    if (state === lastHandledOnline) {
                                        false
                                    } else {
                                        lastHandledOnline = state
                                        true
                                    }
                                }
                            if (shouldHandle) {
                                cancelPendingTimer()
                                handleOnlineSession(state)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun clearLastHandledOnline() {
        synchronized(timerLock) {
            lastHandledOnline = null
        }
    }

    /**
     * Cancels the scheduled online restore timer without clearing persisted pending restore
     * entries so restoration still runs on the next offline or online transition.
     */
    fun cancelPendingTimer() {
        val jobToCancel =
            synchronized(timerLock) {
                val job = restoreTimerJob
                restoreTimerJob = null
                job
            }
        jobToCancel?.cancel()
    }

    /**
     * Synchronously invalidates any in-flight or pending cleanup-interval restore entries when
     * `config.xml` is replaced externally (e.g. `importConfig`), BEFORE the service transitions
     * back to `Offline` or `Online`. Must be called off the main thread.
     */
    fun invalidatePendingForReplacedConfig() {
        configEpoch.incrementAndGet()
        cancelPendingTimer()
        if (!clearPendingRestoreSync()) {
            Log.w(TAG, "Failed to clear pending versioning cleanup restore after config replace")
        }
    }

    /**
     * Synchronously restores any pending lowered `cleanupIntervalS` values directly in
     * `config.xml` when the caller (`SyncthingService.exportConfig`) guarantees the native binary
     * is stopped, so backups never permanently capture `tempCleanupIntervalS`.
     *
     * Intentionally does NOT acquire [mutex] so it cannot deadlock behind an in-flight REST call;
     * bumping [configEpoch] invalidates concurrent runs before they touch `config.xml` or prefs.
     *
     * Returns `null` on success or the failure [Throwable] on error.
     */
    fun restorePendingForStoppedBinaryBlocking(): Throwable? {
        val epoch = configEpoch.incrementAndGet()
        cancelPendingTimer()
        return runBlocking(ioDispatcher) {
            if (readPendingRestoreSync().isEmpty()) {
                return@runBlocking null
            }
            val result =
                localConfig.applyVersioningCleanupIntervalsAtomic(
                    canWrite = { configEpoch.get() == epoch },
                    diffProvider = { folders ->
                        if (configEpoch.get() != epoch) {
                            emptyMap()
                        } else {
                            computeRestoreDiff(folders, readPendingRestoreSync())
                        }
                    },
                )
            val applied = result.getOrElse { error -> return@runBlocking error }
            if (applied && configEpoch.get() == epoch) {
                clearPendingRestore()
            }
            null
        }
    }

    internal suspend fun handleOnlineSession(onlineState: SyncthingConnectionState.Online) {
        val epoch = configEpoch.get()
        val shouldScheduleTimer =
            mutex.withLock {
                if (
                    configEpoch.get() != epoch ||
                        clientHolder.connectionState.value !== onlineState
                ) {
                    return@withLock false
                }
                val pending = readPendingRestore()
                if (pending.isNotEmpty()) {
                    Log.i(TAG, "Restoring ${pending.size} pending versioning cleanup interval(s)")
                    restorePendingOnlineLocked(onlineState, epoch)
                    incrementStartCounter()
                    return@withLock false
                }

                val startupCounter = incrementStartCounter() ?: return@withLock false
                if (cleanupEveryNStarts <= 0 || startupCounter % cleanupEveryNStarts != 0) {
                    Log.v(
                        TAG,
                        "Skipping versioning cleanup workaround (start #$startupCounter)",
                    )
                    return@withLock false
                }

                val loweredResult = lowerCleanupIntervalsOnlineLocked(onlineState, epoch)
                loweredResult.onFailure { error ->
                    Log.w(TAG, "Failed to lower versioning cleanup intervals", error)
                }

                configEpoch.get() == epoch &&
                    readPendingRestore().isNotEmpty() &&
                    clientHolder.connectionState.value === onlineState
            }

        if (shouldScheduleTimer) {
            scheduleRestoreTimer(onlineState, epoch)
        }
    }

    internal suspend fun restorePendingOffline() {
        mutex.withLock {
            restorePendingOfflineLocked()
        }
    }

    private fun scheduleRestoreTimer(
        onlineState: SyncthingConnectionState.Online,
        epoch: Long,
    ) {
        var newJob: Job? = null
        newJob =
            appScope.launch {
                try {
                    delay(cleanupWindowMs)
                    mutex.withLock {
                        if (
                            configEpoch.get() == epoch &&
                                clientHolder.connectionState.value === onlineState
                        ) {
                            restorePendingOnlineLocked(onlineState, epoch)
                        }
                    }
                } finally {
                    synchronized(timerLock) {
                        if (restoreTimerJob === newJob) {
                            restoreTimerJob = null
                        }
                    }
                }
            }
        val previous =
            synchronized(timerLock) {
                val prev = restoreTimerJob
                restoreTimerJob = newJob
                prev
            }
        previous?.cancel()
    }

    private suspend fun lowerCleanupIntervalsOnlineLocked(
        onlineState: SyncthingConnectionState.Online,
        epoch: Long,
    ): Result<Unit> =
        rawConfigMutator.withOnlineReadModifyWrite(
            read = { state ->
                if (state !== onlineState || configEpoch.get() != epoch) {
                    throw ConnectionStateChangedException()
                }
                state.configApi.getFolders()
            },
            write = { state, folders ->
                if (
                    state !== onlineState ||
                        configEpoch.get() != epoch ||
                        clientHolder.connectionState.value !== onlineState
                ) {
                    return@withOnlineReadModifyWrite Result.failure(
                        ConnectionStateChangedException(),
                    )
                }

                val eligible =
                    folders.filter { folder ->
                        folder.versioning.type.isNotBlank() &&
                            folder.versioning.cleanupIntervalS > tempCleanupIntervalS
                    }
                if (eligible.isEmpty()) {
                    return@withOnlineReadModifyWrite Result.success(Unit)
                }

                val originalIntervals =
                    eligible.associate { it.id to it.versioning.cleanupIntervalS }

                // Persist BEFORE sending any REST mutation so process death or a short session
                // can always restore every folder's original cleanupIntervalS.
                if (!writePendingRestore(originalIntervals)) {
                    Log.w(
                        TAG,
                        "Aborting cleanup interval lowering because persisting pending restore failed",
                    )
                    return@withOnlineReadModifyWrite Result.failure(
                        IllegalStateException(
                            "Failed to persist pending versioning cleanup restore",
                        ),
                    )
                }

                val safeFolders = ArrayList<FolderConfigDto>()
                val unsafeFolderIntervals = LinkedHashMap<String, Int>()
                for (folder in eligible) {
                    if (FolderRepository.isPathSegmentSafe(folder.id)) {
                        safeFolders.add(folder)
                    } else {
                        unsafeFolderIntervals[folder.id] = tempCleanupIntervalS
                    }
                }

                var attemptedAnyWrite = false
                var firstError: Exception? = null

                for (folder in safeFolders) {
                    checkOnlineEpoch(onlineState, epoch)?.let { error ->
                        if (!attemptedAnyWrite && configEpoch.get() == epoch) {
                            clearPendingRestore()
                        }
                        return@withOnlineReadModifyWrite Result.failure(error)
                    }
                    attemptedAnyWrite = true
                    try {
                        state.configApi.patchFolder(
                            folder.id,
                            PatchFolderConfigDto(
                                versioning =
                                    PatchVersioningDto(cleanupIntervalS = tempCleanupIntervalS),
                            ),
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(
                            TAG,
                            "Failed to lower cleanupIntervalS for folder [${folder.id}]",
                            e,
                        )
                        if (firstError == null) firstError = e
                    }
                }

                if (unsafeFolderIntervals.isNotEmpty()) {
                    checkOnlineEpoch(onlineState, epoch)?.let { error ->
                        if (!attemptedAnyWrite && configEpoch.get() == epoch) {
                            clearPendingRestore()
                        }
                        return@withOnlineReadModifyWrite Result.failure(error)
                    }
                    try {
                        val rawConfig = state.configApi.getConfig()
                        val updated =
                            updateFolderCleanupIntervalsInRawConfig(
                                config = rawConfig,
                                folderIntervals = unsafeFolderIntervals,
                            )
                        if (updated != null) {
                            checkOnlineEpoch(onlineState, epoch)?.let { error ->
                                if (!attemptedAnyWrite && configEpoch.get() == epoch) {
                                    clearPendingRestore()
                                }
                                return@withOnlineReadModifyWrite Result.failure(error)
                            }
                            attemptedAnyWrite = true
                            state.configApi.replaceConfig(updated)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(
                            TAG,
                            "Failed to lower cleanupIntervalS for URL-unsafe folders",
                            e,
                        )
                        if (firstError == null) firstError = e
                    }
                }

                if (!attemptedAnyWrite && configEpoch.get() == epoch) {
                    clearPendingRestore()
                }
                if (firstError != null) Result.failure(firstError) else Result.success(Unit)
            },
        )

    private suspend fun restorePendingOnlineLocked(
        onlineState: SyncthingConnectionState.Online,
        epoch: Long,
    ) {
        val pendingSnapshot = readPendingRestore()
        if (pendingSnapshot.isEmpty() || configEpoch.get() != epoch) {
            return
        }

        val result =
            rawConfigMutator.withOnlineReadModifyWrite(
                read = { state ->
                    if (state !== onlineState || configEpoch.get() != epoch) {
                        throw ConnectionStateChangedException()
                    }
                    state.configApi.getFolders()
                },
                write = { state, folders ->
                    if (configEpoch.get() != epoch) {
                        return@withOnlineReadModifyWrite Result.failure(
                            ConnectionStateChangedException(),
                        )
                    }
                    val currentPending = readPendingRestore()
                    if (currentPending.isEmpty()) {
                        return@withOnlineReadModifyWrite Result.success(Unit)
                    }
                    val foldersById = folders.associateBy { it.id }
                    val resolvedIds = HashSet<String>()
                    val safeToRestore = LinkedHashMap<String, Int>()
                    val unsafeToRestore = LinkedHashMap<String, Int>()

                    for ((folderId, originalInterval) in currentPending) {
                        val folder = foldersById[folderId]
                        if (
                            folder == null ||
                                folder.versioning.type.isBlank() ||
                                folder.versioning.cleanupIntervalS != tempCleanupIntervalS
                        ) {
                            // Folder deleted, versioning disabled, or user changed cleanupIntervalS
                            // manually (or it was never lowered): do not overwrite.
                            resolvedIds.add(folderId)
                        } else if (FolderRepository.isPathSegmentSafe(folderId)) {
                            safeToRestore[folderId] = originalInterval
                        } else {
                            unsafeToRestore[folderId] = originalInterval
                        }
                    }

                    var firstError: Exception? = null

                    for ((folderId, originalInterval) in safeToRestore) {
                        checkOnlineEpoch(onlineState, epoch)?.let { error ->
                            if (configEpoch.get() == epoch) {
                                persistRemainingPending(currentPending, resolvedIds)
                            }
                            return@withOnlineReadModifyWrite Result.failure(error)
                        }
                        try {
                            state.configApi.patchFolder(
                                folderId,
                                PatchFolderConfigDto(
                                    versioning =
                                        PatchVersioningDto(cleanupIntervalS = originalInterval),
                                ),
                            )
                            resolvedIds.add(folderId)
                        } catch (e: CancellationException) {
                            if (configEpoch.get() == epoch) {
                                persistRemainingPending(
                                    currentPending,
                                    resolvedIds,
                                    nonCancellable = true,
                                )
                            }
                            throw e
                        } catch (e: Exception) {
                            Log.w(
                                TAG,
                                "Failed to restore cleanupIntervalS for folder [$folderId]",
                                e,
                            )
                            if (firstError == null) firstError = e
                        }
                    }

                    if (unsafeToRestore.isNotEmpty()) {
                        checkOnlineEpoch(onlineState, epoch)?.let { error ->
                            if (configEpoch.get() == epoch) {
                                persistRemainingPending(currentPending, resolvedIds)
                            }
                            return@withOnlineReadModifyWrite Result.failure(error)
                        }
                        try {
                            val rawConfig = state.configApi.getConfig()
                            val updated =
                                updateFolderCleanupIntervalsInRawConfig(
                                    config = rawConfig,
                                    folderIntervals = unsafeToRestore,
                                    expectedCurrentInterval = tempCleanupIntervalS,
                                )
                            if (updated == null) {
                                resolvedIds.addAll(unsafeToRestore.keys)
                            } else {
                                checkOnlineEpoch(onlineState, epoch)?.let { error ->
                                    if (configEpoch.get() == epoch) {
                                        persistRemainingPending(currentPending, resolvedIds)
                                    }
                                    return@withOnlineReadModifyWrite Result.failure(error)
                                }
                                state.configApi.replaceConfig(updated)
                                resolvedIds.addAll(unsafeToRestore.keys)
                            }
                        } catch (e: CancellationException) {
                            if (configEpoch.get() == epoch) {
                                persistRemainingPending(
                                    currentPending,
                                    resolvedIds,
                                    nonCancellable = true,
                                )
                            }
                            throw e
                        } catch (e: Exception) {
                            Log.w(
                                TAG,
                                "Failed to restore cleanupIntervalS for URL-unsafe folders",
                                e,
                            )
                            if (firstError == null) firstError = e
                        }
                    }

                    if (configEpoch.get() == epoch) {
                        persistRemainingPending(currentPending, resolvedIds)
                    }
                    if (firstError != null) Result.failure(firstError) else Result.success(Unit)
                },
            )

        result.onFailure { error ->
            Log.w(TAG, "Failed to restore pending versioning cleanup intervals online", error)
        }
    }

    private suspend fun restorePendingOfflineLocked() {
        val epoch = configEpoch.get()
        if (readPendingRestore().isEmpty()) {
            return
        }
        val result =
            localConfig.applyVersioningCleanupIntervalsAtomic(
                canWrite = {
                    configEpoch.get() == epoch &&
                        clientHolder.connectionState.value is SyncthingConnectionState.Offline
                },
                diffProvider = { folders ->
                    if (configEpoch.get() != epoch) {
                        emptyMap()
                    } else {
                        computeRestoreDiff(folders, readPendingRestoreSync())
                    }
                },
            )
        result
            .onSuccess { applied ->
                if (applied && configEpoch.get() == epoch) {
                    clearPendingRestore()
                }
            }
            .onFailure { error ->
                Log.w(TAG, "Failed to restore pending versioning cleanup intervals offline", error)
            }
    }

    private fun computeRestoreDiff(
        folders: List<FolderConfigDto>,
        pending: Map<String, Int>,
    ): Map<String, Int> {
        if (pending.isEmpty()) {
            return emptyMap()
        }
        val foldersById = folders.associateBy { it.id }
        return buildMap {
            for ((folderId, originalInterval) in pending) {
                val folder = foldersById[folderId]
                if (
                    folder != null &&
                        folder.versioning.type.isNotBlank() &&
                        folder.versioning.cleanupIntervalS == tempCleanupIntervalS
                ) {
                    put(folderId, originalInterval)
                }
            }
        }
    }

    private fun checkOnlineEpoch(
        expected: SyncthingConnectionState.Online,
        epoch: Long,
    ): Exception? {
        if (configEpoch.get() != epoch) {
            return ConnectionStateChangedException()
        }
        val current = clientHolder.connectionState.value
        if (current is SyncthingConnectionState.Transitioning) {
            return SyncthingTransitioningException(current)
        }
        if (current !== expected) {
            return ConnectionStateChangedException()
        }
        return null
    }

    private suspend fun incrementStartCounter(): Int? =
        withContext(ioDispatcher) {
            val raw = sharedPreferences.getInt(Constants.PREF_APP_START_COUNTER, 0)
            val next =
                when {
                    raw < 0 -> 1
                    raw == Int.MAX_VALUE -> 1
                    else -> raw + 1
                }
            val committed =
                sharedPreferences.edit().putInt(Constants.PREF_APP_START_COUNTER, next).commit()
            if (!committed) {
                Log.w(TAG, "Failed to persist app start counter ($next)")
                null
            } else {
                next
            }
        }

    private fun readPendingRestoreSync(): Map<String, Int> {
        val raw =
            sharedPreferences.getString(Constants.PREF_PENDING_VERSIONING_CLEANUP_RESTORE, null)
                ?: return emptyMap()
        return try {
            json
                .decodeFromString<Map<String, Int>>(raw)
                .filterValues { it > tempCleanupIntervalS }
        } catch (e: SerializationException) {
            Log.w(TAG, "Corrupted pending versioning cleanup restore pref; clearing", e)
            if (!clearPendingRestoreSync()) {
                Log.w(TAG, "Failed to clear corrupted pending versioning cleanup restore pref")
            }
            emptyMap()
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Invalid pending versioning cleanup restore pref; clearing", e)
            if (!clearPendingRestoreSync()) {
                Log.w(TAG, "Failed to clear invalid pending versioning cleanup restore pref")
            }
            emptyMap()
        }
    }

    private suspend fun readPendingRestore(): Map<String, Int> =
        withContext(ioDispatcher) { readPendingRestoreSync() }

    private fun writePendingRestoreSync(pending: Map<String, Int>): Boolean {
        val editor = sharedPreferences.edit()
        if (pending.isEmpty()) {
            editor.remove(Constants.PREF_PENDING_VERSIONING_CLEANUP_RESTORE)
        } else {
            editor.putString(
                Constants.PREF_PENDING_VERSIONING_CLEANUP_RESTORE,
                json.encodeToString(pending),
            )
        }
        val committed = editor.commit()
        if (!committed) {
            Log.w(
                TAG,
                "Failed to persist pending versioning cleanup restore (size=${pending.size})",
            )
        }
        return committed
    }

    private fun clearPendingRestoreSync(): Boolean = writePendingRestoreSync(emptyMap())

    private suspend fun writePendingRestore(
        pending: Map<String, Int>,
        nonCancellable: Boolean = false,
    ): Boolean {
        val context = if (nonCancellable) NonCancellable + ioDispatcher else ioDispatcher
        return withContext(context) { writePendingRestoreSync(pending) }
    }

    private suspend fun clearPendingRestore() {
        writePendingRestore(emptyMap())
    }

    private suspend fun persistRemainingPending(
        currentPending: Map<String, Int>,
        resolvedIds: Set<String>,
        nonCancellable: Boolean = false,
    ) {
        if (resolvedIds.isEmpty()) {
            return
        }
        val remaining = currentPending.filterKeys { it !in resolvedIds }
        writePendingRestore(remaining, nonCancellable = nonCancellable)
    }

    private class ConnectionStateChangedException :
        IllegalStateException("Syncthing connection state changed")

    companion object {
        private const val TAG = "VersioningCleanup"
        internal const val DEFAULT_CLEANUP_WINDOW_MS = 10_000L
        internal const val DEFAULT_CLEANUP_EVERY_N_STARTS = 10
        internal const val DEFAULT_TEMP_CLEANUP_INTERVAL_S = 2
    }
}

/**
 * Pure helper that updates `versioning.cleanupIntervalS` inside a raw Syncthing config JSON
 * object while preserving all unknown fields. Only updates folders with a non-empty
 * `versioning.type`, and if [expectedCurrentInterval] is provided, only updates folders whose
 * current `cleanupIntervalS` matches it.
 *
 * Returns `null` if no folder was modified.
 */
internal fun updateFolderCleanupIntervalsInRawConfig(
    config: JsonObject,
    folderIntervals: Map<String, Int>,
    expectedCurrentInterval: Int? = null,
): JsonObject? {
    val foldersArray = config["folders"] as? JsonArray ?: return null
    var changed = false
    val updatedFolders =
        foldersArray.map { element ->
            val obj = element as? JsonObject ?: return@map element
            val idElem = obj["id"] as? JsonPrimitive
            if (idElem == null || !idElem.isString) return@map element
            val targetInterval = folderIntervals[idElem.content] ?: return@map element
            val versioning = obj["versioning"] as? JsonObject ?: return@map element
            val typeElem = versioning["type"] as? JsonPrimitive
            if (typeElem == null || !typeElem.isString || typeElem.content.isBlank()) {
                return@map element
            }
            val currentInterval =
                (versioning["cleanupIntervalS"] as? JsonPrimitive)
                    ?.takeIf { !it.isString }
                    ?.content
                    ?.toIntOrNull()
            if (expectedCurrentInterval != null && currentInterval != expectedCurrentInterval) {
                return@map element
            }
            if (currentInterval == targetInterval) {
                element
            } else {
                changed = true
                val updatedVersioning =
                    JsonObject(versioning + ("cleanupIntervalS" to JsonPrimitive(targetInterval)))
                JsonObject(obj + ("versioning" to updatedVersioning))
            }
        }
    return if (changed) {
        JsonObject(config + ("folders" to JsonArray(updatedFolders)))
    } else {
        null
    }
}
