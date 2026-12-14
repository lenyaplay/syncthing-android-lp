package com.nutomic.syncthingandroid

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.activities.MainActivity
import com.nutomic.syncthingandroid.onboarding.OnboardingActivity
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A test that verifies the app launches in general.
 *
 * Found and fixed a bug: if all permissions are granted in advance and the app is launched,
 * config.xml is not created and the app crashes because the onboarding flow is not triggered.
 */
@RunWith(AndroidJUnit4::class)
class AppLaunchTest {
    private lateinit var device: UiDevice
    private lateinit var packageName: String

    @Before
    fun setUp() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        device = UiDevice.getInstance(instrumentation)
        packageName = instrumentation.targetContext.packageName
        device.executeShellCommand("appops set $packageName MANAGE_EXTERNAL_STORAGE allow")
        device.executeShellCommand("pm grant $packageName android.permission.POST_NOTIFICATIONS")
        device.executeShellCommand("dumpsys deviceidle whitelist +$packageName")
    }

    /**
     * Check redirect to [OnboardingActivity] after launch,
     * because [OnboardingActivity] create config.xml file.
     */
    @Test
    fun mainActivity_withPreGrantedPermissions_launchesAndStaysInForeground() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = instrumentation.addMonitor(
            OnboardingActivity::class.java.name,
            null,
            false
        )

        var onboardingActivity: android.app.Activity? = null
        try {
            val intent = Intent(instrumentation.targetContext, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            instrumentation.targetContext.startActivity(intent)
            onboardingActivity = instrumentation.waitForMonitorWithTimeout(monitor, 5_000)
            assertThat(onboardingActivity).isNotNull()
            assertThat(onboardingActivity!!.isFinishing).isFalse()
        } finally {
            onboardingActivity?.finish()
            instrumentation.removeMonitor(monitor)
        }
    }
}