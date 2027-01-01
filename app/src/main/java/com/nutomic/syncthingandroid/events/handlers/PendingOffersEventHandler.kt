package com.nutomic.syncthingandroid.events.handlers

import com.nutomic.syncthingandroid.events.SyncthingEvent
import com.nutomic.syncthingandroid.events.SyncthingEventHandler
import com.nutomic.syncthingandroid.http.retrofit.PendingOffersRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Step 3 in the event pipeline: applies incremental `PendingDevicesChanged` and
 * `PendingFoldersChanged` events (both `added` and `removed`) to [PendingOffersRepository].
 */
@Singleton
class PendingOffersEventHandler @Inject constructor(
    private val pendingOffersRepository: PendingOffersRepository,
) : SyncthingEventHandler {

    override suspend fun handle(event: SyncthingEvent) {
        when (event) {
            is SyncthingEvent.PendingDevicesChanged ->
                pendingOffersRepository.applyPendingDevicesChanged(
                    added = event.added,
                    removed = event.removed,
                )
            is SyncthingEvent.PendingFoldersChanged ->
                pendingOffersRepository.applyPendingFoldersChanged(
                    added = event.added,
                    removed = event.removed,
                )
            else -> Unit
        }
    }
}
