package com.nutomic.syncthingandroid.http.retrofit

import android.content.SharedPreferences
import android.util.Log
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DbCompletionDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConnectionDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceStatDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderDeviceDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderStatusDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.SystemConnectionsDto
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingClusterApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingConfigApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingDbApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingSystemApi
import com.nutomic.syncthingandroid.model.FolderStatus
import com.nutomic.syncthingandroid.service.Constants
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SyncStatusRepositoryFetchBugRegressionTest {

    private val mainDispatcher = StandardTestDispatcher()
    private val connectionState =
        MutableStateFlow<SyncthingConnectionState>(SyncthingConnectionState.Offline.Disabled)
    private lateinit var clientHolder: SyncthingClientHolder
    private lateinit var folderRepository: FolderRepository
    private lateinit var preferences: SharedPreferences
    private lateinit var editor: SharedPreferences.Editor

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        mockkStatic(Log::class)
        every { Log.v(any(), any<String>()) } returns 0
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0

        clientHolder = mockk()
        every { clientHolder.connectionState } returns connectionState
        every { clientHolder.onlineOrNull } answers {
            connectionState.value as? SyncthingConnectionState.Online
        }

        folderRepository = mockk(relaxed = true)
        editor = mockk(relaxed = true)
        every { editor.putString(any(), any()) } returns editor
        preferences = mockk(relaxed = true)
        every { preferences.edit() } returns editor
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
        Dispatchers.resetMain()
    }

    private fun newOnlineState(
        dbApi: SyncthingDbApi = mockk(relaxed = true),
        configApi: SyncthingConfigApi = mockk(relaxed = true),
        systemApi: SyncthingSystemApi = mockk(relaxed = true),
    ) =
        SyncthingConnectionState.Online(
            configApi = configApi,
            dbApi = dbApi,
            systemApi = systemApi,
            clusterApi = mockk<SyncthingClusterApi>(relaxed = true),
        )

    /**
     * Ported from `RestApiShutdownCallbackBugRegressionTest`: a late `getFolderStatusOrFetch`
     * response from `Online(A)` must not overwrite cache state after switching to `Online(B)`.
     */
    @Test
    fun getFolderStatusOrFetch_lateResponseAfterSessionSwitch_doesNotPolluteNewSession() =
        runTest(mainDispatcher) {
            val statusGate = CompletableDeferred<FolderStatusDto>()
            val dbApiA = mockk<SyncthingDbApi>()
            val configApiA = mockk<SyncthingConfigApi>()
            coEvery { dbApiA.getFolderStatus("f1") } coAnswers { statusGate.await() }
            coEvery { configApiA.getFolder("f1") } returns
                FolderConfigDto(id = "f1", path = "/storage/f1", paused = false)

            connectionState.value = newOnlineState(dbApi = dbApiA, configApi = configApiA)

            val repo =
                SyncStatusRepository(
                    clientHolder = clientHolder,
                    folderRepository = folderRepository,
                    appScope = backgroundScope,
                    enableVerboseLog = false,
                    observeState = false,
                    preferences = preferences,
                )

            repo.getFolderStatusOrFetch("f1")
            runCurrent()

            // Switch to Online(B) before Online(A) responds.
            connectionState.value = newOnlineState()

            statusGate.complete(
                FolderStatusDto(state = "idle", stateChanged = "2027-01-01T00:00:00Z"),
            )
            runCurrent()

            assertThat(repo.getFolderStatus("f1").key.stateChanged).isEmpty()
        }

    /**
     * Verifies deduplication of legacy `FoldersAdapter` cache-miss storm: repeated calls for the
     * same placeholder folder while a fetch is in flight issue only one pair of REST requests.
     */
    @Test
    fun getFolderStatusOrFetch_concurrentCacheMisses_deduplicatedToSingleRequest() =
        runTest(mainDispatcher) {
            val statusGate = CompletableDeferred<FolderStatusDto>()
            val dbApi = mockk<SyncthingDbApi>()
            val configApi = mockk<SyncthingConfigApi>()
            coEvery { dbApi.getFolderStatus("f1") } coAnswers { statusGate.await() }
            coEvery { configApi.getFolder("f1") } returns
                FolderConfigDto(id = "f1", path = "/storage/f1", paused = false)

            connectionState.value = newOnlineState(dbApi = dbApi, configApi = configApi)

            val repo =
                SyncStatusRepository(
                    clientHolder = clientHolder,
                    folderRepository = folderRepository,
                    appScope = backgroundScope,
                    enableVerboseLog = false,
                    observeState = false,
                    preferences = preferences,
                )

            repeat(5) { repo.getFolderStatusOrFetch("f1") }
            runCurrent()

            coVerify(exactly = 1) { dbApi.getFolderStatus("f1") }
            coVerify(exactly = 1) { configApi.getFolder("f1") }

            statusGate.complete(
                FolderStatusDto(state = "idle", stateChanged = "2027-01-01T00:00:00Z"),
            )
            runCurrent()

            assertThat(repo.getFolderStatus("f1").key.state).isEqualTo("idle")
        }

    /**
     * Verifies deduplication of legacy `DevicesAdapter` cache-miss storm and batched
     * `SharedPreferences` writes for `/rest/stats/device`.
     */
    @Test
    fun refreshRemoteDeviceStatusAsync_deduplicatesAndBatchesStatsPrefsWrite() =
        runTest(mainDispatcher) {
            val connGate = CompletableDeferred<SystemConnectionsDto>()
            val systemApi = mockk<SyncthingSystemApi>()
            coEvery { systemApi.getConnections() } coAnswers { connGate.await() }
            coEvery { systemApi.getDeviceStats() } returns
                mapOf(
                    "DEV-1" to DeviceStatDto(lastSeen = "2027-01-01T00:00:00Z"),
                    "DEV-2" to DeviceStatDto(lastSeen = "2027-01-01T01:00:00Z"),
                )

            connectionState.value = newOnlineState(systemApi = systemApi)

            val repo =
                SyncStatusRepository(
                    clientHolder = clientHolder,
                    folderRepository = folderRepository,
                    appScope = backgroundScope,
                    enableVerboseLog = false,
                    observeState = false,
                    preferences = preferences,
                )

            repeat(5) { repo.getRemoteDeviceStatusOrFetch("DEV-1") }
            runCurrent()

            coVerify(exactly = 1) { systemApi.getConnections() }
            coVerify(exactly = 1) { systemApi.getDeviceStats() }
            verify(exactly = 1) { preferences.edit() }
            verify(exactly = 1) { editor.apply() }

            connGate.complete(SystemConnectionsDto())
            runCurrent()
        }

    /**
     * Verifies legacy `RestApi.calculateConnectionStats` fixes:
     * - First sample stores baseline bytes with 0 bps (no epoch-duration delta or crash).
     * - Second sample within `REST_UPDATE_INTERVAL` does not throw or divide by zero.
     * - Third sample after `REST_UPDATE_INTERVAL` computes accurate transfer rates.
     */
    @Test
    fun refreshRemoteDeviceStatusAsync_transferRateHandlesFirstAndRapidSamplesSafely() =
        runTest(mainDispatcher) {
            var nowMs = 10_000L
            val samples =
                ArrayDeque(
                    listOf(
                        SystemConnectionsDto(
                            connections =
                                mapOf(
                                    "DEV-1" to
                                        DeviceConnectionDto(
                                            at = "2027-01-01T00:00:00Z",
                                            connected = false,
                                            inBytesTotal = 1_000L,
                                            outBytesTotal = 2_000L,
                                        ),
                                ),
                            total =
                                DeviceConnectionDto(
                                    at = "2027-01-01T00:00:00Z",
                                    inBytesTotal = 1_000L,
                                    outBytesTotal = 2_000L,
                                ),
                        ),
                        SystemConnectionsDto(
                            connections =
                                mapOf(
                                    "DEV-1" to
                                        DeviceConnectionDto(
                                            at = "2027-01-01T00:00:00Z",
                                            connected = true,
                                            inBytesTotal = 1_500L,
                                            outBytesTotal = 2_500L,
                                        ),
                                ),
                            total =
                                DeviceConnectionDto(
                                    at = "2027-01-01T00:00:00Z",
                                    inBytesTotal = 1_500L,
                                    outBytesTotal = 2_500L,
                                ),
                        ),
                        SystemConnectionsDto(
                            connections =
                                mapOf(
                                    "DEV-1" to
                                        DeviceConnectionDto(
                                            at = "2027-01-01T00:00:04Z",
                                            connected = true,
                                            inBytesTotal = 5_000L,
                                            outBytesTotal = 6_000L,
                                        ),
                                ),
                            total =
                                DeviceConnectionDto(
                                    at = "2027-01-01T00:00:04Z",
                                    inBytesTotal = 5_000L,
                                    outBytesTotal = 6_000L,
                                ),
                        ),
                        SystemConnectionsDto(
                            connections =
                                mapOf(
                                    "DEV-1" to
                                        DeviceConnectionDto(
                                            at = "2027-01-01T00:00:05Z",
                                            connected = true,
                                            inBytesTotal = 6_000L,
                                            outBytesTotal = 7_000L,
                                        ),
                                ),
                            total =
                                DeviceConnectionDto(
                                    at = "2027-01-01T00:00:05Z",
                                    inBytesTotal = 6_000L,
                                    outBytesTotal = 7_000L,
                                ),
                        ),
                    ),
                )

            val systemApi = mockk<SyncthingSystemApi>()
            coEvery { systemApi.getConnections() } answers { samples.removeFirst() }
            coEvery { systemApi.getDeviceStats() } returns emptyMap()

            connectionState.value = newOnlineState(systemApi = systemApi)

            val repo =
                SyncStatusRepository(
                    clientHolder = clientHolder,
                    folderRepository = folderRepository,
                    appScope = backgroundScope,
                    enableVerboseLog = false,
                    observeState = false,
                    preferences = preferences,
                    clockMs = { nowMs },
                )

            // Sample 1: baseline only, disconnected, 0 bps.
            repo.refreshRemoteDeviceStatusAsync()
            runCurrent()
            assertThat(repo.getRemoteDeviceStatus("DEV-1").connected).isFalse()
            assertThat(repo.getRemoteDeviceStatus("DEV-1").inBits).isEqualTo(0L)
            assertThat(repo.getTotalConnectionStatistic().inBytesTotal).isEqualTo(1_000L)

            // Sample 2: 500ms later (< REST_UPDATE_INTERVAL) -> preserves fresh connected=true
            // and keeps prior 0 bps without crashing or dividing by zero (Round 1 Bug #1).
            nowMs += 500L
            repo.refreshRemoteDeviceStatusAsync()
            runCurrent()
            assertThat(repo.getRemoteDeviceStatus("DEV-1").connected).isTrue()
            assertThat(repo.getRemoteDeviceStatus("DEV-1").inBits).isEqualTo(0L)

            // Sample 3: after REST_UPDATE_INTERVAL (4000ms total elapsed) -> computes transfer rate.
            nowMs = 10_000L + maxOf(4_000L, Constants.REST_UPDATE_INTERVAL)
            val expectedSeconds = (nowMs - 10_000L) / 1000L
            repo.refreshRemoteDeviceStatusAsync()
            runCurrent()
            assertThat(repo.getRemoteDeviceStatus("DEV-1").inBits)
                .isEqualTo(8L * (5_000L - 1_000L) / expectedSeconds)
            assertThat(repo.getTotalConnectionStatistic().outBits)
                .isEqualTo(8L * (6_000L - 2_000L) / expectedSeconds)

            // Sample 4: backward clock jump (msElapsed < 0) resets baseline instead of freezing.
            nowMs = 1_000L
            repo.refreshRemoteDeviceStatusAsync()
            runCurrent()
            assertThat(repo.getRemoteDeviceStatus("DEV-1").inBits).isEqualTo(0L)
            assertThat(repo.getTotalConnectionStatistic().inBytesTotal).isEqualTo(6_000L)
        }

    /**
     * Guards Decision 2: a stale in-flight `getFolderStatusOrFetch` response must not overwrite a
     * newer live `FolderSummary` event that arrived while the GET was suspended.
     */
    @Test
    fun getFolderStatusOrFetch_liveFolderSummaryArrivingMidFetch_isNotOverwrittenByStaleGet() =
        runTest(mainDispatcher) {
            val statusGate = CompletableDeferred<FolderStatusDto>()
            val dbApi = mockk<SyncthingDbApi>()
            val configApi = mockk<SyncthingConfigApi>()
            coEvery { dbApi.getFolderStatus("f1") } coAnswers { statusGate.await() }
            coEvery { configApi.getFolder("f1") } returns
                FolderConfigDto(id = "f1", path = "/storage/f1", paused = false)

            connectionState.value = newOnlineState(dbApi = dbApi, configApi = configApi)

            val repo =
                SyncStatusRepository(
                    clientHolder = clientHolder,
                    folderRepository = folderRepository,
                    appScope = backgroundScope,
                    enableVerboseLog = false,
                    observeState = false,
                    preferences = preferences,
                )

            repo.getFolderStatusOrFetch("f1")
            runCurrent()

            repo.setLocalFolderStatus(
                "f1",
                FolderStatus().apply {
                    state = "idle"
                    sequence = 11L
                    stateChanged = "2027-01-01T00:00:11Z"
                },
            )

            statusGate.complete(
                FolderStatusDto(
                    state = "scanning",
                    sequence = 10L,
                    stateChanged = "2027-01-01T00:00:10Z",
                ),
            )
            runCurrent()

            val cached = repo.getFolderStatus("f1").key
            assertThat(cached.state).isEqualTo("idle")
            assertThat(cached.sequence).isEqualTo(11L)
        }

    /**
     * Guards Decision 2: a stale in-flight `getFolderStatusOrFetch` response must not overwrite a
     * live `FolderPaused` event that arrived while the GET was suspended.
     */
    @Test
    fun getFolderStatusOrFetch_liveFolderPausedArrivingMidFetch_isNotOverwrittenByStaleGet() =
        runTest(mainDispatcher) {
            val statusGate = CompletableDeferred<FolderStatusDto>()
            val dbApi = mockk<SyncthingDbApi>()
            val configApi = mockk<SyncthingConfigApi>()
            coEvery { dbApi.getFolderStatus("f1") } coAnswers { statusGate.await() }
            coEvery { configApi.getFolder("f1") } returns
                FolderConfigDto(id = "f1", path = "/storage/f1", paused = false)

            connectionState.value = newOnlineState(dbApi = dbApi, configApi = configApi)

            val repo =
                SyncStatusRepository(
                    clientHolder = clientHolder,
                    folderRepository = folderRepository,
                    appScope = backgroundScope,
                    enableVerboseLog = false,
                    observeState = false,
                    preferences = preferences,
                )

            repo.getFolderStatusOrFetch("f1")
            runCurrent()

            repo.updateLocalFolderPause("f1", true)

            statusGate.complete(
                FolderStatusDto(
                    state = "idle",
                    sequence = 10L,
                    stateChanged = "2027-01-01T00:00:10Z",
                ),
            )
            runCurrent()

            assertThat(repo.getFolderStatus("f1").value.paused).isTrue()
        }

    /**
     * Guards Decision 2: a stale in-flight `fetchInitialRemoteCompletions` GET must not overwrite
     * a live `FolderCompletion` event that arrived for the same `(deviceId, folderId)` mid-fetch.
     */
    @Test
    fun fetchInitialRemoteCompletions_liveFolderCompletionArrivingMidFetch_isNotOverwritten() =
        runTest(mainDispatcher) {
            val completionGate = CompletableDeferred<DbCompletionDto>()
            val dbApi = mockk<SyncthingDbApi>()
            coEvery { dbApi.getCompletion("DEV-1", "f1") } coAnswers { completionGate.await() }

            val folder =
                FolderConfigDto(
                    id = "f1",
                    path = "/storage/f1",
                    paused = false,
                    devices = listOf(FolderDeviceDto(deviceID = "DEV-1")),
                )
            every { folderRepository.getCachedFolderById("f1") } returns folder

            connectionState.value = newOnlineState(dbApi = dbApi)

            val repo =
                SyncStatusRepository(
                    clientHolder = clientHolder,
                    folderRepository = folderRepository,
                    appScope = backgroundScope,
                    enableVerboseLog = false,
                    observeState = false,
                    preferences = preferences,
                )

            repo.fetchInitialRemoteCompletions(listOf(folder), localDeviceId = "LOCAL-1")
            runCurrent()

            repo.recordRemoteCompletion(
                deviceId = "DEV-1",
                folderId = "f1",
                needBytes = 0.0,
                completion = 100.0,
            )

            completionGate.complete(
                DbCompletionDto(completion = 25.0, needBytes = 1_000.0, remoteState = "valid"),
            )
            runCurrent()

            assertThat(repo.getRemoteDeviceCompletion("DEV-1")).isEqualTo(100)
            assertThat(repo.getRemoteDeviceNeedBytes("DEV-1")).isEqualTo(0.0)
        }

    /**
     * Guards Round 3 Finding #1: if `updateFromConfig()` removes a folder while
     * `getFolderStatusOrFetch` is in flight, the stale response must not resurrect it.
     */
    @Test
    fun getFolderStatusOrFetch_folderRemovedByUpdateFromConfigMidFetch_isNotResurrected() =
        runTest(mainDispatcher) {
            val statusGate = CompletableDeferred<FolderStatusDto>()
            val dbApi = mockk<SyncthingDbApi>()
            val configApi = mockk<SyncthingConfigApi>()
            coEvery { dbApi.getFolderStatus("f1") } coAnswers { statusGate.await() }
            coEvery { configApi.getFolder("f1") } returns
                FolderConfigDto(id = "f1", path = "/storage/f1", paused = false)

            connectionState.value = newOnlineState(dbApi = dbApi, configApi = configApi)

            val repo =
                SyncStatusRepository(
                    clientHolder = clientHolder,
                    folderRepository = folderRepository,
                    appScope = backgroundScope,
                    enableVerboseLog = false,
                    observeState = false,
                    preferences = preferences,
                )

            repo.getFolderStatusOrFetch("f1")
            runCurrent()

            // Remove f1 from config before the in-flight GET completes.
            repo.updateFromConfig(folders = emptyList(), devices = emptyList())

            statusGate.complete(
                FolderStatusDto(
                    state = "idle",
                    sequence = 5L,
                    stateChanged = "2027-01-01T00:00:05Z",
                ),
            )
            runCurrent()

            assertThat(repo.getFolderStatus("f1").key.stateChanged).isEmpty()
        }
}
