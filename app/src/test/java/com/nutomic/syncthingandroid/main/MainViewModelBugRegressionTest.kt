package com.nutomic.syncthingandroid.main

import android.util.Log
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.http.retrofit.OptionsRepository
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder
import com.nutomic.syncthingandroid.http.retrofit.SyncthingConnectionState
import com.nutomic.syncthingandroid.http.retrofit.data.dto.OptionsConfigDto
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelBugRegressionTest {

    private val testDispatcher = StandardTestDispatcher()
    private val connectionState =
        MutableStateFlow<SyncthingConnectionState>(SyncthingConnectionState.Offline.Disabled)
    private val optionsFlow = MutableStateFlow<OptionsConfigDto?>(null)
    private val urVersionMaxFlow = MutableStateFlow<Int?>(null)
    private val syncedConnectionStateFlow = MutableStateFlow<SyncthingConnectionState?>(null)

    private lateinit var optionsRepository: OptionsRepository
    private lateinit var clientHolder: SyncthingClientHolder

    private val firstInstallTime = 1_000L
    private val afterDelayNow = firstInstallTime + TimeUnit.DAYS.toMillis(4)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        mockkStatic(Log::class)
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0

        optionsRepository = mockk(relaxed = true)
        every { optionsRepository.options } returns optionsFlow
        every { optionsRepository.urVersionMax } returns urVersionMaxFlow
        every { optionsRepository.syncedConnectionState } returns syncedConnectionStateFlow

        clientHolder = mockk()
        every { clientHolder.connectionState } returns connectionState
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
        Dispatchers.resetMain()
    }

    private fun newOnlineState(): SyncthingConnectionState.Online =
        SyncthingConnectionState.Online(
            configApi = mockk<SyncthingConfigApi>(relaxed = true),
            dbApi = mockk<SyncthingDbApi>(relaxed = true),
            systemApi = mockk<SyncthingSystemApi>(relaxed = true),
            clusterApi = mockk<SyncthingClusterApi>(relaxed = true),
        )

    private fun createVm() =
        MainViewModel(
            optionsRepository = optionsRepository,
            clientHolder = clientHolder,
            firstInstallTimeMs = firstInstallTime,
            nowMs = { afterDelayNow },
        )

    /**
     * Guards Review Bug #1: an in-flight getUsageReport() from Online(A) that fails after
     * transitioning to Online(B) must not poison Online(B) or block fetching Online(B)'s report.
     */
    @Test
    fun staleFetchFailureFromPreviousOnlineSession_doesNotPoisonNewOnlineSession() = runTest {
        val onlineA = newOnlineState()
        val onlineB = newOnlineState()
        val reportADeferred = CompletableDeferred<Result<String>>()
        val calls = AtomicInteger(0)
        coEvery { optionsRepository.getUsageReport() } coAnswers {
            if (calls.incrementAndGet() == 1) {
                reportADeferred.await()
            } else {
                Result.success("{ \"session\": \"B\" }")
            }
        }

        val vm = createVm()
        optionsFlow.value = OptionsConfigDto(urAccepted = 0)
        urVersionMaxFlow.value = 3
        connectionState.value = onlineA
        syncedConnectionStateFlow.value = onlineA
        runCurrent()
        assertThat(calls.get()).isEqualTo(1)

        // Restart into Online(B) while Online(A)'s request is still in flight.
        connectionState.value = SyncthingConnectionState.Transitioning.Restarting
        runCurrent()
        connectionState.value = onlineB
        syncedConnectionStateFlow.value = onlineB
        runCurrent()

        // Late failure from Online(A) arrives after Online(B) is active.
        reportADeferred.complete(Result.failure(IOException("evicted")))
        runCurrent()

        assertThat(calls.get()).isEqualTo(2)
        assertThat(vm.uiState.value.usageReportingDialogReport).isEqualTo("{ \"session\": \"B\" }")
    }

    /**
     * Guards Review Bug #1: a late success from Online(A) must not display Online(A)'s report
     * under Online(B).
     */
    @Test
    fun staleFetchSuccessFromPreviousOnlineSession_doesNotShowUnderNewOnlineSession() = runTest {
        val onlineA = newOnlineState()
        val onlineB = newOnlineState()
        val reportADeferred = CompletableDeferred<Result<String>>()
        val calls = AtomicInteger(0)
        coEvery { optionsRepository.getUsageReport() } coAnswers {
            if (calls.incrementAndGet() == 1) {
                reportADeferred.await()
            } else {
                Result.success("{ \"session\": \"B\" }")
            }
        }

        val vm = createVm()
        optionsFlow.value = OptionsConfigDto(urAccepted = 0)
        urVersionMaxFlow.value = 3
        connectionState.value = onlineA
        syncedConnectionStateFlow.value = onlineA
        runCurrent()

        connectionState.value = onlineB
        runCurrent()

        // Late success from Online(A) arrives before Online(B) is synced.
        reportADeferred.complete(Result.success("{ \"session\": \"A\" }"))
        runCurrent()
        assertThat(vm.uiState.value.usageReportingDialogReport).isNull()
    }

    /**
     * Guards Review Bug #2 (Cases A & B): stale Offline options must not trigger getUsageReport()
     * before the active Online session finishes syncing options.
     */
    @Test
    fun offlineOptions_doNotTriggerPromptUntilOnlineSessionSynced() = runTest {
        val online = newOnlineState()
        coEvery { optionsRepository.getUsageReport() } returns Result.success("{}")

        val vm = createVm()
        optionsFlow.value = OptionsConfigDto(urAccepted = 0)
        syncedConnectionStateFlow.value = SyncthingConnectionState.Offline.Disabled
        connectionState.value = online
        runCurrent()

        coVerify(exactly = 0) { optionsRepository.getUsageReport() }
        assertThat(vm.uiState.value.usageReportingDialogReport).isNull()

        // Once the active Online session is synced with decided options, no report is fetched.
        optionsFlow.value = OptionsConfigDto(urAccepted = 3)
        urVersionMaxFlow.value = 3
        syncedConnectionStateFlow.value = online
        runCurrent()

        coVerify(exactly = 0) { optionsRepository.getUsageReport() }
        assertThat(vm.uiState.value.usageReportingDialogReport).isNull()
    }

    /**
     * Guards Review Bug #2 (Case A): an open dialog is dismissed when options become decided
     * externally (e.g. via Settings or ConfigSaved).
     */
    @Test
    fun openDialog_dismissesWhenOptionsBecomeDecided() = runTest {
        val online = newOnlineState()
        coEvery { optionsRepository.getUsageReport() } returns Result.success("{}")

        val vm = createVm()
        optionsFlow.value = OptionsConfigDto(urAccepted = 0)
        urVersionMaxFlow.value = 3
        connectionState.value = online
        syncedConnectionStateFlow.value = online
        runCurrent()
        assertThat(vm.uiState.value.usageReportingDialogReport).isEqualTo("{}")

        optionsFlow.value = OptionsConfigDto(urAccepted = 3)
        runCurrent()
        assertThat(vm.uiState.value.usageReportingDialogReport).isNull()
    }

    /**
     * Guards Review Bug #2 (Case C): an open dialog is dismissed when leaving Online so the user
     * cannot tap Yes/No during Transitioning and hit SyncthingTransitioningException.
     */
    @Test
    fun openDialog_dismissesWhenSessionLeavesOnline() = runTest {
        val online = newOnlineState()
        coEvery { optionsRepository.getUsageReport() } returns Result.success("{}")

        val vm = createVm()
        optionsFlow.value = OptionsConfigDto(urAccepted = 0)
        urVersionMaxFlow.value = 3
        connectionState.value = online
        syncedConnectionStateFlow.value = online
        runCurrent()
        assertThat(vm.uiState.value.usageReportingDialogReport).isEqualTo("{}")

        connectionState.value = SyncthingConnectionState.Transitioning.Restarting
        runCurrent()
        assertThat(vm.uiState.value.usageReportingDialogReport).isNull()
    }

    /**
     * Verifies product decision #2: when setUsageReporting() fails, show an error Toast and keep
     * the prompt suppressed for the current ViewModel session (re-prompting on next app start).
     */
    @Test
    fun failedDecisionSave_emitsErrorToastAndKeepsSuppressedForSession() = runTest {
        val onlineA = newOnlineState()
        val onlineB = newOnlineState()
        coEvery { optionsRepository.getUsageReport() } returns Result.success("{}")
        coEvery { optionsRepository.setUsageReporting(false) } returns
            Result.failure(IOException("network error"))

        val vm = createVm()
        val emittedEffects = mutableListOf<MainUiEffect>()
        backgroundScope.launch { vm.effects.collect { emittedEffects.add(it) } }
        optionsFlow.value = OptionsConfigDto(urAccepted = 0)
        urVersionMaxFlow.value = 3
        connectionState.value = onlineA
        syncedConnectionStateFlow.value = onlineA
        runCurrent()
        assertThat(vm.uiState.value.usageReportingDialogReport).isEqualTo("{}")

        vm.onUsageReportingDecision(false)
        runCurrent()
        assertThat(vm.uiState.value.usageReportingDialogReport).isNull()
        assertThat(emittedEffects)
            .containsExactly(MainUiEffect.ShowToast(R.string.usage_reporting_save_failed))

        // Next Online session within the same ViewModel stays suppressed (asked on next start).
        connectionState.value = onlineB
        syncedConnectionStateFlow.value = onlineB
        runCurrent()
        assertThat(vm.uiState.value.usageReportingDialogReport).isNull()
    }

    /**
     * Guards Review Bug #6: when urAccepted is higher than fallback urVersionMax (e.g., core
     * upgraded and getStatus() failed), the user is still considered accepted/decided.
     */
    @Test
    fun isUsageReportingAccepted_higherVersionThanFallback_staysAcceptedAndDecided() {
        val options = OptionsConfigDto(urAccepted = 4, urSeen = 3)

        assertThat(options.isUsageReportingAccepted(urVersionMax = null)).isTrue()
        assertThat(options.isUsageReportingDecided(urVersionMax = null)).isTrue()
    }

    /**
     * Guards Round 2 Bug #2: if cache is invalidated while staying on the same Online instance
     * (options == null / syncedConnectionState cleared), an open dialog is dismissed and any
     * in-flight fetch is cancelled so stale data cannot reappear.
     */
    @Test
    fun cacheInvalidatedWhileOnline_dismissesDialogAndCancelsInFlightFetch() = runTest {
        val online = newOnlineState()
        val fetchDeferred = CompletableDeferred<Result<String>>()
        val calls = AtomicInteger(0)
        coEvery { optionsRepository.getUsageReport() } coAnswers {
            if (calls.incrementAndGet() == 1) {
                Result.success("{ \"first\": true }")
            } else {
                fetchDeferred.await()
            }
        }

        val vm = createVm()
        optionsFlow.value = OptionsConfigDto(urAccepted = 0)
        urVersionMaxFlow.value = 3
        connectionState.value = online
        syncedConnectionStateFlow.value = online
        runCurrent()
        assertThat(vm.uiState.value.usageReportingDialogReport).isEqualTo("{ \"first\": true }")

        // Cache invalidated directly while Online.
        optionsFlow.value = null
        syncedConnectionStateFlow.value = null
        runCurrent()
        assertThat(vm.uiState.value.usageReportingDialogReport).isNull()

        // Reload completes with undecided options -> starts a new fetch, then invalidated mid-flight.
        optionsFlow.value = OptionsConfigDto(urAccepted = 0)
        syncedConnectionStateFlow.value = online
        runCurrent()
        assertThat(calls.get()).isEqualTo(2)

        optionsFlow.value = null
        syncedConnectionStateFlow.value = null
        runCurrent()
        fetchDeferred.complete(Result.success("{ \"stale\": true }"))
        runCurrent()
        assertThat(vm.uiState.value.usageReportingDialogReport).isNull()
    }
}
