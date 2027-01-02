package com.nutomic.syncthingandroid.service

import android.content.Context
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.http.retrofit.ObjectSyncConditionChecker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

data class RunDecision(
    val shouldRun: Boolean = false,
    val explanation: String = "",
    val isMonitoring: Boolean = false,
)

/**
 * Application-scoped owner of [RunConditionMonitor], exposing the latest run decision and
 * explanation as a [StateFlow] without requiring UI callers to bind to [SyncthingService].
 */
@Singleton
class RunConditionController internal constructor(
    private val defaultExplanation: String,
    private val monitorFactory: (
        onShouldRunChanged: (Boolean) -> Unit,
        onPreconditionChanged: (RunConditionMonitor) -> Unit,
    ) -> RunConditionMonitor,
) {
    @Inject
    constructor(context: Context) : this(
        defaultExplanation = context.applicationContext.getString(
            R.string.reason_run_condition_monitor_not_instantiated,
        ),
        monitorFactory = { onShouldRunChanged, onPreconditionChanged ->
            RunConditionMonitor(
                context.applicationContext,
                onShouldRunChanged,
                onPreconditionChanged,
            )
        },
    )

    private val lock = Any()
    @Volatile
    private var monitor: RunConditionMonitor? = null
    private var starting: Boolean = false

    private val _runDecision = MutableStateFlow(RunDecision(explanation = defaultExplanation))
    val runDecision: StateFlow<RunDecision> = _runDecision.asStateFlow()

    /**
     * Starts monitoring run conditions if not already active. Idempotent.
     * Constructs [RunConditionMonitor] and delivers callbacks outside [lock] to avoid
     * lock-order deadlocks and never emits a stale [defaultExplanation] during construction.
     */
    fun start(
        onShouldRunChanged: (Boolean) -> Unit,
        onPreconditionChanged: (ObjectSyncConditionChecker) -> Unit,
    ) {
        synchronized(lock) {
            if (monitor != null || starting) {
                return
            }
            starting = true
        }

        var constructionComplete = false
        var initialShouldRun: Boolean? = null
        var initialPreconditionMonitor: RunConditionMonitor? = null

        val instance: RunConditionMonitor
        try {
            instance = monitorFactory(
                { shouldRun ->
                    if (!constructionComplete) {
                        initialShouldRun = shouldRun
                        return@monitorFactory
                    }
                    val current = synchronized(lock) { monitor } ?: return@monitorFactory
                    _runDecision.value = RunDecision(
                        shouldRun = shouldRun,
                        explanation = current.runDecisionExplanation,
                        isMonitoring = true,
                    )
                    onShouldRunChanged(shouldRun)
                },
                { m ->
                    if (!constructionComplete) {
                        initialPreconditionMonitor = m
                        return@monitorFactory
                    }
                    if (synchronized(lock) { monitor } !== m) {
                        return@monitorFactory
                    }
                    _runDecision.value = _runDecision.value.copy(
                        explanation = m.runDecisionExplanation,
                        isMonitoring = true,
                    )
                    onPreconditionChanged(
                        ObjectSyncConditionChecker { id -> m.checkObjectSyncConditions(id) },
                    )
                },
            )
        } catch (t: Throwable) {
            synchronized(lock) {
                starting = false
            }
            throw t
        }

        val accepted = synchronized(lock) {
            if (!starting) {
                // stop() was called while monitorFactory was running.
                false
            } else {
                monitor = instance
                starting = false
                constructionComplete = true
                true
            }
        }
        if (!accepted) {
            instance.shutdown()
            return
        }

        val initialDecision = initialShouldRun ?: false
        _runDecision.value = RunDecision(
            shouldRun = initialDecision,
            explanation = instance.runDecisionExplanation,
            isMonitoring = true,
        )
        initialPreconditionMonitor?.let { m ->
            onPreconditionChanged(
                ObjectSyncConditionChecker { id -> m.checkObjectSyncConditions(id) },
            )
        }
        initialShouldRun?.let { shouldRun ->
            onShouldRunChanged(shouldRun)
        }
    }

    /**
     * Stops monitoring and releases all registered receivers/jobs.
     */
    fun stop() {
        val toShutdown = synchronized(lock) {
            starting = false
            val current = monitor
            monitor = null
            _runDecision.value = RunDecision(
                shouldRun = false,
                explanation = defaultExplanation,
                isMonitoring = false,
            )
            current
        }
        toShutdown?.shutdown()
    }

    /**
     * Immediately re-evaluates run conditions if monitoring is active.
     */
    fun evaluate() {
        val current = synchronized(lock) { monitor } ?: return
        current.updateShouldRunDecision()
        synchronized(lock) {
            if (monitor === current) {
                _runDecision.value = _runDecision.value.copy(
                    explanation = current.runDecisionExplanation,
                    isMonitoring = true,
                )
            }
        }
    }

    fun getObjectSyncConditionChecker(): ObjectSyncConditionChecker? {
        val current = synchronized(lock) { monitor } ?: return null
        return ObjectSyncConditionChecker { id -> current.checkObjectSyncConditions(id) }
    }
}
