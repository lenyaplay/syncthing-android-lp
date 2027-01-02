package com.nutomic.syncthingandroid.service

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Resources
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import androidx.preference.PreferenceManager
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.service.RunConditionMonitor.ACTION_UPDATE_SHOULDRUN_DECISION
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.Before
import org.junit.Test

class QuickSettingsTileForceBugRegressionTest {

    private lateinit var prefs: SharedPreferences
    private lateinit var editor: SharedPreferences.Editor
    private lateinit var lbm: LocalBroadcastManager
    private lateinit var appContext: Context
    private lateinit var resources: Resources
    private var storedState: Int = Constants.BTNSTATE_NO_FORCE_START_STOP

    @Before
    fun setUp() {
        storedState = Constants.BTNSTATE_NO_FORCE_START_STOP
        editor = mockk(relaxed = true) {
            every { putInt(Constants.PREF_BTNSTATE_FORCE_START_STOP, any()) } answers {
                storedState = secondArg()
                this@mockk
            }
        }
        prefs = mockk(relaxed = true) {
            every { getInt(Constants.PREF_BTNSTATE_FORCE_START_STOP, any()) } answers { storedState }
            every { edit() } returns editor
        }
        resources = mockk(relaxed = true) {
            every { getString(any()) } returns "label"
        }
        appContext = mockk(relaxed = true)
        every { appContext.resources } returns resources
        lbm = mockk(relaxed = true)

        mockkStatic(PreferenceManager::class)
        every { PreferenceManager.getDefaultSharedPreferences(appContext) } returns prefs

        mockkStatic(LocalBroadcastManager::class)
        every { LocalBroadcastManager.getInstance(appContext) } returns lbm

        mockkStatic(Icon::class)
        every { Icon.createWithResource(any<Context>(), any()) } returns mockk(relaxed = true)
    }

    @After
    fun tearDown() {
        unmockkStatic(PreferenceManager::class)
        unmockkStatic(LocalBroadcastManager::class)
        unmockkStatic(Icon::class)
    }

    /** Item #6: onClick() called before onStartListening() must not NPE and must toggle preference + broadcast. */
    @Test
    fun onClick_beforeOnStartListening_initializesAndTogglesStateAndBroadcasts() {
        val mockTile = mockk<Tile>(relaxed = true) {
            every { state } returns Tile.STATE_INACTIVE
        }
        val service = spyk(QuickSettingsTileForce()) {
            every { applicationContext } returns appContext
            every { qsTile } returns mockTile
        }

        service.onClick()

        assertThat(storedState).isEqualTo(Constants.BTNSTATE_FORCE_START)
        verify(exactly = 1) { lbm.sendBroadcast(any()) }
        verify(exactly = 1) { mockTile.updateTile() }
    }

    /** Item #6: onClick() when getQsTile() returns null must not throw NPE. */
    @Test
    fun onClick_withNullQsTile_doesNotThrow() {
        val service = spyk(QuickSettingsTileForce()) {
            every { applicationContext } returns appContext
            every { qsTile } returns null
        }

        service.onClick()

        assertThat(storedState).isEqualTo(Constants.BTNSTATE_FORCE_START)
        verify(exactly = 1) { lbm.sendBroadcast(any()) }
    }

    /** Item #6: onClick() on an unavailable tile must not toggle the force state. */
    @Test
    fun onClick_whenTileUnavailable_doesNotToggle() {
        val mockTile = mockk<Tile>(relaxed = true) {
            every { state } returns Tile.STATE_UNAVAILABLE
        }
        val service = spyk(QuickSettingsTileForce()) {
            every { applicationContext } returns appContext
            every { qsTile } returns mockTile
        }

        service.onClick()

        assertThat(storedState).isEqualTo(Constants.BTNSTATE_NO_FORCE_START_STOP)
        verify(exactly = 0) { lbm.sendBroadcast(any()) }
    }
}
