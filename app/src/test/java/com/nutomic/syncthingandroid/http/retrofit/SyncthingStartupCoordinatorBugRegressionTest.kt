package com.nutomic.syncthingandroid.http.retrofit

import android.util.Log
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.SystemStatusDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.SystemVersionDto
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingClusterApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingConfigApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingDbApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingSystemApi
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.IOException
import java.net.URL
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SyncthingStartupCoordinatorBugRegressionTest {

    private val mainDispatcher = StandardTestDispatcher()
    private val connectionState =
        MutableStateFlow<SyncthingConnectionState>(SyncthingConnectionState.Offline.Disabled)
    private lateinit var clientHolder: SyncthingClientHolder
    private lateinit var folderRepository: FolderRepository
    private lateinit var deviceRepository: DeviceRepository
    private lateinit var syncStatusRepository: SyncStatusRepository
    private lateinit var systemRepository: SystemRepository

    private val sampleFolders = listOf(FolderConfigDto(id = "f1", path = "/f1"))
    private val sampleDevices = listOf(DeviceConfigDto(deviceID = "DEV-1", name = "Dev 1"))
    private val localDevice = DeviceConfigDto(deviceID = "LOCAL-1", name = "Local")

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        mockkStatic(Log::class)
        every { Log.v(any(), any<String>()) } returns 0
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0

        clientHolder = mockk()
        every { clientHolder.connectionState } returns connectionState
        every { clientHolder.onlineOrNull } answers {
            connectionState.value as? SyncthingConnectionState.Online
        }

        folderRepository = mockk()
        deviceRepository = mockk()
        syncStatusRepository = mockk(relaxed = true)
        systemRepository = mockk(relaxed = true)
        coEvery { deviceRepository.reloadLocalDevice(any()) } returns Result.success(localDevice)
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
        Dispatchers.resetMain()
    }

    private fun onlineState() =
        SyncthingConnectionState.Online(
            configApi = mockk<SyncthingConfigApi>(relaxed = true),
            dbApi = mockk<SyncthingDbApi>(relaxed = true),
            systemApi = mockk<SyncthingSystemApi>(relaxed = true),
            clusterApi = mockk<SyncthingClusterApi>(relaxed = true),
        )

    /**
     * Verifies fix for legacy `RestApi.readConfigFromRestApi` startup hang: if
     * `/rest/system/status` fails transiently after `/rest/system/version` succeeds, startup
     * retries instead of stranding `SyncthingService` in `State.STARTING` forever, and closes the
     * probe handle once done.
     */
    @Test
    fun startStartup_retriesTransientStatusFailureAndClosesProbe() = runTest(mainDispatcher) {
        val probeApi = mockk<SyncthingSystemApi>()
        var statusAttempts = 0
        coEvery { probeApi.getVersion() } returns SystemVersionDto(version = "v2.2.0")
        coEvery { probeApi.getStatus() } coAnswers {
            statusAttempts++
            if (statusAttempts == 1) {
                throw IOException("transient status failure")
            }
            SystemStatusDto(myID = "LOCAL-1")
        }

        val probeHandle = mockk<SyncthingClientHolder.ProbeHandle>(relaxed = true)
        every { probeHandle.baseUrl } returns URL("http://127.0.0.1:8384")
        every { probeHandle.systemApi } returns probeApi
        every { clientHolder.createProbeHandle(any(), any(), any(), any()) } returns probeHandle

        val coordinator =
            SyncthingStartupCoordinator(
                folderRepository = folderRepository,
                deviceRepository = deviceRepository,
                syncStatusRepository = syncStatusRepository,
                systemRepository = systemRepository,
                clientHolder = clientHolder,
                appScope = backgroundScope,
                pollIntervalMs = 150L,
                retryDelayMs = 500L,
                maxSyncAttempts = 3,
            )

        var readyId: String? = null
        var readyVersion: String? = null
        coordinator.startStartup(URL("http://127.0.0.1:8384"), "api-key", null, null) { id, ver ->
            readyId = id
            readyVersion = ver
        }

        runCurrent()
        assertThat(readyId).isNull()
        assertThat(statusAttempts).isEqualTo(1)

        advanceTimeBy(500L)
        runCurrent()

        assertThat(readyId).isEqualTo("LOCAL-1")
        assertThat(readyVersion).isEqualTo("v2.2.0")
        verify(exactly = 1) { probeHandle.close() }
    }

    /** Verifies `cancel()` aborts startup probing and closes the disposable probe handle. */
    @Test
    fun startStartup_cancelClosesProbeHandle() = runTest(mainDispatcher) {
        val probeApi = mockk<SyncthingSystemApi>()
        val gate = CompletableDeferred<SystemVersionDto>()
        coEvery { probeApi.getVersion() } coAnswers { gate.await() }

        val probeHandle = mockk<SyncthingClientHolder.ProbeHandle>(relaxed = true)
        every { probeHandle.baseUrl } returns URL("http://127.0.0.1:8384")
        every { probeHandle.systemApi } returns probeApi
        every { clientHolder.createProbeHandle(any(), any(), any(), any()) } returns probeHandle

        val coordinator =
            SyncthingStartupCoordinator(
                folderRepository = folderRepository,
                deviceRepository = deviceRepository,
                syncStatusRepository = syncStatusRepository,
                systemRepository = systemRepository,
                clientHolder = clientHolder,
                appScope = backgroundScope,
            )

        var readyCalled = false
        coordinator.startStartup(URL("http://127.0.0.1:8384"), "api-key", null, null) { _, _ ->
            readyCalled = true
        }
        runCurrent()

        coordinator.cancel()
        runCurrent()

        assertThat(readyCalled).isFalse()
        verify(exactly = 1) { probeHandle.close() }
    }

    /** Verifies R1-Bug1: transient reload failure retries with force=true and updates caches. */
    @Test
    fun syncConfigOnOnline_retriesTransientFailureWithForceAndUpdatesCaches() =
        runTest(mainDispatcher) {
            connectionState.value = onlineState()
            var folderAttempts = 0
            val forceFlags = mutableListOf<Boolean>()
            coEvery { folderRepository.reloadFolders(any()) } coAnswers {
                forceFlags.add(firstArg())
                folderAttempts++
                if (folderAttempts == 1) {
                    Result.failure(IOException("transient error"))
                } else {
                    Result.success(sampleFolders)
                }
            }
            coEvery { deviceRepository.reloadDevices(any()) } returns Result.success(sampleDevices)

            val coordinator =
                SyncthingStartupCoordinator(
                    folderRepository = folderRepository,
                    deviceRepository = deviceRepository,
                    syncStatusRepository = syncStatusRepository,
                    systemRepository = systemRepository,
                    clientHolder = clientHolder,
                    appScope = backgroundScope,
                    retryDelayMs = 1_000L,
                    maxSyncAttempts = 3,
                )

            coordinator.syncConfigOnOnline("LOCAL-1", "v2.2.0", forceRefresh = false)

            runCurrent()
            assertThat(forceFlags).containsExactly(false)
            verify(exactly = 0) { syncStatusRepository.updateFromConfig(any(), any()) }

            advanceTimeBy(1_000L)
            runCurrent()

            assertThat(forceFlags).containsExactly(false, true).inOrder()
            verify(exactly = 1) {
                syncStatusRepository.updateFromConfig(sampleFolders, sampleDevices)
            }
            verify(exactly = 1) {
                syncStatusRepository.fetchInitialRemoteCompletions(sampleFolders, "LOCAL-1")
            }
        }

    /** Verifies R1-Bug1: stops retrying and skips cache updates after leaving Online. */
    @Test
    fun syncConfigOnOnline_stopsRetryingWhenLeavingOnline() = runTest(mainDispatcher) {
        connectionState.value = onlineState()
        coEvery { folderRepository.reloadFolders(any()) } returns
            Result.failure(IOException("offline soon"))
        coEvery { deviceRepository.reloadDevices(any()) } returns Result.success(sampleDevices)

        val coordinator =
            SyncthingStartupCoordinator(
                folderRepository = folderRepository,
                deviceRepository = deviceRepository,
                syncStatusRepository = syncStatusRepository,
                systemRepository = systemRepository,
                clientHolder = clientHolder,
                appScope = backgroundScope,
                retryDelayMs = 1_000L,
                maxSyncAttempts = 5,
            )

        coordinator.syncConfigOnOnline("LOCAL-1", "v2.2.0", forceRefresh = false)
        runCurrent()
        coVerify(exactly = 1) { folderRepository.reloadFolders(false) }

        connectionState.value = SyncthingConnectionState.Offline.Disabled
        advanceTimeBy(10_000L)
        runCurrent()

        coVerify(exactly = 1) { folderRepository.reloadFolders(any()) }
        verify(exactly = 0) { syncStatusRepository.updateFromConfig(any(), any()) }
    }

    /** Verifies R1-Bug1: newer sync(forceRefresh = true) cancels prior in-flight sync. */
    @Test
    fun syncConfigOnOnline_newerForceRefreshCancelsPriorInFlightSync() = runTest(mainDispatcher) {
        connectionState.value = onlineState()
        val firstGate = CompletableDeferred<Result<List<FolderConfigDto>>>()
        val secondFolders = listOf(FolderConfigDto(id = "f2", path = "/f2"))
        coEvery { folderRepository.reloadFolders(false) } coAnswers { firstGate.await() }
        coEvery { folderRepository.reloadFolders(true) } returns Result.success(secondFolders)
        coEvery { deviceRepository.reloadDevices(any()) } returns Result.success(sampleDevices)

        val coordinator =
            SyncthingStartupCoordinator(
                folderRepository = folderRepository,
                deviceRepository = deviceRepository,
                syncStatusRepository = syncStatusRepository,
                systemRepository = systemRepository,
                clientHolder = clientHolder,
                appScope = backgroundScope,
                retryDelayMs = 1_000L,
                maxSyncAttempts = 3,
            )

        val firstJob = coordinator.syncConfigOnOnline("LOCAL-1", "v2.2.0", forceRefresh = false)
        runCurrent()

        val secondJob = coordinator.syncConfigOnOnline("LOCAL-1", "v2.2.0", forceRefresh = true)
        runCurrent()

        assertThat(firstJob.isCancelled).isTrue()
        assertThat(secondJob.isCompleted).isTrue()

        firstGate.complete(Result.success(sampleFolders))
        runCurrent()

        verify(exactly = 1) { syncStatusRepository.updateFromConfig(secondFolders, sampleDevices) }
        verify(exactly = 0) { syncStatusRepository.updateFromConfig(sampleFolders, any()) }
    }

    /**
     * Verifies Round 1 Bug #3: blank/missing `version` or `myID` responses must not complete
     * startup prematurely; the coordinator retries until both are non-blank.
     */
    @Test
    fun startStartup_retriesBlankVersionAndBlankMyId() = runTest(mainDispatcher) {
        val probeApi = mockk<SyncthingSystemApi>()
        var versionCalls = 0
        var statusCalls = 0
        coEvery { probeApi.getVersion() } coAnswers {
            versionCalls++
            SystemVersionDto(version = if (versionCalls == 1) "   " else "v2.2.0")
        }
        coEvery { probeApi.getStatus() } coAnswers {
            statusCalls++
            SystemStatusDto(myID = if (statusCalls == 1) "" else "LOCAL-1")
        }

        val probeHandle = mockk<SyncthingClientHolder.ProbeHandle>(relaxed = true)
        every { probeHandle.baseUrl } returns URL("http://127.0.0.1:8384")
        every { probeHandle.systemApi } returns probeApi
        every { clientHolder.createProbeHandle(any(), any(), any(), any()) } returns probeHandle

        val coordinator =
            SyncthingStartupCoordinator(
                folderRepository = folderRepository,
                deviceRepository = deviceRepository,
                syncStatusRepository = syncStatusRepository,
                systemRepository = systemRepository,
                clientHolder = clientHolder,
                appScope = backgroundScope,
                pollIntervalMs = 150L,
                retryDelayMs = 500L,
                maxSyncAttempts = 3,
            )

        var readyId: String? = null
        var readyVersion: String? = null
        coordinator.startStartup(URL("http://127.0.0.1:8384"), "api-key", null, null) { id, ver ->
            readyId = id
            readyVersion = ver
        }

        runCurrent()
        assertThat(versionCalls).isEqualTo(1)
        assertThat(statusCalls).isEqualTo(0)
        assertThat(readyId).isNull()

        advanceTimeBy(150L)
        runCurrent()
        assertThat(versionCalls).isEqualTo(2)
        assertThat(statusCalls).isEqualTo(1)
        assertThat(readyId).isNull()

        advanceTimeBy(500L)
        runCurrent()
        assertThat(readyId).isEqualTo("LOCAL-1")
        assertThat(readyVersion).isEqualTo("v2.2.0")
    }

    /**
     * Verifies Round 1 Bug #4: if `connectionState` switches away from `online` while updating
     * caches on `Main.immediate`, `updateDebugFacilitiesIfNeeded` must not run on the stale client.
     */
    @Test
    fun syncConfigOnOnline_skipsUpdateDebugFacilitiesIfSessionSwitched() = runTest(mainDispatcher) {
        val sessionA = onlineState()
        connectionState.value = sessionA
        coEvery { folderRepository.reloadFolders(any()) } returns Result.success(sampleFolders)
        coEvery { deviceRepository.reloadDevices(any()) } returns Result.success(sampleDevices)
        every { syncStatusRepository.updateFromConfig(any(), any()) } answers {
            // Simulate session switch mid-callback.
            connectionState.value = onlineState()
        }

        val coordinator =
            SyncthingStartupCoordinator(
                folderRepository = folderRepository,
                deviceRepository = deviceRepository,
                syncStatusRepository = syncStatusRepository,
                systemRepository = systemRepository,
                clientHolder = clientHolder,
                appScope = backgroundScope,
                retryDelayMs = 1_000L,
                maxSyncAttempts = 3,
            )

        coordinator.syncConfigOnOnline("LOCAL-1", "v2.2.0", forceRefresh = false)
        runCurrent()

        coVerify(exactly = 0) { systemRepository.updateDebugFacilitiesIfNeeded(any(), any()) }
    }
}
