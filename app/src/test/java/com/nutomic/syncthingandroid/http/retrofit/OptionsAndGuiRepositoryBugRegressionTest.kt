package com.nutomic.syncthingandroid.http.retrofit

import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.http.retrofit.data.dto.GuiConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.OptionsConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchGuiConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchOptionsConfigDto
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import retrofit2.HttpException
import retrofit2.Response

@OptIn(ExperimentalCoroutinesApi::class)
class OptionsAndGuiRepositoryBugRegressionTest {

    private val connectionState =
        MutableStateFlow<SyncthingConnectionState>(SyncthingConnectionState.Offline.Disabled)
    private lateinit var clientHolder: SyncthingClientHolder
    private lateinit var configApi: SyncthingConfigApi
    private lateinit var dbApi: SyncthingDbApi
    private lateinit var systemApi: SyncthingSystemApi
    private lateinit var clusterApi: SyncthingClusterApi

    @Before
    fun setUp() {
        configApi = mockk(relaxed = true)
        dbApi = mockk(relaxed = true)
        systemApi = mockk(relaxed = true)
        clusterApi = mockk(relaxed = true)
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

    /** Verifies S2-Bug4: OptionsRepository.reloadOptions does not touch XML while Transitioning. */
    @Test
    fun optionsReload_whenTransitioning_returnsTransitioningExceptionWithoutFallback() = runTest {
        connectionState.value = SyncthingConnectionState.Transitioning.Stopping
        val local = mockk<LocalConfigDataSource>(relaxed = true)
        every { local.configReplaced } returns kotlinx.coroutines.flow.emptyFlow()
        val repo = OptionsRepository(clientHolder, local, backgroundScope)
        runCurrent()

        val result = repo.reloadOptions()

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()).isInstanceOf(SyncthingTransitioningException::class.java)
        coVerify(exactly = 0) { local.getOptions() }
    }

    /** Verifies S2-Bug4: GuiRepository.reloadGui does not touch XML while Transitioning. */
    @Test
    fun guiReload_whenTransitioning_returnsTransitioningExceptionWithoutFallback() = runTest {
        connectionState.value = SyncthingConnectionState.Transitioning.Starting
        val local = mockk<LocalConfigDataSource>(relaxed = true)
        every { local.configReplaced } returns kotlinx.coroutines.flow.emptyFlow()
        val repo =
            GuiRepository(
                clientHolder = clientHolder,
                localConfig = local,
                readLocalPassword = { "" },
                writeLocalPassword = {},
                restartService = {},
                appScope = backgroundScope,
                defaultDispatcher = StandardTestDispatcher(testScheduler),
                hashPassword = { it },
            )
        runCurrent()

        val result = repo.reloadGui()

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()).isInstanceOf(SyncthingTransitioningException::class.java)
        coVerify(exactly = 0) { local.getGui() }
    }

    /** Verifies S2-Bug3: concurrent patchOptions prevents stale reloadOptions from overwriting cache. */
    @Test
    fun optionsReload_whenPatchRunsConcurrently_doesNotOverwriteWithStaleData() = runTest {
        connectionState.value = onlineState()
        val local = mockk<LocalConfigDataSource>(relaxed = true)
        every { local.configReplaced } returns kotlinx.coroutines.flow.emptyFlow()
        val callCount = AtomicInteger(0)
        val reloadStarted = CompletableDeferred<Unit>()
        val reloadGate = CompletableDeferred<Unit>()
        coEvery { configApi.getOptions() } coAnswers {
            if (callCount.incrementAndGet() == 1) {
                OptionsConfigDto(localAnnounceEnabled = true, relaysEnabled = true)
            } else {
                reloadStarted.complete(Unit)
                reloadGate.await()
                OptionsConfigDto(localAnnounceEnabled = true, relaysEnabled = true)
            }
        }
        val repo = OptionsRepository(clientHolder, local, backgroundScope)
        runCurrent()
        assertThat(repo.options.value?.relaysEnabled).isTrue()

        coEvery { configApi.patchOptions(any()) } returns Unit
        val reloadDeferred = async { repo.reloadOptions() }
        reloadStarted.await()
        // Concurrent write bumps writeVersion and updates cached value while reload is suspended.
        repo.patchOptions(PatchOptionsConfigDto(relaysEnabled = false))
        assertThat(repo.options.value?.relaysEnabled).isFalse()
        reloadGate.complete(Unit)
        reloadDeferred.await()

        assertThat(repo.options.value?.relaysEnabled).isFalse()
    }

    /** Verifies S2-Bug3: concurrent patchGui prevents stale reloadGui from overwriting cache. */
    @Test
    fun guiReload_whenPatchRunsConcurrently_doesNotOverwriteWithStaleData() = runTest {
        connectionState.value = onlineState()
        val local = mockk<LocalConfigDataSource>(relaxed = true)
        every { local.configReplaced } returns kotlinx.coroutines.flow.emptyFlow()
        val callCount = AtomicInteger(0)
        val reloadStarted = CompletableDeferred<Unit>()
        val reloadGate = CompletableDeferred<Unit>()
        coEvery { configApi.getGui() } coAnswers {
            if (callCount.incrementAndGet() == 1) {
                GuiConfigDto(address = "127.0.0.1:8384", theme = "default")
            } else {
                reloadStarted.complete(Unit)
                reloadGate.await()
                GuiConfigDto(address = "127.0.0.1:8384", theme = "default")
            }
        }
        val repo =
            GuiRepository(
                clientHolder = clientHolder,
                localConfig = local,
                readLocalPassword = { "current-password" },
                writeLocalPassword = {},
                restartService = {},
                appScope = backgroundScope,
                defaultDispatcher = StandardTestDispatcher(testScheduler),
                hashPassword = { it },
            )
        runCurrent()
        assertThat(repo.gui.value?.theme).isEqualTo("default")

        coEvery { configApi.patchGui(any()) } returns Unit
        val reloadDeferred = async { repo.reloadGui() }
        reloadStarted.await()
        repo.patchGui(PatchGuiConfigDto(theme = "dark"))
        assertThat(repo.gui.value?.theme).isEqualTo("dark")
        reloadGate.complete(Unit)
        reloadDeferred.await()

        assertThat(repo.gui.value?.theme).isEqualTo("dark")
        assertThat(repo.webGuiPassword.value).isEqualTo("current-password")
    }

    /** Verifies S2-Bug8: IOException on address PATCH recovers and restarts if config.xml committed. */
    @Test
    fun guiSetPort_onlineIoExceptionAfterCommit_keepsNewAddressAndRestartsService() = runTest {
        connectionState.value = onlineState()
        val local = mockk<LocalConfigDataSource>(relaxed = true)
        every { local.configReplaced } returns kotlinx.coroutines.flow.emptyFlow()
        val restarts = AtomicInteger(0)
        coEvery { configApi.getGui() } returns GuiConfigDto(address = "127.0.0.1:8384")
        coEvery { configApi.patchGui(PatchGuiConfigDto(address = "127.0.0.1:8385")) } throws
            IOException("socket closed on rebind")
        coEvery { local.getGui() } returns Result.success(GuiConfigDto(address = "127.0.0.1:8385"))

        val repo =
            GuiRepository(
                clientHolder = clientHolder,
                localConfig = local,
                readLocalPassword = { "" },
                writeLocalPassword = {},
                restartService = { restarts.incrementAndGet() },
                appScope = backgroundScope,
                defaultDispatcher = StandardTestDispatcher(testScheduler),
                hashPassword = { it },
            )
        runCurrent()

        val result = repo.setPort(8385)

        assertThat(result.isSuccess).isTrue()
        assertThat(repo.gui.value?.address).isEqualTo("127.0.0.1:8385")
        assertThat(restarts.get()).isEqualTo(1)
    }

    /** Verifies S2-Bug8: IOException on address PATCH rolls back if config.xml did NOT commit. */
    @Test
    fun guiSetPort_onlineIoExceptionWithoutCommit_rollsBackAndDoesNotRestart() = runTest {
        connectionState.value = onlineState()
        val local = mockk<LocalConfigDataSource>(relaxed = true)
        every { local.configReplaced } returns kotlinx.coroutines.flow.emptyFlow()
        val restarts = AtomicInteger(0)
        coEvery { configApi.getGui() } returns GuiConfigDto(address = "127.0.0.1:8384")
        coEvery { configApi.patchGui(PatchGuiConfigDto(address = "127.0.0.1:8385")) } throws
            IOException("connection refused")
        coEvery { local.getGui() } returns Result.success(GuiConfigDto(address = "127.0.0.1:8384"))

        val repo =
            GuiRepository(
                clientHolder = clientHolder,
                localConfig = local,
                readLocalPassword = { "" },
                writeLocalPassword = {},
                restartService = { restarts.incrementAndGet() },
                appScope = backgroundScope,
                defaultDispatcher = StandardTestDispatcher(testScheduler),
                hashPassword = { it },
            )
        runCurrent()

        val result = repo.setPort(8385)

        assertThat(result.isFailure).isTrue()
        assertThat(repo.gui.value?.address).isEqualTo("127.0.0.1:8384")
        assertThat(restarts.get()).isEqualTo(0)
    }

    /**
     * Verifies P1-Bug3: when _gui cache is null and config.xml already has the requested address,
     * an IOException on PATCH must not be treated as committed or trigger restartService().
     */
    @Test
    fun guiPatch_whenCacheNullAndConfigAlreadyMatches_ioExceptionDoesNotFalseCommit() = runTest {
        connectionState.value = onlineState()
        val local = mockk<LocalConfigDataSource>(relaxed = true)
        every { local.configReplaced } returns kotlinx.coroutines.flow.emptyFlow()
        val restarts = AtomicInteger(0)
        coEvery { configApi.getGui() } throws IOException("initial load failed")
        coEvery { local.getGui() } returns Result.success(GuiConfigDto(address = "127.0.0.1:8384"))
        coEvery { configApi.patchGui(PatchGuiConfigDto(address = "127.0.0.1:8384")) } throws
            IOException("connection refused")

        val repo =
            GuiRepository(
                clientHolder = clientHolder,
                localConfig = local,
                readLocalPassword = { "" },
                writeLocalPassword = {},
                restartService = { restarts.incrementAndGet() },
                appScope = backgroundScope,
                defaultDispatcher = StandardTestDispatcher(testScheduler),
                hashPassword = { it },
            )
        // Force _gui back to null by failing both REST and local on initial reload
        coEvery { local.getGui() } returns Result.failure(IOException("unavailable"))
        runCurrent()
        assertThat(repo.gui.value).isNull()

        // Now local config already holds 127.0.0.1:8384 before the PATCH is issued.
        coEvery { local.getGui() } returns Result.success(GuiConfigDto(address = "127.0.0.1:8384"))
        val result = repo.patchGui(PatchGuiConfigDto(address = "127.0.0.1:8384"))

        assertThat(result.isFailure).isTrue()
        assertThat(restarts.get()).isEqualTo(0)
    }

    /**
     * Verifies 2.5: when _gui cache is null and local config.xml is unavailable, patchGui(address)
     * queries live configApi.getGui() so an actual port change still triggers restartService().
     */
    @Test
    fun guiPatch_whenCacheNullAndLocalUnavailable_readsLiveAddressAndRestarts() = runTest {
        connectionState.value = onlineState()
        val local = mockk<LocalConfigDataSource>(relaxed = true)
        every { local.configReplaced } returns kotlinx.coroutines.flow.emptyFlow()
        val restarts = AtomicInteger(0)
        val getGuiCalls = AtomicInteger(0)
        coEvery { configApi.getGui() } coAnswers {
            if (getGuiCalls.incrementAndGet() == 1) {
                throw IOException("initial reload failed")
            } else {
                GuiConfigDto(address = "127.0.0.1:8384")
            }
        }
        coEvery { local.getGui() } returns Result.failure(IOException("config.xml unreadable"))
        coEvery { configApi.patchGui(PatchGuiConfigDto(address = "127.0.0.1:8385")) } returns Unit

        val repo =
            GuiRepository(
                clientHolder = clientHolder,
                localConfig = local,
                readLocalPassword = { "" },
                writeLocalPassword = {},
                restartService = { restarts.incrementAndGet() },
                appScope = backgroundScope,
                defaultDispatcher = StandardTestDispatcher(testScheduler),
                hashPassword = { it },
            )
        runCurrent()
        assertThat(repo.gui.value).isNull()

        val result = repo.patchGui(PatchGuiConfigDto(address = "127.0.0.1:8385"))

        assertThat(result.isSuccess).isTrue()
        assertThat(restarts.get()).isEqualTo(1)
        coVerify(exactly = 2) { configApi.getGui() }
    }

    /**
     * Guards Review Bug #3: a stale reloadOptions() started under Online(A) must not overwrite
     * newer options loaded under Online(B).
     */
    @Test
    fun optionsReload_fromStaleOnlineState_doesNotOverwriteNewerState() = runTest {
        val configApiA = mockk<SyncthingConfigApi>(relaxed = true)
        val configApiB = mockk<SyncthingConfigApi>(relaxed = true)
        val systemApiA = mockk<SyncthingSystemApi>(relaxed = true)
        val systemApiB = mockk<SyncthingSystemApi>(relaxed = true)
        val onlineA = SyncthingConnectionState.Online(configApiA, dbApi, systemApiA, clusterApi)
        val onlineB = SyncthingConnectionState.Online(configApiB, dbApi, systemApiB, clusterApi)
        val local = mockk<LocalConfigDataSource>(relaxed = true)
        every { local.configReplaced } returns kotlinx.coroutines.flow.emptyFlow()

        val staleStarted = CompletableDeferred<Unit>()
        val staleGate = CompletableDeferred<Unit>()
        coEvery { configApiA.getOptions() } coAnswers {
            staleStarted.complete(Unit)
            staleGate.await()
            OptionsConfigDto(localAnnounceEnabled = true)
        }
        coEvery { configApiB.getOptions() } returns OptionsConfigDto(localAnnounceEnabled = false)

        connectionState.value = onlineA
        val repo = OptionsRepository(clientHolder, local, backgroundScope)
        val externalReload = async { repo.reloadOptions() }
        runCurrent()
        staleStarted.await()

        connectionState.value = SyncthingConnectionState.Transitioning.Restarting
        runCurrent()
        connectionState.value = onlineB
        runCurrent()
        assertThat(repo.options.value?.localAnnounceEnabled).isFalse()

        staleGate.complete(Unit)
        externalReload.await()
        runCurrent()

        assertThat(repo.options.value?.localAnnounceEnabled).isFalse()
        assertThat(repo.syncedConnectionState.value).isSameInstanceAs(onlineB)
    }

    /**
     * Guards Review Bug #7: a successful getStatus().urVersionMax must not be discarded just
     * because getOptions() failed.
     */
    @Test
    fun optionsReload_whenGetOptionsFails_preservesSuccessfulUrVersionMax() = runTest {
        val local = mockk<LocalConfigDataSource>(relaxed = true)
        every { local.configReplaced } returns kotlinx.coroutines.flow.emptyFlow()
        val statusStarted = CompletableDeferred<Unit>()
        val errorBody = "forbidden".toResponseBody("text/plain".toMediaType())
        coEvery { systemApi.getStatus() } coAnswers {
            statusStarted.complete(Unit)
            SystemStatusDto(urVersionMax = 4)
        }
        coEvery { configApi.getOptions() } coAnswers {
            statusStarted.await()
            throw HttpException(Response.error<Any>(403, errorBody))
        }

        connectionState.value = onlineState()
        val repo = OptionsRepository(clientHolder, local, backgroundScope)
        runCurrent()

        assertThat(repo.urVersionMax.value).isEqualTo(4)
        assertThat(repo.syncedConnectionState.value).isNull()
    }
}
