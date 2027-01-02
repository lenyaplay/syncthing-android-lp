package com.nutomic.syncthingandroid.http.retrofit

import android.util.Log
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.events.PendingOffersNotificationSyncer
import com.nutomic.syncthingandroid.events.SyncthingEvent
import com.nutomic.syncthingandroid.events.SyncthingEventParser
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PendingDeviceDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PendingFolderDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PendingFolderOfferDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.SyncthingEventDto
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingClusterApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingConfigApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingDbApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingSystemApi
import com.nutomic.syncthingandroid.service.NotificationHandler
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class PendingOffersRepositoryBugRegressionTest {

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        encodeDefaults = true
        explicitNulls = false
    }
    private val parser = SyncthingEventParser(json)
    private lateinit var connectionState: MutableStateFlow<SyncthingConnectionState>
    private lateinit var clientHolder: SyncthingClientHolder

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.v(any(), any<String>()) } returns 0
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0

        connectionState = MutableStateFlow(SyncthingConnectionState.Offline.Disabled)
        clientHolder = mockk()
        every { clientHolder.connectionState } returns connectionState
        every { clientHolder.onlineOrNull } answers {
            connectionState.value as? SyncthingConnectionState.Online
        }
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
    }

    private fun newOnlineState(clusterApi: SyncthingClusterApi): SyncthingConnectionState.Online =
        SyncthingConnectionState.Online(
            configApi = mockk<SyncthingConfigApi>(relaxed = true),
            dbApi = mockk<SyncthingDbApi>(relaxed = true),
            systemApi = mockk<SyncthingSystemApi>(relaxed = true),
            clusterApi = clusterApi,
        )

    /**
     * Guards Decision #2: Syncthing omits `"added"` when only `"removed"` changed; the parser
     * must not drop removed-only `PendingDevicesChanged` / `PendingFoldersChanged` events.
     */
    @Test
    fun parser_parsesRemovedOnlyPendingEventsWithoutAddedKey() {
        val removedDeviceEvent =
            parser.parse(
                SyncthingEventDto(
                    id = 1L,
                    type = "PendingDevicesChanged",
                    time = "2027-01-01T00:00:00Z",
                    data =
                        buildJsonObject {
                            put(
                                "removed",
                                buildJsonArray {
                                    add(buildJsonObject { put("deviceID", "DEV-REMOVED-1") })
                                },
                            )
                        },
                ),
            ) as SyncthingEvent.PendingDevicesChanged
        assertThat(removedDeviceEvent.added).isEmpty()
        assertThat(removedDeviceEvent.removed).containsExactly("DEV-REMOVED-1")

        val removedFolderEvent =
            parser.parse(
                SyncthingEventDto(
                    id = 2L,
                    type = "PendingFoldersChanged",
                    time = "2027-01-01T00:00:00Z",
                    data =
                        buildJsonObject {
                            put(
                                "removed",
                                buildJsonArray {
                                    add(
                                        buildJsonObject {
                                            put("deviceID", "DEV-1")
                                            put("folderID", "folder-1")
                                        },
                                    )
                                },
                            )
                        },
                ),
            ) as SyncthingEvent.PendingFoldersChanged
        assertThat(removedFolderEvent.added).isEmpty()
        assertThat(removedFolderEvent.removed)
            .containsExactly(SyncthingEvent.PendingFolderRemovedEntry("DEV-1", "folder-1"))
    }

    /**
     * Guards Decision #1 race: if an incremental removal event arrives while the initial pending
     * snapshot HTTP fetch is in flight, committing the stale snapshot must NOT resurrect the
     * removed offer.
     */
    @Test
    fun refreshForSession_refetchesWhenEventLandsMidFetch_doesNotResurrectRemovedOffer() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val firstFetchStarted = CompletableDeferred<Unit>()
        val firstFetchRelease = CompletableDeferred<Unit>()
        val fetchCount = AtomicInteger(0)

        val clusterApi =
            object : SyncthingClusterApi {
                override suspend fun getPendingDevices(): Map<String, PendingDeviceDto> {
                    return when (fetchCount.incrementAndGet()) {
                        1 -> {
                            firstFetchStarted.complete(Unit)
                            firstFetchRelease.await()
                            // Stale snapshot still contains D1.
                            mapOf("DEVICE1-AAAA" to PendingDeviceDto(time = "2027-01-01T00:00:00Z", name = "Dev1"))
                        }
                        else -> emptyMap()
                    }
                }

                override suspend fun getPendingFolders(deviceId: String?): Map<String, PendingFolderDto> =
                    emptyMap()
            }

        val repo =
            PendingOffersRepository(
                clientHolder = clientHolder,
                appScope = scope.backgroundScope,
                ioDispatcher = dispatcher,
                observeState = false,
            )
        val online = newOnlineState(clusterApi)
        connectionState.value = online

        val refreshJob = scope.launch { repo.refreshForSession(online) }
        scope.runCurrent()
        assertThat(firstFetchStarted.isCompleted).isTrue()

        // Incremental removal arrives mid-fetch.
        repo.applyPendingDevicesChanged(added = emptyList(), removed = listOf("DEVICE1-AAAA"))
        firstFetchRelease.complete(Unit)
        scope.runCurrent()
        refreshJob.join()

        assertThat(fetchCount.get()).isEqualTo(2)
        assertThat(repo.offers.value.devices).isEmpty()
    }

    /**
     * Guards Decision #2: consent notifications are cancelled both on incremental `removed` events
     * and when leaving `Online` (`Offline`), while unchanged offers are not redundantly re-posted.
     */
    @Test
    fun notificationSyncer_cancelsNotificationsOnRemovedEventAndOnOffline() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val clusterApi =
            object : SyncthingClusterApi {
                override suspend fun getPendingDevices(): Map<String, PendingDeviceDto> = emptyMap()

                override suspend fun getPendingFolders(deviceId: String?): Map<String, PendingFolderDto> =
                    mapOf(
                        "f1" to
                            PendingFolderDto(
                                offeredBy =
                                    mapOf(
                                        "DEVICE1-AAAA" to
                                            PendingFolderOfferDto(
                                                time = "2027-01-01T00:00:00Z",
                                                label = "Docs",
                                            ),
                                    ),
                            ),
                    )
            }
        val repo =
            PendingOffersRepository(
                clientHolder = clientHolder,
                appScope = scope.backgroundScope,
                ioDispatcher = dispatcher,
                observeState = true,
            )
        val notificationHandler = mockk<NotificationHandler>(relaxed = true)
        val deviceRepo = mockk<DeviceRepository>(relaxed = true)
        val folderRepo = mockk<FolderRepository>(relaxed = true)
        every { deviceRepo.devices } returns MutableStateFlow(emptyList())
        every { deviceRepo.getCachedDevices(false) } returns emptyList()
        every { deviceRepo.getCachedLocalDevice() } returns null
        every { folderRepo.folders } returns MutableStateFlow(emptyList())
        every { folderRepo.getCachedFolders() } returns emptyList()

        val syncer =
            PendingOffersNotificationSyncer(
                pendingOffersRepository = repo,
                notificationHandler = notificationHandler,
                deviceRepository = deviceRepo,
                folderRepository = folderRepo,
                appScope = scope.backgroundScope,
            )
        syncer.start()

        connectionState.value = newOnlineState(clusterApi)
        scope.runCurrent()

        verify(exactly = 1) {
            notificationHandler.showFolderShareNotification(
                "DEVICE1-AAAA",
                any(),
                "f1",
                "Docs",
                false,
                true,
            )
        }

        // Adding a device must NOT re-post the unchanged folder offer.
        repo.applyPendingDevicesChanged(
            added = listOf(SyncthingEvent.PendingDeviceEntry("DEVICE2-BBBB", "Peer2", "dynamic")),
            removed = emptyList(),
        )
        scope.runCurrent()
        verify(exactly = 1) {
            notificationHandler.showDeviceConnectNotification("DEVICE2-BBBB", "Peer2", "dynamic")
        }
        verify(exactly = 1) {
            notificationHandler.showFolderShareNotification(
                "DEVICE1-AAAA",
                any(),
                "f1",
                "Docs",
                false,
                true,
            )
        }

        // Incremental removal cancels the folder notification.
        repo.applyPendingFoldersChanged(
            added = emptyList(),
            removed = listOf(SyncthingEvent.PendingFolderRemovedEntry("DEVICE1-AAAA", "f1")),
        )
        scope.runCurrent()
        verify(exactly = 1) {
            notificationHandler.cancelPendingFolderNotification("DEVICE1-AAAA", "f1")
        }

        // Leaving Online cancels remaining device notifications.
        connectionState.value = SyncthingConnectionState.Offline.Disabled
        scope.runCurrent()
        verify(exactly = 1) {
            notificationHandler.cancelPendingDeviceNotification("DEVICE2-BBBB")
        }
    }

    /**
     * Guards Review Bug #1: a replayed `Pending*Changed` event (which carries no `time`) for an
     * offer already posted from the HTTP snapshot (which carries a non-empty `time`) must NOT
     * cancel and re-post the notification.
     */
    @Test
    fun notificationSyncer_replayedEventWithoutTime_doesNotRepostUnchangedOffer() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val clusterApi =
            object : SyncthingClusterApi {
                override suspend fun getPendingDevices(): Map<String, PendingDeviceDto> =
                    mapOf(
                        "DEVICE1-AAAA" to
                            PendingDeviceDto(
                                time = "2027-01-01T00:00:00Z",
                                name = "Phone",
                                address = "dynamic",
                            ),
                    )

                override suspend fun getPendingFolders(deviceId: String?): Map<String, PendingFolderDto> =
                    mapOf(
                        "f1" to
                            PendingFolderDto(
                                offeredBy =
                                    mapOf(
                                        "DEVICE1-AAAA" to
                                            PendingFolderOfferDto(
                                                time = "2027-01-01T00:00:00Z",
                                                label = "Docs",
                                            ),
                                    ),
                            ),
                    )
            }
        val repo =
            PendingOffersRepository(
                clientHolder = clientHolder,
                appScope = scope.backgroundScope,
                ioDispatcher = dispatcher,
                observeState = true,
            )
        val notificationHandler = mockk<NotificationHandler>(relaxed = true)
        val deviceRepo = mockk<DeviceRepository>(relaxed = true)
        val folderRepo = mockk<FolderRepository>(relaxed = true)
        every { deviceRepo.devices } returns MutableStateFlow(emptyList())
        every { deviceRepo.getCachedDevices(false) } returns emptyList()
        every { deviceRepo.getCachedLocalDevice() } returns null
        every { folderRepo.folders } returns MutableStateFlow(emptyList())
        every { folderRepo.getCachedFolders() } returns emptyList()

        val syncer =
            PendingOffersNotificationSyncer(
                pendingOffersRepository = repo,
                notificationHandler = notificationHandler,
                deviceRepository = deviceRepo,
                folderRepository = folderRepo,
                appScope = scope.backgroundScope,
            )
        syncer.start()

        connectionState.value = newOnlineState(clusterApi)
        scope.runCurrent()

        // Replayed events overwrite entries with time = "".
        repo.applyPendingDevicesChanged(
            added = listOf(SyncthingEvent.PendingDeviceEntry("DEVICE1-AAAA", "Phone", "dynamic")),
            removed = emptyList(),
        )
        repo.applyPendingFoldersChanged(
            added = listOf(SyncthingEvent.PendingFolderEntry("DEVICE1-AAAA", "f1", "Docs", false)),
            removed = emptyList(),
        )
        scope.runCurrent()

        verify(exactly = 1) {
            notificationHandler.showDeviceConnectNotification("DEVICE1-AAAA", "Phone", "dynamic")
        }
        verify(exactly = 1) {
            notificationHandler.showFolderShareNotification(
                "DEVICE1-AAAA",
                any(),
                "f1",
                "Docs",
                false,
                true,
            )
        }
    }

    /**
     * Guards Review Bug #2: cancelling `refreshForSession()` mid-flight must propagate
     * `CancellationException` cleanly instead of swallowing it as a failure and logging warnings.
     */
    @Test
    fun refreshForSession_cancellationMidFlight_propagatesAndDoesNotLogFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val started = CompletableDeferred<Unit>()
        val clusterApi =
            object : SyncthingClusterApi {
                override suspend fun getPendingDevices(): Map<String, PendingDeviceDto> {
                    started.complete(Unit)
                    return CompletableDeferred<Map<String, PendingDeviceDto>>().await()
                }

                override suspend fun getPendingFolders(deviceId: String?): Map<String, PendingFolderDto> =
                    CompletableDeferred<Map<String, PendingFolderDto>>().await()
            }

        val repo =
            PendingOffersRepository(
                clientHolder = clientHolder,
                appScope = scope.backgroundScope,
                ioDispatcher = dispatcher,
                observeState = false,
            )
        val online = newOnlineState(clusterApi)
        connectionState.value = online

        val job = scope.launch { repo.refreshForSession(online) }
        scope.runCurrent()
        assertThat(started.isCompleted).isTrue()

        job.cancel()
        scope.runCurrent()

        assertThat(job.isCancelled).isTrue()
        io.mockk.verify(exactly = 0) {
            Log.w(eq("PendingOffersRepository"), any<String>(), any())
        }
    }
}
