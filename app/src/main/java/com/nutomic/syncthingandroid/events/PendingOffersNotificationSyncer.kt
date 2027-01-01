package com.nutomic.syncthingandroid.events

import android.util.Log
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.DeviceRepository
import com.nutomic.syncthingandroid.http.retrofit.FolderRepository
import com.nutomic.syncthingandroid.http.retrofit.PendingDeviceOffer
import com.nutomic.syncthingandroid.http.retrofit.PendingFolderOffer
import com.nutomic.syncthingandroid.http.retrofit.PendingFolderOfferKey
import com.nutomic.syncthingandroid.http.retrofit.PendingOffersRepository
import com.nutomic.syncthingandroid.http.retrofit.PendingOffersState
import com.nutomic.syncthingandroid.service.NotificationHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps Android consent notifications synchronized with [PendingOffersRepository.offers].
 *
 * - Posts notifications for newly added or changed pending device/folder offers.
 * - Cancels notifications automatically when an offer is removed (accepted/ignored in Web UI or
 *   in-app) or when leaving `Online`.
 * - Deduplicates unchanged entries so updating one offer does not re-post unrelated notifications.
 */
@Singleton
class PendingOffersNotificationSyncer @Inject constructor(
    private val pendingOffersRepository: PendingOffersRepository,
    private val notificationHandler: NotificationHandler,
    private val deviceRepository: DeviceRepository,
    private val folderRepository: FolderRepository,
    @ApplicationScope private val appScope: CoroutineScope,
) {
    private data class DisplayedDeviceOffer(
        val deviceId: String,
        val name: String,
        val address: String,
    )

    private data class DisplayedFolderOffer(
        val deviceId: String,
        val folderId: String,
        val folderLabel: String,
        val receiveEncrypted: Boolean,
        val deviceName: String,
        val isNewFolder: Boolean,
    )

    private val started = AtomicBoolean(false)
    private val syncMutex = Mutex()
    private val shownDevices = HashMap<String, DisplayedDeviceOffer>()
    private val shownFolders = HashMap<PendingFolderOfferKey, DisplayedFolderOffer>()

    fun start() {
        if (!started.compareAndSet(false, true)) {
            return
        }
        appScope.launch {
            pendingOffersRepository.offers.collect { state ->
                sync(state)
            }
        }
    }

    internal suspend fun sync(state: PendingOffersState) {
        syncMutex.withLock {
            // Cancel removed device notifications first.
            val removedDeviceIds = shownDevices.keys.filter { it !in state.devices }
            for (deviceId in removedDeviceIds) {
                shownDevices.remove(deviceId)
                notificationHandler.cancelPendingDeviceNotification(deviceId)
            }

            // Cancel removed folder notifications.
            val removedFolderKeys = shownFolders.keys.filter { it !in state.folders }
            for (key in removedFolderKeys) {
                shownFolders.remove(key)
                notificationHandler.cancelPendingFolderNotification(key.deviceId, key.folderId)
            }

            // Post added or changed device offers (deduplicating without timestamp so replayed events
            // after an HTTP snapshot do not cancel and re-post unchanged notifications).
            for ((deviceId, offer) in state.devices) {
                val displayed = DisplayedDeviceOffer(offer.deviceId, offer.name, offer.address)
                if (shownDevices[deviceId] == displayed) {
                    continue
                }
                if (offer.name.isEmpty() && offer.deviceId.length < 7) {
                    Log.w(TAG, "Skipping pending device with malformed ID: ${offer.deviceId}")
                    continue
                }
                notificationHandler.showDeviceConnectNotification(
                    offer.deviceId,
                    offer.name,
                    offer.address,
                )
                shownDevices[deviceId] = displayed
            }

            if (state.folders.isEmpty()) {
                return@withLock
            }

            val devices =
                if (deviceRepository.devices.value == null) {
                    deviceRepository.reloadDevices(force = false).getOrNull()
                        ?: deviceRepository.getCachedDevices(false)
                } else {
                    deviceRepository.getCachedDevices(false)
                }
            val folders =
                if (folderRepository.folders.value == null) {
                    folderRepository.reloadFolders(force = false).getOrNull()
                        ?: folderRepository.getCachedFolders()
                } else {
                    folderRepository.getCachedFolders()
                }
            val localDeviceId = deviceRepository.getCachedLocalDevice()?.deviceID

            for ((key, offer) in state.folders) {
                if (localDeviceId != null && offer.deviceId == localDeviceId) {
                    if (shownFolders.remove(key) != null) {
                        notificationHandler.cancelPendingFolderNotification(key.deviceId, key.folderId)
                    }
                    continue
                }
                val deviceName =
                    devices.firstOrNull { it.deviceID == offer.deviceId }?.displayName
                        ?: offer.deviceId.take(7)
                val isNewFolder = folders.none { it.id == offer.folderId }
                val displayed =
                    DisplayedFolderOffer(
                        deviceId = offer.deviceId,
                        folderId = offer.folderId,
                        folderLabel = offer.folderLabel,
                        receiveEncrypted = offer.receiveEncrypted,
                        deviceName = deviceName,
                        isNewFolder = isNewFolder,
                    )
                if (shownFolders[key] == displayed) {
                    continue
                }
                notificationHandler.showFolderShareNotification(
                    offer.deviceId,
                    deviceName,
                    offer.folderId,
                    offer.folderLabel,
                    offer.receiveEncrypted,
                    isNewFolder,
                )
                shownFolders[key] = displayed
            }
        }
    }

    companion object {
        private const val TAG = "PendingOffersNotify"
    }
}
