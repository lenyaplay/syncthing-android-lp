package com.nutomic.syncthingandroid.http.retrofit

import android.content.SharedPreferences
import android.util.Log
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchDeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchFolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource
import com.nutomic.syncthingandroid.service.Constants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Evaluates whether a folder's or device's custom sync conditions are currently satisfied.
 *
 * The argument uses Syncthing-Fork's preference key prefix ([Constants.PREF_OBJECT_PREFIX_FOLDER]
 * `sc_folder_<id>` or [Constants.PREF_OBJECT_PREFIX_DEVICE] `sc_device_<deviceID>`).
 */
fun interface ObjectSyncConditionChecker {
    fun areConditionsMet(objectPrefixAndId: String): Boolean
}

internal data class PausedStateDiff(
    val folderPauses: Map<String, Boolean>,
    val devicePauses: Map<String, Boolean>,
) {
    val isEmpty: Boolean
        get() = folderPauses.isEmpty() && devicePauses.isEmpty()
}

/**
 * Single source of truth for applying per-folder and per-device custom sync conditions (`paused`).
 *
 * - When [SyncthingConnectionState.Online]: reads folders/devices over REST and sends targeted
 *   `PATCH` requests (or a batched raw `GET /rest/config -> PUT /rest/config` update for
 *   URL-unsafe folder IDs so unknown fields are preserved), serialized via [RawConfigMutator].
 * - When [SyncthingConnectionState.Offline]: atomically reads `config.xml`, computes the diff,
 *   re-verifies `Offline` under `ConfigXml.FILE_LOCK`, and writes all changed `<paused>` flags in
 *   a single pass via [LocalConfigDataSource.applyPausedStatesAtomic].
 * - When [SyncthingConnectionState.Transitioning]: never touches `config.xml`; defers the latest
 *   checker and replays it automatically once the connection becomes `Online` or `Offline`.
 *
 * Lock ordering rule: always acquire [applyMutex] BEFORE [RawConfigMutator] or
 * [LocalConfigDataSource]; never acquire [stateLock] while holding nothing higher than
 * `applyMutex` and never call suspending/IO operations while holding [stateLock].
 */
@Singleton
class CustomRunConditionsApplier(
    private val clientHolder: SyncthingClientHolder,
    private val localConfig: LocalConfigDataSource,
    private val rawConfigMutator: RawConfigMutator,
    private val sharedPreferences: SharedPreferences,
    private val appScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val localDeviceIdProvider: () -> String? = {
        sharedPreferences.getString(Constants.PREF_LOCAL_DEVICE_ID, null)
    },
    observeConnectionState: Boolean = true,
) {
    private val applyMutex = Mutex()
    private val stateLock = Any()
    private var latestGeneration: Long = 0L
    private var clearedGeneration: Long = 0L
    private var pending: PendingRequest? = null
    private var queued: PendingRequest? = null
    private var draining: Boolean = false

    @Inject
    constructor(
        clientHolder: SyncthingClientHolder,
        localConfig: LocalConfigDataSource,
        rawConfigMutator: RawConfigMutator,
        sharedPreferences: SharedPreferences,
        @ApplicationScope appScope: CoroutineScope,
    ) : this(
        clientHolder = clientHolder,
        localConfig = localConfig,
        rawConfigMutator = rawConfigMutator,
        sharedPreferences = sharedPreferences,
        appScope = appScope,
        ioDispatcher = Dispatchers.IO,
        localDeviceIdProvider = {
            sharedPreferences.getString(Constants.PREF_LOCAL_DEVICE_ID, null)
        },
        observeConnectionState = true,
    )

    init {
        if (observeConnectionState) {
            appScope.launch {
                clientHolder.connectionState
                    .filter {
                        it is SyncthingConnectionState.Online ||
                            it is SyncthingConnectionState.Offline
                    }
                    .collect {
                        if (promotePendingToQueue()) {
                            launchDrain()
                        }
                    }
            }
        }
    }

    /**
     * Asynchronously applies custom run conditions using the current connection state, coalescing
     * rapid bursts into at most one in-flight run plus one trailing run with the latest checker.
     */
    fun applyAsync(checker: ObjectSyncConditionChecker) {
        val shouldStartDrain =
            synchronized(stateLock) {
                val req = PendingRequest(checker, ++latestGeneration)
                if (clientHolder.connectionState.value is SyncthingConnectionState.Transitioning) {
                    pending = req
                    false
                } else {
                    pending = null
                    queued = req
                    if (draining) {
                        false
                    } else {
                        draining = true
                        true
                    }
                }
            }
        if (shouldStartDrain) {
            launchDrain()
        }
    }

    /**
     * Suspends and applies custom run conditions once using the current connection state.
     */
    suspend fun apply(checker: ObjectSyncConditionChecker): Result<Unit> {
        val req = synchronized(stateLock) { PendingRequest(checker, ++latestGeneration) }
        return applyMutex.withLock { applyOnce(req, allowRequeue = false) }
    }

    /**
     * Suspends and applies custom run conditions directly to `config.xml` when the caller
     * guarantees the native binary is stopped — including pre-startup maintenance restart while
     * [SyncthingClientHolder.connectionState] is still
     * [SyncthingConnectionState.Transitioning.Restarting].
     *
     * Intentionally does NOT acquire [applyMutex] so the caller cannot block behind an in-flight
     * online REST call; invalidating earlier generations guarantees any concurrent async run sees
     * itself as stale and aborts before touching `config.xml`.
     */
    suspend fun applyOfflineForStoppedBinary(checker: ObjectSyncConditionChecker): Result<Unit> {
        val req =
            synchronized(stateLock) {
                val gen = ++latestGeneration
                clearedGeneration = gen
                pending = null
                queued = null
                PendingRequest(checker, gen)
            }
        return withContext(ioDispatcher) {
            applyOfflineAtomic(
                req = req,
                canWrite = { !isStrictlySuperseded(req) },
            ).map { }
        }
    }

    /**
     * Synchronously applies custom run conditions directly to `config.xml` when the caller
     * (`SyncthingService`) guarantees the native binary is stopped — including pre-startup
     * maintenance restart while [SyncthingClientHolder.connectionState] is still
     * [SyncthingConnectionState.Transitioning.Restarting].
     */
    fun applyOfflineForStoppedBinaryBlocking(checker: ObjectSyncConditionChecker): Result<Unit> =
        runBlocking(ioDispatcher) {
            applyOfflineForStoppedBinary(checker)
        }

    /**
     * Java-friendly variant of [applyOfflineForStoppedBinaryBlocking] that returns `null` on
     * success or the failure [Throwable] on error (avoids exposing Kotlin's inline [Result] class
     * to Java callers).
     */
    fun applyOfflineForStoppedBinaryBlockingOrError(
        checker: ObjectSyncConditionChecker,
    ): Throwable? = applyOfflineForStoppedBinaryBlocking(checker).exceptionOrNull()

    /**
     * Drops any deferred or queued checkers and invalidates in-flight async runs so a destroyed
     * service / `RunConditionMonitor` is not retained or replayed by this singleton.
     */
    fun clearPending() {
        synchronized(stateLock) {
            clearedGeneration = latestGeneration
            pending = null
            queued = null
        }
    }

    private fun promotePendingToQueue(): Boolean =
        synchronized(stateLock) {
            val req = pending ?: return@synchronized false
            pending = null
            if (req.generation <= clearedGeneration || req.generation < latestGeneration) {
                return@synchronized false
            }
            val currentQueued = queued
            if (currentQueued != null && currentQueued.generation > req.generation) {
                return@synchronized false
            }
            queued = req
            if (draining) {
                false
            } else {
                draining = true
                true
            }
        }

    private fun launchDrain() {
        appScope.launch {
            var completedNormally = false
            try {
                while (true) {
                    val req =
                        synchronized(stateLock) {
                            val next = queued
                            queued = null
                            if (next == null) {
                                draining = false
                                null
                            } else {
                                next
                            }
                        } ?: break

                    if (isStale(req)) continue

                    try {
                        val result = applyMutex.withLock { applyOnce(req, allowRequeue = true) }
                        result.onFailure { error ->
                            Log.w(TAG, "Failed to apply custom run conditions", error)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Unexpected error applying custom run conditions", e)
                    }
                }
                completedNormally = true
            } finally {
                if (!completedNormally) {
                    synchronized(stateLock) { draining = false }
                }
            }
        }
    }

    private fun isStale(req: PendingRequest): Boolean =
        synchronized(stateLock) { req.generation <= clearedGeneration }

    private fun isStrictlySuperseded(req: PendingRequest): Boolean =
        synchronized(stateLock) { req.generation < latestGeneration }

    private fun deferOrRequeueIfCurrent(req: PendingRequest, allowRequeue: Boolean): Boolean =
        synchronized(stateLock) {
            if (req.generation <= clearedGeneration || req.generation < latestGeneration) {
                return@synchronized false
            }
            if (clientHolder.connectionState.value is SyncthingConnectionState.Transitioning) {
                val existing = pending
                if (existing == null || req.generation >= existing.generation) {
                    pending = req
                }
                true
            } else if (allowRequeue) {
                val existingQ = queued
                if (existingQ == null || req.generation >= existingQ.generation) {
                    queued = req
                }
                true
            } else {
                false
            }
        }

    private suspend fun applyOnce(
        req: PendingRequest,
        allowRequeue: Boolean,
    ): Result<Unit> {
        if (isStale(req)) return Result.success(Unit)
        return when (val initialState = clientHolder.connectionState.value) {
            is SyncthingConnectionState.Online -> {
                val result = applyOnline(req)
                val error = result.exceptionOrNull()
                if (error != null && isConnectionStateChange(error, initialState)) {
                    deferOrRequeueIfCurrent(req, allowRequeue)
                }
                result
            }
            is SyncthingConnectionState.Offline -> {
                val appliedResult =
                    applyOfflineAtomic(
                        req = req,
                        canWrite = {
                            !isStale(req) &&
                                clientHolder.connectionState.value is SyncthingConnectionState.Offline
                        },
                    )
                val applied =
                    appliedResult.getOrElse {
                        return Result.failure(it)
                    }
                if (!applied && !isStale(req)) {
                    val state = clientHolder.connectionState.value
                    deferOrRequeueIfCurrent(req, allowRequeue)
                    if (state is SyncthingConnectionState.Transitioning) {
                        return Result.failure(SyncthingTransitioningException(state))
                    }
                    if (state is SyncthingConnectionState.Online || !allowRequeue) {
                        return Result.failure(ConnectionStateChangedException())
                    }
                }
                Result.success(Unit)
            }
            is SyncthingConnectionState.Transitioning -> {
                val stored = deferOrRequeueIfCurrent(req, allowRequeue)
                if (!stored && !allowRequeue && !isStale(req)) {
                    Result.failure(ConnectionStateChangedException())
                } else {
                    Result.success(Unit)
                }
            }
        }
    }

    private fun isConnectionStateChange(
        error: Throwable,
        initialState: SyncthingConnectionState.Online,
    ): Boolean =
        error is SyncthingTransitioningException ||
            error is ConnectionStateChangedException ||
            clientHolder.connectionState.value !== initialState ||
            (error is IllegalStateException &&
                (error.message == "Syncthing is not online" ||
                    error.message == "Syncthing connection state changed"))

    private suspend fun applyOnline(req: PendingRequest): Result<Unit> {
        return rawConfigMutator.withOnlineReadModifyWrite(
            read = { state ->
                val folders = state.configApi.getFolders()
                val devices = state.configApi.getDevices()
                val localDeviceId =
                    localDeviceIdProvider()?.takeIf { it.isNotBlank() }
                        ?: try {
                            state.systemApi.getStatus().myID
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to resolve local device ID online", e)
                            null
                        }
                OnlineSnapshot(
                    folders = folders,
                    devices = devices,
                    localDeviceId = localDeviceId,
                )
            },
            write = { state, snapshot ->
                if (isStale(req)) {
                    return@withOnlineReadModifyWrite Result.success(Unit)
                }
                val diff =
                    try {
                        computePausedDiff(
                            folders = snapshot.folders,
                            devices = snapshot.devices,
                            localDeviceId = snapshot.localDeviceId,
                            sharedPreferences = sharedPreferences,
                            checker = req.checker,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        return@withOnlineReadModifyWrite Result.failure(e)
                    }
                if (diff.isEmpty) {
                    return@withOnlineReadModifyWrite Result.success(Unit)
                }

                val safeFolderPauses = LinkedHashMap<String, Boolean>()
                val unsafeFolderPauses = LinkedHashMap<String, Boolean>()
                for ((folderId, paused) in diff.folderPauses) {
                    if (FolderRepository.isPathSegmentSafe(folderId)) {
                        safeFolderPauses[folderId] = paused
                    } else {
                        unsafeFolderPauses[folderId] = paused
                    }
                }

                var firstError: Exception? = null

                for ((folderId, paused) in safeFolderPauses) {
                    if (isStale(req)) return@withOnlineReadModifyWrite Result.success(Unit)
                    checkOnlineState(state)?.let { return@withOnlineReadModifyWrite Result.failure(it) }
                    try {
                        state.configApi.patchFolder(
                            folderId,
                            PatchFolderConfigDto(paused = paused),
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to update paused state for folder [$folderId]", e)
                        if (firstError == null) firstError = e
                    }
                }

                if (unsafeFolderPauses.isNotEmpty()) {
                    if (isStale(req)) return@withOnlineReadModifyWrite Result.success(Unit)
                    checkOnlineState(state)?.let { return@withOnlineReadModifyWrite Result.failure(it) }
                    try {
                        applyUnsafeFolderPausesRaw(req, state, unsafeFolderPauses)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to update paused state for URL-unsafe folders", e)
                        if (firstError == null) firstError = e
                    }
                }

                for ((deviceId, paused) in diff.devicePauses) {
                    if (isStale(req)) return@withOnlineReadModifyWrite Result.success(Unit)
                    checkOnlineState(state)?.let { return@withOnlineReadModifyWrite Result.failure(it) }
                    try {
                        state.configApi.patchDevice(
                            deviceId,
                            PatchDeviceConfigDto(paused = paused),
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to update paused state for device [$deviceId]", e)
                        if (firstError == null) firstError = e
                    }
                }

                if (firstError != null) Result.failure(firstError) else Result.success(Unit)
            },
        )
    }

    private suspend fun applyUnsafeFolderPausesRaw(
        req: PendingRequest,
        state: SyncthingConnectionState.Online,
        unsafeFolderPauses: Map<String, Boolean>,
    ) {
        val rawConfig = state.configApi.getConfig()
        if (isStale(req)) return
        val updated =
            updateFolderPausesInRawConfig(rawConfig, unsafeFolderPauses)
                ?: return
        checkOnlineState(state)?.let { throw it }
        state.configApi.replaceConfig(updated)
    }

    private fun checkOnlineState(expected: SyncthingConnectionState.Online): Exception? {
        val current = clientHolder.connectionState.value
        if (current is SyncthingConnectionState.Transitioning) {
            return SyncthingTransitioningException(current)
        }
        if (current !== expected) {
            return ConnectionStateChangedException()
        }
        return null
    }

    private suspend fun applyOfflineAtomic(
        req: PendingRequest,
        canWrite: () -> Boolean,
    ): Result<Boolean> =
        localConfig.applyPausedStatesAtomic(
            canWrite = canWrite,
            diffProvider = { folders, devices ->
                val diff =
                    computePausedDiff(
                        folders = folders,
                        devices = devices,
                        localDeviceId = localDeviceIdProvider(),
                        sharedPreferences = sharedPreferences,
                        checker = req.checker,
                    )
                diff.folderPauses to diff.devicePauses
            },
        )

    private data class PendingRequest(
        val checker: ObjectSyncConditionChecker,
        val generation: Long,
    )

    private data class OnlineSnapshot(
        val folders: List<FolderConfigDto>,
        val devices: List<DeviceConfigDto>,
        val localDeviceId: String?,
    )

    private class ConnectionStateChangedException :
        IllegalStateException("Syncthing connection state changed")

    companion object {
        private const val TAG = "CustomRunConditions"
    }
}

internal fun updateFolderPausesInRawConfig(
    config: JsonObject,
    folderPauses: Map<String, Boolean>,
): JsonObject? {
    val foldersArray = config["folders"] as? JsonArray ?: return null
    var changed = false
    val updatedFolders =
        foldersArray.map { element ->
            val obj = element as? JsonObject ?: return@map element
            val idElem = obj["id"] as? JsonPrimitive
            if (idElem == null || !idElem.isString) return@map element
            val desiredPaused = folderPauses[idElem.content] ?: return@map element
            val currentPaused =
                (obj["paused"] as? JsonPrimitive)
                    ?.takeIf { !it.isString }
                    ?.content
                    ?.toBooleanStrictOrNull()
            if (currentPaused == desiredPaused) {
                element
            } else {
                changed = true
                JsonObject(obj + ("paused" to JsonPrimitive(desiredPaused)))
            }
        }
    return if (changed) {
        JsonObject(config + ("folders" to JsonArray(updatedFolders)))
    } else {
        null
    }
}

internal fun computePausedDiff(
    folders: List<FolderConfigDto>,
    devices: List<DeviceConfigDto>,
    localDeviceId: String?,
    sharedPreferences: SharedPreferences,
    checker: ObjectSyncConditionChecker,
): PausedStateDiff {
    val folderPauses = LinkedHashMap<String, Boolean>()
    for (folder in folders) {
        val key = Constants.PREF_OBJECT_PREFIX_FOLDER + folder.id
        val enabled =
            sharedPreferences.getBoolean(
                Constants.DYN_PREF_OBJECT_CUSTOM_SYNC_CONDITIONS(key),
                false,
            )
        if (!enabled) continue
        val desiredPaused = !checker.areConditionsMet(key)
        if (folder.paused != desiredPaused) {
            folderPauses[folder.id] = desiredPaused
        }
    }

    val devicePauses = LinkedHashMap<String, Boolean>()
    for (device in devices) {
        if (!localDeviceId.isNullOrBlank() && device.deviceID == localDeviceId) {
            continue
        }
        val key = Constants.PREF_OBJECT_PREFIX_DEVICE + device.deviceID
        val enabled =
            sharedPreferences.getBoolean(
                Constants.DYN_PREF_OBJECT_CUSTOM_SYNC_CONDITIONS(key),
                false,
            )
        if (!enabled) continue
        val desiredPaused = !checker.areConditionsMet(key)
        if (device.paused != desiredPaused) {
            devicePauses[device.deviceID] = desiredPaused
        }
    }

    return PausedStateDiff(
        folderPauses = folderPauses,
        devicePauses = devicePauses,
    )
}
