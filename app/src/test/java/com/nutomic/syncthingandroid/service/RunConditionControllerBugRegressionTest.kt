package com.nutomic.syncthingandroid.service

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RunConditionControllerBugRegressionTest {

    /** Review bug #3: start() must not emit stale defaultExplanation paired with shouldRun=true during construction. */
    @Test
    fun start_withSynchronousCallbackDuringConstruction_doesNotEmitDefaultExplanationWithShouldRunTrue() =
        runTest {
            val emissions = mutableListOf<RunDecision>()
            val defaultExplanation = "not instantiated"
            val monitor = mockk<RunConditionMonitor>(relaxed = true) {
                every { runDecisionExplanation } returns "on wifi"
            }
            val controller = RunConditionController(
                defaultExplanation = defaultExplanation,
                monitorFactory = { onShouldRunChanged, onPreconditionChanged ->
                    // Simulate RunConditionMonitor constructor firing callbacks synchronously.
                    onPreconditionChanged(monitor)
                    onShouldRunChanged(true)
                    monitor
                },
            )
            val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
                controller.runDecision.collect { emissions.add(it) }
            }

            var notifiedShouldRun: Boolean? = null
            var notifiedPrecondition = false
            controller.start(
                onShouldRunChanged = { notifiedShouldRun = it },
                onPreconditionChanged = { notifiedPrecondition = true },
            )

            collectJob.cancel()
            assertThat(notifiedShouldRun).isTrue()
            assertThat(notifiedPrecondition).isTrue()
            assertThat(emissions.none { it.shouldRun && it.explanation == defaultExplanation }).isTrue()
            assertThat(emissions.last()).isEqualTo(
                RunDecision(
                    shouldRun = true,
                    explanation = "on wifi",
                    isMonitoring = true,
                ),
            )
        }

    /** Review bug #3: if stop() is called while monitorFactory is constructing, shut down the created monitor without publishing. */
    @Test
    fun start_whenStoppedDuringConstruction_shutsDownMonitorAndSuppressesCallbacks() {
        val defaultExplanation = "not instantiated"
        val monitor = mockk<RunConditionMonitor>(relaxed = true) {
            every { runDecisionExplanation } returns "on wifi"
        }
        lateinit var controller: RunConditionController
        controller = RunConditionController(
            defaultExplanation = defaultExplanation,
            monitorFactory = { onShouldRunChanged, _ ->
                // Simulate concurrent stop() while constructing.
                controller.stop()
                onShouldRunChanged(true)
                monitor
            },
        )

        var callbackInvoked = false
        controller.start(
            onShouldRunChanged = { callbackInvoked = true },
            onPreconditionChanged = { callbackInvoked = true },
        )

        verify(exactly = 1) { monitor.shutdown() }
        assertThat(callbackInvoked).isFalse()
        assertThat(controller.runDecision.value).isEqualTo(
            RunDecision(
                shouldRun = false,
                explanation = defaultExplanation,
                isMonitoring = false,
            ),
        )
    }
}
