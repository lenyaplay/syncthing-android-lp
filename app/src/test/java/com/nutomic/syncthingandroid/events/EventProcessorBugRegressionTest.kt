package com.nutomic.syncthingandroid.events

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.events.handlers.DiskSpaceErrorNotificationHandler
import com.nutomic.syncthingandroid.events.handlers.FolderSyncCompletionHandler
import com.nutomic.syncthingandroid.events.handlers.MediaStoreEventHandler
import com.nutomic.syncthingandroid.http.retrofit.FolderCompletionOutcome
import com.nutomic.syncthingandroid.http.retrofit.FolderRepository
import com.nutomic.syncthingandroid.http.retrofit.SyncStatusRepository
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder
import com.nutomic.syncthingandroid.http.retrofit.SyncthingConnectionState
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DiskEventDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.SyncthingEventDto
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingClusterApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingConfigApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingDbApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingEventsApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingSystemApi
import com.nutomic.syncthingandroid.service.NotificationHandler
import com.nutomic.syncthingandroid.util.ConflictFilesFinder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class EventProcessorBugRegressionTest {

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
        every { Log.e(any(), any<String>(), any()) } returns 0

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

    private fun newOnlineState(eventsApi: SyncthingEventsApi): SyncthingConnectionState.Online =
        SyncthingConnectionState.Online(
            configApi = mockk<SyncthingConfigApi>(relaxed = true),
            dbApi = mockk<SyncthingDbApi>(relaxed = true),
            systemApi = mockk<SyncthingSystemApi>(relaxed = true),
            clusterApi = mockk<SyncthingClusterApi>(relaxed = true),
            eventsApi = eventsApi,
        )

    private fun fakeEventsApi(
        onGetEvents: suspend (since: Long, limit: Int?, timeout: Int, events: String?) -> List<SyncthingEventDto>,
    ): SyncthingEventsApi =
        object : SyncthingEventsApi {
            override suspend fun getEvents(
                since: Long,
                limit: Int?,
                timeout: Int,
                events: String?,
            ): List<SyncthingEventDto> = onGetEvents(since, limit, timeout, events)

            override suspend fun getDiskEvents(limit: Int, timeout: Int): List<DiskEventDto> =
                emptyList()
        }

    /**
     * Guards legacy Bug #1: a failure on the initial `/rest/events` poll previously hit an empty
     * `onError()` and permanently stopped polling until service restart.
     */
    @Test
    fun pollLoop_retriesAfterInitialErrorAndRecovers() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val received = mutableListOf<SyncthingEvent>()
        val calls = AtomicInteger(0)
        val done = CompletableDeferred<Unit>()

        val eventsApi =
            fakeEventsApi { _, _, _, _ ->
                when (calls.incrementAndGet()) {
                    1 -> throw IOException("transient failure")
                    2 ->
                        listOf(
                            SyncthingEventDto(
                                id = 42L,
                                type = "ConfigSaved",
                                time = "2027-01-01T00:00:00Z",
                                data = buildJsonObject {},
                            ),
                        )
                    else -> {
                        done.complete(Unit)
                        CompletableDeferred<List<SyncthingEventDto>>().await()
                    }
                }
            }

        val handler =
            object : SyncthingEventHandler {
                override suspend fun handle(event: SyncthingEvent) {
                    received.add(event)
                }
            }

        val scope = TestScope(dispatcher)
        val processor =
            SyncthingEventProcessor(
                clientHolder = clientHolder,
                parser = parser,
                handlers = listOf(handler),
                appScope = scope.backgroundScope,
                ioDispatcher = dispatcher,
                retryInitialDelayMs = 100L,
                retryMaxDelayMs = 500L,
                clockMs = { testScheduler.currentTime },
            )
        processor.start()

        connectionState.value = newOnlineState(eventsApi)
        scope.runCurrent()
        assertThat(calls.get()).isEqualTo(1)
        assertThat(received).isEmpty()

        scope.advanceTimeBy(100L)
        scope.runCurrent()
        assertThat(received).containsExactly(SyncthingEvent.ConfigSaved(42L, "2027-01-01T00:00:00Z"))
        assertThat(done.isCompleted).isTrue()
    }

    /**
     * Guards legacy Bug #2: commented-out `break` in `RemoteDownloadProgress` caused 8 event
     * types to fall through into `RemoteIndexUpdated`, risking `ClassCastException` and killing
     * the poll loop.
     */
    @Test
    fun parser_ignoredEventTypesDoNotFallThroughIntoRemoteIndexUpdated() {
        val ignoredTypes =
            listOf(
                "DeviceDiscovered",
                "DownloadProgress",
                "FolderScanProgress",
                "FolderWatchStateChanged",
                "ItemStarted",
                "ListenAddressesChanged",
                "LoginAttempt",
                "RemoteDownloadProgress",
            )
        for (type in ignoredTypes) {
            val dto =
                SyncthingEventDto(
                    id = 10L,
                    type = type,
                    time = "2027-01-01T00:00:00Z",
                    data =
                        buildJsonObject {
                            put("device", "DEV-1")
                            put("folder", "f1")
                            // Non-numeric "items" would throw ClassCastException in legacy code.
                            put("items", buildJsonArray { add("not-a-double") })
                        },
                )
            val parsed = parser.parse(dto)
            assertThat(parsed).isInstanceOf(SyncthingEvent.Ignored::class.java)
        }
    }

    /**
     * Guards legacy Bug #4: leaving `Online(A)` (or switching to `Online(B)`) must drop stale
     * in-flight events from `Online(A)` so handlers never process events from a previous session.
     */
    @Test
    fun pollLoop_dropsStaleEventsFromPreviousOnlineSession() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val received = mutableListOf<SyncthingEvent>()
        val stalePollDeferred = CompletableDeferred<List<SyncthingEventDto>>()
        val stalePollStarted = CompletableDeferred<Unit>()
        val newPollStarted = CompletableDeferred<Unit>()

        val eventsApiA =
            fakeEventsApi { _, _, _, _ ->
                stalePollStarted.complete(Unit)
                stalePollDeferred.await()
            }
        val eventsApiB =
            fakeEventsApi { _, _, _, _ ->
                if (!newPollStarted.isCompleted) {
                    newPollStarted.complete(Unit)
                    listOf(SyncthingEventDto(id = 1L, type = "ConfigSaved", time = "B"))
                } else {
                    CompletableDeferred<List<SyncthingEventDto>>().await()
                }
            }

        val handler =
            object : SyncthingEventHandler {
                override suspend fun handle(event: SyncthingEvent) {
                    received.add(event)
                }
            }

        val scope = TestScope(dispatcher)
        val processor =
            SyncthingEventProcessor(
                clientHolder = clientHolder,
                parser = parser,
                handlers = listOf(handler),
                appScope = scope.backgroundScope,
                ioDispatcher = dispatcher,
                clockMs = { testScheduler.currentTime },
            )
        processor.start()

        connectionState.value = newOnlineState(eventsApiA)
        scope.runCurrent()
        assertThat(stalePollStarted.isCompleted).isTrue()

        // Switch to Online(B) while Online(A)'s poll is still in flight.
        connectionState.value = newOnlineState(eventsApiB)
        scope.runCurrent()
        assertThat(newPollStarted.isCompleted).isTrue()

        // Completing the stale deferred after cancellation must never dispatch its event.
        stalePollDeferred.complete(listOf(SyncthingEventDto(id = 99L, type = "ConfigSaved", time = "A")))
        scope.runCurrent()

        assertThat(received).containsExactly(SyncthingEvent.ConfigSaved(1L, "B"))
    }

    /**
     * Guards legacy Bug #5: malformed/missing fields previously threw NPE or `ClassCastException`,
     * and `JsonElement.toString()` left literal JSON quotes and escaped characters in error and
     * filename strings.
     */
    @Test
    fun parser_handlesMissingFieldsAndUnescapesStrings() {
        assertThat(parser.parse(SyncthingEventDto(id = 1, type = "DeviceConnected", data = null)))
            .isNull()

        val pendingFolder =
            parser.parse(
                SyncthingEventDto(
                    id = 2,
                    type = "PendingFoldersChanged",
                    data =
                        buildJsonObject {
                            put(
                                "added",
                                buildJsonArray {
                                    add(
                                        buildJsonObject {
                                            put("deviceID", "DEVICE1")
                                            put("folderID", "folder-1")
                                            // folderLabel and receiveEncrypted intentionally omitted
                                        },
                                    )
                                    add(
                                        buildJsonObject {
                                            // Missing deviceID must be skipped without NPE
                                            put("folderID", "folder-2")
                                        },
                                    )
                                },
                            )
                        },
                ),
            ) as SyncthingEvent.PendingFoldersChanged
        assertThat(pendingFolder.added)
            .containsExactly(
                SyncthingEvent.PendingFolderEntry(
                    deviceId = "DEVICE1",
                    folderId = "folder-1",
                    folderLabel = "",
                    receiveEncrypted = false,
                ),
            )

        val folderCompletionMissingNeedBytes =
            parser.parse(
                SyncthingEventDto(
                    id = 3,
                    type = "FolderCompletion",
                    data =
                        buildJsonObject {
                            put("device", "DEV-1")
                            put("folder", "f1")
                            put("completion", 100.0)
                        },
                ),
            ) as SyncthingEvent.FolderCompletion
        assertThat(folderCompletionMissingNeedBytes.needBytes).isEqualTo(0.0)
        assertThat(folderCompletionMissingNeedBytes.completion).isEqualTo(100.0)

        val folderCompletionMissingCompletion =
            parser.parse(
                SyncthingEventDto(
                    id = 4,
                    type = "FolderCompletion",
                    data =
                        buildJsonObject {
                            put("device", "DEV-1")
                            put("folder", "f1")
                        },
                ),
            )
        assertThat(folderCompletionMissingCompletion).isNull()

        val folderErrors =
            parser.parse(
                SyncthingEventDto(
                    id = 5,
                    type = "FolderErrors",
                    data =
                        buildJsonObject {
                            put("folder", "f1")
                            put(
                                "errors",
                                buildJsonArray {
                                    add(
                                        buildJsonObject {
                                            put("path", "dir/a\"b\\c.txt")
                                            put("error", "insufficient space in basic \"vol\"")
                                        },
                                    )
                                },
                            )
                        },
                ),
            ) as SyncthingEvent.FolderErrors
        assertThat(folderErrors.errors)
            .containsExactly(
                SyncthingEvent.FolderErrorEntry(
                    path = "dir/a\"b\\c.txt",
                    error = "insufficient space in basic \"vol\"",
                ),
            )

        val localIndex =
            parser.parse(
                SyncthingEventDto(
                    id = 6,
                    type = "LocalIndexUpdated",
                    data =
                        buildJsonObject {
                            put("folder", "f1")
                            put(
                                "filenames",
                                buildJsonArray {
                                    add("sub/file \"quoted\".txt")
                                },
                            )
                        },
                ),
            ) as SyncthingEvent.LocalIndexUpdated
        assertThat(localIndex.filenames).containsExactly("sub/file \"quoted\".txt")
    }

    /**
     * Guards legacy Bug #5 (MediaStore): legacy code used `||` instead of `&&` for folderPath /
     * folderType, crashing with NPE when `folderType` was blank or passing `"null/file"`.
     */
    @Test
    fun mediaStoreHandler_skipsFolderWithBlankTypeOrBlankPath() = runTest {
        val folderRepository = mockk<FolderRepository>()
        every { folderRepository.folders } returns
            MutableStateFlow(
                listOf(
                    FolderConfigDto(id = "f-no-type", path = "/storage/a", type = ""),
                    FolderConfigDto(id = "f-no-path", path = "", type = "sendreceive"),
                ),
            )
        every { folderRepository.getCachedFolderById("f-no-type") } returns
            FolderConfigDto(id = "f-no-type", path = "/storage/a", type = "")
        every { folderRepository.getCachedFolderById("f-no-path") } returns
            FolderConfigDto(id = "f-no-path", path = "", type = "sendreceive")

        val scanned = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val handler =
            MediaStoreEventHandler(
                folderRepository = folderRepository,
                ioDispatcher = StandardTestDispatcher(testScheduler),
                fileExists = { false },
                deleteFromMediaStore = {
                    deleted.add(it)
                    1
                },
                scanFile = { scanned.add(it) },
            )

        handler.handle(SyncthingEvent.ItemFinished(1, "t", "update", null, "f-no-type", "a.jpg"))
        handler.handle(SyncthingEvent.ItemFinished(2, "t", "delete", null, "f-no-path", "b.jpg"))

        assertThat(scanned).isEmpty()
        assertThat(deleted).isEmpty()
    }

    /**
     * Guards legacy Bug #6: each fresh `Online` session must start from `since = 0L` instead of
     * reusing a persisted event ID from a previous binary run, and must advance `since` past
     * malformed/ignored events so one bad event never loops infinitely.
     */
    @Test
    fun pollLoop_startsFreshPerSessionAndAdvancesSincePastIgnoredOrInvalidEvents() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val seenSincesA = mutableListOf<Long>()
        val seenSincesB = mutableListOf<Long>()
        val sessionBDone = CompletableDeferred<Unit>()

        val eventsApiA =
            fakeEventsApi { since, _, _, _ ->
                seenSincesA.add(since)
                when (since) {
                    0L ->
                        listOf(
                            SyncthingEventDto(id = 5L, type = "Ping"),
                            SyncthingEventDto(id = 12L, type = "DeviceConnected", data = null),
                        )
                    else -> CompletableDeferred<List<SyncthingEventDto>>().await()
                }
            }
        val eventsApiB =
            fakeEventsApi { since, _, _, _ ->
                seenSincesB.add(since)
                sessionBDone.complete(Unit)
                CompletableDeferred<List<SyncthingEventDto>>().await()
            }

        val scope = TestScope(dispatcher)
        val processor =
            SyncthingEventProcessor(
                clientHolder = clientHolder,
                parser = parser,
                handlers = emptyList(),
                appScope = scope.backgroundScope,
                ioDispatcher = dispatcher,
                clockMs = { testScheduler.currentTime },
            )
        processor.start()

        connectionState.value = newOnlineState(eventsApiA)
        scope.runCurrent()
        assertThat(seenSincesA).containsExactly(0L, 12L).inOrder()

        connectionState.value = SyncthingConnectionState.Offline.Disabled
        scope.runCurrent()
        connectionState.value = newOnlineState(eventsApiB)
        scope.runCurrent()
        assertThat(sessionBDone.isCompleted).isTrue()
        assertThat(seenSincesB).containsExactly(0L)
    }

    /**
     * Guards Option B invariant: handlers run strictly in declared order for each event, and an
     * exception thrown by one handler does not block subsequent handlers or abort later events.
     */
    @Test
    fun pollLoop_dispatchesHandlersInOrderAndIsolatesHandlerFailures() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val log = mutableListOf<String>()
        var served = false
        val eventsApi =
            fakeEventsApi { _, _, _, _ ->
                if (!served) {
                    served = true
                    listOf(
                        SyncthingEventDto(id = 1L, type = "ConfigSaved"),
                        SyncthingEventDto(id = 2L, type = "FolderPaused", data = buildJsonObject { put("id", "f1") }),
                    )
                } else {
                    CompletableDeferred<List<SyncthingEventDto>>().await()
                }
            }

        val first =
            object : SyncthingEventHandler {
                override suspend fun handle(event: SyncthingEvent) {
                    log.add("h1:${event.id}")
                    if (event.id == 1L) throw IllegalStateException("boom")
                }
            }
        val second =
            object : SyncthingEventHandler {
                override suspend fun handle(event: SyncthingEvent) {
                    log.add("h2:${event.id}")
                }
            }

        val scope = TestScope(dispatcher)
        val processor =
            SyncthingEventProcessor(
                clientHolder = clientHolder,
                parser = parser,
                handlers = listOf(first, second),
                appScope = scope.backgroundScope,
                ioDispatcher = dispatcher,
                clockMs = { testScheduler.currentTime },
            )
        processor.start()

        connectionState.value = newOnlineState(eventsApi)
        scope.runCurrent()

        assertThat(log).containsExactly("h1:1", "h2:1", "h1:2", "h2:2").inOrder()
    }

    /**
     * Guards Review Bug #2: when `FolderSyncCompletionHandler.onCompletion()` runs for `Online(B)`
     * BEFORE the `init` collector observes `Online(B)`, old `Online(A)` jobs must be cancelled and
     * the delayed collector must NOT cancel `Online(B)`'s new conflict scan or completion hook.
     */
    @Test
    fun folderSyncCompletionHandler_onCompletionBeforeCollector_doesNotCancelOnlineBWork() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val onlineA = newOnlineState(mockk(relaxed = true))
        val onlineB = newOnlineState(mockk(relaxed = true))
        val jobA = Job()
        val jobB = Job()
        val findCalls = AtomicInteger(0)

        val conflictFilesFinder = mockk<ConflictFilesFinder>()
        every { conflictFilesFinder.findAsync(any(), any()) } answers {
            if (findCalls.incrementAndGet() == 1) jobA else jobB
        }

        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getBoolean(any(), any()) } returns false
        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns context

        val handler =
            FolderSyncCompletionHandler(
                context = context,
                preferences = prefs,
                clientHolder = clientHolder,
                syncStatusRepository = mockk<SyncStatusRepository>(relaxed = true),
                conflictFilesFinder = conflictFilesFinder,
                appScope = scope.backgroundScope,
                ioDispatcher = dispatcher,
                observeState = true,
            )

        val folder = FolderConfigDto(id = "f1", path = "/storage/f1", type = "sendreceive")
        val outcome =
            FolderCompletionOutcome(
                folder = folder,
                folderState = "idle",
                deviceId = "DEV-1",
                shouldFindConflictFiles = true,
                shouldNotifySyncCompleted = false,
            )

        connectionState.value = onlineA
        scope.runCurrent()
        handler.onCompletion(outcome)
        assertThat(jobA.isActive).isTrue()

        // Switch to Online(B) and invoke onCompletion BEFORE the init collector executes.
        connectionState.value = onlineB
        handler.onCompletion(outcome)
        assertThat(jobA.isCancelled).isTrue()
        assertThat(jobB.isActive).isTrue()

        // Delayed init collector now processes Online(B) — it must NOT cancel jobB.
        scope.runCurrent()
        assertThat(jobB.isActive).isTrue()
        assertThat(jobB.isCancelled).isFalse()
    }

    /**
     * Guards Decision #4: `DiskSpaceErrorNotificationHandler` must include the folder path when
     * reporting `no space left on device` even if `folder.type` is blank.
     */
    @Test
    fun diskSpaceErrorHandler_usesFolderPathEvenWhenFolderTypeIsBlank() = runTest {
        val sep = java.io.File.separator
        val folderRepository = mockk<FolderRepository>()
        val folder = FolderConfigDto(id = "f1", path = "${sep}storage${sep}photos", type = "")
        every { folderRepository.folders } returns MutableStateFlow(listOf(folder))
        every { folderRepository.getCachedFolderById("f1") } returns folder

        val notificationHandler = mockk<NotificationHandler>(relaxed = true)
        val handler = DiskSpaceErrorNotificationHandler(notificationHandler, folderRepository)

        handler.handle(
            SyncthingEvent.ItemFinished(
                id = 7L,
                time = "t",
                action = "update",
                error = "write failed: no space left on device",
                folderId = "f1",
                item = "pic.jpg",
            ),
        )

        verify(exactly = 1) {
            notificationHandler.showCrashedNotification(
                R.string.notification_out_of_disk_space,
                "photos${sep}pic.jpg",
            )
        }
    }
}
