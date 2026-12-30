package com.nutomic.syncthingandroid.http.retrofit

import android.util.Log
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.http.retrofit.data.dto.CreateDeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.CreateFolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DiscoveredDeviceDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.GuiConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.OptionsConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchDeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchGuiConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchOptionsConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingClusterApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingConfigApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingDbApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingSystemApi
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceRepositoryTest {

    private val connectionState =
        MutableStateFlow<SyncthingConnectionState>(SyncthingConnectionState.Offline)
    private lateinit var clientHolder: SyncthingClientHolder
    private lateinit var configApi: SyncthingConfigApi
    private lateinit var systemApi: SyncthingSystemApi
    private lateinit var dbApi: SyncthingDbApi
    private lateinit var clusterApi: SyncthingClusterApi
    private lateinit var localConfig: FakeLocalConfigDataSource

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0

        configApi = mockk(relaxed = true)
        systemApi = mockk(relaxed = true)
        dbApi = mockk(relaxed = true)
        clusterApi = mockk(relaxed = true)
        localConfig = FakeLocalConfigDataSource()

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

    @Test
    fun deleteDevice_doesNotMutateConfigXmlIfStateTransitionsDuringLocalIdResolution() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var cachedLocalId: String? = null
        val repo =
            DeviceRepository(
                clientHolder = clientHolder,
                localConfig = localConfig,
                getCachedLocalDeviceId = { cachedLocalId },
                cacheLocalDeviceId = { cachedLocalId = it },
                resolveOfflineLocalDeviceId = {
                    // Simulate slow native device-id lookup while state transitions away from Offline.
                    connectionState.value = SyncthingConnectionState.Transitioning.Starting
                    "LOCAL-ID"
                },
                appScope = backgroundScope,
                ioDispatcher = dispatcher,
            )

        val deleteResult = repo.deleteDevice("REMOTE-ID")

        assertThat(deleteResult.isFailure).isTrue()
        assertThat(deleteResult.exceptionOrNull())
            .isInstanceOf(SyncthingTransitioningException::class.java)
        assertThat(localConfig.deletedDeviceIds).isEmpty()
    }

    @Test
    fun updateDevice_guardsConcurrentReloadWhenLocalDeviceCacheIsNull() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val oldLocal = DeviceConfigDto(deviceID = "LOCAL-ID", name = "OldName")
        val newLocal = DeviceConfigDto(deviceID = "LOCAL-ID", name = "NewName")
        val getGate = CompletableDeferred<Unit>()

        localConfig.devices = mutableListOf(oldLocal)
        localConfig.onGetDevices = { getGate.await() }

        val repo =
            DeviceRepository(
                clientHolder = clientHolder,
                localConfig = localConfig,
                getCachedLocalDeviceId = { "LOCAL-ID" },
                appScope = backgroundScope,
                ioDispatcher = dispatcher,
            )

        // Start reloadLocalDevice() while _localDevice.value is still null; pause it on GET.
        val reloadDeferred = async { repo.reloadLocalDevice() }
        runCurrent()
        assertThat(repo.localDevice.value).isNull()

        // Run updateDevice() for local device while reload is in-flight and cache is null.
        val updateResult = repo.updateDevice(newLocal)
        assertThat(updateResult.isSuccess).isTrue()
        assertThat(repo.localDevice.value).isEqualTo(newLocal)

        // Unblock stale GET and ensure it does NOT overwrite newLocal with oldLocal.
        getGate.complete(Unit)
        reloadDeferred.await()
        assertThat(repo.localDevice.value).isEqualTo(newLocal)
    }

    @Test
    fun updateDevice_rollsBackNullLocalDeviceCacheOnFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val updated = DeviceConfigDto(deviceID = "LOCAL-ID", name = "Broken")
        val writeGate = CompletableDeferred<Unit>()
        localConfig.onUpdateDevice = { writeGate.await() }
        localConfig.updateDeviceResult = Result.failure(IOException("disk full"))

        val repo =
            DeviceRepository(
                clientHolder = clientHolder,
                localConfig = localConfig,
                getCachedLocalDeviceId = { "LOCAL-ID" },
                appScope = backgroundScope,
                ioDispatcher = dispatcher,
            )
        assertThat(repo.localDevice.value).isNull()

        val updateDeferred = async { repo.updateDevice(updated) }
        runCurrent()
        // Optimistic update applied even though cache started as null.
        assertThat(repo.localDevice.value).isEqualTo(updated)

        writeGate.complete(Unit)
        val result = updateDeferred.await()
        assertThat(result.isFailure).isTrue()
        assertThat(repo.localDevice.value).isNull()
    }

    @Test
    fun refreshDiscoveredDevices_ignoresOutOfOrderStaleResponse() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val firstGate = CompletableDeferred<Map<String, DiscoveredDeviceDto>>()
        val secondResult = mapOf("DEV-NEW" to DiscoveredDeviceDto(listOf("tcp://10.0.0.2:22000")))
        var callCount = 0
        coEvery { systemApi.getDiscoveredDevices() } coAnswers {
            callCount++
            when (callCount) {
                1 -> emptyMap() // init Online collector
                2 -> firstGate.await() // slow older refresh
                else -> secondResult // fast newer refresh
            }
        }
        coEvery { configApi.getDevice("LOCAL-ID") } returns DeviceConfigDto(deviceID = "LOCAL-ID")

        val repo =
            DeviceRepository(
                clientHolder = clientHolder,
                localConfig = localConfig,
                getCachedLocalDeviceId = { "LOCAL-ID" },
                appScope = backgroundScope,
                ioDispatcher = dispatcher,
            )
        connectionState.value = onlineState()
        runCurrent()

        val slowOlder = async { repo.refreshDiscoveredDevices() }
        runCurrent()
        val fastNewer = async { repo.refreshDiscoveredDevices() }
        runCurrent()

        assertThat(fastNewer.await().isSuccess).isTrue()
        assertThat(repo.discoveredDevices.value).isEqualTo(secondResult)

        // Complete slow older call with stale data — must NOT overwrite secondResult.
        firstGate.complete(mapOf("DEV-STALE" to DiscoveredDeviceDto(listOf("tcp://10.0.0.1:22000"))))
        slowOlder.await()

        assertThat(repo.discoveredDevices.value).isEqualTo(secondResult)
    }

    private class FakeLocalConfigDataSource : LocalConfigDataSource {
        private val _configReplaced =
            MutableSharedFlow<Unit>(
                extraBufferCapacity = 1,
                onBufferOverflow = BufferOverflow.DROP_OLDEST,
            )
        override val configReplaced: Flow<Unit> = _configReplaced.asSharedFlow()

        var devices: MutableList<DeviceConfigDto> = mutableListOf()
        var onGetDevices: (suspend () -> Unit)? = null
        var onUpdateDevice: (suspend () -> Unit)? = null
        var updateDeviceResult: Result<Unit> = Result.success(Unit)
        val deletedDeviceIds = mutableListOf<String>()

        override suspend fun getOptions(): Result<OptionsConfigDto> =
            Result.success(OptionsConfigDto())

        override suspend fun patchOptions(patch: PatchOptionsConfigDto): Result<Unit> =
            Result.success(Unit)

        override suspend fun getGui(): Result<GuiConfigDto> = Result.success(GuiConfigDto())

        override suspend fun patchGui(patch: PatchGuiConfigDto): Result<Unit> = Result.success(Unit)

        override suspend fun getDevices(): Result<List<DeviceConfigDto>> {
            onGetDevices?.invoke()
            return Result.success(devices.toList())
        }

        override suspend fun patchDevice(
            deviceId: String,
            patch: PatchDeviceConfigDto,
        ): Result<Unit> = Result.success(Unit)

        override suspend fun getFolders(): Result<List<FolderConfigDto>> =
            Result.success(emptyList())

        override suspend fun addFolder(folder: CreateFolderConfigDto): Result<Unit> =
            Result.success(Unit)

        override suspend fun updateFolder(folder: FolderConfigDto): Result<Unit> =
            Result.success(Unit)

        override suspend fun deleteFolder(folderId: String): Result<Unit> = Result.success(Unit)

        override suspend fun addDevice(device: CreateDeviceConfigDto): Result<Unit> =
            Result.success(Unit)

        override suspend fun updateDevice(device: DeviceConfigDto): Result<Unit> {
            onUpdateDevice?.invoke()
            if (updateDeviceResult.isFailure) return updateDeviceResult
            devices.removeAll { it.deviceID == device.deviceID }
            devices += device
            return Result.success(Unit)
        }

        override suspend fun deleteDevice(deviceId: String): Result<Unit> {
            deletedDeviceIds += deviceId
            devices.removeAll { it.deviceID == deviceId }
            return Result.success(Unit)
        }
    }
}
