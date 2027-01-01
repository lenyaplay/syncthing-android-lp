package com.nutomic.syncthingandroid.events

import com.nutomic.syncthingandroid.events.handlers.ConfigSavedEventHandler
import com.nutomic.syncthingandroid.events.handlers.DiskSpaceErrorNotificationHandler
import com.nutomic.syncthingandroid.events.handlers.MediaStoreEventHandler
import com.nutomic.syncthingandroid.events.handlers.PendingOffersEventHandler
import com.nutomic.syncthingandroid.events.handlers.SyncStatusEventHandler
import dagger.Module
import dagger.Provides
import javax.inject.Singleton

/**
 * Defines the explicit, ordered list of [SyncthingEventHandler] steps invoked for every event.
 */
@Module
object EventModule {
    @Provides
    @Singleton
    fun provideSyncthingEventHandlers(
        configSavedEventHandler: ConfigSavedEventHandler,
        syncStatusEventHandler: SyncStatusEventHandler,
        pendingOffersEventHandler: PendingOffersEventHandler,
        diskSpaceErrorNotificationHandler: DiskSpaceErrorNotificationHandler,
        mediaStoreEventHandler: MediaStoreEventHandler,
    ): List<@JvmSuppressWildcards SyncthingEventHandler> =
        listOf(
            configSavedEventHandler,
            syncStatusEventHandler,
            pendingOffersEventHandler,
            diskSpaceErrorNotificationHandler,
            mediaStoreEventHandler,
        )
}
