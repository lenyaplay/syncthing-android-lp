package com.nutomic.syncthingandroid.service

import android.content.Context
import android.content.res.Resources
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.http.retrofit.SyncSummary
import com.nutomic.syncthingandroid.http.retrofit.SyncthingConnectionState
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingClusterApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingConfigApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingDbApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingSystemApi
import io.mockk.every
import io.mockk.mockk
import org.junit.Test

class PersistentNotificationTextRendererBugRegressionTest {

    /**
     * Guards Decision #3 (legacy `mLastNotificationText` stale-text bug): restarting into
     * `State.ACTIVE` with 0 connected devices after a prior `ACTIVE` session with 2 devices must
     * render the "no remote devices connected" string instead of retaining prior session text.
     */
    @Test
    fun render_activeZeroConnectedAfterPreviousOnline_neverReturnsStaleText() {
        val resources = mockk<Resources>()
        val context = mockk<Context>()
        every { context.resources } returns resources
        every { context.getString(R.string.syncthing_disabled) } returns "Sleeping"
        every { context.getString(R.string.no_remote_devices_connected) } returns "No remote devices"
        every {
            context.getString(R.string.syncthing_active_details, any())
        } answers {
            "Active: ${secondArg<Array<Any>>()[0]}"
        }
        every {
            resources.getQuantityString(R.plurals.device_online_up_to_date, 2, 2)
        } returns "2 devices up to date"

        val onlineState =
            SyncthingConnectionState.Online(
                configApi = mockk<SyncthingConfigApi>(relaxed = true),
                dbApi = mockk<SyncthingDbApi>(relaxed = true),
                systemApi = mockk<SyncthingSystemApi>(relaxed = true),
                clusterApi = mockk<SyncthingClusterApi>(relaxed = true),
            )
        val beforeStop =
            PersistentNotificationTextRenderer.render(
                context,
                onlineState,
                SyncSummary(onlineDeviceCount = 2, totalSyncCompletion = 100),
            )
        val stopped =
            PersistentNotificationTextRenderer.render(
                context,
                SyncthingConnectionState.Offline.Disabled,
                SyncSummary(),
            )
        val restarted =
            PersistentNotificationTextRenderer.render(
                context,
                onlineState,
                SyncSummary(onlineDeviceCount = 0, totalSyncCompletion = -1),
            )

        assertThat(beforeStop).isEqualTo("Active: 2 devices up to date")
        assertThat(stopped).isEqualTo("Sleeping")
        assertThat(restarted).isEqualTo("Active: No remote devices")
    }

    /**
     * Guards legacy `getNotificationIdFromText` negative-hash bug: `hashCode() % 1000` could yield
     * negative numbers or collide with persistent notification IDs (1..100).
     */
    @Test
    fun stableRequestCode_isAlwaysPositiveAndAboveReservedIds() {
        val tags =
            listOf(
                NotificationHandler.pendingDeviceTag("AAAAAAA"),
                NotificationHandler.pendingDeviceTag("BBBBBBB"),
                NotificationHandler.pendingFolderTag("DEV-1", "folder-negative-hash-test-123456"),
                NotificationHandler.pendingFolderTag("DEV-2", "another-folder-with-arbitrary-name"),
            )
        for (tag in tags) {
            val code = NotificationHandler.stableRequestCode(tag)
            assertThat(code).isAtLeast(1000)
        }
        // Extreme negative hashCode() edge case (Integer.MIN_VALUE).
        val minHashCode = NotificationHandler.stableRequestCode("polygenelubricants")
        assertThat(minHashCode).isAtLeast(1000)
    }
}
