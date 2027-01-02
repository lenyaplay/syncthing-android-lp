package com.nutomic.syncthingandroid.http.retrofit

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchFolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.VersioningDto
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingClusterApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingConfigApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingDbApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingSystemApi
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.util.ConfigXml
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Field
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class VersioningCleanupManagerBugRegressionTest {
    @get:Rule val tempFolder = TemporaryFolder()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
    private val connectionState =
        MutableStateFlow<SyncthingConnectionState>(SyncthingConnectionState.Offline.Disabled)
    private val configReplaced = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private lateinit var clientHolder: SyncthingClientHolder
    private lateinit var configApi: SyncthingConfigApi
    private lateinit var onlineState: SyncthingConnectionState.Online
    private lateinit var localConfig: LocalConfigDataSource
    private lateinit var prefs: SharedPreferences
    private lateinit var prefStore: MutableMap<String, Any?>
    private val commitResult = AtomicBoolean(true)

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
        onlineState =
            SyncthingConnectionState.Online(
                configApi = configApi,
                dbApi = mockk<SyncthingDbApi>(relaxed = true),
                systemApi = mockk<SyncthingSystemApi>(relaxed = true),
                clusterApi = mockk<SyncthingClusterApi>(relaxed = true),
            )
        localConfig = mockk(relaxed = true)
        every { localConfig.configReplaced } returns configReplaced

        prefStore = LinkedHashMap()
        commitResult.set(true)
        prefs = createInMemoryPrefs(prefStore, commitResult)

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

    private fun createInMemoryPrefs(
        store: MutableMap<String, Any?>,
        commitSucceeds: AtomicBoolean,
    ): SharedPreferences {
        val prefs = mockk<SharedPreferences>()
        every { prefs.getInt(any(), any()) } answers {
            (store[firstArg<String>()] as? Int) ?: secondArg()
        }
        every { prefs.getString(any(), any()) } answers {
            (store[firstArg<String>()] as? String) ?: secondArg()
        }
        every { prefs.edit() } answers {
            val pendingOps = ArrayList<() -> Unit>()
            val editor = mockk<SharedPreferences.Editor>()
            every { editor.putInt(any(), any()) } answers {
                val k = firstArg<String>()
                val v = secondArg<Int>()
                pendingOps.add { store[k] = v }
                editor
            }
            every { editor.putString(any(), any()) } answers {
                val k = firstArg<String>()
                val v = secondArg<String?>()
                pendingOps.add {
                    if (v == null) store.remove(k) else store[k] = v
                }
                editor
            }
            every { editor.remove(any()) } answers {
                val k = firstArg<String>()
                pendingOps.add { store.remove(k) }
                editor
            }
            every { editor.commit() } answers {
                if (commitSucceeds.get()) {
                    pendingOps.forEach { it() }
                    true
                } else {
                    false
                }
            }
            every { editor.apply() } answers {
                if (commitSucceeds.get()) pendingOps.forEach { it() }
            }
            editor
        }
        return prefs
    }

    /** Review bug #1: exportConfig during the 10s window must restore config.xml and clear pref. */
    @Test
    fun restorePendingForStoppedBinaryBlocking_restoresIntervalsAndClearsPending() {
        prefStore[Constants.PREF_PENDING_VERSIONING_CLEANUP_RESTORE] =
            json.encodeToString(mapOf("f1" to 7200))
        connectionState.value = SyncthingConnectionState.Transitioning.Restarting
        var capturedUpdates: Map<String, Int>? = null
        coEvery {
            localConfig.applyVersioningCleanupIntervalsAtomic(any(), any())
        } answers {
            val diffProvider = secondArg<(List<FolderConfigDto>) -> Map<String, Int>>()
            capturedUpdates =
                diffProvider(
                    listOf(
                        FolderConfigDto(
                            id = "f1",
                            path = "/tmp/f1",
                            versioning = VersioningDto(type = "trashcan", cleanupIntervalS = 2),
                        ),
                    ),
                )
            Result.success(true)
        }

        val manager =
            VersioningCleanupManager(
                clientHolder = clientHolder,
                localConfig = localConfig,
                rawConfigMutator = RawConfigMutator(clientHolder, mockk(relaxed = true)),
                sharedPreferences = prefs,
                json = json,
                appScope = mockk(relaxed = true),
                observeState = false,
            )

        val error = manager.restorePendingForStoppedBinaryBlocking()

        assertThat(error).isNull()
        assertThat(capturedUpdates).containsExactly("f1", 7200)
        assertThat(prefStore.containsKey(Constants.PREF_PENDING_VERSIONING_CLEANUP_RESTORE))
            .isFalse()
    }

    /** Review bug #2: offline restore must re-read prefs inside diffProvider after config replace. */
    @Test
    fun restorePendingOffline_rereadsPendingAndSkipsStaleAfterConfigReplace() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        prefStore[Constants.PREF_PENDING_VERSIONING_CLEANUP_RESTORE] =
            json.encodeToString(mapOf("f1" to 3600))
        connectionState.value = SyncthingConnectionState.Offline.Disabled

        val enteredApply = CompletableDeferred<Unit>()
        val proceedApply = CompletableDeferred<Unit>()
        var capturedUpdates: Map<String, Int>? = null
        coEvery {
            localConfig.applyVersioningCleanupIntervalsAtomic(any(), any())
        } coAnswers {
            enteredApply.complete(Unit)
            proceedApply.await()
            val canWrite = firstArg<() -> Boolean>()
            val diffProvider = secondArg<(List<FolderConfigDto>) -> Map<String, Int>>()
            if (!canWrite()) {
                Result.success(false)
            } else {
                capturedUpdates =
                    diffProvider(
                        listOf(
                            FolderConfigDto(
                                id = "f1",
                                path = "/tmp/f1",
                                versioning =
                                    VersioningDto(type = "trashcan", cleanupIntervalS = 2),
                            ),
                        ),
                    )
                Result.success(true)
            }
        }

        val manager =
            VersioningCleanupManager(
                clientHolder = clientHolder,
                localConfig = localConfig,
                rawConfigMutator = RawConfigMutator(clientHolder, backgroundScope),
                sharedPreferences = prefs,
                json = json,
                appScope = backgroundScope,
                ioDispatcher = dispatcher,
                observeState = false,
            )

        val job = launch { manager.restorePendingOffline() }
        runCurrent()
        enteredApply.await()

        // Simulate importConfig replacing config.xml and clearing pending pref synchronously.
        manager.invalidatePendingForReplacedConfig()
        proceedApply.complete(Unit)
        job.join()

        assertThat(capturedUpdates).isNull()
    }

    /** Review bug #3: invalidatePendingForReplacedConfig must clear pref synchronously. */
    @Test
    fun invalidatePendingForReplacedConfig_clearsPendingSynchronously() {
        prefStore[Constants.PREF_PENDING_VERSIONING_CLEANUP_RESTORE] =
            json.encodeToString(mapOf("f1" to 3600))

        val manager =
            VersioningCleanupManager(
                clientHolder = clientHolder,
                localConfig = localConfig,
                rawConfigMutator = RawConfigMutator(clientHolder, mockk(relaxed = true)),
                sharedPreferences = prefs,
                json = json,
                appScope = mockk(relaxed = true),
                observeState = false,
            )

        manager.invalidatePendingForReplacedConfig()

        assertThat(prefStore.containsKey(Constants.PREF_PENDING_VERSIONING_CLEANUP_RESTORE))
            .isFalse()
    }

    /**
     * Round 2 review regression: a delayed async configReplaced emission after synchronous
     * invalidatePendingForReplacedConfig() must NOT wipe the next online session's pending map.
     */
    @Test
    fun staleConfigReplacedEmission_doesNotWipeNextSessionPendingRestore() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        prefStore[Constants.PREF_PENDING_VERSIONING_CLEANUP_RESTORE] =
            json.encodeToString(mapOf("old-folder" to 3600))
        coEvery { configApi.getFolders() } returns
            listOf(
                FolderConfigDto(
                    id = "f1",
                    path = "/tmp/f1",
                    versioning = VersioningDto(type = "trashcan", cleanupIntervalS = 3600),
                ),
            )
        coEvery { configApi.patchFolder("f1", any<PatchFolderConfigDto>()) } returns Unit

        val manager =
            VersioningCleanupManager(
                clientHolder = clientHolder,
                localConfig = localConfig,
                rawConfigMutator = RawConfigMutator(clientHolder, backgroundScope),
                sharedPreferences = prefs,
                json = json,
                appScope = backgroundScope,
                ioDispatcher = dispatcher,
                cleanupEveryNStarts = 1,
                cleanupWindowMs = 10_000L,
                observeState = true,
            )

        // Sync invalidation runs during extractImportedConfig(); async emission arrives later.
        manager.invalidatePendingForReplacedConfig()
        assertThat(prefStore.containsKey(Constants.PREF_PENDING_VERSIONING_CLEANUP_RESTORE))
            .isFalse()

        // Next session starts and lowers f1 before the async configReplaced event is delivered.
        connectionState.value = onlineState
        runCurrent()
        val rawBefore = prefStore[Constants.PREF_PENDING_VERSIONING_CLEANUP_RESTORE] as? String
        assertThat(rawBefore).isNotNull()

        // Delayed async emission from the already-handled import arrives.
        configReplaced.emit(Unit)
        runCurrent()

        val rawAfter = prefStore[Constants.PREF_PENDING_VERSIONING_CLEANUP_RESTORE] as? String
        assertThat(rawAfter).isEqualTo(rawBefore)
        assertThat(json.decodeFromString<Map<String, Int>>(rawAfter!!))
            .containsExactly("f1", 3600)
    }

    /** Review bug #4: resolvedIds must be persisted with NonCancellable on CancellationException. */
    @Test
    fun restorePendingOnline_persistsResolvedIdsOnCancellationException() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        connectionState.value = onlineState
        prefStore[Constants.PREF_PENDING_VERSIONING_CLEANUP_RESTORE] =
            json.encodeToString(mapOf("f1" to 3600, "f2" to 7200))

        coEvery { configApi.getFolders() } returns
            listOf(
                FolderConfigDto(
                    id = "f1",
                    path = "/tmp/f1",
                    versioning = VersioningDto(type = "trashcan", cleanupIntervalS = 2),
                ),
                FolderConfigDto(
                    id = "f2",
                    path = "/tmp/f2",
                    versioning = VersioningDto(type = "trashcan", cleanupIntervalS = 2),
                ),
            )
        val scopeToCancel = kotlinx.coroutines.CoroutineScope(dispatcher + kotlinx.coroutines.SupervisorJob())
        coEvery { configApi.patchFolder("f1", any<PatchFolderConfigDto>()) } returns Unit
        coEvery { configApi.patchFolder("f2", any<PatchFolderConfigDto>()) } answers {
            scopeToCancel.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
            throw CancellationException("cancelled")
        }

        val manager =
            VersioningCleanupManager(
                clientHolder = clientHolder,
                localConfig = localConfig,
                rawConfigMutator = RawConfigMutator(clientHolder, scopeToCancel),
                sharedPreferences = prefs,
                json = json,
                appScope = scopeToCancel,
                ioDispatcher = dispatcher,
                observeState = false,
            )

        val thrown =
            try {
                manager.handleOnlineSession(onlineState)
                null
            } catch (e: CancellationException) {
                e
            }

        assertThat(thrown).isNotNull()
        val remainingRaw = prefStore[Constants.PREF_PENDING_VERSIONING_CLEANUP_RESTORE] as? String
        assertThat(remainingRaw).isNotNull()
        val remaining = json.decodeFromString<Map<String, Int>>(remainingRaw!!)
        assertThat(remaining).containsExactly("f2", 7200)
    }

    /** Review bug #5: failed start-counter commit must abort lowering instead of firing every start. */
    @Test
    fun handleOnlineSession_abortsLoweringWhenStartCounterCommitFails() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        connectionState.value = onlineState
        prefStore[Constants.PREF_APP_START_COUNTER] = 9
        commitResult.set(false)

        val manager =
            VersioningCleanupManager(
                clientHolder = clientHolder,
                localConfig = localConfig,
                rawConfigMutator = RawConfigMutator(clientHolder, backgroundScope),
                sharedPreferences = prefs,
                json = json,
                appScope = backgroundScope,
                ioDispatcher = dispatcher,
                observeState = false,
            )

        manager.handleOnlineSession(onlineState)

        coVerify(exactly = 0) { configApi.getFolders() }
        coVerify(exactly = 0) { configApi.patchFolder(any(), any<PatchFolderConfigDto>()) }
    }

    /** Review bug #6: lastHandledOnline must be cleared on Offline/Transitioning so Online isn't pinned. */
    @Test
    fun connectionStateObserver_clearsLastHandledOnlineOnOffline() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val getFoldersCalls = AtomicInteger(0)
        coEvery { configApi.getFolders() } answers {
            getFoldersCalls.incrementAndGet()
            emptyList()
        }

        VersioningCleanupManager(
            clientHolder = clientHolder,
            localConfig = localConfig,
            rawConfigMutator = RawConfigMutator(clientHolder, backgroundScope),
            sharedPreferences = prefs,
            json = json,
            appScope = backgroundScope,
            ioDispatcher = dispatcher,
            cleanupEveryNStarts = 1,
            observeState = true,
        )
        runCurrent()

        connectionState.value = onlineState
        runCurrent()
        assertThat(getFoldersCalls.get()).isEqualTo(1)

        connectionState.value = SyncthingConnectionState.Offline.Disabled
        runCurrent()

        // Re-emitting the same Online instance only runs again if lastHandledOnline was cleared.
        connectionState.value = onlineState
        runCurrent()
        assertThat(getFoldersCalls.get()).isEqualTo(2)
    }

    /** Review bug #7: ignore non-element <?folder?> nodes, whitespace type, and nested cleanupIntervalS. */
    @Test
    fun applyVersioningCleanupIntervals_handlesPiWhitespaceTypeAndNestedElement() {
        val filesDir: File = tempFolder.newFolder("files")
        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns filesDir
        every { context.applicationContext } returns context

        val xml =
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <configuration version="37">
                <?folder id="pi"?>
                <folder id="ws" path="/tmp/ws">
                    <versioning type="   ">
                        <cleanupIntervalS>2</cleanupIntervalS>
                    </versioning>
                </folder>
                <folder id="nested" path="/tmp/nested">
                    <versioning type="trashcan">
                        <custom><cleanupIntervalS>999</cleanupIntervalS></custom>
                    </versioning>
                </folder>
            </configuration>
            """
                .trimIndent()
        File(filesDir, "config.xml").writeText(xml, Charsets.UTF_8)

        val configXml = ConfigXml(context)
        configXml.loadConfigReadOnly()
        val changed =
            configXml.applyVersioningCleanupIntervals(
                mapOf("pi" to 3600, "ws" to 3600, "nested" to 7200),
            )

        assertThat(changed).isTrue()
        val docField: Field = ConfigXml::class.java.getDeclaredField("mConfig")
        docField.isAccessible = true
        val doc = docField.get(configXml) as org.w3c.dom.Document
        val folders = doc.documentElement.getElementsByTagName("folder")
        // "ws" must remain untouched (2)
        val wsCleanup =
            (folders.item(0) as org.w3c.dom.Element)
                .getElementsByTagName("cleanupIntervalS")
                .item(0)
                .textContent
        assertThat(wsCleanup).isEqualTo("2")
        // "nested": <custom><cleanupIntervalS> must stay 999, direct child must be created as 7200
        val nestedVersioning =
            (folders.item(1) as org.w3c.dom.Element)
                .getElementsByTagName("versioning")
                .item(0) as org.w3c.dom.Element
        val customCleanup =
            (nestedVersioning.getElementsByTagName("custom").item(0) as org.w3c.dom.Element)
                .getElementsByTagName("cleanupIntervalS")
                .item(0)
                .textContent
        assertThat(customCleanup).isEqualTo("999")
        var directCleanup: String? = null
        val children = nestedVersioning.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            if (child.nodeType == org.w3c.dom.Node.ELEMENT_NODE && child.nodeName == "cleanupIntervalS") {
                directCleanup = child.textContent
            }
        }
        assertThat(directCleanup).isEqualTo("7200")
    }
}
