package com.nutomic.syncthingandroid

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.NoMatchingViewException
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.UiDevice
import com.nutomic.syncthingandroid.activities.MainActivity
import com.nutomic.syncthingandroid.onboarding.OnboardingActivity
import com.nutomic.syncthingandroid.service.SyncthingService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
/**
 * Syncs folders from the host to the Android app's private internal storage.
 *
 * Verifies that:
 * - The service running the Syncthing process starts on Android.
 * - The Android Syncthing loads the preconfigured `config.xml`.
 * - After adding a folder via the REST API, the folder appears on screen, confirming that
 *   `MainActivity` picks up configuration changes.
 */
class HostToAndroidSyncTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val testContext = instrumentation.context
    private val appContext = instrumentation.targetContext
    private lateinit var hostApi: SyncthingTestApi
    private val androidApi = SyncthingTestApi("https://127.0.0.1:18385", "test-android-api-key")

    @Before
    fun setUp() {
        hostApi = resolveHostApi()

        // Grant storage permission before starting the service; otherwise, it will stop itself due to missing permissions
        val device = UiDevice.getInstance(instrumentation)
        val packageName = instrumentation.targetContext.packageName
        device.executeShellCommand("appops set $packageName MANAGE_EXTERNAL_STORAGE allow")

        // Copy the Android test config from androidTest/assets/android-config to the app's filesDir
        copyAssetDir("android-config", appContext.filesDir)

        // MainActivity automatically starts SyncthingService
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val intent = Intent(instrumentation.targetContext, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        instrumentation.targetContext.startActivity(intent)

        // Wait until the service is running and listening on the expected port
        waitUntil(timeoutMs = 20_000, description = "Android Syncthing health") {
            androidApi.isHealthy()
        }
    }

    @Test
    fun syncsPrebuiltFolderFromHostToAndroid() {
        val folderId = "test-sample-folder"
        val hostDeviceId = hostApi.getDeviceId()
        val androidDeviceId = androidApi.getDeviceId()

        // Register the fixture folder on Host Syncthing (copied by Gradle before tests start)
        val hostConfigDir = hostApi.getConfigDir()
        val hostFolderPath = "$hostConfigDir/fixtures"
        hostApi.addFolder(
            folderId = folderId,
            path = hostFolderPath,
            sharedWithDeviceIds = listOf(hostDeviceId, androidDeviceId)
        )

        // Create the target folder on Android and register it in Android Syncthing
        val androidSyncDir = File(appContext.filesDir, "synced/$folderId").apply {
            deleteRecursively()
            mkdirs()
        }
        androidApi.addFolder(
            folderId = folderId,
            path = androidSyncDir.absolutePath,
            sharedWithDeviceIds = listOf(androidDeviceId, hostDeviceId)
        )

        // Wait until the host finishes scanning the fixture files
        var expectedGlobalFiles = 0
        waitUntil(timeoutMs = 15_000, description = "Host initial scan") {
            val status = hostApi.getFolderStatus(folderId)
            expectedGlobalFiles = status.optInt("globalFiles", 0)
            status.optString("state") == "idle" && expectedGlobalFiles > 0
        }

        // Wait until Android finishes downloading all files
        waitUntil(timeoutMs = 30_000, description = "Android folder sync") {
            val status = androidApi.getFolderStatus(folderId)
            status.optString("state") == "idle" &&
                    status.optInt("needFiles", -1) == 0 &&
                    status.optLong("needBytes", -1L) == 0L &&
                    status.optInt("inSyncFiles", 0) == expectedGlobalFiles
        }

        // Verify synced files on Android
        // TODO: Verify all fixture files
        val emptyFile = File(androidSyncDir, "empty.txt")
        assertTrue("Expected empty.txt to exist", emptyFile.isFile)
        assertEquals("", emptyFile.readText().trim())

        // Verify that MainActivity displays the synced folder
        var currentActivity: Activity? = null
        instrumentation.runOnMainSync {
            currentActivity = ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED)
                .firstOrNull()
        }
        assertTrue(
            "Expected MainActivity to be resumed, but was ${currentActivity?.javaClass?.name}",
            currentActivity is MainActivity
        )

        waitUntil(timeoutMs = 10_000, description = "Folder '$folderId' to appear in UI") {
            try {
                onView(withText(folderId)).check(matches(isDisplayed()))
                true
            } catch (_: NoMatchingViewException) {
                false
            } catch (_: AssertionError) {
                false
            }
        }
    }

    private fun resolveHostApi(): SyncthingTestApi {
        val candidates = listOf("https://127.0.0.1:18384", "https://10.0.2.2:18384")
        for (url in candidates) {
            val api = SyncthingTestApi(url, "test-host-api-key")
            if (api.isHealthy()) return api
        }
        error("Host Syncthing is not reachable on $candidates. Did startHostSyncthing run?")
    }

    private fun copyAssetDir(assetPath: String, targetDir: File) {
        targetDir.mkdirs()
        val entries = testContext.assets.list(assetPath).orEmpty()
        for (name in entries) {
            testContext.assets.open("$assetPath/$name").use { input ->
                File(targetDir, name).outputStream().use { output ->
                    input.copyTo(output)
                }
            }
        }
    }

    private fun waitUntil(
        timeoutMs: Long,
        pollMs: Long = 300,
        description: String,
        condition: () -> Boolean
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(pollMs)
        }
        error("Timed out after ${timeoutMs}ms waiting for: $description")
    }
}