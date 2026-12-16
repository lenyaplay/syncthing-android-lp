import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.TimeUnit
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.logging.Logging
import org.gradle.api.provider.Property
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

fun resolveAdbBinary(): String {
    val isWindows = System.getProperty("os.name").contains("win", ignoreCase = true)
    val adbName = if (isWindows) "adb.exe" else "adb"
    val sdkDir = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
    if (!sdkDir.isNullOrBlank()) {
        val sdkAdb = File(sdkDir, "platform-tools/$adbName")
        if (sdkAdb.isFile) return sdkAdb.absolutePath
    }
    return "adb"
}

abstract class HostSyncthingService : BuildService<HostSyncthingService.Params>, AutoCloseable {

    interface Params : BuildServiceParameters {
        val binaryFile: RegularFileProperty
        val homeDir: DirectoryProperty
        val configSourceDir: DirectoryProperty
        val fixturesSourceDir: DirectoryProperty
        val adbBinary: Property<String>
    }

    private val logger = Logging.getLogger(HostSyncthingService::class.java)
    private var process: Process? = null

    @Synchronized
    fun startIfNeeded() {
        if (process?.isAlive == true) return

        val binary = parameters.binaryFile.get().asFile
        if (!binary.isFile) {
            throw GradleException("Host Syncthing binary not found at: ${binary.absolutePath}")
        }

        val homeDir = parameters.homeDir.get().asFile
        if (homeDir.exists() && !homeDir.deleteRecursively()) {
            throw GradleException(
                "Failed to clean ${homeDir.absolutePath}. A previous syncthing process may still be running."
            )
        }
        homeDir.mkdirs()

        val configSource = parameters.configSourceDir.get().asFile
        if (configSource.exists()) {
            configSource.copyRecursively(homeDir, overwrite = true)
        } else {
            logger.warn("WARN: Host config directory not found at ${configSource.absolutePath}")
        }

        val fixturesSource = parameters.fixturesSourceDir.get().asFile
        if (fixturesSource.exists()) {
            fixturesSource.copyRecursively(File(homeDir, "fixtures"), overwrite = true)
        }
        generateDynamicFixtures(File(homeDir, "fixtures"))

        val logFile = File(homeDir, "syncthing.log")
        val pb = ProcessBuilder(
            binary.absolutePath, "serve",
            "--home=${homeDir.absolutePath}",
            "--gui-address=127.0.0.1:18384",
            "--no-browser", "--no-restart", "--no-upgrade"
        )
        pb.directory(homeDir)
        pb.redirectErrorStream(true)
        pb.redirectOutput(logFile)

        val proc = pb.start()
        process = proc

        try {
            waitForHostSyncthing(proc, logFile)
        } catch (e: Exception) {
            proc.destroyForcibly()
            process = null
            throw e
        }

        logger.lifecycle("Host Syncthing is ready on 127.0.0.1:18384 (sync port 22011)")
        runAdb("reverse", "tcp:22011", "tcp:22011")
        runAdb("reverse", "tcp:18384", "tcp:18384")
    }

    @Synchronized
    override fun close() {
        val proc = process ?: return
        logger.lifecycle("Stopping host Syncthing...")
        proc.toHandle().descendants().forEach { it.destroyForcibly() }
        proc.destroyForcibly()
        proc.waitFor(5, TimeUnit.SECONDS)
        process = null

        runAdb("reverse", "--remove", "tcp:22011")
        runAdb("reverse", "--remove", "tcp:18384")
    }

    private fun waitForHostSyncthing(proc: Process, logFile: File, timeoutMs: Long = 15_000) {
        val healthUrl = URI.create("https://127.0.0.1:18384/rest/noauth/health").toURL()
        val sslContext = SSLContext.getInstance("TLS").apply {
            val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            })
            init(null, trustAll, SecureRandom())
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastError: String? = null

        while (System.currentTimeMillis() < deadline) {
            if (!proc.isAlive) {
                val logTail = if (logFile.exists()) logFile.readLines().takeLast(30)
                    .joinToString("\n") else "No log"
                throw GradleException("Host Syncthing exited prematurely (code ${proc.exitValue()}).\n$logTail")
            }

            var conn: HttpURLConnection? = null
            try {
                conn = healthUrl.openConnection() as HttpsURLConnection
                conn.sslSocketFactory = sslContext.socketFactory
                conn.setHostnameVerifier { _, _ -> true }
                conn.connectTimeout = 500
                conn.readTimeout = 500
                if (conn.responseCode == 200) return
                lastError = "HTTP ${conn.responseCode}"
            } catch (e: IOException) {
                // Expected while the process is still binding to the port (ConnectException / SocketTimeoutException)
                lastError = e.message
            } finally {
                conn?.disconnect()
            }

            Thread.sleep(300)
        }

        throw GradleException(
            "Timed out waiting for host Syncthing on 127.0.0.1:18384 (last error: $lastError). Check ${logFile.absolutePath}"
        )
    }

    private fun runAdb(vararg args: String) {
        val adb = parameters.adbBinary.get()
        val serial = System.getenv("ANDROID_SERIAL")?.takeIf { it.isNotBlank() }
        val fullArgs = buildList {
            add(adb)
            if (serial != null) {
                add("-s")
                add(serial)
            }
            addAll(args)
        }
        val cmd = fullArgs.joinToString(" ")

        try {
            val proc = ProcessBuilder(fullArgs)
                .redirectErrorStream(true)
                .start()

            if (!proc.waitFor(5, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                logger.warn("WARN: '$cmd' timed out after 5s. Skipping port forwarding.")
                return
            }

            val output = proc.inputStream.bufferedReader().readText().trim()
            val exitCode = proc.exitValue()
            if (exitCode != 0) {
                val details = output.ifEmpty { "No output" }
                logger.warn("WARN: '$cmd' failed (exit code $exitCode): $details")
            }
        } catch (e: Exception) {
            logger.warn("WARN: Failed to run '$cmd': ${e.message}")
        }
    }

    private fun generateDynamicFixtures(fixtureRoot: File) {
        fixtureRoot.mkdirs()

        val chunkSize = 128 * 1024 // 131,072 bytes (Syncthing's default block size = 128 KiB for files <= 256 MiB)

        // 1. Block-boundary and multi-block files (distinct seeds ensure distinct hashes)
        generateDeterministicFile(File(fixtureRoot, "chunk_minus_1.bin"), chunkSize - 1, seed = 101L)
        generateDeterministicFile(File(fixtureRoot, "chunk_exact.bin"), chunkSize, seed = 102L)
        generateDeterministicFile(File(fixtureRoot, "chunk_plus_1.bin"), chunkSize + 1, seed = 103L)
        generateDeterministicFile(File(fixtureRoot, "random_2mb.bin"), 2 * 1024 * 1024, seed = 42L)

        // 2. Empty directories (Git does not track empty dirs, so create them on the fly)
        File(fixtureRoot, "empty_dir").mkdirs()
        File(fixtureRoot, "nested_empty/level2/level3").mkdirs()
    }

    private fun generateDeterministicFile(target: File, sizeBytes: Int, seed: Long) {
        target.parentFile?.mkdirs()
        val rng = java.util.Random(seed)
        val buffer = ByteArray(64 * 1024)
        var remaining = sizeBytes

        target.outputStream().buffered().use { out ->
            while (remaining > 0) {
                val toWrite = minOf(buffer.size, remaining)
                rng.nextBytes(buffer)
                out.write(buffer, 0, toWrite)
                remaining -= toWrite
            }
        }
    }
}

abstract class StartHostSyncthingTask : DefaultTask() {
    @get:Internal
    abstract val service: Property<HostSyncthingService>

    @TaskAction
    fun run() {
        service.get().startIfNeeded()
    }
}

val hostSyncthingService = gradle.sharedServices.registerIfAbsent(
    "hostSyncthing",
    HostSyncthingService::class.java
) {
    val isWindows = System.getProperty("os.name").contains("win", ignoreCase = true)
    val exeName = if (isWindows) "syncthing.exe" else "syncthing"
    parameters.binaryFile.set(
        rootProject.layout.projectDirectory.file("syncthing/build/syncthing-host-bin/$exeName")
    )
    parameters.homeDir.set(layout.buildDirectory.dir("syncthing-host"))
    parameters.configSourceDir.set(layout.projectDirectory.dir("src/androidTest/host-config"))
    parameters.fixturesSourceDir.set(layout.projectDirectory.dir("src/androidTest/host-fixtures"))
    parameters.adbBinary.set(resolveAdbBinary())
}

val startHostSyncthing = tasks.register<StartHostSyncthingTask>("startHostSyncthing") {
    dependsOn(":syncthing:buildHost")
    usesService(hostSyncthingService)
    service.set(hostSyncthingService)
}

tasks.matching {
    it.name.startsWith("connected") && it.name.endsWith("AndroidTest")
}.configureEach {
    dependsOn(startHostSyncthing)
    usesService(hostSyncthingService)
}