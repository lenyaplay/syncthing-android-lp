package com.nutomic.syncthingandroid.http.retrofit

import android.util.Log
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.events.SyncthingEvent
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PendingDevicesDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PendingFoldersDto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

data class PendingDeviceOffer(
    val deviceId: String,
    val name: String,
    val address: String,
    val time: String = "",
)

data class PendingFolderOfferKey(
    val deviceId: String,
    val folderId: String,
)

data class PendingFolderOffer(
    val deviceId: String,
    val folderId: String,
    val folderLabel: String,
    val receiveEncrypted: Boolean,
    val time: String = "",
)

data class PendingOffersState(
    val devices: Map<String, PendingDeviceOffer> = emptyMap(),
    val folders: Map<PendingFolderOfferKey, PendingFolderOffer> = emptyMap(),
)

/**
 * Single source of truth for pending device connection requests and pending folder share offers.
 *
 * - Reconciles session state synchronously under [stateLock] against
 *   [SyncthingClientHolder.connectionState] so delayed collectors can never wipe fresh `Online(B)`
 *   state and offline mutations can never leak into a later session.
 * - Fetches `/rest/cluster/pending/devices` and `/rest/cluster/pending/folders` once per `Online`
 *   session (bounded re-fetch if an incremental `Pending*Changed` event races with the HTTP call so
 *   a stale snapshot can never drop an addition or resurrect a removal).
 * - Publishes immutable [PendingOffersState] snapshots outside [stateLock] guarded by a monotonic
 *   sequence number and dedicated [publishLock].
 */
@Singleton
class PendingOffersRepository(
    private val clientHolder: SyncthingClientHolder,
    private val appScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxRefreshAttempts: Int = DEFAULT_MAX_REFRESH_ATTEMPTS,
    observeState: Boolean = true,
) {
    private data class StampedState(
        val seq: Long,
        val state: PendingOffersState,
    )

    private data class ReconcileResult(
        val online: SyncthingConnectionState.Online?,
        val resetSnapshot: StampedState?,
    )

    private val stateLock = Any()
    private val publishLock = Any()

    private var lastOnline: SyncthingConnectionState.Online? = null
    private var devices = LinkedHashMap<String, PendingDeviceOffer>()
    private var folders = LinkedHashMap<PendingFolderOfferKey, PendingFolderOffer>()
    private var eventMutationSeq = 0L
    private var publishSeq = 0L
    private var lastPublishedSeq = 0L

    private val _offers = MutableStateFlow(PendingOffersState())
    val offers: StateFlow<PendingOffersState> = _offers.asStateFlow()

    @Inject
    constructor(
        clientHolder: SyncthingClientHolder,
        @ApplicationScope appScope: CoroutineScope,
    ) : this(
        clientHolder = clientHolder,
        appScope = appScope,
        ioDispatcher = Dispatchers.IO,
        maxRefreshAttempts = DEFAULT_MAX_REFRESH_ATTEMPTS,
        observeState = true,
    )

    init {
        if (observeState) {
            appScope.launch {
                clientHolder.connectionState.collectLatest {
                    val reconciled = synchronized(stateLock) { reconcileSessionLocked() }
                    publish(reconciled.resetSnapshot)
                    val online = reconciled.online ?: return@collectLatest
                    refreshForSession(online)
                }
            }
        }
    }

    private fun reconcileSessionLocked(): ReconcileResult {
        val current = clientHolder.connectionState.value
        return when (current) {
            is SyncthingConnectionState.Online -> {
                if (lastOnline != null && lastOnline !== current) {
                    clearLocked()
                    lastOnline = current
                    ReconcileResult(online = current, resetSnapshot = stampLocked())
                } else {
                    lastOnline = current
                    ReconcileResult(online = current, resetSnapshot = null)
                }
            }
            is SyncthingConnectionState.Offline,
            is SyncthingConnectionState.Transitioning -> {
                if (lastOnline != null) {
                    clearLocked()
                    lastOnline = null
                    ReconcileResult(online = null, resetSnapshot = stampLocked())
                } else {
                    ReconcileResult(online = null, resetSnapshot = null)
                }
            }
        }
    }

    private fun clearLocked() {
        devices.clear()
        folders.clear()
        eventMutationSeq += 1L
    }

    private fun stampLocked(): StampedState {
        publishSeq += 1L
        return StampedState(
            seq = publishSeq,
            state =
                PendingOffersState(
                    devices = LinkedHashMap(devices),
                    folders = LinkedHashMap(folders),
                ),
        )
    }

    private fun publish(stamped: StampedState?) {
        if (stamped == null) {
            return
        }
        synchronized(publishLock) {
            if (stamped.seq > lastPublishedSeq) {
                lastPublishedSeq = stamped.seq
                _offers.value = stamped.state
            }
        }
    }

    internal suspend fun refreshForSession(session: SyncthingConnectionState.Online) {
        for (attempt in 1..maxRefreshAttempts) {
            val seqBefore =
                synchronized(stateLock) {
                    val reconciled = reconcileSessionLocked()
                    if (reconciled.online !== session) {
                        return
                    }
                    eventMutationSeq
                }

            val (devicesResult, foldersResult) =
                try {
                    withContext(ioDispatcher) {
                        coroutineScope {
                            val devicesDeferred =
                                async { runSuspendCatching { session.clusterApi.getPendingDevices() } }
                            val foldersDeferred =
                                async { runSuspendCatching { session.clusterApi.getPendingFolders(null) } }
                            devicesDeferred.await() to foldersDeferred.await()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                }

            val devicesDto = devicesResult.getOrNull()
            val foldersDto = foldersResult.getOrNull()
            if (devicesDto == null) {
                Log.w(TAG, "Failed to load pending devices", devicesResult.exceptionOrNull())
            }
            if (foldersDto == null) {
                Log.w(TAG, "Failed to load pending folders", foldersResult.exceptionOrNull())
            }
            if (devicesDto == null && foldersDto == null) {
                return
            }

            var shouldRetry = false
            val toPublish =
                synchronized(stateLock) {
                    val reconciled = reconcileSessionLocked()
                    if (reconciled.online !== session) {
                        return@synchronized reconciled.resetSnapshot
                    }
                    if (eventMutationSeq != seqBefore) {
                        // An incremental Pending*Changed event landed while fetching the snapshot.
                        // Re-fetch so we never overwrite newer events with stale HTTP data.
                        shouldRetry = attempt < maxRefreshAttempts
                        return@synchronized reconciled.resetSnapshot
                    }
                    if (devicesDto != null) {
                        devices = mapPendingDevices(devicesDto)
                    }
                    if (foldersDto != null) {
                        folders = mapPendingFolders(foldersDto)
                    }
                    stampLocked()
                }
            publish(toPublish)
            if (!shouldRetry) {
                return
            }
        }
    }

    fun applyPendingDevicesChanged(
        added: List<SyncthingEvent.PendingDeviceEntry>,
        removed: List<String>,
    ) {
        if (added.isEmpty() && removed.isEmpty()) {
            return
        }
        val toPublish =
            synchronized(stateLock) {
                val reconciled = reconcileSessionLocked()
                if (reconciled.online == null) {
                    return@synchronized reconciled.resetSnapshot
                }
                for (deviceId in removed) {
                    devices.remove(deviceId)
                }
                for (entry in added) {
                    devices[entry.deviceId] =
                        PendingDeviceOffer(
                            deviceId = entry.deviceId,
                            name = entry.name,
                            address = entry.address,
                        )
                }
                eventMutationSeq += 1L
                stampLocked()
            }
        publish(toPublish)
    }

    fun applyPendingFoldersChanged(
        added: List<SyncthingEvent.PendingFolderEntry>,
        removed: List<SyncthingEvent.PendingFolderRemovedEntry>,
    ) {
        if (added.isEmpty() && removed.isEmpty()) {
            return
        }
        val toPublish =
            synchronized(stateLock) {
                val reconciled = reconcileSessionLocked()
                if (reconciled.online == null) {
                    return@synchronized reconciled.resetSnapshot
                }
                for (entry in removed) {
                    folders.remove(PendingFolderOfferKey(entry.deviceId, entry.folderId))
                }
                for (entry in added) {
                    val key = PendingFolderOfferKey(entry.deviceId, entry.folderId)
                    folders[key] =
                        PendingFolderOffer(
                            deviceId = entry.deviceId,
                            folderId = entry.folderId,
                            folderLabel = entry.folderLabel,
                            receiveEncrypted = entry.receiveEncrypted,
                        )
                }
                eventMutationSeq += 1L
                stampLocked()
            }
        publish(toPublish)
    }

    private fun mapPendingDevices(dto: PendingDevicesDto): LinkedHashMap<String, PendingDeviceOffer> {
        val result = LinkedHashMap<String, PendingDeviceOffer>()
        for ((deviceId, entry) in dto) {
            if (deviceId.isBlank() || entry.time.isBlank()) {
                continue
            }
            result[deviceId] =
                PendingDeviceOffer(
                    deviceId = deviceId,
                    name = entry.name,
                    address = entry.address,
                    time = entry.time,
                )
        }
        return result
    }

    private fun mapPendingFolders(
        dto: PendingFoldersDto,
    ): LinkedHashMap<PendingFolderOfferKey, PendingFolderOffer> {
        val result = LinkedHashMap<PendingFolderOfferKey, PendingFolderOffer>()
        for ((folderId, pendingFolder) in dto) {
            if (folderId.isBlank()) {
                continue
            }
            for ((deviceId, offer) in pendingFolder.offeredBy) {
                if (deviceId.isBlank()) {
                    continue
                }
                val key = PendingFolderOfferKey(deviceId, folderId)
                result[key] =
                    PendingFolderOffer(
                        deviceId = deviceId,
                        folderId = folderId,
                        folderLabel = offer.label,
                        receiveEncrypted = offer.receiveEncrypted,
                        time = offer.time,
                    )
            }
        }
        return result
    }

    private inline fun <T> runSuspendCatching(block: () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    companion object {
        private const val TAG = "PendingOffersRepository"
        internal const val DEFAULT_MAX_REFRESH_ATTEMPTS = 3
    }
}
