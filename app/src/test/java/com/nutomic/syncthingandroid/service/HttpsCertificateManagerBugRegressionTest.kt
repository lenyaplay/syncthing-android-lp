package com.nutomic.syncthingandroid.service

import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder
import kotlinx.serialization.json.Json
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class HttpsCertificateManagerBugRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class ImmediateScheduler : HttpsCertificateManager.Scheduler {
        val delayed = mutableListOf<Runnable>()

        override fun post(action: Runnable) {
            action.run()
        }

        override fun postDelayed(action: Runnable, delayMs: Long) {
            delayed.add(action)
        }

        override fun removeCallbacks(action: Runnable) {
            delayed.remove(action)
        }
    }

    private class FakeProcessHost(
        override var isDestroyed: Boolean = false,
        override var isStoppingForConfigError: Boolean = false,
        override var shouldRun: Boolean = true,
        private val onStart: () -> Unit = {},
    ) : HttpsCertificateManager.ProcessHost {
        override fun stopBinary(keepRestarting: Boolean, force: Boolean, markOffline: Boolean) = Unit
        override fun startBinary() = onStart()
    }

    /** Review bug #1: cancelPending() while waiting in retry must notify the active listener and unlock reuse. */
    @Test
    fun cancelPending_duringRetry_notifiesActiveListenerAndAllowsNextOperation() {
        val certFile = tempFolder.newFile("https-cert.pem").apply { writeText("old-cert") }
        val keyFile = tempFolder.newFile("https-key.pem").apply { writeText("old-key") }
        val holder = SyncthingClientHolder(Json { ignoreUnknownKeys = true })
        holder.markStarting()
        val scheduler = ImmediateScheduler()
        val manager = HttpsCertificateManager(
            certFile = certFile,
            keyFile = keyFile,
            syncthingClientHolder = holder,
            scheduler = scheduler,
            fingerprintOf = { String(it) },
        )

        val firstResults = mutableListOf<HttpsCertReplaceResult>()
        manager.replaceHttpsCertificate(
            certPem = "new-cert".toByteArray(),
            keyPem = "new-key".toByteArray(),
            host = FakeProcessHost(shouldRun = false),
            listener = { result, _ -> firstResults.add(result) },
        )
        assertThat(scheduler.delayed).hasSize(1)
        assertThat(firstResults).isEmpty()

        manager.cancelPending()
        assertThat(scheduler.delayed).isEmpty()
        assertThat(firstResults).containsExactly(HttpsCertReplaceResult.FAILED_NOT_ONLINE)

        // Singleton must be usable again after cancelPending()
        holder.markOffline()
        val secondResults = mutableListOf<HttpsCertReplaceResult>()
        manager.replaceHttpsCertificate(
            certPem = "next-cert".toByteArray(),
            keyPem = "next-key".toByteArray(),
            host = FakeProcessHost(shouldRun = false),
            listener = { result, _ -> secondResults.add(result) },
        )
        assertThat(secondResults).containsExactly(HttpsCertReplaceResult.SUCCESS_PENDING_START)
        assertThat(certFile.readText()).isEqualTo("next-cert")
    }

    /** Review bug #2: RuntimeException from startBinary() must restore cert/key backups and reset in-progress state. */
    @Test
    fun verifyRestartAndRollback_startBinaryThrows_restoresBackupsAndResetsInProgress() {
        val certFile = tempFolder.newFile("https-cert.pem").apply { writeText("old-cert") }
        val keyFile = tempFolder.newFile("https-key.pem").apply { writeText("old-key") }
        val holder = SyncthingClientHolder(Json { ignoreUnknownKeys = true })
        val scheduler = ImmediateScheduler()
        val manager = HttpsCertificateManager(
            certFile = certFile,
            keyFile = keyFile,
            syncthingClientHolder = holder,
            scheduler = scheduler,
            fingerprintOf = { String(it) },
        )

        var threw = false
        try {
            manager.replaceHttpsCertificate(
                certPem = "new-cert".toByteArray(),
                keyPem = "new-key".toByteArray(),
                host = FakeProcessHost(shouldRun = true, onStart = { throw IllegalStateException("boom") }),
                listener = { _, _ -> },
            )
        } catch (expected: IllegalStateException) {
            threw = true
        }

        assertThat(threw).isTrue()
        assertThat(certFile.readText()).isEqualTo("old-cert")
        assertThat(keyFile.readText()).isEqualTo("old-key")
        assertThat(File(tempFolder.root, "https-cert.pem.bak").exists()).isFalse()
        assertThat(File(tempFolder.root, "https-key.pem.bak").exists()).isFalse()

        // Manager must accept a subsequent operation after the exception
        val nextResults = mutableListOf<HttpsCertReplaceResult>()
        manager.replaceHttpsCertificate(
            certPem = "ok-cert".toByteArray(),
            keyPem = "ok-key".toByteArray(),
            host = FakeProcessHost(shouldRun = false),
            listener = { result, _ -> nextResults.add(result) },
        )
        assertThat(nextResults).containsExactly(HttpsCertReplaceResult.SUCCESS_PENDING_START)
    }
}
