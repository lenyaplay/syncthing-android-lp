package com.nutomic.syncthingandroid.http.retrofit

import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingClusterApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingConfigApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingDbApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingEventsApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingSystemApi

sealed interface SyncthingConnectionState {
    /** The native binary is guaranteed to be stopped — safe to read and write `config.xml`. */
    data object Offline : SyncthingConnectionState

    /** Transitional state — writing to `config.xml` and sending REST mutations are not allowed. */
    sealed interface Transitioning : SyncthingConnectionState {
        data object Starting : Transitioning

        data object Stopping : Transitioning

        data object Restarting : Transitioning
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
    ) : SyncthingConnectionState
}

class SyncthingTransitioningException(
    val state: SyncthingConnectionState.Transitioning,
) : IllegalStateException("Syncthing is currently $state")
