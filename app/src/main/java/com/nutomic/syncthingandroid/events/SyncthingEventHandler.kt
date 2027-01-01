package com.nutomic.syncthingandroid.events

/**
 * Single step in the explicit, ordered Syncthing event processing pipeline.
 */
interface SyncthingEventHandler {
    suspend fun handle(event: SyncthingEvent)
}
