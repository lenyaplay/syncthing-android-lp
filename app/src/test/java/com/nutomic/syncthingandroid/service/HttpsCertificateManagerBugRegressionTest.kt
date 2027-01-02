package com.nutomic.syncthingandroid.service

import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
        override var isDestroyed: Boolean = false,
        private val onMutation: suspend (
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

    /** Review bug #1: cancelPending() while waiting in verification must notify active listener and unlock reuse. */
    @Test
    fun cancelPending_duringVerify_notifiesActiveListenerAndAllowsNextOperation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val certFile = tempFolder.newFile("https-cert.pem").apply { writeText("old-cert") }
        val keyFile = tempFolder.newFile("https-key.pem").apply { writeText("old-key") }
        val holder = SyncthingClientHolder(Json { ignoreUnknownKeys = true }, scope)
        holder.markStarting()
        val manager = HttpsCertificateManager(
            certFile = certFile,
            keyFile = keyFile,
            syncthingClientHolder = holder,
            appScope = scope,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            verifyTimeoutMs = 30_000L,
            fingerprintOf = { String(it) },
        )

        val firstResults = mutableListOf<HttpsCertReplaceResult>()
        val firstHost = FakeProcessHost { ioMutation, _, _, _ ->
            ioMutation()
            HttpsCertificateManager.CertMutationOutcome.StartedForVerification
        }
        manager.replaceHttpsCertificate(
            certPem = "new-cert".toByteArray(),
            keyPem = "new-key".toByteArray(),
            host = firstHost,
            listener = { result, _ -> firstResults.add(result) },
        )
        runCurrent()
        assertThat(firstResults).isEmpty()
        assertThat(certFile.readText()).isEqualTo("new-cert")

        manager.cancelPending()
        runCurrent()
        assertThat(firstResults).containsExactly(HttpsCertReplaceResult.FAILED_NOT_ONLINE)
        assertThat(certFile.readText()).isEqualTo("old-cert")
        assertThat(keyFile.readText()).isEqualTo("old-key")

        // Singleton must be usable again after cancelPending()
        holder.markOffline()
        val secondResults = mutableListOf<HttpsCertReplaceResult>()
        val secondHost = FakeProcessHost { ioMutation, _, pendingCleanup, _ ->
            ioMutation()
            pendingCleanup()
            HttpsCertificateManager.CertMutationOutcome.PendingStart
        }
        manager.replaceHttpsCertificate(
            certPem = "next-cert".toByteArray(),
            keyPem = "next-key".toByteArray(),
            host = secondHost,
            listener = { result, _ -> secondResults.add(result) },
        )
        runCurrent()
        assertThat(secondResults).containsExactly(HttpsCertReplaceResult.SUCCESS_PENDING_START)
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
            appScope = throwingScope,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            verifyTimeoutMs = 30_000L,
            fingerprintOf = { String(it) },
        )

        throwingManager.replaceHttpsCertificate(
            certPem = "new-cert".toByteArray(),
            keyPem = "new-key".toByteArray(),
            host = host,
            listener = { _, _ -> },
        )
        runCurrent()

        assertThat(uncaught.isCompleted).isTrue()
        assertThat(uncaught.await()).isInstanceOf(IllegalStateException::class.java)
        assertThat(certFile.readText()).isEqualTo("old-cert")
        assertThat(keyFile.readText()).isEqualTo("old-key")
        assertThat(File(tempFolder.root, "https-cert.pem.bak").exists()).isFalse()
        assertThat(File(tempFolder.root, "https-key.pem.bak").exists()).isFalse()

        // Manager must accept a subsequent operation after the exception
        val nextResults = mutableListOf<HttpsCertReplaceResult>()
        val okHost = FakeProcessHost { ioMutation, _, pendingCleanup, _ ->
            ioMutation()
            pendingCleanup()
            HttpsCertificateManager.CertMutationOutcome.PendingStart
        }
        throwingManager.replaceHttpsCertificate(
            certPem = "ok-cert".toByteArray(),
            keyPem = "ok-key".toByteArray(),
            host = okHost,
            listener = { result, _ -> nextResults.add(result) },
        )
        runCurrent()
        assertThat(nextResults).containsExactly(HttpsCertReplaceResult.SUCCESS_PENDING_START)
    }
}
