package com.nutomic.syncthingandroid.http.retrofit

import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingClusterApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingConfigApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingDbApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingEventsApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingSystemApi
import com.nutomic.syncthingandroid.service.SyncthingService
import java.util.concurrent.atomic.AtomicLong

sealed interface SyncthingConnectionState {
    /** The native binary is guaranteed to be stopped — safe to read and write `config.xml`. */
    sealed interface Offline : SyncthingConnectionState {
        /** Stopped normally (initial state, run conditions not met, or stopped). */
        data object Disabled : Offline

        /** Stopped due to a fatal error (unreadable config, port unavailable, etc.). */
        data object Error : Offline
    }

    /** Transitional state — writing to `config.xml` and sending REST mutations are not allowed. */
    sealed interface Transitioning : SyncthingConnectionState {
        data object Starting : Transitioning

        data object Stopping : Transitioning

        data object Restarting : Transitioning

        data object Maintenance : Transitioning
    }

    /**
     * Syncthing core is active — REST API clients are atomically available in a single snapshot.
     */
    data class Online(
        val configApi: SyncthingConfigApi,
        val dbApi: SyncthingDbApi,
        val systemApi: SyncthingSystemApi,
        val clusterApi: SyncthingClusterApi,
        val eventsApi: SyncthingEventsApi? = null,
        val sessionId: Long = nextSessionId(),
    ) : SyncthingConnectionState

    companion object {
        private val sessionIdGenerator = AtomicLong(0L)

        fun nextSessionId(): Long = sessionIdGenerator.incrementAndGet()
    }
}

fun SyncthingConnectionState.toLegacyServiceState(): SyncthingService.State =
    when (this) {
        SyncthingConnectionState.Offline.Disabled -> SyncthingService.State.DISABLED
        SyncthingConnectionState.Offline.Error -> SyncthingService.State.ERROR
        SyncthingConnectionState.Transitioning.Starting -> SyncthingService.State.STARTING
        SyncthingConnectionState.Transitioning.Stopping -> SyncthingService.State.DISABLED
        SyncthingConnectionState.Transitioning.Restarting -> SyncthingService.State.INIT
        SyncthingConnectionState.Transitioning.Maintenance -> SyncthingService.State.INIT
        is SyncthingConnectionState.Online -> SyncthingService.State.ACTIVE
    }

class SyncthingTransitioningException(
    val state: SyncthingConnectionState.Transitioning,
) : IllegalStateException("Syncthing is currently $state")
