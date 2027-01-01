package com.nutomic.syncthingandroid.service

import android.content.Context
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.http.retrofit.SyncSummary

/**
 * Pure renderer for the persistent foreground notification text.
 *
 * Keeping this stateless guarantees that restarting into `State.ACTIVE` with 0 connected devices
 * never reuses stale text from an earlier session.
 */
object PersistentNotificationTextRenderer {
    @JvmStatic
    fun render(
        context: Context,
        serviceState: SyncthingService.State,
        syncSummary: SyncSummary,
    ): String =
        when (serviceState) {
            SyncthingService.State.ERROR,
            SyncthingService.State.INIT -> context.getString(R.string.syncthing_terminated)
            SyncthingService.State.DISABLED -> context.getString(R.string.syncthing_disabled)
            SyncthingService.State.STARTING -> context.getString(R.string.syncthing_starting)
            SyncthingService.State.ACTIVE -> renderActiveText(context, syncSummary)
        }

    private fun renderActiveText(context: Context, syncSummary: SyncSummary): String {
        val onlineDeviceCount = syncSummary.onlineDeviceCount
        val totalSyncCompletion = syncSummary.totalSyncCompletion
        return when {
            totalSyncCompletion == -1 ->
                context.getString(
                    R.string.syncthing_active_details,
                    context.getString(R.string.no_remote_devices_connected),
                )
            totalSyncCompletion == 100 ->
                context.getString(
                    R.string.syncthing_active_details,
                    context.resources.getQuantityString(
                        R.plurals.device_online_up_to_date,
                        onlineDeviceCount,
                        onlineDeviceCount,
                    ),
                )
            else ->
                context.resources.getQuantityString(
                    R.plurals.syncthing_active_syncing_device_online,
                    onlineDeviceCount,
                    totalSyncCompletion,
                    onlineDeviceCount,
                )
        }
    }
}
