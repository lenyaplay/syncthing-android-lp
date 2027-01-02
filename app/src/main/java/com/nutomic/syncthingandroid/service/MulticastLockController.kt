package com.nutomic.syncthingandroid.service

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.OptionsRepository
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder
import com.nutomic.syncthingandroid.http.retrofit.SyncthingConnectionState
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private const val TAG = "MulticastLockController"

@Singleton
class MulticastLockController
@Inject
constructor(
    context: Context,
    clientHolder: SyncthingClientHolder,
    optionsRepository: OptionsRepository,
    @ApplicationScope appScope: CoroutineScope,
) {
    private val lock: WifiManager.MulticastLock? =
        (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
            ?.createMulticastLock("multicastLock")
            ?.apply { setReferenceCounted(false) }

    init {
        appScope.launch {
            combine(
                    clientHolder.connectionState.map {
                        it is SyncthingConnectionState.Transitioning.Starting ||
                            it is SyncthingConnectionState.Online
                    },
                    optionsRepository.options,
                ) { running, options ->
                    running && (options?.localAnnounceEnabled == true)
                }
                .distinctUntilChanged()
                .collect { shouldHold -> updateLock(shouldHold) }
        }
    }

    @Synchronized
    private fun updateLock(shouldHold: Boolean) {
        val multicastLock = lock ?: return
        if (shouldHold && !multicastLock.isHeld) {
            Log.i(TAG, "Acquiring MulticastLock")
            multicastLock.acquire()
        } else if (!shouldHold && multicastLock.isHeld) {
            Log.i(TAG, "Releasing MulticastLock")
            multicastLock.release()
        }
    }
}
