package com.nutomic.syncthingandroid.e2e

import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.nutomic.syncthingandroid.test_support.FileLogger
import com.nutomic.syncthingandroid.test_support.copyAssetDir
import com.nutomic.syncthingandroid.test_support.waitUntil
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ServiceRestartE2eTest {
    private lateinit var device: UiDevice
    val packageName = "com.github.catfriend1.syncthingfork.autotest"

    @Before
    fun setUp() {
        device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        device.executeShellCommand("am force-stop $packageName")

        device.executeShellCommand("appops set $packageName MANAGE_EXTERNAL_STORAGE allow")
        device.executeShellCommand("pm grant $packageName android.permission.POST_NOTIFICATIONS")
        device.executeShellCommand("dumpsys deviceidle whitelist +$packageName")

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val testContext = instrumentation.context

        // Copy to test app externalCacheDir
        val testCacheDir = testContext.externalCacheDir
            ?: throw IllegalStateException("External cache directory is unavailable")
        testContext.copyAssetDir("android-config", testCacheDir)

        copyDirToInternalFilesDebuggable(packageName, testCacheDir)

        FileLogger.logFileTree(testCacheDir)
        FileLogger.logFileTreeWithRunAs(packageName, "files")
    }

    fun copyDirToInternalFilesDebuggable(
        packageName: String,
        sourceDir: File
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val uiAutomation = instrumentation.uiAutomation
        val device = UiDevice.getInstance(instrumentation)

        device.executeShellCommand("run-as $packageName rm -rf files")
        device.executeShellCommand("run-as $packageName mkdir -p files")

        sourceDir.walkTopDown()
            .filter { it.isFile }
            .forEach { file ->
                val relPath = file.relativeTo(sourceDir).invariantSeparatorsPath
                val parentRel = File(relPath).parent
                if (parentRel != null) {
                    device.executeShellCommand("run-as $packageName mkdir -p files/$parentRel")
                }

                // Use dd of=files/$relPath and executeShellCommandRwe (to see stderr!)
                val pfds = uiAutomation.executeShellCommandRwe("run-as $packageName dd of=files/$relPath")
                ParcelFileDescriptor.AutoCloseOutputStream(pfds[1]).use { outStream ->
                    file.inputStream().use { inStream ->
                        inStream.copyTo(outStream)
                    }
                }
                val stdout = ParcelFileDescriptor.AutoCloseInputStream(pfds[0]).bufferedReader().use { it.readText() }
                val stderr = ParcelFileDescriptor.AutoCloseInputStream(pfds[2]).bufferedReader().use { it.readText() }
                Log.d(TAG, "dd $relPath -> stdout=[$stdout], stderr=[$stderr]")
            }
    }

    @Test
    fun stickyServiceRecoversNativeCoreAfterProcessDeath() {
        device.executeShellCommand("am start -W -n $packageName/com.nutomic.syncthingandroid.onboarding.OnboardingActivity")

        var oldAppPid = ""
        var oldGoPid = ""
        waitUntil(
            timeoutMs = 20_000,
            description = "Wait for app and Go processes to start"
        ) {
            oldAppPid = device.executeShellCommand("pidof -s $packageName").trim()
            oldGoPid = device.executeShellCommand("pgrep -f libsyncthingnative.so").trim()
            oldAppPid.isNotEmpty() && oldGoPid.isNotEmpty()
        }

        device.executeShellCommand("run-as $packageName kill -9 $oldAppPid $oldGoPid")
        waitUntil(
            timeoutMs = 5_000,
            pollMs = 100,
            description = "Wait for Go process to terminate"
        ) {
            device.executeShellCommand("pgrep -f libsyncthingnative.so").trim().isEmpty()
        }

        waitUntil(
            timeoutMs = 25_000,
            description = "Wait for service to restart and become ACTIVE"
        ) {
            val newAppPid = device.executeShellCommand("pidof -s $packageName").trim()
            val newGoPid = device.executeShellCommand("pgrep -f libsyncthingnative.so").trim()
            newAppPid.isNotEmpty() && newAppPid != oldAppPid
                    && newGoPid.isNotEmpty() && newGoPid != oldGoPid
                    && device.dumpService()["st.state"] == "ACTIVE"
        }

        // Verify that the Go binary is running, the sync port is listening, and the REST API is ready
        waitUntil(
            timeoutMs = 5_000,
            description = "Wait for Go binary to be running"
        ) {
            device.executeShellCommand("pgrep -f libsyncthingnative.so").trim().isNotEmpty()
        }
        // Autotest/debug builds listen on port 22011 from config instead of the default 22000/22001 release/debug
        waitUntil(
            timeoutMs = 5_000,
            description = "Wait for sync port 22001 to start listening"
        ) {
            device.executeShellCommand("cat /proc/net/tcp /proc/net/tcp6")
                .contains(":${22011.toString(16)} ", ignoreCase = true)
        }
        assertEquals("true", device.dumpService()["st.restApiReady"])
    }

    fun UiDevice.dumpService(): Map<String, String> {
        val serviceComponent = "$packageName/com.nutomic.syncthingandroid.service.SyncthingService"
        return executeShellCommand("dumpsys activity service $serviceComponent")
            .lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("st.") && it.contains("=") }
            .associate { it.substringBefore("=") to it.substringAfter("=") }
    }

    companion object {
        const val TAG = "ServiceRestartE2eTest"
    }
}