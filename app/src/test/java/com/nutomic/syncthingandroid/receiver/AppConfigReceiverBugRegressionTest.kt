package com.nutomic.syncthingandroid.receiver

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.util.Log
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.service.RunConditionController
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.Before
import org.junit.Test

class AppConfigReceiverBugRegressionTest {

    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var editor: SharedPreferences.Editor
    private lateinit var runConditionController: RunConditionController
    private lateinit var receiver: AppConfigReceiver
    private var startServiceCalls: Int = 0
    private val storedInts = mutableMapOf<String, Int>()
    private val storedBooleans = mutableMapOf<String, Boolean>()

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0

        storedInts.clear()
        storedBooleans.clear()

        context = mockk(relaxed = true) {
            every { packageName } returns PACKAGE_NAME
            every { applicationContext } returns this
        }
        editor = mockk(relaxed = true) {
            every { putInt(any(), any()) } answers {
                storedInts[firstArg()] = secondArg()
                this@mockk
            }
            every { putBoolean(any(), any()) } answers {
                storedBooleans[firstArg()] = secondArg()
                this@mockk
            }
        }
        prefs = mockk(relaxed = true) {
            every { edit() } returns editor
            every { getBoolean(any(), any()) } answers {
                storedBooleans[firstArg()] ?: secondArg()
            }
            every { getInt(any(), any()) } answers {
                storedInts[firstArg()] ?: secondArg()
            }
        }
        runConditionController = mockk(relaxed = true)
        startServiceCalls = 0
        receiver = AppConfigReceiver().apply {
            preferences = prefs
            runConditionController = this@AppConfigReceiverBugRegressionTest.runConditionController
            serviceStarter = {
                startServiceCalls++
                true
            }
        }
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
    }

    private fun intentWithAction(action: String?): Intent = mockk(relaxed = true) {
        every { getAction() } returns action
    }

    /** Exported receiver crash bug: null intent or null action must not throw NPE. */
    @Test
    fun onReceive_nullIntentOrNullAction_doesNotThrowOrMutateState() {
        storedBooleans[Constants.PREF_BROADCAST_SERVICE_CONTROL] = true

        receiver.onReceive(context, null)
        receiver.onReceive(context, intentWithAction(null))
        receiver.onReceive(null, intentWithAction("$PACKAGE_NAME.action.START"))

        assertThat(storedInts.containsKey(Constants.PREF_BTNSTATE_FORCE_START_STOP)).isFalse()
        assertThat(startServiceCalls).isEqualTo(0)
        verify(exactly = 0) { runConditionController.evaluate() }
    }

    /** Regex/spoofing bug: replaceFirst() treated dots as wildcards and matched non-prefix substrings. */
    @Test
    fun onReceive_spoofedActionExploitingRegexOrSubstring_isRejected() {
        storedBooleans[Constants.PREF_BROADCAST_SERVICE_CONTROL] = true
        val dotReplaced = PACKAGE_NAME.replace('.', 'X') + ".action.START"
        val nonPrefix = "evil.$PACKAGE_NAME.action.START"

        receiver.onReceive(context, intentWithAction(dotReplaced))
        receiver.onReceive(context, intentWithAction(nonPrefix))

        assertThat(storedInts.containsKey(Constants.PREF_BTNSTATE_FORCE_START_STOP)).isFalse()
        assertThat(startServiceCalls).isEqualTo(0)
        verify(exactly = 0) { runConditionController.evaluate() }
    }

    /** External app compatibility: START/FOLLOW/STOP update state, evaluate controller, and gate by pref. */
    @Test
    fun onReceive_validActions_respectPrefAndDriveController() {
        // When disabled, all actions must be ignored.
        storedBooleans[Constants.PREF_BROADCAST_SERVICE_CONTROL] = false
        receiver.onReceive(context, intentWithAction("$PACKAGE_NAME.action.START"))
        receiver.onReceive(context, intentWithAction("$PACKAGE_NAME.action.FOLLOW"))
        receiver.onReceive(context, intentWithAction("$PACKAGE_NAME.action.STOP"))
        assertThat(storedInts.containsKey(Constants.PREF_BTNSTATE_FORCE_START_STOP)).isFalse()
        assertThat(startServiceCalls).isEqualTo(0)
        verify(exactly = 0) { runConditionController.evaluate() }

        // When enabled, each action updates state, evaluates controller, and starts only on START/FOLLOW.
        storedBooleans[Constants.PREF_BROADCAST_SERVICE_CONTROL] = true

        receiver.onReceive(context, intentWithAction("$PACKAGE_NAME.action.START"))
        assertThat(storedInts[Constants.PREF_BTNSTATE_FORCE_START_STOP])
            .isEqualTo(Constants.BTNSTATE_FORCE_START)
        assertThat(startServiceCalls).isEqualTo(1)

        receiver.onReceive(context, intentWithAction("$PACKAGE_NAME.action.FOLLOW"))
        assertThat(storedInts[Constants.PREF_BTNSTATE_FORCE_START_STOP])
            .isEqualTo(Constants.BTNSTATE_NO_FORCE_START_STOP)
        assertThat(startServiceCalls).isEqualTo(2)

        receiver.onReceive(context, intentWithAction("$PACKAGE_NAME.action.STOP"))
        assertThat(storedInts[Constants.PREF_BTNSTATE_FORCE_START_STOP])
            .isEqualTo(Constants.BTNSTATE_FORCE_STOP)
        assertThat(startServiceCalls).isEqualTo(2)

        verify(exactly = 3) { runConditionController.evaluate() }
    }

    /**
     * Android background service start restriction: startServiceCompat catches IllegalStateException
     * and SecurityException and returns false without crashing AppConfigReceiver.
     *
     * Note: in plain JVM unit tests Build.VERSION.SDK_INT is 0, so only the startService() branch
     * executes; the API 26+/31+ startForegroundService() / ForegroundServiceStartNotAllowedException
     * path uses the same catch(IllegalStateException) block.
     */
    @Test
    fun startServiceCompat_whenServiceStartThrows_returnsFalseWithoutCrash() {
        val illegalStateContext = mockk<Context>(relaxed = true) {
            every { startService(any()) } throws IllegalStateException("background restricted")
        }
        val securityContext = mockk<Context>(relaxed = true) {
            every { startService(any()) } throws SecurityException("not allowed")
        }

        assertThat(BootReceiver.startServiceCompat(illegalStateContext)).isFalse()
        assertThat(BootReceiver.startServiceCompat(securityContext)).isFalse()

        // Ensure AppConfigReceiver.onReceive does not crash when using the real BootReceiver.startServiceCompat.
        storedBooleans[Constants.PREF_BROADCAST_SERVICE_CONTROL] = true
        every { illegalStateContext.packageName } returns PACKAGE_NAME
        receiver.serviceStarter = BootReceiver::startServiceCompat
        receiver.onReceive(illegalStateContext, intentWithAction("$PACKAGE_NAME.action.START"))
        verify(exactly = 1) { runConditionController.evaluate() }
    }

    companion object {
        private const val PACKAGE_NAME = "com.github.catfriend1.syncthingfork"
    }
}
