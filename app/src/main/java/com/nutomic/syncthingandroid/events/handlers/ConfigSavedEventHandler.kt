package com.nutomic.syncthingandroid.events.handlers

import android.util.Log
import com.nutomic.syncthingandroid.events.SyncthingEvent
import com.nutomic.syncthingandroid.events.SyncthingEventHandler
import com.nutomic.syncthingandroid.http.retrofit.DeviceRepository
import com.nutomic.syncthingandroid.http.retrofit.FolderRepository
import com.nutomic.syncthingandroid.http.retrofit.GuiRepository
import com.nutomic.syncthingandroid.http.retrofit.OptionsRepository
import com.nutomic.syncthingandroid.http.retrofit.SyncStatusRepository
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder
import com.nutomic.syncthingandroid.http.retrofit.SyncthingConnectionState
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Step 1 in the event pipeline: refreshes config repositories and syncs runtime completion caches
 * immediately when `ConfigSaved` arrives, before subsequent events in the batch execute.
 */
@Singleton
class ConfigSavedEventHandler @Inject constructor(
    private val clientHolder: SyncthingClientHolder,
    private val folderRepository: FolderRepository,
    private val deviceRepository: DeviceRepository,
    private val optionsRepository: OptionsRepository,
    private val guiRepository: GuiRepository,
    private val syncStatusRepository: SyncStatusRepository,
) : SyncthingEventHandler {

    override suspend fun handle(event: SyncthingEvent) {
        if (event !is SyncthingEvent.ConfigSaved) {
            return
        }
        val session = clientHolder.connectionState.value as? SyncthingConnectionState.Online ?: return
        Log.d(TAG, "Handling ConfigSaved (id=${event.id})")

        val (foldersResult, devicesResult) =
            coroutineScope {
                val foldersDeferred = async { folderRepository.reloadFolders(force = true) }
                val devicesDeferred = async { deviceRepository.reloadDevices(force = true) }
                val localDeviceDeferred = async { deviceRepository.reloadLocalDevice(force = true) }
                val optionsDeferred = async { optionsRepository.reloadOptions() }
                val guiDeferred = async { guiRepository.reloadGui() }

                localDeviceDeferred.await()
                optionsDeferred.await()
                guiDeferred.await()
                foldersDeferred.await() to devicesDeferred.await()
            }

        if (clientHolder.connectionState.value !== session) {
            return
        }
        val folders = foldersResult.getOrNull()
        val devices = devicesResult.getOrNull()
        if (folders != null && devices != null) {
            syncStatusRepository.updateFromConfig(folders, devices)
        } else {
            Log.w(
                TAG,
                "ConfigSaved refresh incomplete: foldersOk=${folders != null}, devicesOk=${devices != null}",
            )
        }
    }

    companion object {
        private const val TAG = "ConfigSavedEventHandler"
    }
}
