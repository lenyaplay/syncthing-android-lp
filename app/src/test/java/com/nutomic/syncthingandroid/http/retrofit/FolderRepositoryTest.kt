package com.nutomic.syncthingandroid.http.retrofit

import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.http.retrofit.data.dto.CreateFolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingClusterApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingConfigApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingDbApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingSystemApi
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Before
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

@OptIn(ExperimentalCoroutinesApi::class)
class FolderRepositoryTest {

    private val connectionState =
        MutableStateFlow<SyncthingConnectionState>(SyncthingConnectionState.Offline)
    private lateinit var clientHolder: SyncthingClientHolder
    private lateinit var configApi: SyncthingConfigApi
    private lateinit var dbApi: SyncthingDbApi
    private lateinit var systemApi: SyncthingSystemApi
    private lateinit var clusterApi: SyncthingClusterApi
    private lateinit var localConfig: LocalConfigDataSource

    @Before
    fun setUp() {
        configApi = mockk(relaxed = true)
        dbApi = mockk(relaxed = true)
        systemApi = mockk(relaxed = true)
        clusterApi = mockk(relaxed = true)
        localConfig = mockk(relaxed = true)
        every { localConfig.configReplaced } returns kotlinx.coroutines.flow.emptyFlow()
        clientHolder = mockk()
        every { clientHolder.connectionState } returns connectionState
        every { clientHolder.onlineOrNull } answers {
            connectionState.value as? SyncthingConnectionState.Online
        }
    }

    private fun onlineState() =
        SyncthingConnectionState.Online(
            configApi = configApi,
            dbApi = dbApi,
            systemApi = systemApi,
            clusterApi = clusterApi,
        )

    /** Verifies S1-Bug1: online addFolder rejects duplicate folder ID instead of upserting. */
    @Test
    fun addFolder_onlineDuplicateId_failsWithoutCallingPost() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        connectionState.value = onlineState()
        coEvery { configApi.getFolder("existing") } returns
            FolderConfigDto(id = "existing", path = "/storage/existing")

        val repo =
            FolderRepository(
                clientHolder = clientHolder,
                localConfig = localConfig,
                appScope = backgroundScope,
                tildeAbsolutePath = "/storage/emulated/0",
                ioDispatcher = dispatcher,
            )

        val result = repo.addFolder(CreateFolderConfigDto(id = "existing", path = "/storage/new"))

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()).isInstanceOf(IllegalStateException::class.java)
        coVerify(exactly = 0) { configApi.addFolder(any()) }
    }

    /**
     * Verifies S1-Bug1 & S1-Bug10: online addFolder aborts POST if connectionState transitions
     * between the duplicate-check GET (404) and the POST.
     */
    @Test
    fun addFolder_stateTransitionsBetweenGet404AndPost_abortsWithTransitioning() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        connectionState.value = onlineState()
        val getGate = CompletableDeferred<Unit>()
        coEvery { configApi.getFolder("new-folder") } coAnswers {
            getGate.await()
            throw HttpException(Response.error<Any>(404, "".toResponseBody()))
        }

        val repo =
            FolderRepository(
                clientHolder = clientHolder,
                localConfig = localConfig,
                appScope = backgroundScope,
                tildeAbsolutePath = "/storage/emulated/0",
                ioDispatcher = dispatcher,
            )

        val deferred = async {
            repo.addFolder(CreateFolderConfigDto(id = "new-folder", path = "/storage/new"))
        }
        runCurrent()
        connectionState.value = SyncthingConnectionState.Transitioning.Stopping
        getGate.complete(Unit)

        val result = deferred.await()
        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()).isInstanceOf(SyncthingTransitioningException::class.java)
        coVerify(exactly = 0) { configApi.addFolder(any()) }
    }

    /** Verifies S2-Bug4: getFolders must not fall back to config.xml while Transitioning. */
    @Test
    fun getFolders_whenTransitioning_returnsTransitioningExceptionWithoutFallback() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        connectionState.value = SyncthingConnectionState.Transitioning.Starting
        val trackingLocal = mockk<com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource>(relaxed = true)

        val repo =
            FolderRepository(
                clientHolder = clientHolder,
                localConfig = trackingLocal,
                appScope = backgroundScope,
                tildeAbsolutePath = "/storage/emulated/0",
                ioDispatcher = dispatcher,
            )

        val result = repo.getFolders()

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()).isInstanceOf(SyncthingTransitioningException::class.java)
        coVerify(exactly = 0) { trackingLocal.getFolders() }
    }

    /**
     * Verifies S2-Bug4: if a REST getFolder fails with IOException after state became
     * Transitioning, runRestWithFallback must NOT touch config.xml.
     */
    @Test
    fun getFolder_whenRestFailsAfterTransitioning_doesNotFallbackToXml() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        connectionState.value = onlineState()
        val trackingLocal = mockk<com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource>(relaxed = true)
        coEvery { configApi.getFolder("f1") } coAnswers {
            connectionState.value = SyncthingConnectionState.Transitioning.Stopping
            throw java.io.IOException("connection closed")
        }

        val repo =
            FolderRepository(
                clientHolder = clientHolder,
                localConfig = trackingLocal,
                appScope = backgroundScope,
                tildeAbsolutePath = "/storage/emulated/0",
                ioDispatcher = dispatcher,
            )

        val result = repo.getFolder("f1")

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()).isInstanceOf(SyncthingTransitioningException::class.java)
        coVerify(exactly = 0) { trackingLocal.getFolders() }
    }
}
