package com.nutomic.syncthingandroid.http.retrofit

import android.util.Log
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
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
import java.io.IOException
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
class RestApiConfigSyncerBugRegressionTest {

    private val mainDispatcher = StandardTestDispatcher()
    private val connectionState =
        MutableStateFlow<SyncthingConnectionState>(SyncthingConnectionState.Offline)
    private lateinit var clientHolder: SyncthingClientHolder
    private lateinit var folderRepository: FolderRepository
    private lateinit var deviceRepository: DeviceRepository

    private val sampleFolders = listOf(FolderConfigDto(id = "f1", path = "/f1"))
    private val sampleDevices = listOf(DeviceConfigDto(deviceID = "DEV-1", name = "Dev 1"))
    private val localDevice = DeviceConfigDto(deviceID = "LOCAL-1", name = "Local")

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        mockkStatic(Log::class)
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0

        clientHolder = mockk()
        every { clientHolder.connectionState } returns connectionState
        every { clientHolder.onlineOrNull } answers {
            connectionState.value as? SyncthingConnectionState.Online
        }

        folderRepository = mockk()
        deviceRepository = mockk()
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

    /** Verifies R1-Bug1: transient reload failure retries with force=true and delivers result. */
    @Test
    fun sync_retriesTransientFailureWithForceAndDeliversResult() = runTest(mainDispatcher) {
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

        val syncer =
            RestApiConfigSyncer(
                folderRepository = folderRepository,
                deviceRepository = deviceRepository,
                clientHolder = clientHolder,
                appScope = backgroundScope,
                retryDelayMs = 1_000L,
                maxAttempts = 3,
            )

        var deliveredFolders: List<FolderConfigDto>? = null
        var deliveredDevices: List<DeviceConfigDto>? = null
        syncer.sync(forceRefresh = false) { folders, devices ->
            deliveredFolders = folders
            deliveredDevices = devices
        }

        runCurrent()
        assertThat(deliveredFolders).isNull()
        assertThat(forceFlags).containsExactly(false)

        advanceTimeBy(1_000L)
        runCurrent()

        assertThat(forceFlags).containsExactly(false, true).inOrder()
        assertThat(deliveredFolders).isEqualTo(sampleFolders)
        assertThat(deliveredDevices).isEqualTo(sampleDevices)
    }

    /** Verifies R1-Bug1: stops retrying and skips callback after leaving Online. */
    @Test
    fun sync_stopsRetryingAndSkipsCallbackWhenLeavingOnline() = runTest(mainDispatcher) {
        connectionState.value = onlineState()
        coEvery { folderRepository.reloadFolders(any()) } returns
            Result.failure(IOException("offline soon"))
        coEvery { deviceRepository.reloadDevices(any()) } returns Result.success(sampleDevices)

        val syncer =
            RestApiConfigSyncer(
                folderRepository = folderRepository,
                deviceRepository = deviceRepository,
                clientHolder = clientHolder,
                appScope = backgroundScope,
                retryDelayMs = 1_000L,
                maxAttempts = 5,
            )

        var callbackCalls = 0
        syncer.sync(forceRefresh = false) { _, _ -> callbackCalls++ }

        runCurrent()
        coVerify(exactly = 1) { folderRepository.reloadFolders(false) }

        connectionState.value = SyncthingConnectionState.Offline
        advanceTimeBy(10_000L)
        runCurrent()

        coVerify(exactly = 1) { folderRepository.reloadFolders(any()) }
        assertThat(callbackCalls).isEqualTo(0)
    }

    /** Verifies R1-Bug1: newer sync(forceRefresh = true) cancels prior in-flight sync. */
    @Test
    fun sync_newerForceRefreshCancelsPriorInFlightSync() = runTest(mainDispatcher) {
        connectionState.value = onlineState()
        val firstGate = CompletableDeferred<Result<List<FolderConfigDto>>>()
        val secondFolders = listOf(FolderConfigDto(id = "f2", path = "/f2"))
        coEvery { folderRepository.reloadFolders(false) } coAnswers { firstGate.await() }
        coEvery { folderRepository.reloadFolders(true) } returns Result.success(secondFolders)
        coEvery { deviceRepository.reloadDevices(any()) } returns Result.success(sampleDevices)

        val syncer =
            RestApiConfigSyncer(
                folderRepository = folderRepository,
                deviceRepository = deviceRepository,
                clientHolder = clientHolder,
                appScope = backgroundScope,
                retryDelayMs = 1_000L,
                maxAttempts = 3,
            )

        val delivered = mutableListOf<List<FolderConfigDto>>()
        val firstJob = syncer.sync(forceRefresh = false) { folders, _ -> delivered.add(folders) }
        runCurrent()

        val secondJob = syncer.sync(forceRefresh = true) { folders, _ -> delivered.add(folders) }
        runCurrent()

        assertThat(firstJob.isCancelled).isTrue()
        assertThat(secondJob.isCompleted).isTrue()

        firstGate.complete(Result.success(sampleFolders))
        runCurrent()

        assertThat(delivered).containsExactly(secondFolders)
    }
}
