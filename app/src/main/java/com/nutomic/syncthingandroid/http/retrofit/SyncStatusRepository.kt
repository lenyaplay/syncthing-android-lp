package com.nutomic.syncthingandroid.http.retrofit

import android.content.SharedPreferences
import android.util.Log
import androidx.core.util.Consumer
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConnectionDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderStatusDto
import com.nutomic.syncthingandroid.model.CachedFolderStatus
import com.nutomic.syncthingandroid.model.Connection
import com.nutomic.syncthingandroid.model.FolderStatus
import com.nutomic.syncthingandroid.model.LocalCompletion
import com.nutomic.syncthingandroid.model.RemoteCompletion
import com.nutomic.syncthingandroid.model.RemoteCompletionInfo
import com.nutomic.syncthingandroid.service.AppPrefs
import com.nutomic.syncthingandroid.service.Constants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.floor

/**
 * Snapshot of overall synchronization status used for the persistent notification and status UI.
 */
data class SyncSummary(
    val onlineDeviceCount: Int = 0,
    val totalSyncCompletion: Int = -1,
)

/**
 * Follow-up work determined atomically when a remote `FolderCompletion` event reaches 100%.
 */
data class FolderCompletionOutcome(
    val folder: FolderConfigDto,
    val folderState: String,
    val deviceId: String,
    val shouldFindConflictFiles: Boolean,
    val shouldNotifySyncCompleted: Boolean,
)

/**
 * In-memory runtime repository holding local folder status and remote device completion caches.
 *
 * Extracted from `RestApi` so the event pipeline, repositories, and UI can read/write runtime
 * status independently of Volley. State is reconciled synchronously against
 * [SyncthingClientHolder.connectionState] on every access and reset on `Offline` /
 * `Transitioning` or session changes so stale data can never leak across sessions and delayed
 * collectors can never wipe fresh `Online(B)` state. Mutations received while not `Online` are
 * dropped so they cannot bleed into the next `Online` session.
 */
@Singleton
class SyncStatusRepository(
    private val clientHolder: SyncthingClientHolder,
    private val folderRepository: FolderRepository,
    private val appScope: CoroutineScope,
    enableVerboseLog: Boolean,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val fileExists: (String) -> Boolean = { File(it).exists() },
    observeState: Boolean = true,
    private val preferences: SharedPreferences? = null,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private data class ReconcileResult(
        val online: SyncthingConnectionState.Online?,
        val resetSummary: StampedSummary?,
    )

    internal data class StampedSummary(
        val seq: Long,
        val summary: SyncSummary,
    )

    private val stateLock = Any()
    private val publishLock = Any()
    private val verboseLog = enableVerboseLog
    private var localCompletion = LocalCompletion(verboseLog)
    private var remoteCompletion = RemoteCompletion(verboseLog)
    private var lastOnline: SyncthingConnectionState.Online? = null
    private var summarySeq = 0L
    private var lastPublishedSummarySeq = 0L
    private var previousConnections: Map<String, Connection> = emptyMap()
    private var previousTotalConnection: Connection = Connection()
    private var hasPreviousConnections: Boolean = false
    private var previousConnectionTimeMs: Long = 0L
    private val inFlightFolderFetches = mutableSetOf<String>()
    private val folderEventGenerations = mutableMapOf<String, Long>()
    private val remoteCompletionEventGenerations = mutableMapOf<Pair<String, String>, Long>()
    private var configGeneration = 0L
    private var connectionsRefreshInFlight = false
    private var initialCompletionsJob: Job? = null

    private val _syncSummary = MutableStateFlow(SyncSummary())
    val syncSummary: StateFlow<SyncSummary> = _syncSummary.asStateFlow()

    @Inject
    constructor(
        clientHolder: SyncthingClientHolder,
        folderRepository: FolderRepository,
        @ApplicationScope appScope: CoroutineScope,
        preferences: SharedPreferences,
    ) : this(
        clientHolder = clientHolder,
        folderRepository = folderRepository,
        appScope = appScope,
        enableVerboseLog = AppPrefs.getPrefVerboseLog(preferences),
        ioDispatcher = Dispatchers.IO,
        fileExists = { File(it).exists() },
        observeState = true,
        preferences = preferences,
        clockMs = { System.nanoTime() / 1_000_000L },
    )

    init {
        if (observeState) {
            appScope.launch {
                clientHolder.connectionState.collect {
                    val summaryToPublish =
                        synchronized(stateLock) { reconcileSessionLocked().resetSummary }
                    publishSummary(summaryToPublish)
                }
            }
        }
    }

    /**
     * Reconciles [lastOnline] with [SyncthingClientHolder.connectionState] under [stateLock].
     * Returns the current `Online` session (or `null` when `Offline`/`Transitioning`) and a reset
     * [SyncSummary] if runtime state was cleared. Callers must publish the summary outside
     * [stateLock] to avoid invoking `Main.immediate` collectors while holding the lock.
     */
    private fun reconcileSessionLocked(): ReconcileResult {
        val current = clientHolder.connectionState.value
        return when (current) {
            is SyncthingConnectionState.Online -> {
                if (lastOnline != null && lastOnline !== current) {
                    resetRuntimeStateLocked()
                    lastOnline = current
                    ReconcileResult(online = current, resetSummary = stampSummaryLocked(SyncSummary()))
                } else {
                    lastOnline = current
                    ReconcileResult(online = current, resetSummary = null)
                }
            }
            is SyncthingConnectionState.Offline,
            is SyncthingConnectionState.Transitioning -> {
                if (lastOnline != null) {
                    resetRuntimeStateLocked()
                    lastOnline = null
                    ReconcileResult(online = null, resetSummary = stampSummaryLocked(SyncSummary()))
                } else {
                    ReconcileResult(online = null, resetSummary = null)
                }
            }
        }
    }

    fun resetRuntimeState() {
        val summary =
            synchronized(stateLock) {
                resetRuntimeStateLocked()
                lastOnline = null
                stampSummaryLocked(SyncSummary())
            }
        publishSummary(summary)
    }

    private fun resetRuntimeStateLocked() {
        localCompletion = LocalCompletion(verboseLog)
        remoteCompletion = RemoteCompletion(verboseLog)
        previousConnections = emptyMap()
        previousTotalConnection = Connection()
        hasPreviousConnections = false
        previousConnectionTimeMs = 0L
        inFlightFolderFetches.clear()
        folderEventGenerations.clear()
        remoteCompletionEventGenerations.clear()
        configGeneration = 0L
        connectionsRefreshInFlight = false
        initialCompletionsJob?.cancel()
        initialCompletionsJob = null
    }

    private fun bumpFolderEventGenerationLocked(folderId: String) {
        folderEventGenerations[folderId] = (folderEventGenerations[folderId] ?: 0L) + 1L
    }

    private fun bumpRemoteCompletionGenerationLocked(deviceId: String, folderId: String) {
        val key = deviceId to folderId
        remoteCompletionEventGenerations[key] = (remoteCompletionEventGenerations[key] ?: 0L) + 1L
    }

    private fun stampSummaryLocked(summary: SyncSummary): StampedSummary {
        summarySeq += 1L
        return StampedSummary(seq = summarySeq, summary = summary)
    }

    internal fun publishSummary(stamped: StampedSummary?) {
        if (stamped == null) {
            return
        }
        synchronized(publishLock) {
            if (stamped.seq > lastPublishedSummarySeq) {
                lastPublishedSummarySeq = stamped.seq
                _syncSummary.value = stamped.summary
            }
        }
    }

    fun updateFromConfig(
        folders: List<FolderConfigDto>,
        devices: List<DeviceConfigDto>,
    ) {
        val summary =
            synchronized(stateLock) {
                val reconciled = reconcileSessionLocked()
                if (reconciled.online == null) {
                    return@synchronized reconciled.resetSummary
                }
                localCompletion.updateFromConfig(folders)
                remoteCompletion.updateFromConfig(devices, folders)
                configGeneration += 1L
                computeSyncSummaryLocked()
            }
        publishSummary(summary)
    }

    fun getFolderStatus(folderId: String): Map.Entry<FolderStatus, CachedFolderStatus> {
        val resetSummary: StampedSummary?
        val result =
            synchronized(stateLock) {
                resetSummary = reconcileSessionLocked().resetSummary
                localCompletion.getFolderStatus(folderId)
            }
        publishSummary(resetSummary)
        return result
    }

    /**
     * Returns the cached folder status and triggers at most one deduplicated Retrofit fetch if the
     * entry is still an uninitialized placeholder (empty `stateChanged`).
     */
    fun getFolderStatusOrFetch(folderId: String): Map.Entry<FolderStatus, CachedFolderStatus> {
        val resetSummary: StampedSummary?
        val result: Map.Entry<FolderStatus, CachedFolderStatus>
        val sessionToFetch: SyncthingConnectionState.Online?
        val startGeneration: Long
        val startConfigGeneration: Long
        synchronized(stateLock) {
            val reconciled = reconcileSessionLocked()
            resetSummary = reconciled.resetSummary
            result = localCompletion.getFolderStatus(folderId)
            startGeneration = folderEventGenerations[folderId] ?: 0L
            startConfigGeneration = configGeneration
            val isPlaceholder = result.key.stateChanged.isEmpty()
            sessionToFetch =
                if (isPlaceholder && reconciled.online != null && inFlightFolderFetches.add(folderId)) {
                    reconciled.online
                } else {
                    null
                }
        }
        publishSummary(resetSummary)

        if (sessionToFetch != null) {
            if (verboseLog) {
                Log.v(TAG, "getFolderStatusOrFetch: Cache miss, folderId=\"$folderId\". Fetching.")
            }
            appScope.launch {
                try {
                    val (statusDto, folderDto) =
                        coroutineScope {
                            val statusDeferred =
                                async { sessionToFetch.dbApi.getFolderStatus(folderId) }
                            val configDeferred =
                                async { sessionToFetch.configApi.getFolder(folderId) }
                            statusDeferred.await() to configDeferred.await()
                        }
                    val summary =
                        synchronized(stateLock) {
                            val reconciled = reconcileSessionLocked()
                            if (reconciled.online !== sessionToFetch) {
                                return@synchronized reconciled.resetSummary
                            }
                            val currentGeneration = folderEventGenerations[folderId] ?: 0L
                            val existing = localCompletion.getFolderStatus(folderId).key
                            if (
                                configGeneration != startConfigGeneration ||
                                    currentGeneration != startGeneration ||
                                    (existing.stateChanged.isNotEmpty() &&
                                        statusDto.sequence < existing.sequence)
                            ) {
                                if (verboseLog) {
                                    Log.v(
                                        TAG,
                                        "getFolderStatusOrFetch: Skipping stale response for folderId=\"$folderId\" (cfg $startConfigGeneration -> $configGeneration, gen $startGeneration -> $currentGeneration, seq ${statusDto.sequence} vs ${existing.sequence})",
                                    )
                                }
                                return@synchronized reconciled.resetSummary
                            }
                            localCompletion.setFolderStatus(
                                folderId,
                                folderDto.paused,
                                toFolderStatus(statusDto),
                            )
                            computeSyncSummaryLocked()
                        }
                    publishSummary(summary)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "getFolderStatusOrFetch failed for folderId=$folderId", e)
                } finally {
                    synchronized(stateLock) {
                        if (lastOnline === sessionToFetch) {
                            inFlightFolderFetches.remove(folderId)
                        }
                    }
                }
            }
        }
        return result
    }

    fun setLocalFolderStatus(folderId: String, folderStatus: FolderStatus) {
        val summary =
            synchronized(stateLock) {
                val reconciled = reconcileSessionLocked()
                if (reconciled.online == null) {
                    return@synchronized reconciled.resetSummary
                }
                bumpFolderEventGenerationLocked(folderId)
                localCompletion.setFolderStatus(folderId, folderStatus)
                computeSyncSummaryLocked()
            }
        publishSummary(summary)
    }

    fun setLocalFolderStatus(
        folderId: String,
        paused: Boolean,
        folderStatus: FolderStatus,
    ) {
        val summary =
            synchronized(stateLock) {
                val reconciled = reconcileSessionLocked()
                if (reconciled.online == null) {
                    return@synchronized reconciled.resetSummary
                }
                bumpFolderEventGenerationLocked(folderId)
                localCompletion.setFolderStatus(folderId, paused, folderStatus)
                computeSyncSummaryLocked()
            }
        publishSummary(summary)
    }

    fun updateLocalFolderPause(folderId: String, newPaused: Boolean) {
        val summary =
            synchronized(stateLock) {
                val reconciled = reconcileSessionLocked()
                if (reconciled.online == null) {
                    return@synchronized reconciled.resetSummary
                }
                bumpFolderEventGenerationLocked(folderId)
                localCompletion.setFolderStatus(folderId, newPaused, FolderStatus())
                computeSyncSummaryLocked()
            }
        publishSummary(summary)
    }

    fun updateLocalFolderState(folderId: String, newState: String) {
        val summary =
            synchronized(stateLock) {
                val reconciled = reconcileSessionLocked()
                if (reconciled.online == null) {
                    return@synchronized reconciled.resetSummary
                }
                bumpFolderEventGenerationLocked(folderId)
                val cacheEntry = localCompletion.getFolderStatus(folderId)
                cacheEntry.key.state = newState
                localCompletion.setFolderStatus(folderId, cacheEntry.key)
                computeSyncSummaryLocked()
            }
        publishSummary(summary)
    }

    suspend fun setLocalFolderLastItemFinished(
        folderId: String,
        lastItemFinishedAction: String,
        lastItemFinishedItem: String,
        lastItemFinishedTime: String,
    ) {
        val session = clientHolder.connectionState.value as? SyncthingConnectionState.Online
        if (session == null) {
            val resetSummary = synchronized(stateLock) { reconcileSessionLocked().resetSummary }
            publishSummary(resetSummary)
            return
        }
        var realAction = lastItemFinishedAction
        if (lastItemFinishedAction == "update") {
            val folder = folderRepository.getCachedFolderById(folderId)
            if (folder != null && folder.path.isNotEmpty()) {
                val fullPath = folder.path + "/" + lastItemFinishedItem
                val exists = withContext(ioDispatcher) { fileExists(fullPath) }
                if (!exists) {
                    realAction = "delete"
                }
            }
        }
        val resetSummary =
            synchronized(stateLock) {
                val reconciled = reconcileSessionLocked()
                if (reconciled.online == null || reconciled.online !== session) {
                    return@synchronized reconciled.resetSummary
                }
                localCompletion.setLastItemFinished(
                    folderId,
                    realAction,
                    lastItemFinishedItem,
                    lastItemFinishedTime,
                )
                reconciled.resetSummary
            }
        publishSummary(resetSummary)
    }

    fun setRemoteIndexUpdated(folderId: String, remoteIndexUpdated: Boolean) {
        val resetSummary =
            synchronized(stateLock) {
                val reconciled = reconcileSessionLocked()
                if (reconciled.online == null) {
                    return@synchronized reconciled.resetSummary
                }
                localCompletion.setRemoteIndexUpdated(folderId, remoteIndexUpdated)
                reconciled.resetSummary
            }
        publishSummary(resetSummary)
    }

    fun updateRemoteDeviceConnected(deviceId: String, newConnected: Boolean) {
        val summary =
            synchronized(stateLock) {
                val reconciled = reconcileSessionLocked()
                if (reconciled.online == null) {
                    return@synchronized reconciled.resetSummary
                }
                val cacheEntry = remoteCompletion.getDeviceStatus(deviceId)
                cacheEntry.connected = newConnected
                remoteCompletion.setDeviceStatus(deviceId, cacheEntry)
                computeSyncSummaryLocked()
            }
        publishSummary(summary)
    }

    fun updateRemoteDevicePaused(deviceId: String, newPaused: Boolean) {
        val summary =
            synchronized(stateLock) {
                val reconciled = reconcileSessionLocked()
                if (reconciled.online == null) {
                    return@synchronized reconciled.resetSummary
                }
                val cacheEntry = remoteCompletion.getDeviceStatus(deviceId)
                cacheEntry.connected = false
                cacheEntry.paused = newPaused
                remoteCompletion.setDeviceStatus(deviceId, cacheEntry)
                computeSyncSummaryLocked()
            }
        publishSummary(summary)
    }

    fun setRemoteDeviceStatus(deviceId: String, connection: Connection) {
        val summary =
            synchronized(stateLock) {
                val reconciled = reconcileSessionLocked()
                if (reconciled.online == null) {
                    return@synchronized reconciled.resetSummary
                }
                remoteCompletion.setDeviceStatus(deviceId, connection)
                computeSyncSummaryLocked()
            }
        publishSummary(summary)
    }

    fun getRemoteDeviceStatus(deviceId: String): Connection {
        val resetSummary: StampedSummary?
        val result =
            synchronized(stateLock) {
                resetSummary = reconcileSessionLocked().resetSummary
                remoteCompletion.getDeviceStatus(deviceId)
            }
        publishSummary(resetSummary)
        return result
    }

    /**
     * Returns the cached connection status for [deviceId] and kicks off a single deduplicated
     * refresh of `/rest/system/connections` and `/rest/stats/device` if the entry is missing.
     */
    fun getRemoteDeviceStatusOrFetch(deviceId: String): Connection {
        val entry = getRemoteDeviceStatus(deviceId)
        if (entry.at.isEmpty()) {
            if (verboseLog && deviceId.isNotEmpty()) {
                Log.v(TAG, "getRemoteDeviceStatusOrFetch: Cache miss, deviceId=\"$deviceId\".")
            }
            refreshRemoteDeviceStatusAsync()
        }
        return entry
    }

    /**
     * Refreshes `/rest/system/connections` (with safe transfer-rate calculation) and
     * `/rest/stats/device` (batched into a single `SharedPreferences` edit) at most once per
     * concurrent call burst.
     */
    fun refreshRemoteDeviceStatusAsync() {
        val resetSummary: StampedSummary?
        val session: SyncthingConnectionState.Online?
        synchronized(stateLock) {
            val reconciled = reconcileSessionLocked()
            resetSummary = reconciled.resetSummary
            session =
                if (reconciled.online != null && !connectionsRefreshInFlight) {
                    connectionsRefreshInFlight = true
                    reconciled.online
                } else {
                    null
                }
        }
        publishSummary(resetSummary)
        if (session == null) {
            return
        }

        appScope.launch {
            try {
                coroutineScope {
                    val connectionsJob = launch {
                        try {
                            val dto = session.systemApi.getConnections()
                            val now = clockMs()
                            val summary =
                                synchronized(stateLock) {
                                    val reconciled = reconcileSessionLocked()
                                    if (reconciled.online !== session) {
                                        return@synchronized reconciled.resetSummary
                                    }
                                    val updatedConnections =
                                        updateConnectionStatsLocked(
                                            connectionsMap = dto.connections,
                                            totalDto = dto.total,
                                            nowMs = now,
                                        )
                                    for ((id, connection) in updatedConnections) {
                                        remoteCompletion.setDeviceStatus(id, connection)
                                    }
                                    computeSyncSummaryLocked()
                                }
                            publishSummary(summary)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "refreshRemoteDeviceStatusAsync: connections fetch failed", e)
                        }
                    }

                    val statsJob = launch {
                        try {
                            val stats = session.systemApi.getDeviceStats()
                            val prefs = preferences ?: return@launch
                            if (clientHolder.onlineOrNull !== session) {
                                return@launch
                            }
                            if (stats.isNotEmpty()) {
                                val editor = prefs.edit()
                                for ((deviceId, stat) in stats) {
                                    editor.putString(
                                        Constants.PREF_CACHE_DEVICE_LASTSEEN_PREFIX + deviceId,
                                        stat.lastSeen,
                                    )
                                }
                                editor.apply()
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "refreshRemoteDeviceStatusAsync: device stats fetch failed", e)
                        }
                    }
                    connectionsJob.join()
                    statsJob.join()
                }
            } finally {
                synchronized(stateLock) {
                    if (lastOnline === session) {
                        connectionsRefreshInFlight = false
                    }
                }
            }
        }
    }

    /**
     * Returns a defensive copy of the most recently calculated total connection statistics for the
     * active session.
     */
    fun getTotalConnectionStatistic(): Connection {
        val resetSummary: StampedSummary?
        val copy: Connection
        synchronized(stateLock) {
            resetSummary = reconcileSessionLocked().resetSummary
            copy = copyConnection(previousTotalConnection)
        }
        publishSummary(resetSummary)
        return copy
    }

    /**
     * Computes transfer rates for all remote connections and `total` under [stateLock].
     *
     * Fixes legacy `RestApi.calculateConnectionStats` bugs:
     * - First sample (or backward clock jump) stores baseline totals with 0 bps.
     * - Calls within [Constants.REST_UPDATE_INTERVAL] keep fresh connection state from the REST
     *   response and preserve previously computed `inBits`/`outBits` without overwriting live
     *   event state, throwing on an absent `Optional`, or dividing by zero.
     */
    private fun updateConnectionStatsLocked(
        connectionsMap: Map<String, DeviceConnectionDto>,
        totalDto: DeviceConnectionDto,
        nowMs: Long,
    ): Map<String, Connection> {
        val msElapsed = nowMs - previousConnectionTimeMs
        if (hasPreviousConnections && msElapsed >= 0L && msElapsed < Constants.REST_UPDATE_INTERVAL) {
            val fresh = HashMap<String, Connection>(connectionsMap.size)
            for ((id, dto) in connectionsMap) {
                val current = toConnection(dto)
                val prev = previousConnections[id]
                if (prev != null) {
                    current.inBits = prev.inBits
                    current.outBits = prev.outBits
                }
                fresh[id] = current
            }
            return fresh
        }

        val mapped = HashMap<String, Connection>(connectionsMap.size)
        val total = toConnection(totalDto)

        if (!hasPreviousConnections || msElapsed < 0L) {
            for ((id, dto) in connectionsMap) {
                mapped[id] = toConnection(dto)
            }
            previousConnectionTimeMs = nowMs
            previousConnections = mapped.mapValues { (_, c) -> copyConnection(c) }
            previousTotalConnection = copyConnection(total)
            hasPreviousConnections = true
            return mapped
        }

        val safeMsElapsed = msElapsed.coerceAtLeast(1000L)
        for ((id, dto) in connectionsMap) {
            val current = toConnection(dto)
            val prev = previousConnections[id] ?: Connection()
            current.setTransferRate(prev, safeMsElapsed)
            mapped[id] = current
        }
        total.setTransferRate(previousTotalConnection, safeMsElapsed)

        previousConnectionTimeMs = nowMs
        previousConnections = mapped.mapValues { (_, c) -> copyConnection(c) }
        previousTotalConnection = copyConnection(total)
        return mapped
    }

    /**
     * Queries `/rest/db/completion` for each non-paused folder / remote device pair after config
     * loads during startup, cancelling any superseded fetch job.
     */
    fun fetchInitialRemoteCompletions(
        folders: List<FolderConfigDto>,
        localDeviceId: String,
    ) {
        val session: SyncthingConnectionState.Online?
        val resetSummary: StampedSummary?
        synchronized(stateLock) {
            val reconciled = reconcileSessionLocked()
            resetSummary = reconciled.resetSummary
            session = reconciled.online
            initialCompletionsJob?.cancel()
            initialCompletionsJob = null
        }
        publishSummary(resetSummary)
        if (session == null) {
            return
        }

        val pairs =
            folders
                .asSequence()
                .filter { !it.paused }
                .flatMap { folder ->
                    folder.devices
                        .asSequence()
                        .map { it.deviceID }
                        .filter { it != localDeviceId }
                        .map { deviceId -> folder.id to deviceId }
                }
                .toList()
        if (pairs.isEmpty()) {
            return
        }

        val startConfigGeneration: Long
        val startGenerations =
            synchronized(stateLock) {
                startConfigGeneration = configGeneration
                pairs.associate { (folderId, deviceId) ->
                    val key = deviceId to folderId
                    key to (remoteCompletionEventGenerations[key] ?: 0L)
                }
            }

        val job =
            appScope.launch {
                coroutineScope {
                    pairs
                        .map { (folderId, deviceId) ->
                            async {
                                try {
                                    val key = deviceId to folderId
                                    val startGen = startGenerations[key] ?: 0L
                                    val dto = session.dbApi.getCompletion(deviceId, folderId)
                                    val summary =
                                        synchronized(stateLock) {
                                            val reconciled = reconcileSessionLocked()
                                            if (reconciled.online !== session) {
                                                return@synchronized reconciled.resetSummary
                                            }
                                            val currentGen =
                                                remoteCompletionEventGenerations[key] ?: 0L
                                            if (
                                                configGeneration != startConfigGeneration ||
                                                    currentGen != startGen
                                            ) {
                                                if (verboseLog) {
                                                    Log.v(
                                                        TAG,
                                                        "fetchInitialRemoteCompletions: Skipping stale response for folder=$folderId device=$deviceId (cfg $startConfigGeneration -> $configGeneration, gen $startGen -> $currentGen)",
                                                    )
                                                }
                                                return@synchronized reconciled.resetSummary
                                            }
                                            val info =
                                                RemoteCompletionInfo().apply {
                                                    needBytes = dto.needBytes
                                                    completion = dto.completion
                                                }
                                            remoteCompletion.setCompletionInfo(
                                                deviceId,
                                                folderId,
                                                info,
                                            )
                                            computeSyncSummaryLocked()
                                        }
                                    publishSummary(summary)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    Log.w(
                                        TAG,
                                        "fetchInitialRemoteCompletions failed for folder=$folderId device=$deviceId",
                                        e,
                                    )
                                }
                            }
                        }
                        .awaitAll()
                }
            }
        synchronized(stateLock) {
            if (lastOnline === session) {
                initialCompletionsJob?.cancel()
                initialCompletionsJob = job
                job.invokeOnCompletion {
                    synchronized(stateLock) {
                        if (initialCompletionsJob === job) {
                            initialCompletionsJob = null
                        }
                    }
                }
            } else {
                job.cancel()
            }
        }
    }

    fun getRemoteDeviceCompletion(deviceId: String): Int {
        val resetSummary: StampedSummary?
        val result =
            synchronized(stateLock) {
                resetSummary = reconcileSessionLocked().resetSummary
                remoteCompletion.getDeviceCompletion(deviceId)
            }
        publishSummary(resetSummary)
        return result
    }

    fun getRemoteDeviceNeedBytes(deviceId: String): Double {
        val resetSummary: StampedSummary?
        val result =
            synchronized(stateLock) {
                resetSummary = reconcileSessionLocked().resetSummary
                remoteCompletion.getDeviceNeedBytes(deviceId)
            }
        publishSummary(resetSummary)
        return result
    }

    fun getOnlineDeviceCount(): Int {
        val resetSummary: StampedSummary?
        val result =
            synchronized(stateLock) {
                resetSummary = reconcileSessionLocked().resetSummary
                remoteCompletion.onlineDeviceCount
            }
        publishSummary(resetSummary)
        return result
    }

    fun getTotalSyncCompletion(): Int {
        val resetSummary: StampedSummary?
        val result =
            synchronized(stateLock) {
                resetSummary = reconcileSessionLocked().resetSummary
                computeTotalSyncCompletionLocked()
            }
        publishSummary(resetSummary)
        return result
    }

    fun setDiscoveredConflictFiles(folderId: String, conflictFiles: List<String>) {
        val resetSummary =
            synchronized(stateLock) {
                val reconciled = reconcileSessionLocked()
                if (reconciled.online == null) {
                    return@synchronized reconciled.resetSummary
                }
                localCompletion.setDiscoveredConflictFiles(folderId, conflictFiles.toTypedArray())
                reconciled.resetSummary
            }
        publishSummary(resetSummary)
    }

    /**
     * Populates initial completion cache during startup without triggering conflict scans or
     * completion broadcasts.
     */
    fun setInitialRemoteCompletion(
        deviceId: String,
        folderId: String,
        needBytes: Double,
        completion: Double,
    ) {
        val info =
            RemoteCompletionInfo().apply {
                this.needBytes = needBytes
                this.completion = completion
            }
        val summary =
            synchronized(stateLock) {
                val reconciled = reconcileSessionLocked()
                if (reconciled.online == null) {
                    return@synchronized reconciled.resetSummary
                }
                remoteCompletion.setCompletionInfo(deviceId, folderId, info)
                computeSyncSummaryLocked()
            }
        publishSummary(summary)
    }

    /**
     * Records a `FolderCompletion` event and atomically computes any follow-up work (conflict
     * scan / completion broadcast) without running side effects inside the repository lock.
     */
    fun recordRemoteCompletion(
        deviceId: String,
        folderId: String,
        needBytes: Double,
        completion: Double,
    ): FolderCompletionOutcome? {
        if (clientHolder.connectionState.value !is SyncthingConnectionState.Online) {
            val resetSummary = synchronized(stateLock) { reconcileSessionLocked().resetSummary }
            publishSummary(resetSummary)
            return null
        }
        val folder = folderRepository.getCachedFolderById(folderId)
        if (folder == null) {
            Log.e(TAG, "recordRemoteCompletion: folder not found in cache for folderId=$folderId")
            return null
        }

        val info = RemoteCompletionInfo()
        if (folder.paused) {
            if (verboseLog) {
                Log.v(
                    TAG,
                    "recordRemoteCompletion: Paused folder \"$folderId\" - overriding completion $completion% -> 100%",
                )
            }
            info.completion = 100.0
            info.needBytes = 0.0
        } else {
            info.completion = completion
            info.needBytes = needBytes
        }

        val summary: StampedSummary?
        val outcome =
            synchronized(stateLock) {
                val reconciled = reconcileSessionLocked()
                if (reconciled.online == null) {
                    summary = reconciled.resetSummary
                    return@synchronized null
                }
                bumpRemoteCompletionGenerationLocked(deviceId, folderId)
                remoteCompletion.setCompletionInfo(deviceId, folderId, info)
                summary = computeSyncSummaryLocked()

                var shouldFindConflictFiles = false
                var shouldNotifySyncCompleted = false

                val cacheEntry = localCompletion.getFolderStatus(folderId)
                val folderStatus = cacheEntry.key
                val folderIsSyncing = folderStatus.state.contains("sync")
                if (info.completion == 100.0 && !folderIsSyncing) {
                    val cachedFolderStatus = cacheEntry.value
                    // A conflict file can only appear or disappear through a local change, which
                    // moves the folder's sequence, so skip the walk while the sequence is unchanged.
                    if (
                        folderStatus.sequence == 0L ||
                            folderStatus.sequence != cachedFolderStatus.conflictFilesCheckedSequence
                    ) {
                        localCompletion.setConflictFilesCheckedSequence(
                            folderId,
                            folderStatus.sequence,
                        )
                        shouldFindConflictFiles = true
                    }
                    if (cachedFolderStatus.remoteIndexUpdated) {
                        localCompletion.setRemoteIndexUpdated(folderId, false)
                        shouldNotifySyncCompleted = true
                    }
                }

                FolderCompletionOutcome(
                    folder = folder,
                    folderState = folderStatus.state,
                    deviceId = deviceId,
                    shouldFindConflictFiles = shouldFindConflictFiles,
                    shouldNotifySyncCompleted = shouldNotifySyncCompleted,
                )
            }
        publishSummary(summary)
        return outcome
    }

    fun observeSyncSummary(onSummary: Consumer<SyncSummary>): Job =
        appScope.launch(Dispatchers.Main.immediate) {
            syncSummary.collect { summary ->
                onSummary.accept(summary)
            }
        }

    private fun computeTotalSyncCompletionLocked(): Int {
        val totalDeviceCompletion = remoteCompletion.totalDeviceCompletion
        if (totalDeviceCompletion == -1) {
            return -1
        }
        val totalFolderCompletion = localCompletion.totalFolderCompletion
        val totalSyncCompletion =
            if (totalFolderCompletion == 100) {
                totalDeviceCompletion
            } else {
                floor((totalFolderCompletion + totalDeviceCompletion).toDouble() / 2.0).toInt()
            }
        return totalSyncCompletion.coerceIn(0, 100)
    }

    private fun computeSyncSummaryLocked(): StampedSummary =
        stampSummaryLocked(
            SyncSummary(
                onlineDeviceCount = remoteCompletion.onlineDeviceCount,
                totalSyncCompletion = computeTotalSyncCompletionLocked(),
            ),
        )

    companion object {
        private const val TAG = "SyncStatusRepository"

        internal fun toConnection(dto: DeviceConnectionDto): Connection =
            Connection().apply {
                address = dto.address
                at = dto.at
                clientVersion = dto.clientVersion
                connected = dto.connected
                paused = dto.paused
                isLocal = dto.isLocal
                type = dto.type
                inBytesTotal = dto.inBytesTotal
                outBytesTotal = dto.outBytesTotal
                crypto = dto.crypto
                startedAt = dto.startedAt
            }

        private fun copyConnection(source: Connection): Connection =
            Connection().apply {
                address = source.address
                at = source.at
                clientVersion = source.clientVersion
                connected = source.connected
                paused = source.paused
                isLocal = source.isLocal
                type = source.type
                inBytesTotal = source.inBytesTotal
                outBytesTotal = source.outBytesTotal
                crypto = source.crypto
                startedAt = source.startedAt
                inBits = source.inBits
                outBits = source.outBits
            }

        @JvmStatic
        fun toFolderStatus(dto: FolderStatusDto): FolderStatus =
            FolderStatus().apply {
                error = dto.error
                errors = dto.errors.toLong()
                globalBytes = dto.globalBytes
                globalDeleted = dto.globalDeleted.toLong()
                globalDirectories = dto.globalDirectories.toLong()
                globalFiles = dto.globalFiles.toLong()
                globalSymlinks = dto.globalSymlinks.toLong()
                globalTotalItems = dto.globalTotalItems.toLong()
                ignorePatterns = dto.ignorePatterns
                inSyncBytes = dto.inSyncBytes
                inSyncFiles = dto.inSyncFiles.toLong()
                localBytes = dto.localBytes
                localDeleted = dto.localDeleted.toLong()
                localDirectories = dto.localDirectories.toLong()
                localFiles = dto.localFiles.toLong()
                localSymlinks = dto.localSymlinks.toLong()
                localTotalItems = dto.localTotalItems.toLong()
                needBytes = dto.needBytes
                needDeletes = dto.needDeletes.toLong()
                needDirectories = dto.needDirectories.toLong()
                needFiles = dto.needFiles.toLong()
                needSymlinks = dto.needSymlinks.toLong()
                needTotalItems = dto.needTotalItems.toLong()
                receiveOnlyChangedBytes = dto.receiveOnlyChangedBytes
                receiveOnlyChangedDeletes = dto.receiveOnlyChangedDeletes.toLong()
                receiveOnlyChangedDirectories = dto.receiveOnlyChangedDirectories.toLong()
                receiveOnlyChangedFiles = dto.receiveOnlyChangedFiles.toLong()
                receiveOnlyChangedSymlinks = dto.receiveOnlyChangedSymlinks.toLong()
                receiveOnlyTotalItems = dto.receiveOnlyTotalItems.toLong()
                sequence = dto.sequence
                remoteSequence = dto.remoteSequence.toMutableMap()
                state = dto.state
                stateChanged = dto.stateChanged
                watchError = dto.watchError
            }
    }
}
