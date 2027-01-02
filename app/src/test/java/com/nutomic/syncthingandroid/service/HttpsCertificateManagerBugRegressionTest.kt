package com.nutomic.syncthingandroid.service

import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class HttpsCertificateManagerBugRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeProcessHost(
        var onMutation: suspend (
            ioMutation: () -> Unit,
            onWriteErrorRollback: () -> Unit,
            onPendingStartCleanup: () -> Unit,
            onAbortRollback: () -> Unit,
        ) -> HttpsCertificateManager.CertMutationOutcome,
    ) : HttpsCertificateManager.ProcessHost {
        override suspend fun runCertMutation(
            ioMutation: () -> Unit,
            onWriteErrorRollback: () -> Unit,
            onPendingStartCleanup: () -> Unit,
            onAbortRollback: () -> Unit,
        ): HttpsCertificateManager.CertMutationOutcome =
            onMutation(ioMutation, onWriteErrorRollback, onPendingStartCleanup, onAbortRollback)

        override suspend fun runCertRollback(ioRollback: () -> Unit) {
            ioRollback()
        }
    }

    /** Review bug #1: cancelPending() while waiting in verification must notify active caller and unlock reuse. */
    @Test
    fun cancelPending_duringVerify_notifiesActiveListenerAndAllowsNextOperation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val certFile = tempFolder.newFile("https-cert.pem").apply { writeText("old-cert") }
        val keyFile = tempFolder.newFile("https-key.pem").apply { writeText("old-key") }
        val holder = SyncthingClientHolder(Json { ignoreUnknownKeys = true }, scope)
        holder.markStarting()
        val host = FakeProcessHost { ioMutation, _, _, _ ->
            ioMutation()
            HttpsCertificateManager.CertMutationOutcome.StartedForVerification
        }
        val manager = HttpsCertificateManager(
            certFile = certFile,
            keyFile = keyFile,
            syncthingClientHolder = holder,
            processHost = host,
            appScope = scope,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            verifyTimeoutMs = 30_000L,
            fingerprintOf = { String(it) },
        )

        val firstDeferred = async {
            manager.replaceHttpsCertificate(
                certPem = "new-cert".toByteArray(),
                keyPem = "new-key".toByteArray(),
            )
        }
        runCurrent()
        assertThat(firstDeferred.isCompleted).isFalse()
        assertThat(certFile.readText()).isEqualTo("new-cert")

        manager.cancelPending()
        runCurrent()
        assertThat(firstDeferred.isCompleted).isTrue()
        assertThat(firstDeferred.await().result).isEqualTo(HttpsCertReplaceResult.FAILED_NOT_ONLINE)
        assertThat(certFile.readText()).isEqualTo("old-cert")
        assertThat(keyFile.readText()).isEqualTo("old-key")

        // Singleton must be usable again after cancelPending()
        holder.markOffline()
        host.onMutation = { ioMutation, _, pendingCleanup, _ ->
            ioMutation()
            pendingCleanup()
            HttpsCertificateManager.CertMutationOutcome.PendingStart
        }
        val secondDeferred = async {
            manager.replaceHttpsCertificate(
                certPem = "next-cert".toByteArray(),
                keyPem = "next-key".toByteArray(),
            )
        }
        runCurrent()
        assertThat(secondDeferred.await().result).isEqualTo(HttpsCertReplaceResult.SUCCESS_PENDING_START)
        assertThat(certFile.readText()).isEqualTo("next-cert")
    }

    /** Review bug #2: RuntimeException during startup must restore cert/key backups and reset in-progress state. */
    @Test
    fun replaceHttpsCertificate_mutationThrows_restoresBackupsAndResetsInProgress() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val certFile = tempFolder.newFile("https-cert.pem").apply { writeText("old-cert") }
        val keyFile = tempFolder.newFile("https-key.pem").apply { writeText("old-key") }
        val holder = SyncthingClientHolder(Json { ignoreUnknownKeys = true }, scope)

        val uncaught = CompletableDeferred<Throwable>()
        val host = FakeProcessHost { ioMutation, _, _, abortRollback ->
            ioMutation()
            abortRollback()
            throw IllegalStateException("boom")
        }
        val throwingScope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + dispatcher + kotlinx.coroutines.CoroutineExceptionHandler { _, t -> uncaught.complete(t) },
        )
        val throwingManager = HttpsCertificateManager(
            certFile = certFile,
            keyFile = keyFile,
            syncthingClientHolder = holder,
            processHost = host,
            appScope = throwingScope,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            verifyTimeoutMs = 30_000L,
            fingerprintOf = { String(it) },
        )

        val firstResult = runCatching {
            throwingManager.replaceHttpsCertificate(
                certPem = "new-cert".toByteArray(),
                keyPem = "new-key".toByteArray(),
            )
        }
        runCurrent()

        assertThat(uncaught.isCompleted).isFalse()
        assertThat(firstResult.exceptionOrNull()).isInstanceOf(IllegalStateException::class.java)
        assertThat(certFile.readText()).isEqualTo("old-cert")
        assertThat(keyFile.readText()).isEqualTo("old-key")
        assertThat(File(tempFolder.root, "https-cert.pem.bak").exists()).isFalse()
        assertThat(File(tempFolder.root, "https-key.pem.bak").exists()).isFalse()

        // Manager must accept a subsequent operation after the exception
        host.onMutation = { ioMutation, _, pendingCleanup, _ ->
            ioMutation()
            pendingCleanup()
            HttpsCertificateManager.CertMutationOutcome.PendingStart
        }
        val nextDeferred = async {
            throwingManager.replaceHttpsCertificate(
                certPem = "ok-cert".toByteArray(),
                keyPem = "ok-key".toByteArray(),
            )
        }
        runCurrent()
        assertThat(nextDeferred.await().result).isEqualTo(HttpsCertReplaceResult.SUCCESS_PENDING_START)
    }
}
