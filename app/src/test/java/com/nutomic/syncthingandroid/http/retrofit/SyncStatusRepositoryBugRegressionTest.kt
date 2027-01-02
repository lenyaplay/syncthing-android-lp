package com.nutomic.syncthingandroid.http.retrofit

import android.util.Log
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderDeviceDto
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingClusterApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingConfigApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingDbApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingSystemApi
import com.nutomic.syncthingandroid.model.FolderStatus
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.concurrent.Executors

@OptIn(ExperimentalCoroutinesApi::class)
class SyncStatusRepositoryBugRegressionTest {

    private lateinit var connectionState: MutableStateFlow<SyncthingConnectionState>
    private lateinit var clientHolder: SyncthingClientHolder
    private lateinit var folderRepository: FolderRepository
    private lateinit var onlineState: SyncthingConnectionState.Online

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.v(any(), any<String>()) } returns 0
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0

        connectionState = MutableStateFlow(SyncthingConnectionState.Offline.Disabled)
        onlineState =
            SyncthingConnectionState.Online(
                configApi = mockk<SyncthingConfigApi>(relaxed = true),
                dbApi = mockk<SyncthingDbApi>(relaxed = true),
                systemApi = mockk<SyncthingSystemApi>(relaxed = true),
                clusterApi = mockk<SyncthingClusterApi>(relaxed = true),
            )
        clientHolder = mockk()
        every { clientHolder.connectionState } returns connectionState
        every { clientHolder.onlineOrNull } answers {
            connectionState.value as? SyncthingConnectionState.Online
        }
        folderRepository = mockk(relaxed = true)
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
    }

    /**
     * Guards legacy bug in `RemoteCompletion.removeFolder`: an erroneous `break;` stopped after
     * removing the deleted folder from only the first device in `mDeviceFolderMap`.
     */
    @Test
    fun updateFromConfig_removesDeletedFolderFromAllDevices() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val repo =
            SyncStatusRepository(
                clientHolder = clientHolder,
                folderRepository = folderRepository,
                appScope = TestScope(dispatcher).backgroundScope,
                enableVerboseLog = false,
                ioDispatcher = dispatcher,
                observeState = false,
            )
        connectionState.value = onlineState

        val devA = DeviceConfigDto(deviceID = "AAAAAAA-AAAAAAA", name = "A")
        val devB = DeviceConfigDto(deviceID = "BBBBBBB-BBBBBBB", name = "B")
        val folder =
            FolderConfigDto(
                id = "shared-folder",
                path = "/storage/shared",
                type = "sendreceive",
                devices = listOf(FolderDeviceDto(devA.deviceID), FolderDeviceDto(devB.deviceID)),
            )

        repo.updateFromConfig(listOf(folder), listOf(devA, devB))
        repo.setInitialRemoteCompletion(devA.deviceID, folder.id, needBytes = 500.0, completion = 50.0)
        repo.setInitialRemoteCompletion(devB.deviceID, folder.id, needBytes = 700.0, completion = 30.0)

        // Delete the folder from config; BOTH devices must drop its needBytes and completion.
        repo.updateFromConfig(emptyList(), listOf(devA, devB))

        assertThat(repo.getRemoteDeviceNeedBytes(devA.deviceID)).isEqualTo(0.0)
        assertThat(repo.getRemoteDeviceNeedBytes(devB.deviceID)).isEqualTo(0.0)
        assertThat(repo.getRemoteDeviceCompletion(devA.deviceID)).isEqualTo(100)
        assertThat(repo.getRemoteDeviceCompletion(devB.deviceID)).isEqualTo(100)
    }

    /**
     * Guards session isolation: transitioning `Online -> Offline` must clear cached completion
     * and online device counts so stale data from a previous binary run never leaks.
     */
    @Test
    fun leavingOnline_clearsRuntimeStateAndResetsSyncSummary() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val repo =
            SyncStatusRepository(
                clientHolder = clientHolder,
                folderRepository = folderRepository,
                appScope = scope.backgroundScope,
                enableVerboseLog = false,
                ioDispatcher = dispatcher,
                observeState = true,
            )

        connectionState.value = onlineState
        scope.runCurrent()

        val devA = DeviceConfigDto(deviceID = "AAAAAAA-AAAAAAA", name = "A")
        val folder = FolderConfigDto(id = "f1", path = "/storage/f1", type = "sendreceive")
        repo.updateFromConfig(listOf(folder), listOf(devA))
        repo.updateRemoteDeviceConnected(devA.deviceID, true)
        repo.setLocalFolderStatus(folder.id, FolderStatus().apply { state = "idle" })
        assertThat(repo.syncSummary.value).isEqualTo(SyncSummary(onlineDeviceCount = 1, totalSyncCompletion = 100))

        connectionState.value = SyncthingConnectionState.Offline.Disabled
        scope.runCurrent()

        assertThat(repo.syncSummary.value).isEqualTo(SyncSummary(onlineDeviceCount = 0, totalSyncCompletion = -1))
        assertThat(repo.getOnlineDeviceCount()).isEqualTo(0)
        assertThat(repo.getRemoteDeviceStatus(devA.deviceID).connected).isFalse()
    }

    /**
     * Guards moving `ItemFinished` file existence check off the main thread onto `ioDispatcher`
     * and overriding paused folder completion to 100%.
     */
    @Test
    fun setLocalFolderLastItemFinished_checksFileExistsOffCallerThread_andPausedFolderOverridesCompletion() = runTest {
        val callerThread = Thread.currentThread()
        val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-io-thread") }
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        try {
            val testDispatcher = StandardTestDispatcher(testScheduler)
            var checkedPath: String? = null
            var checkedThread: Thread? = null
            val repo =
                SyncStatusRepository(
                    clientHolder = clientHolder,
                    folderRepository = folderRepository,
                    appScope = TestScope(testDispatcher).backgroundScope,
                    enableVerboseLog = false,
                    ioDispatcher = ioDispatcher,
                    fileExists = { path ->
                        checkedPath = path
                        checkedThread = Thread.currentThread()
                        false
                    },
                    observeState = false,
                )
            connectionState.value = onlineState

            val pausedFolder =
                FolderConfigDto(id = "f-paused", path = "/storage/f1", type = "sendreceive", paused = true)
            every { folderRepository.getCachedFolderById("f-paused") } returns pausedFolder

            repo.setLocalFolderLastItemFinished("f-paused", "update", "gone.txt", "2027-01-01T00:00:00Z")
            assertThat(checkedPath).isEqualTo("/storage/f1/gone.txt")
            assertThat(checkedThread).isNotNull()
            assertThat(checkedThread).isNotSameInstanceAs(callerThread)
            assertThat(repo.getFolderStatus("f-paused").value.lastItemFinishedAction).isEqualTo("delete")

            val outcome = repo.recordRemoteCompletion("DEV-1", "f-paused", needBytes = 999.0, completion = 12.0)
            assertThat(outcome).isNotNull()
            assertThat(repo.getRemoteDeviceCompletion("DEV-1")).isEqualTo(100)
            assertThat(repo.getRemoteDeviceNeedBytes("DEV-1")).isEqualTo(0.0)
        } finally {
            ioExecutor.shutdownNow()
        }
    }

    /**
     * Guards Review Bug #1: when `connectionState` transitions `Online(A) -> Online(B)` and
     * `Online(B)` writes arrive BEFORE `SyncStatusRepository`'s `init` collector runs, stale
     * `Online(A)` state must be cleared and the delayed collector must NOT wipe `Online(B)`'s
     * fresh state.
     */
    @Test
    fun sessionSwitch_writerBeforeCollector_preservesOnlineBStateAndClearsOnlineA() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val onlineA = onlineState
        val onlineB =
            SyncthingConnectionState.Online(
                configApi = mockk<SyncthingConfigApi>(relaxed = true),
                dbApi = mockk<SyncthingDbApi>(relaxed = true),
                systemApi = mockk<SyncthingSystemApi>(relaxed = true),
                clusterApi = mockk<SyncthingClusterApi>(relaxed = true),
            )
        val repo =
            SyncStatusRepository(
                clientHolder = clientHolder,
                folderRepository = folderRepository,
                appScope = scope.backgroundScope,
                enableVerboseLog = false,
                ioDispatcher = dispatcher,
                observeState = true,
            )

        connectionState.value = onlineA
        scope.runCurrent()

        val devA = DeviceConfigDto(deviceID = "AAAAAAA-AAAAAAA", name = "A")
        val devB = DeviceConfigDto(deviceID = "BBBBBBB-BBBBBBB", name = "B")
        val folder = FolderConfigDto(id = "f1", path = "/storage/f1", type = "sendreceive")
        repo.updateFromConfig(listOf(folder), listOf(devA))
        repo.updateRemoteDeviceConnected(devA.deviceID, true)
        assertThat(repo.getOnlineDeviceCount()).isEqualTo(1)

        // Switch to Online(B) and DO NOT run the init collector yet.
        connectionState.value = onlineB

        // Online(B) writes arrive before the collector executes.
        repo.updateFromConfig(listOf(folder), listOf(devB))
        repo.updateRemoteDeviceConnected(devB.deviceID, true)

        // Now let the delayed init collector run for Online(B).
        scope.runCurrent()

        // Online(A) must be gone, and Online(B)'s fresh state must NOT be wiped.
        assertThat(repo.getRemoteDeviceStatus(devA.deviceID).connected).isFalse()
        assertThat(repo.getRemoteDeviceStatus(devB.deviceID).connected).isTrue()
        assertThat(repo.syncSummary.value.onlineDeviceCount).isEqualTo(1)
    }

    /**
     * Guards offline-mutation bleed: late writes arriving after `Online(A) -> Offline` must be
     * dropped so they cannot leak into a subsequent `Online(B)` session.
     */
    @Test
    fun offlineMutation_isDroppedAndDoesNotLeakIntoNextOnlineSession() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val onlineA = onlineState
        val onlineB =
            SyncthingConnectionState.Online(
                configApi = mockk<SyncthingConfigApi>(relaxed = true),
                dbApi = mockk<SyncthingDbApi>(relaxed = true),
                systemApi = mockk<SyncthingSystemApi>(relaxed = true),
                clusterApi = mockk<SyncthingClusterApi>(relaxed = true),
            )
        val repo =
            SyncStatusRepository(
                clientHolder = clientHolder,
                folderRepository = folderRepository,
                appScope = scope.backgroundScope,
                enableVerboseLog = false,
                ioDispatcher = dispatcher,
                observeState = true,
            )

        connectionState.value = onlineA
        scope.runCurrent()

        val staleDev = DeviceConfigDto(deviceID = "STALE00-STALE00", name = "Stale")
        val folder = FolderConfigDto(id = "f-stale", path = "/storage/f-stale", type = "sendreceive")

        // Leave Online and receive late writes while Offline.
        connectionState.value = SyncthingConnectionState.Offline.Disabled
        repo.updateFromConfig(listOf(folder), listOf(staleDev))
        repo.updateRemoteDeviceConnected(staleDev.deviceID, true)
        repo.setLocalFolderStatus(folder.id, FolderStatus().apply { state = "scanning" })
        repo.setInitialRemoteCompletion(staleDev.deviceID, folder.id, needBytes = 42.0, completion = 50.0)
        scope.runCurrent()

        assertThat(repo.getOnlineDeviceCount()).isEqualTo(0)
        assertThat(repo.getRemoteDeviceStatus(staleDev.deviceID).connected).isFalse()
        assertThat(repo.getRemoteDeviceNeedBytes(staleDev.deviceID)).isEqualTo(0.0)

        // Transition to Online(B) — none of the dropped Offline mutations may appear.
        connectionState.value = onlineB
        scope.runCurrent()

        assertThat(repo.getOnlineDeviceCount()).isEqualTo(0)
        assertThat(repo.getRemoteDeviceStatus(staleDev.deviceID).connected).isFalse()
        assertThat(repo.getFolderStatus(folder.id).key.stateChanged).isEmpty()
    }

    /**
     * Guards Review Round 2 Bug #1: an older summary captured before releasing `stateLock` must
     * never overwrite a newer `SyncSummary` that has already been published.
     */
    @Test
    fun publishSummary_ignoresOutOfOrderStaleSequenceNumber() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val repo =
            SyncStatusRepository(
                clientHolder = clientHolder,
                folderRepository = folderRepository,
                appScope = TestScope(dispatcher).backgroundScope,
                enableVerboseLog = false,
                ioDispatcher = dispatcher,
                observeState = false,
            )

        val older = SyncStatusRepository.StampedSummary(seq = 1L, summary = SyncSummary(0, -1))
        val newer = SyncStatusRepository.StampedSummary(seq = 2L, summary = SyncSummary(2, 85))

        repo.publishSummary(newer)
        repo.publishSummary(older)

        assertThat(repo.syncSummary.value).isEqualTo(SyncSummary(2, 85))
    }
}
