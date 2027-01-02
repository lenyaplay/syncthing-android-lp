package com.nutomic.syncthingandroid.service

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.MainThread
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder
import com.nutomic.syncthingandroid.http.retrofit.SyncthingConnectionState
import com.nutomic.syncthingandroid.util.CertificateValidator
import kotlinx.coroutines.Job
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

fun interface OnHttpsCertReplaceResultListener {
    fun onResult(result: HttpsCertReplaceResult, errorDetail: String?)
}

/**
 * Manages replacing and resetting the Web GUI HTTPS certificate/key files with backup,
 * post-restart fingerprint verification, and automatic rollback on failure.
 */
@Singleton
class HttpsCertificateManager internal constructor(
    private val certFile: File,
    private val keyFile: File,
    private val syncthingClientHolder: SyncthingClientHolder,
    private val scheduler: Scheduler,
    private val fingerprintOf: (ByteArray) -> String?,
) {
    @Inject
    constructor(
        context: Context,
        syncthingClientHolder: SyncthingClientHolder,
    ) : this(
        certFile = Constants.getHttpsCertFile(context),
        keyFile = Constants.getHttpsKeyFile(context),
        syncthingClientHolder = syncthingClientHolder,
        scheduler = MainHandlerScheduler(Handler(Looper.getMainLooper())),
        fingerprintOf = CertificateValidator::leafFingerprint,
    )

    interface ProcessHost {
        val isDestroyed: Boolean
        val isStoppingForConfigError: Boolean
        val shouldRun: Boolean
        fun stopBinary(keepRestarting: Boolean, force: Boolean, markOffline: Boolean)
        fun startBinary()
    }

    internal interface Scheduler {
        fun post(action: Runnable)
        fun postDelayed(action: Runnable, delayMs: Long)
        fun removeCallbacks(action: Runnable)
    }

    private class MainHandlerScheduler(private val handler: Handler) : Scheduler {
        override fun post(action: Runnable) {
            handler.post(action)
        }

        override fun postDelayed(action: Runnable, delayMs: Long) {
            handler.postDelayed(action, delayMs)
        }

        override fun removeCallbacks(action: Runnable) {
            handler.removeCallbacks(action)
        }
    }

    private var operationInProgress: Boolean = false
    private var activeListener: OnHttpsCertReplaceResultListener? = null
    private var activeCertBak: File? = null
    private var activeKeyBak: File? = null
    private var pendingRetry: Runnable? = null
    private var certVerifyWatchdog: Runnable? = null
    private var certVerifyJob: Job? = null

    /**
     * Replaces the Web GUI HTTPS certificate and key with the supplied PEM bytes, then restarts
     * Syncthing so the new files take effect. If the restart fails to bring the Web GUI back
     * online serving the supplied certificate, the previous certificate and key are restored
     * automatically.
     *
     * The bytes are expected to already be validated (see [CertificateValidator]).
     * All lifecycle orchestration is marshalled onto the main thread.
     */
    fun replaceHttpsCertificate(
        certPem: ByteArray,
        keyPem: ByteArray,
        host: ProcessHost,
        listener: OnHttpsCertReplaceResultListener,
    ) {
        scheduler.post {
            startReplaceOrReset(host, listener) {
                attemptReplace(certPem, keyPem, host, listener)
            }
        }
    }

    /**
     * Deletes the user-supplied HTTPS certificate/key so Syncthing regenerates a fresh self-signed
     * certificate at the next start, then restarts (with rollback on failure).
     */
    fun resetHttpsCertificate(
        host: ProcessHost,
        listener: OnHttpsCertReplaceResultListener,
    ) {
        scheduler.post {
            startReplaceOrReset(host, listener) {
                attemptReset(host, listener)
            }
        }
    }

    /**
     * Cancels any queued retry, watchdog timer, and state observer, restores unverified cert
     * backups if present, notifies the active listener with [HttpsCertReplaceResult.FAILED_NOT_ONLINE],
     * and resets in-progress state so this singleton remains usable across service restarts.
     */
    @MainThread
    fun cancelPending() {
        pendingRetry?.let {
            scheduler.removeCallbacks(it)
            pendingRetry = null
        }
        cancelCertVerification()
        val certBak = activeCertBak
        val keyBak = activeKeyBak
        val listener = activeListener
        activeCertBak = null
        activeKeyBak = null
        activeListener = null
        operationInProgress = false
        if (certBak != null || keyBak != null) {
            restoreFile(certBak, certFile)
            restoreFile(keyBak, keyFile)
        }
        listener?.onResult(HttpsCertReplaceResult.FAILED_NOT_ONLINE, null)
    }

    private fun finishOperation(
        listener: OnHttpsCertReplaceResultListener,
        result: HttpsCertReplaceResult,
        errorDetail: String? = null,
    ) {
        activeCertBak = null
        activeKeyBak = null
        activeListener = null
        operationInProgress = false
        listener.onResult(result, errorDetail)
    }

    private fun startReplaceOrReset(
        host: ProcessHost,
        listener: OnHttpsCertReplaceResultListener,
        action: () -> Unit,
    ) {
        if (host.isDestroyed) {
            listener.onResult(HttpsCertReplaceResult.FAILED_NOT_ONLINE, null)
            return
        }
        if (operationInProgress) {
            Log.w(TAG, "HTTPS certificate operation already in progress; rejecting concurrent request")
            listener.onResult(HttpsCertReplaceResult.FAILED, null)
            return
        }
        operationInProgress = true
        activeListener = listener
        action()
    }

    private fun attemptReplace(
        certPem: ByteArray,
        keyPem: ByteArray,
        host: ProcessHost,
        listener: OnHttpsCertReplaceResultListener,
    ) {
        pendingRetry = null
        if (host.isDestroyed) {
            finishOperation(listener, HttpsCertReplaceResult.FAILED_NOT_ONLINE)
            return
        }
        // shutdown() defers while STARTING; wait it out so our file writes don't race the binary.
        if (syncthingClientHolder.isStarting || syncthingClientHolder.isMaintenance) {
            val retry = Runnable { attemptReplace(certPem, keyPem, host, listener) }
            pendingRetry = retry
            scheduler.postDelayed(retry, RETRY_DELAY_MS)
            return
        }

        // Stop the binary so it releases the cert/key before we overwrite them.
        val shouldRun = host.shouldRun
        if (!syncthingClientHolder.isOffline) {
            host.stopBinary(keepRestarting = shouldRun, force = false, markOffline = !shouldRun)
        }

        val certBak = backupFile(certFile)
        val keyBak = backupFile(keyFile)
        activeCertBak = certBak
        activeKeyBak = keyBak

        try {
            writeBytesAtomic(certFile, certPem)
            writeBytesAtomic(keyFile, keyPem)
            restrictToOwner(keyFile)
        } catch (e: IOException) {
            Log.e(TAG, "attemptReplace: Failed to write new cert/key", e)
            restoreFile(certBak, certFile)
            restoreFile(keyBak, keyFile)
            if (host.shouldRun) {
                if (syncthingClientHolder.isError) {
                    syncthingClientHolder.markRestarting()
                }
                host.startBinary()
            } else if (!syncthingClientHolder.isOffline) {
                syncthingClientHolder.markOffline()
            }
            finishOperation(listener, HttpsCertReplaceResult.FAILED, e.message)
            return
        }

        // Captured before the restart so we can tell afterwards whether syncthing is actually
        // serving what we wrote, or replaced it with a self-signed certificate of its own.
        val expectedFingerprint = fingerprintOf(certPem)
        applyCertChangeWithVerify(certBak, keyBak, expectedFingerprint, host, listener)
    }

    private fun attemptReset(
        host: ProcessHost,
        listener: OnHttpsCertReplaceResultListener,
    ) {
        pendingRetry = null
        if (host.isDestroyed) {
            finishOperation(listener, HttpsCertReplaceResult.FAILED_NOT_ONLINE)
            return
        }
        if (syncthingClientHolder.isStarting || syncthingClientHolder.isMaintenance) {
            val retry = Runnable { attemptReset(host, listener) }
            pendingRetry = retry
            scheduler.postDelayed(retry, RETRY_DELAY_MS)
            return
        }

        val shouldRun = host.shouldRun
        if (!syncthingClientHolder.isOffline) {
            host.stopBinary(keepRestarting = shouldRun, force = false, markOffline = !shouldRun)
        }

        val certBak = backupFile(certFile)
        val keyBak = backupFile(keyFile)
        activeCertBak = certBak
        activeKeyBak = keyBak
        // Removing the files makes syncthing generate a fresh self-signed certificate at startup.
        deleteQuietly(certFile)
        deleteQuietly(keyFile)

        // No expected fingerprint: regenerating is the whole point here, so any certificate
        // syncthing comes up with is the right one.
        applyCertChangeWithVerify(certBak, keyBak, null, host, listener)
    }

    private fun applyCertChangeWithVerify(
        certBak: File?,
        keyBak: File?,
        expectedFingerprint: String?,
        host: ProcessHost,
        listener: OnHttpsCertReplaceResultListener,
    ) {
        if (host.shouldRun) {
            verifyRestartAndRollback(certBak, keyBak, expectedFingerprint, host, listener)
        } else {
            // Not currently meant to run; the new files will take effect on next start.
            deleteQuietly(certBak)
            deleteQuietly(keyBak)
            if (!syncthingClientHolder.isOffline) {
                syncthingClientHolder.markOffline()
            }
            finishOperation(listener, HttpsCertReplaceResult.SUCCESS_PENDING_START)
        }
    }

    private fun cancelCertVerification() {
        certVerifyWatchdog?.let {
            scheduler.removeCallbacks(it)
            certVerifyWatchdog = null
        }
        certVerifyJob?.let {
            it.cancel()
            certVerifyJob = null
        }
    }

    /**
     * Restarts the binary and watches the connection state: failure on Offline / watchdog timeout.
     *
     * Reaching Online is necessary but not sufficient. When syncthing cannot load the cert/key
     * pair it does not fail — it generates a fresh self-signed certificate, overwrites the files,
     * and starts normally. So success additionally requires the certificate on disk to still be
     * the one we wrote, identified by [expectedFingerprint].
     */
    private fun verifyRestartAndRollback(
        certBak: File?,
        keyBak: File?,
        expectedFingerprint: String?,
        host: ProcessHost,
        listener: OnHttpsCertReplaceResultListener,
    ) {
        cancelCertVerification()
        var resolved = false
        var failureReason = HttpsCertReplaceResult.FAILED_NOT_ONLINE

        val finishFailure = {
            // Stop first, then restore. In the FAILED_CERT_REJECTED case syncthing is running and
            // serving a certificate that differs from the file on disk; restoring the file
            // underneath a live instance would leave SyncthingTrustManager pinning against a
            // certificate that is not the one being served, so any request in that window fails.
            val shouldRunNow = host.shouldRun
            if (!syncthingClientHolder.isOffline && !syncthingClientHolder.isRestarting) {
                // Force stop even if hung in Starting before restoring cert backups.
                host.stopBinary(
                    keepRestarting = shouldRunNow,
                    force = true,
                    markOffline = !shouldRunNow,
                )
            }
            restoreFile(certBak, certFile)
            restoreFile(keyBak, keyFile)
            if (!host.isStoppingForConfigError && !host.isDestroyed && shouldRunNow) {
                if (syncthingClientHolder.isError) {
                    syncthingClientHolder.markRestarting()
                }
                // Bring the previous, known-good certificate back online.
                host.startBinary()
            } else if (!syncthingClientHolder.isOffline) {
                syncthingClientHolder.markOffline()
            }
            finishOperation(listener, failureReason)
        }

        val finishSuccess = {
            if (expectedFingerprint != null && !certFileHasFingerprint(certFile, expectedFingerprint)) {
                Log.w(
                    TAG,
                    "verifyRestartAndRollback: Syncthing replaced the supplied certificate " +
                        "with a generated one; rolling back.",
                )
                failureReason = HttpsCertReplaceResult.FAILED_CERT_REJECTED
                finishFailure()
            } else {
                deleteQuietly(certBak)
                deleteQuietly(keyBak)
                finishOperation(listener, HttpsCertReplaceResult.SUCCESS)
            }
        }

        val watchdog = Runnable {
            if (host.isDestroyed || resolved) {
                return@Runnable
            }
            resolved = true
            cancelCertVerification()
            if (syncthingClientHolder.isOnline) {
                finishSuccess()
            } else {
                finishFailure()
            }
        }
        certVerifyWatchdog = watchdog

        if (syncthingClientHolder.isError) {
            syncthingClientHolder.markRestarting()
        }
        try {
            host.startBinary()
        } catch (e: RuntimeException) {
            cancelCertVerification()
            restoreFile(certBak, certFile)
            restoreFile(keyBak, keyFile)
            activeCertBak = null
            activeKeyBak = null
            activeListener = null
            operationInProgress = false
            throw e
        }
        if (host.isStoppingForConfigError || host.isDestroyed) {
            cancelCertVerification()
            restoreFile(certBak, certFile)
            restoreFile(keyBak, keyFile)
            finishOperation(listener, failureReason)
            return
        }

        scheduler.postDelayed(watchdog, HTTPS_CERT_VERIFY_TIMEOUT_MS)
        // Observe after startBinary so StateFlow conflation cannot drop Starting or race
        // with a pre-existing Offline state before the new startup begins.
        certVerifyJob = syncthingClientHolder.observeConnectionState(onState = { state ->
            if (host.isDestroyed || resolved) {
                return@observeConnectionState
            }
            val success = state is SyncthingConnectionState.Online
            val failure = state is SyncthingConnectionState.Offline
            if (!success && !failure) {
                return@observeConnectionState
            }
            resolved = true
            cancelCertVerification()
            if (success) {
                finishSuccess()
            } else {
                finishFailure()
            }
        })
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
        internal const val RETRY_DELAY_MS = 1_000L

        /**
         * Backstop timeout for [verifyRestartAndRollback] in case the state machine never reaches
         * a terminal state (e.g. the binary crashed via a path that doesn't transition to ERROR).
         */
        internal const val HTTPS_CERT_VERIFY_TIMEOUT_MS = 30_000L
    }
}
