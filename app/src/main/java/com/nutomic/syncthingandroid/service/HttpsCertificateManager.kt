package com.nutomic.syncthingandroid.service

import android.content.Context
import android.util.Log
import androidx.annotation.MainThread
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder
import com.nutomic.syncthingandroid.http.retrofit.SyncthingConnectionState
import com.nutomic.syncthingandroid.util.CertificateValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Outcome of [HttpsCertificateManager.replaceHttpsCertificate] /
 * [HttpsCertificateManager.resetHttpsCertificate].
 */
enum class HttpsCertReplaceResult {
    /**
     * The new certificate was applied and Syncthing came back online serving it.
     */
    SUCCESS,

    /**
     * The files were written but Syncthing is not currently meant to run; applies on next start.
     */
    SUCCESS_PENDING_START,

    /**
     * Writing the files failed; the previous certificate was restored. Carries a detail message.
     */
    FAILED,

    /**
     * Syncthing came online but was not serving the new certificate: it could not load the
     * cert/key pair and generated a replacement self-signed certificate instead of failing.
     * The previous certificate has been restored.
     */
    FAILED_CERT_REJECTED,

    /**
     * Syncthing did not come back online at all; the previous certificate was restored.
     */
    FAILED_NOT_ONLINE,
}

data class HttpsCertOutcome(
    val result: HttpsCertReplaceResult,
    val errorDetail: String? = null,
)

/**
 * Manages replacing and resetting the Web GUI HTTPS certificate/key files with backup,
 * post-restart fingerprint verification, and automatic rollback on failure.
 */
@Singleton
class HttpsCertificateManager internal constructor(
    private val certFile: File,
    private val keyFile: File,
    private val syncthingClientHolder: SyncthingClientHolder,
    private val processHost: ProcessHost,
    private val appScope: CoroutineScope,
    private val mainDispatcher: CoroutineDispatcher,
    private val ioDispatcher: CoroutineDispatcher,
    private val verifyTimeoutMs: Long,
    private val fingerprintOf: (ByteArray) -> String?,
) {
    @Inject
    constructor(
        context: Context,
        syncthingClientHolder: SyncthingClientHolder,
        processHost: ProcessHost,
        @ApplicationScope appScope: CoroutineScope,
    ) : this(
        certFile = Constants.getHttpsCertFile(context),
        keyFile = Constants.getHttpsKeyFile(context),
        syncthingClientHolder = syncthingClientHolder,
        processHost = processHost,
        appScope = appScope,
        mainDispatcher = Dispatchers.Main,
        ioDispatcher = Dispatchers.IO,
        verifyTimeoutMs = HTTPS_CERT_VERIFY_TIMEOUT_MS,
        fingerprintOf = CertificateValidator::leafFingerprint,
    )

    sealed interface CertMutationOutcome {
        data object StartedForVerification : CertMutationOutcome
        data object PendingStart : CertMutationOutcome
        data class WriteFailed(val errorDetail: String?) : CertMutationOutcome
        data object FailedNotOnline : CertMutationOutcome
    }

    interface ProcessHost {
        suspend fun runCertMutation(
            ioMutation: () -> Unit,
            onWriteErrorRollback: () -> Unit,
            onPendingStartCleanup: () -> Unit,
            onAbortRollback: () -> Unit,
        ): CertMutationOutcome

        suspend fun runCertRollback(ioRollback: () -> Unit)
    }

    private val fileLock = Any()
    private var operationInProgress: Boolean = false
    private var activeResult: CompletableDeferred<HttpsCertOutcome>? = null
    private var activeCertBak: File? = null
    private var activeKeyBak: File? = null
    private var operationJob: Job? = null

    /**
     * Replaces the Web GUI HTTPS certificate and key with the supplied PEM bytes, then restarts
     * Syncthing if a service is running so the new files take effect. If the restart fails to
     * bring the Web GUI back online serving the supplied certificate, the previous certificate
     * and key are restored automatically.
     *
     * The bytes are expected to already be validated (see [CertificateValidator]).
     */
    suspend fun replaceHttpsCertificate(
        certPem: ByteArray,
        keyPem: ByteArray,
    ): HttpsCertOutcome {
        val expectedFingerprint = fingerprintOf(certPem)
        return runOperation(expectedFingerprint) {
            var certBak: File? = null
            var keyBak: File? = null
            val outcome = processHost.runCertMutation(
                ioMutation = {
                    synchronized(fileLock) {
                        certBak = backupFile(certFile)
                        keyBak = backupFile(keyFile)
                        activeCertBak = certBak
                        activeKeyBak = keyBak
                        try {
                            writeBytesAtomic(certFile, certPem)
                            writeBytesAtomic(keyFile, keyPem)
                            restrictToOwner(keyFile)
                        } catch (e: IOException) {
                            Log.e(TAG, "replaceHttpsCertificate: Failed to write new cert/key", e)
                            throw e
                        }
                    }
                },
                onWriteErrorRollback = {
                    restoreBackupsLocked(certBak, keyBak)
                },
                onPendingStartCleanup = {
                    deleteBackupsLocked(certBak, keyBak)
                },
                onAbortRollback = {
                    restoreBackupsLocked(certBak, keyBak)
                },
            )
            MutationResult(outcome, certBak, keyBak)
        }
    }

    /**
     * Deletes the user-supplied HTTPS certificate/key so Syncthing regenerates a fresh self-signed
     * certificate at the next start, then restarts (with rollback on failure) if a service is
     * running.
     */
    suspend fun resetHttpsCertificate(): HttpsCertOutcome {
        return runOperation(expectedFingerprint = null) {
            var certBak: File? = null
            var keyBak: File? = null
            val outcome = processHost.runCertMutation(
                ioMutation = {
                    synchronized(fileLock) {
                        certBak = backupFile(certFile)
                        keyBak = backupFile(keyFile)
                        activeCertBak = certBak
                        activeKeyBak = keyBak
                        // Removing the files makes syncthing generate a fresh self-signed certificate at startup.
                        deleteQuietly(certFile)
                        deleteQuietly(keyFile)
                    }
                },
                onWriteErrorRollback = {
                    restoreBackupsLocked(certBak, keyBak)
                },
                onPendingStartCleanup = {
                    deleteBackupsLocked(certBak, keyBak)
                },
                onAbortRollback = {
                    restoreBackupsLocked(certBak, keyBak)
                },
            )
            MutationResult(outcome, certBak, keyBak)
        }
    }

    /**
     * Cancels any in-flight certificate operation, restores unverified cert backups if present,
     * resolves the active caller with [HttpsCertReplaceResult.FAILED_NOT_ONLINE], and resets
     * in-progress state so this singleton remains usable across service restarts.
     */
    @MainThread
    fun cancelPending() {
        operationJob?.cancel()
        operationJob = null
        val certBak: File?
        val keyBak: File?
        synchronized(fileLock) {
            certBak = activeCertBak
            keyBak = activeKeyBak
            activeCertBak = null
            activeKeyBak = null
        }
        val resultDeferred = activeResult
        activeResult = null
        operationInProgress = false
        if (certBak != null || keyBak != null) {
            appScope.launch(ioDispatcher) {
                restoreBackupsLocked(certBak, keyBak)
            }
        }
        resultDeferred?.complete(HttpsCertOutcome(HttpsCertReplaceResult.FAILED_NOT_ONLINE))
    }

    private fun restoreBackupsLocked(certBak: File?, keyBak: File?) {
        synchronized(fileLock) {
            restoreFile(certBak, certFile)
            restoreFile(keyBak, keyFile)
            if (activeCertBak === certBak) activeCertBak = null
            if (activeKeyBak === keyBak) activeKeyBak = null
        }
    }

    private fun deleteBackupsLocked(certBak: File?, keyBak: File?) {
        synchronized(fileLock) {
            deleteQuietly(certBak)
            deleteQuietly(keyBak)
            if (activeCertBak === certBak) activeCertBak = null
            if (activeKeyBak === keyBak) activeKeyBak = null
        }
    }

    private data class MutationResult(
        val outcome: CertMutationOutcome,
        val certBak: File?,
        val keyBak: File?,
    )

    private suspend fun runOperation(
        expectedFingerprint: String?,
        performMutation: suspend () -> MutationResult,
    ): HttpsCertOutcome {
        val resultDeferred = CompletableDeferred<HttpsCertOutcome>()
        appScope.launch(mainDispatcher) {
            if (operationInProgress) {
                Log.w(
                    TAG,
                    "HTTPS certificate operation already in progress; rejecting concurrent request",
                )
                resultDeferred.complete(HttpsCertOutcome(HttpsCertReplaceResult.FAILED))
                return@launch
            }
            operationInProgress = true
            activeResult = resultDeferred
            val job = launch(mainDispatcher) {
                try {
                    val mutation = performMutation()
                    when (val outcome = mutation.outcome) {
                        CertMutationOutcome.PendingStart ->
                            finishOperation(resultDeferred, HttpsCertReplaceResult.SUCCESS_PENDING_START)

                        is CertMutationOutcome.WriteFailed ->
                            finishOperation(
                                resultDeferred,
                                HttpsCertReplaceResult.FAILED,
                                outcome.errorDetail,
                            )

                        CertMutationOutcome.FailedNotOnline ->
                            finishOperation(resultDeferred, HttpsCertReplaceResult.FAILED_NOT_ONLINE)

                        CertMutationOutcome.StartedForVerification -> {
                            verifyAndMaybeRollback(
                                certBak = mutation.certBak,
                                keyBak = mutation.keyBak,
                                expectedFingerprint = expectedFingerprint,
                                resultDeferred = resultDeferred,
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    if (activeResult === resultDeferred) {
                        synchronized(fileLock) {
                            activeCertBak = null
                            activeKeyBak = null
                        }
                        activeResult = null
                        operationJob = null
                        operationInProgress = false
                    }
                    resultDeferred.completeExceptionally(e)
                }
            }
            operationJob = job
        }
        return resultDeferred.await()
    }

    private suspend fun verifyAndMaybeRollback(
        certBak: File?,
        keyBak: File?,
        expectedFingerprint: String?,
        resultDeferred: CompletableDeferred<HttpsCertOutcome>,
    ) {
        val terminalState = withTimeoutOrNull(verifyTimeoutMs) {
            syncthingClientHolder.connectionState.first {
                it is SyncthingConnectionState.Online || it is SyncthingConnectionState.Offline
            }
        }
        val cameOnline = when (terminalState) {
            is SyncthingConnectionState.Online -> true
            is SyncthingConnectionState.Offline -> false
            is SyncthingConnectionState.Transitioning, null -> syncthingClientHolder.isOnline
        }

        if (cameOnline) {
            val fingerprintMatches = expectedFingerprint == null || withContext(ioDispatcher) {
                certFileHasFingerprint(certFile, expectedFingerprint)
            }
            if (fingerprintMatches) {
                withContext(ioDispatcher) {
                    deleteBackupsLocked(certBak, keyBak)
                }
                finishOperation(resultDeferred, HttpsCertReplaceResult.SUCCESS)
                return
            }
            Log.w(
                TAG,
                "verifyAndMaybeRollback: Syncthing replaced the supplied certificate " +
                    "with a generated one; rolling back.",
            )
            processHost.runCertRollback {
                restoreBackupsLocked(certBak, keyBak)
            }
            finishOperation(resultDeferred, HttpsCertReplaceResult.FAILED_CERT_REJECTED)
        } else {
            processHost.runCertRollback {
                restoreBackupsLocked(certBak, keyBak)
            }
            finishOperation(resultDeferred, HttpsCertReplaceResult.FAILED_NOT_ONLINE)
        }
    }

    private fun finishOperation(
        resultDeferred: CompletableDeferred<HttpsCertOutcome>,
        result: HttpsCertReplaceResult,
        errorDetail: String? = null,
    ) {
        if (activeResult !== resultDeferred) {
            return
        }
        synchronized(fileLock) {
            activeCertBak = null
            activeKeyBak = null
        }
        activeResult = null
        operationJob = null
        operationInProgress = false
        resultDeferred.complete(HttpsCertOutcome(result, errorDetail))
    }

    private fun certFileHasFingerprint(file: File, expected: String): Boolean {
        return try {
            expected == fingerprintOf(file.readBytes())
        } catch (e: IOException) {
            Log.w(TAG, "certFileHasFingerprint: Failed to read ${file.name}", e)
            false
        }
    }

    private fun backupFile(file: File): File? {
        if (!file.exists()) {
            return null
        }
        val bak = File(file.parentFile, "${file.name}.bak")
        deleteQuietly(bak)
        if (file.renameTo(bak)) {
            return bak
        }
        Log.w(TAG, "backupFile: Failed to back up ${file.name}")
        return null
    }

    private fun restoreFile(bak: File?, target: File) {
        if (bak == null || !bak.exists()) {
            return
        }
        deleteQuietly(target)
        if (!bak.renameTo(target)) {
            Log.w(TAG, "restoreFile: Failed to restore ${target.name}")
        }
    }

    private fun deleteQuietly(file: File?) {
        if (file != null && file.exists() && !file.delete()) {
            Log.w(TAG, "deleteQuietly: Failed to delete ${file.name}")
        }
    }

    @Throws(IOException::class)
    private fun writeBytesAtomic(target: File, data: ByteArray) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(data)
            fos.flush()
            fos.fd.sync()
        }
        if (!tmp.renameTo(target)) {
            deleteQuietly(tmp)
            throw IOException("Failed to rename ${tmp.name} to ${target.name}")
        }
    }

    private fun restrictToOwner(file: File) {
        // Mirror syncthing core, which writes the HTTPS key with 0600 permissions.
        file.setReadable(false, false)
        file.setReadable(true, true)
        file.setWritable(false, false)
        file.setWritable(true, true)
        file.setExecutable(false, false)
    }

    companion object {
        private const val TAG = "HttpsCertManager"

        /**
         * Backstop timeout for post-restart verification in case the state machine never reaches
         * a terminal state (e.g. the binary crashed via a path that doesn't transition to ERROR).
         */
        internal const val HTTPS_CERT_VERIFY_TIMEOUT_MS = 30_000L
    }
}
