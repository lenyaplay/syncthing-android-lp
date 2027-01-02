package com.nutomic.syncthingandroid.service

import android.content.SharedPreferences
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.http.SyncthingTrustManager
import com.nutomic.syncthingandroid.http.retrofit.CustomRunConditionsApplier
import com.nutomic.syncthingandroid.http.retrofit.DeviceRepository
import com.nutomic.syncthingandroid.http.retrofit.FolderRepository
import com.nutomic.syncthingandroid.http.retrofit.ObjectSyncConditionChecker
import com.nutomic.syncthingandroid.http.retrofit.RawConfigMutator
import com.nutomic.syncthingandroid.http.retrofit.SyncStatusRepository
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder
import com.nutomic.syncthingandroid.http.retrofit.SyncthingConnectionState
import com.nutomic.syncthingandroid.http.retrofit.SyncthingStartupCoordinator
import com.nutomic.syncthingandroid.http.retrofit.SystemRepository
import com.nutomic.syncthingandroid.http.retrofit.VersioningCleanupManager
import com.nutomic.syncthingandroid.http.retrofit.data.dto.GuiConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.local.ConfigXmlDataSource
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import android.util.Log
import org.junit.After
import org.junit.Before
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.net.ssl.SSLContext

@OptIn(ExperimentalCoroutinesApi::class)
class SyncthingProcessControllerBugRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.i(any(), any()) } returns 0
        every { Log.d(any(), any()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0
        every { Log.v(any(), any()) } returns 0
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
    }

    private class FakeProcessHandle : SyncthingProcessController.ProcessHandle {
        var started = false
        var stopped = false
        var awaited = false

        override fun start(onUncaughtException: (Throwable) -> Unit) {
            started = true
        }

        override fun stopProcess() {
            stopped = true
        }

        override fun forceKillProcess() = Unit

        override fun awaitExit(timeoutMs: Long): Boolean {
            awaited = true
            return true
        }
    }

    private class FakeServiceHost : SyncthingProcessController.ServiceHost {
        override fun requestStopSelf() = Unit
        override fun reevaluateRunConditions() = Unit
        override fun getObjectSyncConditionChecker(): ObjectSyncConditionChecker? = null
    }

    /** Review bug #2: immediate service recreation before DestroyShutdown runs must still clean up the orphaned process and exit Stopping. */
    @Test
    fun destroyShutdown_afterImmediateReattach_cleansUpOrphanProcessAndExitsStopping() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val json = Json { ignoreUnknownKeys = true }
        val prefs = mockk<SharedPreferences>(relaxed = true) {
            every { getBoolean(any(), any()) } returns false
            every { getString(any(), any()) } returns ""
        }
        val holder = SyncthingClientHolder(json, scope)
        val guiDto = GuiConfigDto(
            address = "127.0.0.1:8384",
            apiKey = "test-key",
            useTLS = false,
        )
        val localConfig = mockk<LocalConfigDataSource>(relaxed = true) {
            every {
                // suspend mock handled below
                configReplaced
            } returns kotlinx.coroutines.flow.emptyFlow()
        }
        coEvery { localConfig.prepareStartupConfig(any()) } answers {
            firstArg<() -> Unit>().invoke()
            Result.success(guiDto)
        }
        val rawConfigMutator = mockk<RawConfigMutator>(relaxed = true)
        val applier = CustomRunConditionsApplier(
            clientHolder = holder,
            localConfig = localConfig,
            rawConfigMutator = rawConfigMutator,
            sharedPreferences = prefs,
            appScope = scope,
            ioDispatcher = dispatcher,
            observeConnectionState = false,
        )
        val startupCoordinator = mockk<SyncthingStartupCoordinator>(relaxed = true) {
            every { isStartupInProgress } returns true
        }
        val notificationHandler = mockk<NotificationHandler>(relaxed = true)
        val backupManager = ConfigBackupManager(
            preferences = prefs,
            localConfigDataSource = localConfig,
            versioningCleanupManager = mockk<VersioningCleanupManager>(relaxed = true),
            externalStorageDirProvider = { tempFolder.root },
            filesDir = tempFolder.root,
            cacheDir = tempFolder.root,
            indexDbFolder = File(tempFolder.root, "index-v2"),
            resetDatabaseRunner = {},
        )
        val processHandle = FakeProcessHandle()
        val tlsConfig = SyncthingProcessController.TlsConfig(
            sslContext = SSLContext.getInstance("TLS").apply { init(null, null, null) },
            trustManager = mockk<SyncthingTrustManager>(relaxed = true),
        )
        val controller = SyncthingProcessController(
            preferences = prefs,
            clientHolder = holder,
            localConfigDataSource = localConfig,
            customRunConditionsApplier = applier,
            startupCoordinator = startupCoordinator,
            notificationHandler = notificationHandler,
            configBackupManager = backupManager,
            appScope = scope,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            processFactory = { processHandle },
            resetDatabaseRunner = {},
            killStaleBinary = {},
            forceKillStaleBinaryLegacy = {},
            isPortListening = { false },
            tlsConfigFactory = { tlsConfig },
            gracefulShutdownTimeoutMs = 100L,
            forceKillTimeoutMs = 100L,
        )

        val oldHost = FakeServiceHost()
        val newHost = FakeServiceHost()
        controller.attach(oldHost)
        controller.onShouldRunDecisionChanged(true)
        advanceUntilIdle()
        assertThat(processHandle.started).isTrue()
        assertThat(holder.isStarting).isTrue()

        // Simulate Android destroying old service and immediately recreating a new one before
        // DestroyShutdown is processed on the actor.
        controller.detachAndShutdown(oldHost)
        assertThat(holder.connectionState.value).isEqualTo(SyncthingConnectionState.Transitioning.Stopping)
        controller.attach(newHost)
        advanceUntilIdle()

        assertThat(processHandle.stopped).isTrue()
        assertThat(processHandle.awaited).isTrue()
        assertThat(holder.connectionState.value).isEqualTo(SyncthingConnectionState.Offline.Disabled)
    }
}
