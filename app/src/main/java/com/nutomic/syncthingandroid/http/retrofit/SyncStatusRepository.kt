package com.nutomic.syncthingandroid.http.retrofit

import android.content.SharedPreferences
import android.util.Log
import androidx.core.util.Consumer
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderStatusDto
import com.nutomic.syncthingandroid.model.CachedFolderStatus
import com.nutomic.syncthingandroid.model.Connection
import com.nutomic.syncthingandroid.model.FolderStatus
import com.nutomic.syncthingandroid.model.LocalCompletion
import com.nutomic.syncthingandroid.model.RemoteCompletion
import com.nutomic.syncthingandroid.model.RemoteCompletionInfo
import com.nutomic.syncthingandroid.service.AppPrefs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

    fun setLocalFolderStatus(folderId: String, folderStatus: FolderStatus) {
        val summary =
            synchronized(stateLock) {
                val reconciled = reconcileSessionLocked()
                if (reconciled.online == null) {
                    return@synchronized reconciled.resetSummary
                }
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
