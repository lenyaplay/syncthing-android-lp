package com.nutomic.syncthingandroid.http.retrofit

import android.util.Log
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.SystemStatusDto
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FolderAndDeviceCacheBugRegressionTest {

    private val connectionState =
        MutableStateFlow<SyncthingConnectionState>(SyncthingConnectionState.Offline.Disabled)
    private lateinit var clientHolder: SyncthingClientHolder
    private lateinit var configApi: SyncthingConfigApi
    private lateinit var dbApi: SyncthingDbApi
    private lateinit var systemApi: SyncthingSystemApi
    private lateinit var clusterApi: SyncthingClusterApi
    private lateinit var localConfig: LocalConfigDataSource

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.d(any(), any<String>()) } returns 0

        configApi = mockk(relaxed = true)
        dbApi = mockk(relaxed = true)
        systemApi = mockk(relaxed = true)
        clusterApi = mockk(relaxed = true)
        localConfig = mockk(relaxed = true)
        every { localConfig.configReplaced } returns emptyFlow()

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

    private fun onlineState() =
        SyncthingConnectionState.Online(
            configApi = configApi,
            dbApi = dbApi,
            systemApi = systemApi,
            clusterApi = clusterApi,
        )

    /** Verifies R1 single-flight coalescing: force=false shares 1 GET; force=true starts a new GET. */
    @Test
    fun folderRepository_coalescesConcurrentReloadsAndForceStartsFresh() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        connectionState.value = onlineState()
        val firstGate = CompletableDeferred<List<FolderConfigDto>>()
        val secondList = listOf(FolderConfigDto(id = "f2", path = "/f2"))
        var callCount = 0
        coEvery { configApi.getFolders() } coAnswers {
            callCount++
            if (callCount == 1) firstGate.await() else secondList
        }

        val repo =
            FolderRepository(
                clientHolder = clientHolder,
                localConfig = localConfig,
                appScope = backgroundScope,
                tildeAbsolutePath = "/storage/emulated/0",
                ioDispatcher = dispatcher,
                observeState = false,
            )

        val d1 = async { repo.reloadFolders(force = false) }
        val d2 = async { repo.reloadFolders(force = false) }
        runCurrent()
        assertThat(callCount).isEqualTo(1)

        val dForced = async { repo.reloadFolders(force = true) }
        runCurrent()
        assertThat(callCount).isEqualTo(2)
        assertThat(dForced.await().getOrNull()).isEqualTo(secondList)

        val firstList = listOf(FolderConfigDto(id = "f1", path = "/f1"))
        firstGate.complete(firstList)
        assertThat(d1.await().getOrNull()).isEqualTo(firstList)
        assertThat(d2.await().getOrNull()).isEqualTo(firstList)
        // Superseded older reload must not overwrite the fresher force=true snapshot in cache.
        assertThat(repo.getCachedFolders()).isEqualTo(secondList)
    }

    /** Verifies stale GET cannot overwrite newer updateFolder or configReplaced invalidation. */
    @Test
    fun folderRepository_staleReloadDoesNotOverwriteWriteOrConfigReplaced() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val configReplaced = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        every { localConfig.configReplaced } returns configReplaced
        connectionState.value = onlineState()

        val initialFolder = FolderConfigDto(id = "f1", label = "Old", path = "/f1")
        val updatedFolder = FolderConfigDto(id = "f1", label = "New", path = "/f1")
        val staleGetGate = CompletableDeferred<List<FolderConfigDto>>()
        var getCount = 0
        coEvery { configApi.getFolders() } coAnswers {
            getCount++
            when (getCount) {
                1 -> listOf(initialFolder)
                2 -> staleGetGate.await()
                else -> listOf(updatedFolder)
            }
        }
        coEvery { configApi.replaceFolder(any(), any()) } returns Unit

        val repo =
            FolderRepository(
                clientHolder = clientHolder,
                localConfig = localConfig,
                appScope = backgroundScope,
                tildeAbsolutePath = "/storage/emulated/0",
                ioDispatcher = dispatcher,
                observeState = true,
            )
        runCurrent()
        assertThat(repo.getCachedFolders()).containsExactly(initialFolder)

        val staleReload = async { repo.reloadFolders(force = true) }
        runCurrent()

        assertThat(repo.updateFolder(updatedFolder).isSuccess).isTrue()
        assertThat(repo.getCachedFolders()).containsExactly(updatedFolder)

        staleGetGate.complete(listOf(initialFolder))
        staleReload.await()
        assertThat(repo.getCachedFolders()).containsExactly(updatedFolder)

        // Now verify configReplaced invalidates cache so a stale in-flight GET does not repopulate it.
        val preInvalidationGate = CompletableDeferred<List<FolderConfigDto>>()
        getCount = 0
        coEvery { configApi.getFolders() } coAnswers {
            getCount++
            if (getCount == 1) preInvalidationGate.await() else listOf(updatedFolder)
        }
        val beforeReplace = async { repo.reloadFolders(force = true) }
        runCurrent()

        configReplaced.tryEmit(Unit)
        runCurrent()
        assertThat(repo.getCachedFolders()).containsExactly(updatedFolder)

        preInvalidationGate.complete(listOf(initialFolder))
        beforeReplace.await()
        assertThat(repo.getCachedFolders()).containsExactly(updatedFolder)
    }

    /** Verifies R1 single-flight coalescing for DeviceRepository.reloadDevices and reloadLocalDevice. */
    @Test
    fun deviceRepository_coalescesConcurrentReloadsAndForceStartsFresh() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        connectionState.value = onlineState()
        val devicesGate = CompletableDeferred<List<DeviceConfigDto>>()
        val localGate = CompletableDeferred<DeviceConfigDto>()
        val dev1 = DeviceConfigDto(deviceID = "LOCAL-ID", name = "Local")
        val dev2 = DeviceConfigDto(deviceID = "REMOTE-ID", name = "Remote")
        var devicesCalls = 0
        var localCalls = 0
        coEvery { configApi.getDevices() } coAnswers {
            devicesCalls++
            if (devicesCalls == 1) devicesGate.await() else listOf(dev1, dev2)
        }
        coEvery { systemApi.getStatus() } returns SystemStatusDto(myID = "LOCAL-ID")
        coEvery { configApi.getDevice("LOCAL-ID") } coAnswers {
            localCalls++
            if (localCalls == 1) localGate.await() else dev1
        }

        val repo =
            DeviceRepository(
                clientHolder = clientHolder,
                localConfig = localConfig,
                getCachedLocalDeviceId = { "LOCAL-ID" },
                appScope = backgroundScope,
                ioDispatcher = dispatcher,
                observeState = false,
            )

        val rd1 = async { repo.reloadDevices(force = false) }
        val rd2 = async { repo.reloadDevices(force = false) }
        val rl1 = async { repo.reloadLocalDevice(force = false) }
        val rl2 = async { repo.reloadLocalDevice(force = false) }
        runCurrent()
        assertThat(devicesCalls).isEqualTo(1)
        assertThat(localCalls).isEqualTo(1)

        val rdForced = async { repo.reloadDevices(force = true) }
        val rlForced = async { repo.reloadLocalDevice(force = true) }
        runCurrent()
        assertThat(devicesCalls).isEqualTo(2)
        assertThat(localCalls).isEqualTo(2)
        assertThat(rdForced.await().getOrNull()).containsExactly(dev1, dev2)
        assertThat(rlForced.await().getOrNull()).isEqualTo(dev1)

        devicesGate.complete(listOf(dev1))
        localGate.complete(dev1.copy(name = "Stale"))
        rd1.await()
        rd2.await()
        rl1.await()
        rl2.await()
        // Superseded older reloads must not overwrite the fresher force=true snapshots in cache.
        assertThat(repo.devices.value).containsExactly(dev1, dev2)
        assertThat(repo.localDevice.value).isEqualTo(dev1)
        coVerify(exactly = 2) { configApi.getDevices() }
        coVerify(exactly = 2) { configApi.getDevice("LOCAL-ID") }
    }

    /** Verifies getCachedDevices(false) excludes local device and returns empty when local ID is unknown. */
    @Test
    fun deviceRepository_getCachedDevicesExcludesLocalAndGuardsUnknownLocalId() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        connectionState.value = onlineState()
        val local = DeviceConfigDto(deviceID = "LOCAL-ID", name = "Local")
        val remote = DeviceConfigDto(deviceID = "REMOTE-ID", name = "Remote")
        var cachedLocalId: String? = null
        coEvery { configApi.getDevices() } returns listOf(local, remote)

        val repo =
            DeviceRepository(
                clientHolder = clientHolder,
                localConfig = localConfig,
                getCachedLocalDeviceId = { cachedLocalId },
                appScope = backgroundScope,
                ioDispatcher = dispatcher,
                observeState = false,
            )

        assertThat(repo.reloadDevices().isSuccess).isTrue()
        assertThat(repo.getCachedDevices(includeLocal = true)).containsExactly(local, remote)
        assertThat(repo.getCachedDevices(includeLocal = false)).isEmpty()

        cachedLocalId = "LOCAL-ID"
        assertThat(repo.getCachedDevices(includeLocal = false)).containsExactly(remote)
    }
}
