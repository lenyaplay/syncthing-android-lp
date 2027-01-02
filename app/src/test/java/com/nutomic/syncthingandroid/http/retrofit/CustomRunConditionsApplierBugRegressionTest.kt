package com.nutomic.syncthingandroid.http.retrofit

import android.content.SharedPreferences
import android.util.Log
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchDeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchFolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingClusterApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingConfigApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingDbApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingSystemApi
import com.nutomic.syncthingandroid.service.Constants
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class CustomRunConditionsApplierBugRegressionTest {
    private val connectionState =
        MutableStateFlow<SyncthingConnectionState>(SyncthingConnectionState.Offline.Disabled)
    private lateinit var clientHolder: SyncthingClientHolder
    private lateinit var configApi: SyncthingConfigApi
    private lateinit var systemApi: SyncthingSystemApi
    private lateinit var onlineState: SyncthingConnectionState.Online
    private lateinit var localConfig: LocalConfigDataSource
    private lateinit var prefs: SharedPreferences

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

        configApi = mockk(relaxed = true)
        systemApi = mockk(relaxed = true)
        onlineState =
            SyncthingConnectionState.Online(
                configApi = configApi,
                dbApi = mockk<SyncthingDbApi>(relaxed = true),
                systemApi = systemApi,
                clusterApi = mockk<SyncthingClusterApi>(relaxed = true),
            )
        localConfig = mockk(relaxed = true)
        every { localConfig.configReplaced } returns emptyFlow()
        prefs = mockk(relaxed = true)
        every { prefs.getBoolean(any(), any()) } answers { secondArg() }
        every { prefs.getString(any(), any()) } answers { secondArg() }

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

    private fun enableCustomConditions(vararg keys: String) {
        for (key in keys) {
            every {
                prefs.getBoolean(Constants.DYN_PREF_OBJECT_CUSTOM_SYNC_CONDITIONS(key), false)
            } returns true
        }
    }

    /** Review bug #1: runtime exception from checker must not wedge draining=true forever. */
    @Test
    fun applyAsync_recoversAfterCheckerThrowsRuntimeException() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        connectionState.value = onlineState
        enableCustomConditions(Constants.PREF_OBJECT_PREFIX_FOLDER + "f1")
        coEvery { configApi.getFolders() } returns
            listOf(FolderConfigDto(id = "f1", path = "/tmp/f1", paused = false))
        coEvery { configApi.getDevices() } returns emptyList()

        val rawConfigMutator = RawConfigMutator(clientHolder, backgroundScope)
        val applier =
            CustomRunConditionsApplier(
                clientHolder = clientHolder,
                localConfig = localConfig,
                rawConfigMutator = rawConfigMutator,
                sharedPreferences = prefs,
                appScope = backgroundScope,
                ioDispatcher = dispatcher,
                localDeviceIdProvider = { "LOCAL-1" },
                observeConnectionState = true,
            )

        applier.applyAsync { throw IllegalStateException("boom") }
        runCurrent()

        applier.applyAsync { false }
        runCurrent()

        coVerify(exactly = 1) { configApi.patchFolder("f1", PatchFolderConfigDto(paused = true)) }
    }

    /** Review bug #2: offline pre-startup apply must not block behind an in-flight online REST call. */
    @Test
    fun applyOfflineForStoppedBinaryBlocking_doesNotBlockBehindInFlightOnlineCall() = runTest {
        connectionState.value = onlineState
        enableCustomConditions(Constants.PREF_OBJECT_PREFIX_FOLDER + "f1")
        val onlineGate = CompletableDeferred<Unit>()
        coEvery { configApi.getFolders() } coAnswers {
            onlineGate.await()
            listOf(FolderConfigDto(id = "f1", path = "/tmp/f1", paused = false))
        }
        coEvery { configApi.getDevices() } returns emptyList()

        val offlineWriteCount = AtomicInteger(0)
        coEvery {
            localConfig.applyPausedStatesAtomic(any(), any())
        } coAnswers {
            val canWrite = firstArg<() -> Boolean>()
            val diffProvider =
                secondArg<
                    (List<FolderConfigDto>, List<DeviceConfigDto>) -> Pair<
                        Map<String, Boolean>,
                        Map<String, Boolean>,
                    >,
                >()
            assertThat(canWrite()).isTrue()
            val (folders, _) =
                diffProvider(
                    listOf(FolderConfigDto(id = "f1", path = "/tmp/f1", paused = false)),
                    emptyList(),
                )
            assertThat(folders).containsEntry("f1", true)
            offlineWriteCount.incrementAndGet()
            Result.success(true)
        }

        val rawConfigMutator = RawConfigMutator(clientHolder, backgroundScope)
        val applier =
            CustomRunConditionsApplier(
                clientHolder = clientHolder,
                localConfig = localConfig,
                rawConfigMutator = rawConfigMutator,
                sharedPreferences = prefs,
                appScope = backgroundScope,
                ioDispatcher = Dispatchers.Default,
                localDeviceIdProvider = { "LOCAL-1" },
                observeConnectionState = true,
            )

        // Start an online apply that stays blocked inside getFolders().
        applier.applyAsync { false }
        runCurrent()

        // Must complete without waiting on onlineGate.
        val result = applier.applyOfflineForStoppedBinaryBlocking { false }
        assertThat(result.isSuccess).isTrue()
        assertThat(offlineWriteCount.get()).isEqualTo(1)

        // Once the stale online call finishes, it must NOT overwrite with a stale patch.
        onlineGate.complete(Unit)
        runCurrent()
        coVerify(exactly = 0) { configApi.patchFolder(any(), any()) }
    }

    /** Review bug #4: clearPending() during in-flight online call must not re-defer on Stopping. */
    @Test
    fun clearPending_preventsInFlightOnlineFailureFromReDeferringDestroyedChecker() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        connectionState.value = onlineState
        enableCustomConditions(Constants.PREF_OBJECT_PREFIX_FOLDER + "f1")

        val getFoldersGate = CompletableDeferred<Unit>()
        coEvery { configApi.getFolders() } coAnswers {
            getFoldersGate.await()
            listOf(FolderConfigDto(id = "f1", path = "/tmp/f1", paused = false))
        }
        coEvery { configApi.getDevices() } returns emptyList()

        val rawConfigMutator = RawConfigMutator(clientHolder, backgroundScope)
        val applier =
            CustomRunConditionsApplier(
                clientHolder = clientHolder,
                localConfig = localConfig,
                rawConfigMutator = rawConfigMutator,
                sharedPreferences = prefs,
                appScope = backgroundScope,
                ioDispatcher = dispatcher,
                localDeviceIdProvider = { "LOCAL-1" },
                observeConnectionState = true,
            )

        val destroyedCheckerCalls = AtomicInteger(0)
        applier.applyAsync {
            destroyedCheckerCalls.incrementAndGet()
            false
        }
        runCurrent()

        // Simulate SyncthingService.onDestroy(): clearPending() then markStopping().
        applier.clearPending()
        connectionState.value = SyncthingConnectionState.Transitioning.Stopping
        runCurrent()
        getFoldersGate.complete(Unit)
        runCurrent()

        // Transition back to Offline; destroyed checker must never be replayed.
        connectionState.value = SyncthingConnectionState.Offline.Disabled
        runCurrent()

        assertThat(destroyedCheckerCalls.get()).isEqualTo(0)
        coVerify(exactly = 0) { localConfig.applyPausedStatesAtomic(any(), any()) }
    }

    /** Review bug #5: offline apply must skip write when connectionState leaves Offline before save. */
    @Test
    fun applyOfflineIfStillOffline_skipsWriteWhenStateBecomesStarting() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        connectionState.value = SyncthingConnectionState.Offline.Disabled
        enableCustomConditions(Constants.PREF_OBJECT_PREFIX_FOLDER + "f1")

        var canWriteResult = true
        coEvery { localConfig.applyPausedStatesAtomic(any(), any()) } coAnswers {
            val canWrite = firstArg<() -> Boolean>()
            // Simulate launchStartupTask calling markStarting() before write commits.
            connectionState.value = SyncthingConnectionState.Transitioning.Starting
            canWriteResult = canWrite()
            Result.success(canWriteResult)
        }

        val rawConfigMutator = RawConfigMutator(clientHolder, backgroundScope)
        val applier =
            CustomRunConditionsApplier(
                clientHolder = clientHolder,
                localConfig = localConfig,
                rawConfigMutator = rawConfigMutator,
                sharedPreferences = prefs,
                appScope = backgroundScope,
                ioDispatcher = dispatcher,
                localDeviceIdProvider = { "LOCAL-1" },
                observeConnectionState = true,
            )

        applier.applyAsync { false }
        runCurrent()

        assertThat(canWriteResult).isFalse()
    }

    /** Review bug #9: direct Offline -> Online flip must retry via REST instead of dropping update. */
    @Test
    fun applyOfflineIfStillOffline_retriesOnlineOnDirectOfflineToOnlineTransition() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        connectionState.value = SyncthingConnectionState.Offline.Disabled
        enableCustomConditions(Constants.PREF_OBJECT_PREFIX_FOLDER + "f1")

        coEvery { localConfig.applyPausedStatesAtomic(any(), any()) } coAnswers {
            val canWrite = firstArg<() -> Boolean>()
            // Direct Offline -> Online jump (no Transitioning intermediate).
            connectionState.value = onlineState
            Result.success(canWrite())
        }
        coEvery { configApi.getFolders() } returns
            listOf(FolderConfigDto(id = "f1", path = "/tmp/f1", paused = false))
        coEvery { configApi.getDevices() } returns emptyList()

        val rawConfigMutator = RawConfigMutator(clientHolder, backgroundScope)
        val applier =
            CustomRunConditionsApplier(
                clientHolder = clientHolder,
                localConfig = localConfig,
                rawConfigMutator = rawConfigMutator,
                sharedPreferences = prefs,
                appScope = backgroundScope,
                ioDispatcher = dispatcher,
                localDeviceIdProvider = { "LOCAL-1" },
                observeConnectionState = true,
            )

        applier.applyAsync { false }
        runCurrent()

        coVerify(exactly = 1) { configApi.patchFolder("f1", PatchFolderConfigDto(paused = true)) }
    }

    /** Review bug #7: URL-unsafe and empty folder IDs preserve unknown JSON fields via raw config replace. */
    @Test
    fun applyOnline_urlUnsafeFolderId_preservesUnknownJsonFieldsAndRejectsEmptyIdAsSafe() = runTest {
        assertThat(FolderRepository.isPathSegmentSafe("")).isFalse()
        assertThat(FolderRepository.isPathSegmentSafe("a/b")).isFalse()
        assertThat(FolderRepository.isPathSegmentSafe("a\tb")).isFalse()
        assertThat(FolderRepository.isPathSegmentSafe("a\u007Fb")).isFalse()

        val dispatcher = StandardTestDispatcher(testScheduler)
        connectionState.value = onlineState
        enableCustomConditions(Constants.PREF_OBJECT_PREFIX_FOLDER + "a/b")

        val rawConfig =
            buildJsonObject {
                put(
                    "folders",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("id", "a/b")
                                put("paused", false)
                                put("futureSyncthingField", "keep-me")
                            },
                        )
                    },
                )
                put("devices", JsonArray(emptyList()))
            }
        val replacedSlot = slot<JsonObject>()
        coEvery { configApi.getFolders() } returns
            listOf(FolderConfigDto(id = "a/b", path = "/tmp/ab", paused = false))
        coEvery { configApi.getDevices() } returns emptyList()
        coEvery { configApi.getConfig() } returns rawConfig
        coEvery { configApi.replaceConfig(capture(replacedSlot)) } returns Unit

        val rawConfigMutator = RawConfigMutator(clientHolder, backgroundScope)
        val applier =
            CustomRunConditionsApplier(
                clientHolder = clientHolder,
                localConfig = localConfig,
                rawConfigMutator = rawConfigMutator,
                sharedPreferences = prefs,
                appScope = backgroundScope,
                ioDispatcher = dispatcher,
                localDeviceIdProvider = { "LOCAL-1" },
                observeConnectionState = true,
            )

        applier.applyAsync { false }
        runCurrent()

        coVerify(exactly = 0) { configApi.patchFolder(any(), any()) }
        coVerify(exactly = 0) { configApi.upsertFolder(any()) }
        val updatedFolder = replacedSlot.captured["folders"]!!.jsonArray[0].jsonObject
        assertThat(updatedFolder["paused"]).isEqualTo(JsonPrimitive(true))
        assertThat(updatedFolder["futureSyncthingField"]).isEqualTo(JsonPrimitive("keep-me"))
    }

    /** Review bug #3: stale pending checker must not overwrite a newer queued checker. */
    @Test
    fun pendingChecker_doesNotOverwriteNewerQueuedCheckerOnTransition() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        connectionState.value = SyncthingConnectionState.Transitioning.Starting
        enableCustomConditions(Constants.PREF_OBJECT_PREFIX_FOLDER + "f1")
        coEvery { configApi.getFolders() } returns
            listOf(FolderConfigDto(id = "f1", path = "/tmp/f1", paused = false))
        coEvery { configApi.getDevices() } returns emptyList()

        val rawConfigMutator = RawConfigMutator(clientHolder, backgroundScope)
        val applier =
            CustomRunConditionsApplier(
                clientHolder = clientHolder,
                localConfig = localConfig,
                rawConfigMutator = rawConfigMutator,
                sharedPreferences = prefs,
                appScope = backgroundScope,
                ioDispatcher = dispatcher,
                localDeviceIdProvider = { "LOCAL-1" },
                observeConnectionState = true,
            )

        val staleCalls = AtomicInteger(0)
        val newerCalls = AtomicInteger(0)
        // Deferred during Starting.
        applier.applyAsync {
            staleCalls.incrementAndGet()
            false
        }
        // State becomes Online, and a newer checker arrives before the collector runs.
        connectionState.value = onlineState
        applier.applyAsync {
            newerCalls.incrementAndGet()
            true
        }
        runCurrent()

        assertThat(staleCalls.get()).isEqualTo(0)
        assertThat(newerCalls.get()).isEqualTo(1)
        coVerify(exactly = 0) { configApi.patchFolder(any(), any()) }
    }

    /** Review bug #8: PatchDeviceConfigDto(paused) must update DeviceRepository's optimistic local device cache. */
    @Test
    fun deviceRepository_patchDevice_updatesPausedInLocalDeviceCache() = runTest {
        val localId = "LOCAL-1"
        val localDevice = DeviceConfigDto(deviceID = localId, name = "Phone", paused = false)
        connectionState.value = onlineState
        every { prefs.getString(Constants.PREF_LOCAL_DEVICE_ID, null) } returns localId
        coEvery { configApi.getDevices() } returns listOf(localDevice)
        coEvery { configApi.getDevice(localId) } returns localDevice

        val rawConfigMutator = RawConfigMutator(clientHolder, backgroundScope)
        val repo =
            DeviceRepository(
                clientHolder = clientHolder,
                localConfig = localConfig,
                getCachedLocalDeviceId = { localId },
                cacheLocalDeviceId = {},
                appScope = backgroundScope,
                ioDispatcher = StandardTestDispatcher(testScheduler),
                rawConfigMutator = rawConfigMutator,
            )
        runCurrent()

        assertThat(repo.localDevice.value?.paused).isFalse()

        val patchResult = repo.patchDevice(localId, PatchDeviceConfigDto(paused = true))
        assertThat(patchResult.isSuccess).isTrue()
        assertThat(repo.localDevice.value?.paused).isTrue()
    }

    /** Review Pass #2 P2 #2: clearPending() during raw getConfig() must prevent stale replaceConfig(). */
    @Test
    fun applyOnline_urlUnsafeFolderId_skipsReplaceConfigWhenClearedDuringGetConfig() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        connectionState.value = onlineState
        enableCustomConditions(Constants.PREF_OBJECT_PREFIX_FOLDER + "a/b")

        val getConfigGate = CompletableDeferred<Unit>()
        coEvery { configApi.getFolders() } returns
            listOf(FolderConfigDto(id = "a/b", path = "/tmp/ab", paused = false))
        coEvery { configApi.getDevices() } returns emptyList()
        coEvery { configApi.getConfig() } coAnswers {
            getConfigGate.await()
            buildJsonObject {
                put(
                    "folders",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("id", "a/b")
                                put("paused", false)
                            },
                        )
                    },
                )
            }
        }

        val rawConfigMutator = RawConfigMutator(clientHolder, backgroundScope)
        val applier =
            CustomRunConditionsApplier(
                clientHolder = clientHolder,
                localConfig = localConfig,
                rawConfigMutator = rawConfigMutator,
                sharedPreferences = prefs,
                appScope = backgroundScope,
                ioDispatcher = dispatcher,
                localDeviceIdProvider = { "LOCAL-1" },
                observeConnectionState = true,
            )

        applier.applyAsync { false }
        runCurrent()

        applier.clearPending()
        getConfigGate.complete(Unit)
        runCurrent()

        coVerify(exactly = 1) { configApi.getConfig() }
        coVerify(exactly = 0) { configApi.replaceConfig(any()) }
    }

    /** Review Pass #2 P2 #3: suspend apply() must fail instead of succeeding if Transitioning drops. */
    @Test
    fun apply_returnsFailureWhenTransitioningLeavesBeforeDefer() = runTest {
        val flakyState = mockk<kotlinx.coroutines.flow.StateFlow<SyncthingConnectionState>>()
        every { flakyState.value } returnsMany
            listOf(
                SyncthingConnectionState.Transitioning.Starting,
                onlineState,
            )
        every { clientHolder.connectionState } returns flakyState

        val rawConfigMutator = RawConfigMutator(clientHolder, backgroundScope)
        val applier =
            CustomRunConditionsApplier(
                clientHolder = clientHolder,
                localConfig = localConfig,
                rawConfigMutator = rawConfigMutator,
                sharedPreferences = prefs,
                appScope = backgroundScope,
                ioDispatcher = StandardTestDispatcher(testScheduler),
                localDeviceIdProvider = { "LOCAL-1" },
                observeConnectionState = false,
            )

        val result = applier.apply { false }
        assertThat(result.isFailure).isTrue()
    }

    /** Review Pass #2 P2 #4: JSON string "true" must not be treated as boolean true. */
    @Test
    fun updateFolderPausesInRawConfig_replacesStringBooleanWithJsonBoolean() {
        val rawConfig =
            buildJsonObject {
                put(
                    "folders",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("id", "a/b")
                                put("paused", "true")
                            },
                        )
                    },
                )
            }

        val updated = updateFolderPausesInRawConfig(rawConfig, mapOf("a/b" to true))
        assertThat(updated).isNotNull()
        val paused = updated!!["folders"]!!.jsonArray[0].jsonObject["paused"] as JsonPrimitive
        assertThat(paused.isString).isFalse()
        assertThat(paused.content).isEqualTo("true")
    }

    /** Review Pass #3 P2 #1: applyAsync() must requeue when Transitioning flips before defer. */
    @Test
    fun applyAsync_requeuesWhenTransitioningLeavesBeforeDefer() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        enableCustomConditions(Constants.PREF_OBJECT_PREFIX_FOLDER + "f1")
        val onlineApi = configApi
        coEvery { onlineApi.getFolders() } returns
            listOf(FolderConfigDto(id = "f1", path = "/tmp/f1", paused = false))
        coEvery { onlineApi.getDevices() } returns emptyList()

        val flakyState = mockk<kotlinx.coroutines.flow.StateFlow<SyncthingConnectionState>>()
        every { flakyState.value } returnsMany
            listOf(
                onlineState, // applyAsync sees Online -> queues & starts drain
                SyncthingConnectionState.Transitioning.Starting, // applyOnce enters Transitioning
                onlineState, // deferOrRequeueIfCurrent sees Online -> must requeue
            ) andThen onlineState // subsequent calls stay Online
        every { clientHolder.connectionState } returns flakyState

        val rawConfigMutator = RawConfigMutator(clientHolder, backgroundScope)
        val applier =
            CustomRunConditionsApplier(
                clientHolder = clientHolder,
                localConfig = localConfig,
                rawConfigMutator = rawConfigMutator,
                sharedPreferences = prefs,
                appScope = backgroundScope,
                ioDispatcher = dispatcher,
                localDeviceIdProvider = { "LOCAL-1" },
                observeConnectionState = false,
            )

        applier.applyAsync { false }
        runCurrent()

        coVerify(exactly = 1) { onlineApi.patchFolder("f1", PatchFolderConfigDto(paused = true)) }
    }

    /** Review Pass #3 P2 #2: RawConfigMutator Online1->Online2 error must retry on Online2. */
    @Test
    fun applyAsync_retriesWhenRawConfigMutatorDetectsOnlineStateReplacement() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        enableCustomConditions(Constants.PREF_OBJECT_PREFIX_FOLDER + "f1")

        val configApi2 = mockk<SyncthingConfigApi>(relaxed = true)
        val onlineState2 =
            SyncthingConnectionState.Online(
                configApi = configApi2,
                dbApi = mockk<SyncthingDbApi>(relaxed = true),
                systemApi = systemApi,
                clusterApi = mockk<SyncthingClusterApi>(relaxed = true),
            )
        connectionState.value = onlineState

        coEvery { configApi.getFolders() } coAnswers {
            // Simulate Online1 replaced by Online2 mid-read.
            connectionState.value = onlineState2
            listOf(FolderConfigDto(id = "f1", path = "/tmp/f1", paused = false))
        }
        coEvery { configApi.getDevices() } returns emptyList()
        coEvery { configApi2.getFolders() } returns
            listOf(FolderConfigDto(id = "f1", path = "/tmp/f1", paused = false))
        coEvery { configApi2.getDevices() } returns emptyList()

        val rawConfigMutator = RawConfigMutator(clientHolder, backgroundScope)
        val applier =
            CustomRunConditionsApplier(
                clientHolder = clientHolder,
                localConfig = localConfig,
                rawConfigMutator = rawConfigMutator,
                sharedPreferences = prefs,
                appScope = backgroundScope,
                ioDispatcher = dispatcher,
                localDeviceIdProvider = { "LOCAL-1" },
                observeConnectionState = false,
            )

        applier.applyAsync { false }
        runCurrent()

        coVerify(exactly = 0) { configApi.patchFolder(any(), any()) }
        coVerify(exactly = 1) { configApi2.patchFolder("f1", PatchFolderConfigDto(paused = true)) }
    }
}
