package com.nutomic.syncthingandroid.service

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.http.SyncthingTrustManager
import com.nutomic.syncthingandroid.http.retrofit.CustomRunConditionsApplier
import com.nutomic.syncthingandroid.http.retrofit.ObjectSyncConditionChecker
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder
import com.nutomic.syncthingandroid.http.retrofit.SyncthingConnectionState
import com.nutomic.syncthingandroid.http.retrofit.SyncthingStartupCoordinator
import com.nutomic.syncthingandroid.http.retrofit.data.dto.GuiConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource
import com.nutomic.syncthingandroid.util.ConfigXml
import com.nutomic.syncthingandroid.util.Util
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URL
import java.security.KeyManagementException
import java.security.NoSuchAlgorithmException
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager

/**
 * Owns the native Syncthing binary lifecycle and serializes all start/stop/restart/maintenance/
 * certificate operations through a single coroutine command actor off the main thread.
 */
@Singleton
class SyncthingProcessController internal constructor(
    private val preferences: SharedPreferences,
    private val clientHolder: SyncthingClientHolder,
    private val localConfigDataSource: LocalConfigDataSource,
    private val customRunConditionsApplier: CustomRunConditionsApplier,
    private val startupCoordinator: SyncthingStartupCoordinator,
    private val notificationHandler: NotificationHandler,
    private val configBackupManager: ConfigBackupManager,
    private val runConditionController: RunConditionController,
    private val appScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val mainDispatcher: CoroutineDispatcher,
    private val processFactory: (SyncthingRunnable.Command) -> ProcessHandle,
    private val resetDatabaseRunner: () -> Unit,
    private val killStaleBinary: () -> Unit,
    private val forceKillStaleBinaryLegacy: () -> Unit,
    private val isPortListening: (Int) -> Boolean,
    private val tlsConfigFactory: () -> TlsConfig,
    private val gracefulShutdownTimeoutMs: Long,
    private val forceKillTimeoutMs: Long,
) : HttpsCertificateManager.ProcessHost {

    @Inject
    constructor(
        context: Context,
        preferences: SharedPreferences,
        clientHolder: SyncthingClientHolder,
        localConfigDataSource: LocalConfigDataSource,
        customRunConditionsApplier: CustomRunConditionsApplier,
        startupCoordinator: SyncthingStartupCoordinator,
        notificationHandler: NotificationHandler,
        configBackupManager: ConfigBackupManager,
        runConditionController: RunConditionController,
        @ApplicationScope appScope: CoroutineScope,
    ) : this(
        preferences = preferences,
        clientHolder = clientHolder,
        localConfigDataSource = localConfigDataSource,
        customRunConditionsApplier = customRunConditionsApplier,
        startupCoordinator = startupCoordinator,
        notificationHandler = notificationHandler,
        configBackupManager = configBackupManager,
        runConditionController = runConditionController,
        appScope = appScope,
        ioDispatcher = Dispatchers.IO,
        mainDispatcher = Dispatchers.Main,
        processFactory = { command -> DefaultProcessHandle(SyncthingRunnable(context, command)) },
        resetDatabaseRunner = {
            SyncthingRunnable(context, SyncthingRunnable.Command.resetdatabase).run()
        },
        killStaleBinary = { Util.killProcess(Constants.FILENAME_SYNCTHING_BINARY) },
        forceKillStaleBinaryLegacy = { Util.forceKillProcess(Constants.FILENAME_SYNCTHING_BINARY) },
        isPortListening = { port -> Util.isTcpPortListening(port) },
        tlsConfigFactory = { createTlsConfig(context) },
        gracefulShutdownTimeoutMs = SHUTDOWN_GRACEFUL_TIMEOUT_MS,
        forceKillTimeoutMs = SHUTDOWN_FORCE_KILL_TIMEOUT_MS,
    )

    interface ServiceHost {
        fun requestStopSelf()
        fun refreshNotification()
    }

    internal interface ProcessHandle {
        fun start(onUncaughtException: (Throwable) -> Unit)
        fun stopProcess()
        fun forceKillProcess()
        fun awaitExit(timeoutMs: Long): Boolean
    }

    private class DefaultProcessHandle(
        private val runnable: SyncthingRunnable,
    ) : ProcessHandle {
        private var thread: Thread? = null

        override fun start(onUncaughtException: (Throwable) -> Unit) {
            val t = Thread(runnable)
            t.setUncaughtExceptionHandler { _, ex -> onUncaughtException(ex) }
            thread = t
            t.start()
        }

        override fun stopProcess() {
            runnable.stopProcess()
        }

        override fun forceKillProcess() {
            runnable.forceKillProcess()
        }

        override fun awaitExit(timeoutMs: Long): Boolean {
            val t = thread ?: return true
            return try {
                t.join(timeoutMs)
                !t.isAlive
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                Log.w(TAG, "mSyncthingRunnableThread InterruptedException")
                false
            }
        }
    }

    internal data class TlsConfig(
        val sslContext: SSLContext,
        val trustManager: SyncthingTrustManager,
    )

    private sealed interface ProcessCommand {
        data class ReconcileShouldRun(val sessionGen: Long) : ProcessCommand
        data class ApplyCustomRunConditions(
            val sessionGen: Long,
            val checker: ObjectSyncConditionChecker,
        ) : ProcessCommand

        data class AfterFreshStart(val sessionGen: Long) : ProcessCommand
        data class Restart(val sessionGen: Long) : ProcessCommand
        data class Stop(
            val sessionGen: Long,
            val force: Boolean,
            val forceStopSeq: Long,
        ) : ProcessCommand

        data class ResetDatabase(val sessionGen: Long) : ProcessCommand
        data class ResetDeltas(val sessionGen: Long) : ProcessCommand
        data class RunMaintenance<T>(
            val ioTask: () -> T,
            val isSuccess: (T) -> Boolean,
            val busyResult: T,
            val reevaluateRunConditions: Boolean,
            val result: CompletableDeferred<T>,
        ) : ProcessCommand

        data class CertMutation(
            val isCancelled: AtomicBoolean,
            val ioMutation: () -> Unit,
            val onWriteErrorRollback: () -> Unit,
            val onPendingStartCleanup: () -> Unit,
            val onAbortRollback: () -> Unit,
            val result: CompletableDeferred<HttpsCertificateManager.CertMutationOutcome>,
        ) : ProcessCommand

        data class CertRollback(
            val ioRollback: () -> Unit,
            val result: CompletableDeferred<Unit>,
        ) : ProcessCommand

        data class DestroyShutdown(
            val destroyedGen: Long,
            val leaveMaintenance: Boolean,
            val capturedProcess: ProcessHandle?,
        ) : ProcessCommand
    }

    private val stateLock = Any()
    @Volatile
    private var attachedHost: ServiceHost? = null
    @Volatile
    private var sessionGeneration: Long = 0L
    private var startupGeneration: Long = 0L
    private var stoppingForConfigError: Boolean = false
    private var desiredShouldRun: Boolean = false
    private var activeProcess: ProcessHandle? = null
    private var waitingForStartupJob: Job? = null
    private var forceStopSeq: Long = 0L
    private var handledForceStopSeq: Long = 0L

    private val commandChannel = Channel<ProcessCommand>(Channel.UNLIMITED)

    private val _isServiceAttached = MutableStateFlow(false)
    val isServiceAttached: StateFlow<Boolean> = _isServiceAttached.asStateFlow()

    val shouldRun: Boolean
        get() = synchronized(stateLock) { desiredShouldRun }

    init {
        appScope.launch(ioDispatcher) {
            try {
                configBackupManager.recoverInterruptedImportIfNeeded()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to recover interrupted config import", e)
            }
            for (command in commandChannel) {
                try {
                    handleCommand(command)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Unhandled error processing command $command", e)
                }
            }
        }
    }

    fun attach(host: ServiceHost) {
        synchronized(stateLock) {
            attachedHost = host
            sessionGeneration++
            stoppingForConfigError = false
            desiredShouldRun = false
            handledForceStopSeq = forceStopSeq
            _isServiceAttached.value = true
        }
        // Keep restartHandler lock-free: SyncthingClientHolder invokes it while holding its own lock.
        clientHolder.setRestartHandler { requestRestart() }
    }

    fun detachAndShutdown(host: ServiceHost) {
        val destroyedGen: Long
        val proc: ProcessHandle?
        synchronized(stateLock) {
            if (attachedHost !== host) {
                return
            }
            attachedHost = null
            destroyedGen = ++sessionGeneration
            startupGeneration++
            waitingForStartupJob?.cancel()
            waitingForStartupJob = null
            proc = activeProcess
            _isServiceAttached.value = false
        }
        clientHolder.setRestartHandler(null)
        startupCoordinator.cancel()
        proc?.stopProcess()
        // If maintenance (e.g. importConfig) is still running, keep connectionState Transitioning
        // so repositories cannot read/write config.xml underneath it; RunMaintenance exits it.
        val maintenanceInProgress = clientHolder.isMaintenance
        if (!maintenanceInProgress) {
            if (proc != null || clientHolder.isOnline || clientHolder.isStarting) {
                clientHolder.markStopping()
            } else {
                clientHolder.markOffline()
            }
        }
        commandChannel.trySend(
            ProcessCommand.DestroyShutdown(destroyedGen, maintenanceInProgress, proc),
        )
    }

    fun onShouldRunDecisionChanged(newShouldRun: Boolean) {
        val gen: Long
        val attached: Boolean
        synchronized(stateLock) {
            if (newShouldRun == desiredShouldRun) {
                return
            }
            desiredShouldRun = newShouldRun
            gen = sessionGeneration
            attached = attachedHost != null
        }
        Log.i(
            TAG,
            "shouldRun decision changed to $newShouldRun according to configured run conditions.",
        )
        if (!attached || clientHolder.isMaintenance) {
            return
        }
        commandChannel.trySend(ProcessCommand.ReconcileShouldRun(gen))
    }

    fun applyCustomRunConditions(checker: ObjectSyncConditionChecker) {
        val gen: Long
        val attached: Boolean
        synchronized(stateLock) {
            gen = sessionGeneration
            attached = attachedHost != null
        }
        if (!attached || clientHolder.isMaintenance) {
            return
        }
        if (clientHolder.isOnline || clientHolder.isStarting) {
            customRunConditionsApplier.applyAsync(checker)
            return
        }
        commandChannel.trySend(ProcessCommand.ApplyCustomRunConditions(gen, checker))
    }

    fun afterFreshServiceInstanceStart() {
        val gen = currentSessionGen() ?: return
        commandChannel.trySend(ProcessCommand.AfterFreshStart(gen))
    }

    fun requestRestart() {
        val gen = currentSessionGen() ?: return
        commandChannel.trySend(ProcessCommand.Restart(gen))
    }

    fun requestStop(force: Boolean) {
        if (force) {
            val gen: Long
            val seq: Long
            synchronized(stateLock) {
                gen = sessionGeneration
                seq = ++forceStopSeq
                waitingForStartupJob?.cancel()
                waitingForStartupJob = null
            }
            commandChannel.trySend(ProcessCommand.Stop(gen, force = true, forceStopSeq = seq))
        } else {
            val gen = currentSessionGen() ?: return
            commandChannel.trySend(ProcessCommand.Stop(gen, force = false, forceStopSeq = 0L))
        }
    }

    fun refreshNotification() {
        val host = synchronized(stateLock) { attachedHost } ?: return
        appScope.launch(mainDispatcher) {
            val current = synchronized(stateLock) { attachedHost }
            if (current === host) {
                current.refreshNotification()
            }
        }
    }

    fun requestResetDatabase() {
        val gen = synchronized(stateLock) { sessionGeneration }
        commandChannel.trySend(ProcessCommand.ResetDatabase(gen))
    }

    fun requestResetDeltas(): Boolean {
        val gen = currentSessionGen() ?: return false
        commandChannel.trySend(ProcessCommand.ResetDeltas(gen))
        return true
    }

    suspend fun exportConfig(): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        commandChannel.trySend(
            ProcessCommand.RunMaintenance(
                ioTask = configBackupManager::exportConfigFiles,
                isSuccess = { it },
                busyResult = false,
                reevaluateRunConditions = false,
                result = deferred,
            ),
        )
        return deferred.await()
    }

    suspend fun importConfig(): ImportConfigResult {
        // Precheck zip file I/O on background dispatcher before stopping the native binary.
        val validation = withContext(ioDispatcher) {
            configBackupManager.validateBackupZip()
        }
        val validated = when (validation) {
            is ConfigBackupManager.BackupValidationResult.Valid -> validation.backup
            is ConfigBackupManager.BackupValidationResult.Invalid -> return validation.error
        }
        val deferred = CompletableDeferred<ImportConfigResult>()
        commandChannel.trySend(
            ProcessCommand.RunMaintenance(
                ioTask = { configBackupManager.extractImportedConfig(validated) },
                isSuccess = { it == ImportConfigResult.SUCCESS },
                busyResult = ImportConfigResult.BUSY,
                reevaluateRunConditions = true,
                result = deferred,
            ),
        )
        return deferred.await()
    }

    override suspend fun runCertMutation(
        ioMutation: () -> Unit,
        onWriteErrorRollback: () -> Unit,
        onPendingStartCleanup: () -> Unit,
        onAbortRollback: () -> Unit,
    ): HttpsCertificateManager.CertMutationOutcome {
        val cancelled = AtomicBoolean(false)
        val deferred = CompletableDeferred<HttpsCertificateManager.CertMutationOutcome>()
        commandChannel.trySend(
            ProcessCommand.CertMutation(
                isCancelled = cancelled,
                ioMutation = ioMutation,
                onWriteErrorRollback = onWriteErrorRollback,
                onPendingStartCleanup = onPendingStartCleanup,
                onAbortRollback = onAbortRollback,
                result = deferred,
            ),
        )
        return try {
            deferred.await()
        } catch (e: CancellationException) {
            cancelled.set(true)
            deferred.cancel(e)
            throw e
        }
    }

    override suspend fun runCertRollback(ioRollback: () -> Unit) {
        val deferred = CompletableDeferred<Unit>()
        commandChannel.trySend(
            ProcessCommand.CertRollback(
                ioRollback = ioRollback,
                result = deferred,
            ),
        )
        deferred.await()
    }

    private suspend fun handleCommand(command: ProcessCommand) {
        when (command) {
            is ProcessCommand.ReconcileShouldRun -> handleReconcileShouldRun(command.sessionGen)
            is ProcessCommand.ApplyCustomRunConditions ->
                handleApplyCustomRunConditions(command.sessionGen, command.checker)

            is ProcessCommand.AfterFreshStart -> handleAfterFreshStart(command.sessionGen)
            is ProcessCommand.Restart -> handleRestart(command.sessionGen)
            is ProcessCommand.Stop -> handleStop(command)
            is ProcessCommand.ResetDatabase -> handleResetDatabase(command.sessionGen)
            is ProcessCommand.ResetDeltas -> handleResetDeltas(command.sessionGen)
            is ProcessCommand.RunMaintenance<*> -> handleRunMaintenance(command)
            is ProcessCommand.CertMutation -> handleCertMutation(command)
            is ProcessCommand.CertRollback -> handleCertRollback(command)
            is ProcessCommand.DestroyShutdown -> handleDestroyShutdown(command)
        }
    }

    private suspend fun handleReconcileShouldRun(sessionGen: Long) {
        if (!isSessionActiveAndNotForceStopped(sessionGen) || clientHolder.isMaintenance) {
            return
        }
        val state = clientHolder.connectionState.value
        if (currentShouldRun()) {
            val hasProcess = synchronized(stateLock) { activeProcess != null }
            if (state == SyncthingConnectionState.Offline.Disabled ||
                (state == SyncthingConnectionState.Transitioning.Restarting && !hasProcess)
            ) {
                launchBinaryLocked(sessionGen, SyncthingRunnable.Command.main)
            }
        } else {
            if (state is SyncthingConnectionState.Offline) {
                return
            }
            if (clientHolder.isStarting && !awaitStartupSettled(sessionGen)) {
                return
            }
            if (clientHolder.connectionState.value !is SyncthingConnectionState.Offline) {
                shutdownBinaryLocked(keepRestarting = false, markOffline = true)
            }
        }
    }

    private suspend fun handleApplyCustomRunConditions(
        sessionGen: Long,
        checker: ObjectSyncConditionChecker,
    ) {
        if (!isSessionActiveAndNotForceStopped(sessionGen) || clientHolder.isMaintenance) {
            return
        }
        val state = clientHolder.connectionState.value
        if (state is SyncthingConnectionState.Online ||
            state == SyncthingConnectionState.Transitioning.Starting
        ) {
            customRunConditionsApplier.applyAsync(checker)
            return
        }
        if (state != SyncthingConnectionState.Offline.Disabled &&
            state != SyncthingConnectionState.Transitioning.Restarting
        ) {
            return
        }
        val result = customRunConditionsApplier.applyOfflineForStoppedBinary(checker)
        val error = result.exceptionOrNull()
        if (error is ConfigXml.OpenConfigException) {
            handleOpenConfigError(sessionGen, "applyCustomRunConditions:OpenConfigException")
        } else if (error != null) {
            Log.w(TAG, "applyCustomRunConditions: Failed to apply offline", error)
        }
    }

    private suspend fun handleAfterFreshStart(sessionGen: Long) {
        if (!isSessionActiveAndNotForceStopped(sessionGen)) {
            return
        }
        logV(
            "afterFreshServiceInstanceStart: Service started from scratch, SyncthingNative state is " +
                clientHolder.connectionState.value,
        )
        if (clientHolder.connectionState.value == SyncthingConnectionState.Offline.Disabled) {
            try {
                withContext(ioDispatcher) {
                    localConfigDataSource.prepareStartupConfig().getOrThrow()
                }
            } catch (_: ConfigXml.OpenConfigException) {
                handleOpenConfigError(sessionGen, "afterFreshServiceInstanceStart:OpenConfigException")
            }
        }
    }

    private suspend fun handleRestart(sessionGen: Long) {
        if (!isSessionActiveAndNotForceStopped(sessionGen) || clientHolder.isMaintenance) {
            return
        }
        if (clientHolder.isStarting) {
            if (!awaitStartupSettled(sessionGen) || clientHolder.isMaintenance) {
                return
            }
        }
        val hasProcess = synchronized(stateLock) { activeProcess != null }
        if (clientHolder.isOnline || (clientHolder.isRestarting && hasProcess)) {
            shutdownBinaryLocked(keepRestarting = true, markOffline = false)
            if (isSessionActiveAndNotForceStopped(sessionGen)) {
                launchBinaryLocked(sessionGen, SyncthingRunnable.Command.main)
            } else if (!clientHolder.isOffline) {
                clientHolder.markOffline()
            }
        } else if (!clientHolder.isOffline) {
            clientHolder.markOffline()
        }
    }

    private suspend fun handleStop(command: ProcessCommand.Stop) {
        try {
            if (!isSessionActive(command.sessionGen)) {
                return
            }
            if (command.force) {
                shutdownBinaryLocked(keepRestarting = false, markOffline = true)
            } else {
                if (isForceStopped()) {
                    return
                }
                if (clientHolder.isStarting && !awaitStartupSettled(command.sessionGen)) {
                    return
                }
                if (clientHolder.isStarting || clientHolder.isOnline) {
                    shutdownBinaryLocked(keepRestarting = false, markOffline = true)
                }
            }
        } finally {
            if (command.forceStopSeq > 0L) {
                synchronized(stateLock) {
                    handledForceStopSeq = maxOf(handledForceStopSeq, command.forceStopSeq)
                }
            }
        }
    }

    private suspend fun handleResetDatabase(sessionGen: Long) {
        val wasAttached = synchronized(stateLock) {
            attachedHost != null && sessionGeneration == sessionGen && forceStopSeq <= handledForceStopSeq
        }
        if (clientHolder.isMaintenance) {
            return
        }
        if (wasAttached && clientHolder.isStarting) {
            if (!awaitStartupSettled(sessionGen) || clientHolder.isMaintenance) {
                return
            }
        }
        Log.i(TAG, "Invoking reset of database")
        if (!clientHolder.isOffline) {
            shutdownBinaryLocked(
                keepRestarting = wasAttached && currentShouldRun(),
                markOffline = false,
            )
        }
        var willRestart = false
        clientHolder.markMaintenance()
        try {
            withContext(ioDispatcher) { resetDatabaseRunner() }
            val liveGen = synchronized(stateLock) {
                if (attachedHost != null && forceStopSeq <= handledForceStopSeq) sessionGeneration else null
            }
            if (liveGen != null && currentShouldRun()) {
                willRestart = true
                clientHolder.markRestarting()
                launchBinaryLocked(liveGen, SyncthingRunnable.Command.main)
            }
        } finally {
            if (!willRestart && !clientHolder.isError) {
                clientHolder.markOffline()
            }
        }
    }

    private suspend fun handleResetDeltas(sessionGen: Long) {
        if (!isSessionActiveAndNotForceStopped(sessionGen) || clientHolder.isMaintenance) {
            return
        }
        if (clientHolder.isStarting) {
            if (!awaitStartupSettled(sessionGen) || clientHolder.isMaintenance) {
                return
            }
        }
        Log.i(TAG, "Invoking reset of delta indexes")
        if (!clientHolder.isOffline) {
            shutdownBinaryLocked(keepRestarting = true, markOffline = false)
        }
        if (!isSessionActiveAndNotForceStopped(sessionGen)) {
            if (!clientHolder.isOffline) {
                clientHolder.markOffline()
            }
            return
        }
        launchBinaryLocked(sessionGen, SyncthingRunnable.Command.resetdeltas)
        if (!currentShouldRun() && clientHolder.isStarting) {
            if (awaitStartupSettled(sessionGen) &&
                !currentShouldRun() &&
                !clientHolder.isOffline &&
                !clientHolder.isMaintenance
            ) {
                shutdownBinaryLocked(keepRestarting = false, markOffline = true)
            }
        }
    }

    private suspend fun <T> handleRunMaintenance(command: ProcessCommand.RunMaintenance<T>) {
        if (clientHolder.isMaintenance || clientHolder.isStarting) {
            Log.w(TAG, "runWithSyncthingStopped: Busy or starting, aborting")
            command.result.complete(command.busyResult)
            return
        }
        val wasAttachedAndActive = synchronized(stateLock) {
            attachedHost != null && forceStopSeq <= handledForceStopSeq
        }
        if (!clientHolder.isOffline) {
            shutdownBinaryLocked(
                keepRestarting = wasAttachedAndActive && currentShouldRun(),
                markOffline = false,
            )
        }
        clientHolder.markMaintenance()

        var taskResult: T = command.busyResult
        var taskSucceeded = false
        var taskError: Throwable? = null
        try {
            taskResult = withContext(ioDispatcher) { command.ioTask() }
            taskSucceeded = command.isSuccess(taskResult)
        } catch (e: CancellationException) {
            clientHolder.markOffline()
            command.result.cancel(e)
            throw e
        } catch (e: Throwable) {
            taskError = e
        }

        try {
            var abortedForConfigError = false
            val liveSessionGen = synchronized(stateLock) {
                if (attachedHost != null && forceStopSeq <= handledForceStopSeq) {
                    sessionGeneration
                } else {
                    null
                }
            }
            if (liveSessionGen != null) {
                if (command.reevaluateRunConditions && taskSucceeded) {
                    withContext(mainDispatcher) { runConditionController.evaluate() }
                }
                if (isSessionActiveAndNotForceStopped(liveSessionGen)) {
                    if (command.reevaluateRunConditions && taskSucceeded && currentShouldRun()) {
                        val checker = withContext(mainDispatcher) {
                            runConditionController.getObjectSyncConditionChecker()
                        }
                        if (checker != null) {
                            val error =
                                customRunConditionsApplier.applyOfflineForStoppedBinary(checker)
                                    .exceptionOrNull()
                            if (error is ConfigXml.OpenConfigException) {
                                handleOpenConfigError(
                                    liveSessionGen,
                                    "runWithSyncthingStopped:OpenConfigException",
                                )
                                abortedForConfigError = true
                            } else if (error != null) {
                                Log.w(
                                    TAG,
                                    "runWithSyncthingStopped: Failed to apply custom run conditions",
                                    error,
                                )
                            }
                        }
                    }
                    if (!abortedForConfigError) {
                        if (currentShouldRun() && isSessionActiveAndNotForceStopped(liveSessionGen)) {
                            clientHolder.markRestarting()
                            launchBinaryLocked(liveSessionGen, SyncthingRunnable.Command.main)
                        } else {
                            clientHolder.markOffline()
                        }
                    }
                } else {
                    clientHolder.markOffline()
                }
            } else {
                // No live service session (offline maintenance, or destroyed/force-stopped during task).
                clientHolder.markOffline()
            }
        } catch (e: CancellationException) {
            if (!clientHolder.isOffline) {
                clientHolder.markOffline()
            }
            command.result.cancel(e)
            throw e
        } catch (e: Throwable) {
            if (!clientHolder.isOffline && !clientHolder.isError) {
                clientHolder.markOffline()
            }
            if (taskError == null) {
                taskError = e
            }
        }

        if (taskError != null) {
            command.result.completeExceptionally(taskError)
            throw taskError
        } else {
            command.result.complete(taskResult)
        }
    }

    private suspend fun handleCertMutation(command: ProcessCommand.CertMutation) {
        try {
            if (command.isCancelled.get() || command.result.isCompleted) {
                return
            }
            val (attachedAtStart, genAtStart) = synchronized(stateLock) {
                val attached = attachedHost != null && forceStopSeq <= handledForceStopSeq
                attached to sessionGeneration
            }
            if (attachedAtStart && clientHolder.isStarting) {
                if (!awaitStartupSettled(genAtStart)) {
                    command.result.complete(HttpsCertificateManager.CertMutationOutcome.FailedNotOnline)
                    return
                }
            }
            if (command.isCancelled.get() || command.result.isCompleted) {
                return
            }
            if (clientHolder.isMaintenance || clientHolder.isStarting) {
                command.result.complete(HttpsCertificateManager.CertMutationOutcome.FailedNotOnline)
                return
            }

            if (!clientHolder.isOffline) {
                shutdownBinaryLocked(keepRestarting = false, markOffline = false)
            }
            if (command.isCancelled.get() || command.result.isCompleted) {
                if (!clientHolder.isOffline && !clientHolder.isError) {
                    clientHolder.markOffline()
                }
                return
            }
            clientHolder.markMaintenance()

            try {
                withContext(ioDispatcher) { command.ioMutation() }
            } catch (e: IOException) {
                withContext(ioDispatcher) { command.onWriteErrorRollback() }
                val liveGen = synchronized(stateLock) {
                    if (attachedHost != null && forceStopSeq <= handledForceStopSeq) {
                        sessionGeneration
                    } else {
                        null
                    }
                }
                if (liveGen != null && currentShouldRun()) {
                    clientHolder.markRestarting()
                    launchBinaryLocked(liveGen, SyncthingRunnable.Command.main)
                } else {
                    clientHolder.markOffline()
                }
                command.result.complete(HttpsCertificateManager.CertMutationOutcome.WriteFailed(e.message))
                return
            }

            val (liveGen, forceStopped) = synchronized(stateLock) {
                val live = if (attachedHost != null) sessionGeneration else null
                live to (forceStopSeq > handledForceStopSeq)
            }
            if (liveGen == null || forceStopped) {
                if (attachedAtStart) {
                    // Service was destroyed or force-stopped mid-mutation: preserve abort rollback.
                    withContext(ioDispatcher) { command.onAbortRollback() }
                    clientHolder.markOffline()
                    command.result.complete(HttpsCertificateManager.CertMutationOutcome.FailedNotOnline)
                } else {
                    // Clean offline mutation while no service was attached.
                    withContext(ioDispatcher) { command.onPendingStartCleanup() }
                    clientHolder.markOffline()
                    command.result.complete(HttpsCertificateManager.CertMutationOutcome.PendingStart)
                }
                return
            }

            if (!currentShouldRun()) {
                withContext(ioDispatcher) { command.onPendingStartCleanup() }
                clientHolder.markOffline()
                command.result.complete(HttpsCertificateManager.CertMutationOutcome.PendingStart)
                return
            }

            clientHolder.markRestarting()
            val started: Boolean
            try {
                started = launchBinaryLocked(liveGen, SyncthingRunnable.Command.main)
            } catch (e: RuntimeException) {
                withContext(ioDispatcher) { command.onAbortRollback() }
                if (!clientHolder.isOffline && !clientHolder.isError) {
                    clientHolder.markOffline()
                }
                command.result.completeExceptionally(e)
                return
            }

            val configError = synchronized(stateLock) { stoppingForConfigError }
            if (!started || configError || !isSessionActiveAndNotForceStopped(liveGen)) {
                withContext(ioDispatcher) { command.onAbortRollback() }
                if (!clientHolder.isOffline && !clientHolder.isError) {
                    clientHolder.markOffline()
                }
                command.result.complete(HttpsCertificateManager.CertMutationOutcome.FailedNotOnline)
                return
            }

            command.result.complete(HttpsCertificateManager.CertMutationOutcome.StartedForVerification)
        } catch (e: CancellationException) {
            if (!clientHolder.isOffline && !clientHolder.isError) {
                clientHolder.markOffline()
            }
            command.result.cancel(e)
            throw e
        } catch (e: Exception) {
            if (!clientHolder.isOffline && !clientHolder.isError) {
                clientHolder.markOffline()
            }
            command.result.completeExceptionally(e)
        }
    }

    private suspend fun handleCertRollback(command: ProcessCommand.CertRollback) {
        try {
            val liveGen = synchronized(stateLock) {
                if (attachedHost != null && forceStopSeq <= handledForceStopSeq) {
                    sessionGeneration
                } else {
                    null
                }
            }
            val shouldRunNow = liveGen != null && currentShouldRun()
            if (!clientHolder.isOffline && !clientHolder.isRestarting) {
                shutdownBinaryLocked(keepRestarting = shouldRunNow, markOffline = !shouldRunNow)
            }
            withContext(ioDispatcher) { command.ioRollback() }
            val configError = synchronized(stateLock) { stoppingForConfigError }
            if (!configError && liveGen != null && isSessionActiveAndNotForceStopped(liveGen) && shouldRunNow) {
                if (clientHolder.isError) {
                    clientHolder.markRestarting()
                }
                launchBinaryLocked(liveGen, SyncthingRunnable.Command.main)
            } else if (!clientHolder.isOffline) {
                clientHolder.markOffline()
            }
            command.result.complete(Unit)
        } catch (e: CancellationException) {
            command.result.cancel(e)
            throw e
        } catch (e: Exception) {
            command.result.completeExceptionally(e)
        }
    }

    private suspend fun handleDestroyShutdown(command: ProcessCommand.DestroyShutdown) {
        val hasNewerSession = synchronized(stateLock) { sessionGeneration != command.destroyedGen }
        if (!hasNewerSession) {
            shutdownBinaryLocked(keepRestarting = false, markOffline = !command.leaveMaintenance)
            return
        }
        // A newer service session attached before DestroyShutdown ran. Still await/force-kill
        // the orphaned process from the previous session and clear Stopping if nothing replaced it.
        val orphan = command.capturedProcess
        if (orphan != null) {
            awaitAndForceKillProcess(orphan)
            synchronized(stateLock) {
                if (activeProcess === orphan) {
                    activeProcess = null
                }
            }
        }
        val noNewProcess = synchronized(stateLock) { activeProcess == null }
        if (!command.leaveMaintenance &&
            noNewProcess &&
            clientHolder.connectionState.value == SyncthingConnectionState.Transitioning.Stopping
        ) {
            clientHolder.markOffline()
        }
    }

    private suspend fun launchBinaryLocked(
        sessionGen: Long,
        srCommand: SyncthingRunnable.Command,
    ): Boolean {
        val state = clientHolder.connectionState.value
        if (state != SyncthingConnectionState.Offline.Disabled &&
            state != SyncthingConnectionState.Transitioning.Restarting
        ) {
            Log.e(TAG, "launchBinaryLocked: Wrong state $state detected. Cancelling.")
            return false
        }

        // Transition out of Offline under ConfigXml.FILE_LOCK so an in-flight offline config
        // write cannot race startup and overwrite config.xml underneath the starting binary.
        val startupGui: GuiConfigDto = try {
            withContext(ioDispatcher) {
                localConfigDataSource.prepareStartupConfig(
                    beforeLoad = { clientHolder.markStarting() },
                ).getOrThrow()
            }
        } catch (_: ConfigXml.OpenConfigException) {
            handleOpenConfigError(sessionGen, "launchStartupTask:OpenConfigException")
            return false
        } catch (e: RuntimeException) {
            clientHolder.markOffline()
            throw e
        }

        if (!isSessionActiveAndNotForceStopped(sessionGen)) {
            clientHolder.markOffline()
            return false
        }

        // Check if an old syncthing instance is still running (e.g. after an in-place upgrade).
        withContext(ioDispatcher) { killStaleBinary() }
        if (!isSessionActiveAndNotForceStopped(sessionGen)) {
            clientHolder.markOffline()
            return false
        }

        val webGuiTcpPort = startupGui.bindPort
        val isWebUIPortListening = withContext(ioDispatcher) { isPortListening(webGuiTcpPort) }
        if (!isSessionActiveAndNotForceStopped(sessionGen)) {
            clientHolder.markOffline()
            return false
        }
        if (isWebUIPortListening) {
            Log.e(
                TAG,
                "launchBinaryLocked: WebUI tcp port $webGuiTcpPort unavailable. Second instance?",
            )
            notificationHandler.showCrashedNotification(
                R.string.webui_tcp_port_unavailable,
                webGuiTcpPort.toString(),
            )
            clientHolder.markError()
            return false
        }

        val alreadyRunning = synchronized(stateLock) { activeProcess != null }
        if (alreadyRunning) {
            Log.e(TAG, "launchBinaryLocked: Syncthing binary lifecycle violated")
            clientHolder.markError()
            return false
        }

        val webGuiUrl: URL
        val apiKey = startupGui.apiKey
        try {
            webGuiUrl = startupGui.buildWebGuiUrl()
        } catch (e: RuntimeException) {
            clientHolder.markOffline()
            throw e
        }

        Log.i(TAG, "Web GUI will be available at $webGuiUrl")
        val handle = processFactory(srCommand)
        var aborted = false
        val expectedGen = synchronized(stateLock) {
            if (attachedHost == null || sessionGeneration != sessionGen || forceStopSeq > handledForceStopSeq) {
                aborted = true
                -1L
            } else {
                activeProcess = handle
                ++startupGeneration
            }
        }
        if (aborted) {
            clientHolder.markOffline()
            return false
        }

        handle.start { ex ->
            Log.e(
                TAG,
                "mSyncthingRunnableThread: Uncaught exception [ExecutableNotFoundException]",
                ex,
            )
            notificationHandler.showCrashedNotification(
                R.string.executable_not_found,
                Constants.FILENAME_SYNCTHING_BINARY,
            )
            requestStop(force = true)
        }

        val tlsConfig = withContext(ioDispatcher) { tlsConfigFactory() }
        val stillCurrent = synchronized(stateLock) {
            attachedHost != null && startupGeneration == expectedGen && sessionGeneration == sessionGen
        }
        if (!stillCurrent) {
            return false
        }
        startupCoordinator.startStartup(
            webGuiUrl = webGuiUrl,
            apiKey = apiKey,
            sslSocketFactory = tlsConfig.sslContext.socketFactory,
            trustManager = tlsConfig.trustManager,
            onReady = { localDeviceId, version ->
                onApiAvailable(expectedGen, startupGui, localDeviceId, version)
            },
        )
        return true
    }

    private fun onApiAvailable(
        expectedGen: Long,
        startupGui: GuiConfigDto,
        localDeviceId: String,
        version: String,
    ) {
        val preCheckOk = synchronized(stateLock) {
            attachedHost != null && expectedGen == startupGeneration && clientHolder.isStarting
        }
        if (!preCheckOk) {
            Log.e(
                TAG,
                "onApiAvailable: Wrong state ${clientHolder.connectionState.value} detected. Cancelling callback.",
            )
            return
        }
        val tlsConfig = tlsConfigFactory()
        val url = startupGui.buildWebGuiUrl()
        val stillValid = synchronized(stateLock) {
            attachedHost != null && expectedGen == startupGeneration
        }
        if (!stillValid || !clientHolder.isStarting) {
            return
        }
        clientHolder.reconfigure(
            baseUrl = url,
            apiKey = startupGui.apiKey,
            sslSocketFactory = tlsConfig.sslContext.socketFactory,
            trustManager = tlsConfig.trustManager,
        )
        logV("SyncthingClientHolder configured for url=$url")
        startupCoordinator.syncConfigOnOnline(localDeviceId, version, false)
    }

    private suspend fun shutdownBinaryLocked(keepRestarting: Boolean, markOffline: Boolean) {
        val startupInProgress = startupCoordinator.isStartupInProgress
        val proc: ProcessHandle?
        synchronized(stateLock) {
            startupGeneration++
            proc = activeProcess
        }
        if (keepRestarting) {
            clientHolder.markRestarting()
        } else if (proc != null || clientHolder.isOnline || startupInProgress) {
            clientHolder.markStopping()
        }

        startupCoordinator.cancel()
        notificationHandler.cancelRestartNotification()

        if (proc != null) {
            awaitAndForceKillProcess(proc)
            synchronized(stateLock) {
                if (activeProcess === proc) {
                    activeProcess = null
                }
            }
        }

        if (markOffline && !keepRestarting) {
            clientHolder.markOffline()
        }
    }

    private suspend fun awaitAndForceKillProcess(proc: ProcessHandle) {
        withContext(ioDispatcher) {
            proc.stopProcess()
            logV("Waiting for mSyncthingRunnableThread to finish after stopProcess() ...")
            val exited = proc.awaitExit(gracefulShutdownTimeoutMs)
            if (!exited) {
                Log.w(
                    TAG,
                    "Syncthing did not exit within ${gracefulShutdownTimeoutMs}ms; force killing.",
                )
                proc.forceKillProcess()
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                    // Process.destroyForcibly() requires API 26+; escalate via shell SIGKILL.
                    forceKillStaleBinaryLegacy()
                }
                proc.awaitExit(forceKillTimeoutMs)
            }
            Log.d(TAG, "Finished mSyncthingRunnableThread.")
        }
    }

    private suspend fun awaitStartupSettled(sessionGen: Long): Boolean {
        if (!clientHolder.isStarting) {
            return isSessionActiveAndNotForceStopped(sessionGen)
        }
        val waitJob = appScope.launch(ioDispatcher) {
            clientHolder.connectionState.first {
                it !is SyncthingConnectionState.Transitioning.Starting
            }
        }
        val shouldCancelImmediately = synchronized(stateLock) {
            if (attachedHost == null || sessionGeneration != sessionGen || forceStopSeq > handledForceStopSeq) {
                true
            } else {
                waitingForStartupJob = waitJob
                false
            }
        }
        if (shouldCancelImmediately) {
            waitJob.cancel()
        }
        try {
            waitJob.join()
        } finally {
            synchronized(stateLock) {
                if (waitingForStartupJob === waitJob) {
                    waitingForStartupJob = null
                }
            }
        }
        return isSessionActiveAndNotForceStopped(sessionGen)
    }

    private suspend fun handleOpenConfigError(sessionGen: Long, reason: String) {
        notificationHandler.showCrashedNotification(R.string.config_read_failed, reason)
        val hostToStop = synchronized(stateLock) {
            if (sessionGeneration == sessionGen) {
                stoppingForConfigError = true
                attachedHost
            } else {
                null
            }
        }
        clientHolder.markError()
        if (hostToStop != null) {
            withContext(mainDispatcher) { hostToStop.requestStopSelf() }
        }
    }

    private fun currentSessionGen(): Long? =
        synchronized(stateLock) {
            if (attachedHost != null) sessionGeneration else null
        }

    private fun currentShouldRun(): Boolean = synchronized(stateLock) { desiredShouldRun }

    private fun isSessionActive(sessionGen: Long): Boolean =
        synchronized(stateLock) { attachedHost != null && sessionGeneration == sessionGen }

    private fun isForceStopped(): Boolean =
        synchronized(stateLock) { forceStopSeq > handledForceStopSeq }

    private fun isSessionActiveAndNotForceStopped(sessionGen: Long): Boolean =
        synchronized(stateLock) {
            attachedHost != null && sessionGeneration == sessionGen && forceStopSeq <= handledForceStopSeq
        }

    private fun logV(message: String) {
        if (AppPrefs.getPrefVerboseLog(preferences)) {
            Log.v(TAG, message)
        }
    }

    companion object {
        private const val TAG = "SyncthingProcCtrl"
        internal const val SHUTDOWN_GRACEFUL_TIMEOUT_MS = 5_000L
        internal const val SHUTDOWN_FORCE_KILL_TIMEOUT_MS = 2_000L

        internal fun createTlsConfig(context: Context): TlsConfig {
            val httpsCertPath = Constants.getHttpsCertFile(context)
            return try {
                val sslContext = SSLContext.getInstance("TLS")
                val trustManager = SyncthingTrustManager(httpsCertPath)
                sslContext.init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
                TlsConfig(sslContext, trustManager)
            } catch (e: NoSuchAlgorithmException) {
                Log.e(TAG, "TLS algorithm is not supported on this device", e)
                throw RuntimeException("TLS algorithm unavailable", e)
            } catch (e: KeyManagementException) {
                Log.e(
                    TAG,
                    "Failed to initialize SSLContext with SyncthingTrustManager (cert=$httpsCertPath)",
                    e,
                )
                throw RuntimeException("Invalid SSL key/trust configuration", e)
            }
        }
    }
}
