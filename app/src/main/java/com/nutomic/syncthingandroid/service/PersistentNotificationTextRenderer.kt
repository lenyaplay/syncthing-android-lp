package com.nutomic.syncthingandroid.service

import android.content.Context
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.http.retrofit.SyncSummary
import com.nutomic.syncthingandroid.http.retrofit.SyncthingConnectionState

/**
 * Pure renderer for the persistent foreground notification text.
 *
 * Keeping this stateless guarantees that restarting into `Online` with 0 connected devices never
 * reuses stale text from an earlier session.
 */
object PersistentNotificationTextRenderer {
    @JvmStatic
    fun render(
        context: Context,
        connectionState: SyncthingConnectionState,
        syncSummary: SyncSummary,
    ): String =
        when (connectionState) {
            SyncthingConnectionState.Offline.Error,
            SyncthingConnectionState.Transitioning.Restarting,
            SyncthingConnectionState.Transitioning.Maintenance ->
                context.getString(R.string.syncthing_terminated)
            SyncthingConnectionState.Offline.Disabled,
            SyncthingConnectionState.Transitioning.Stopping ->
                context.getString(R.string.syncthing_disabled)
            SyncthingConnectionState.Transitioning.Starting ->
                context.getString(R.string.syncthing_starting)
            is SyncthingConnectionState.Online -> renderActiveText(context, syncSummary)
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
