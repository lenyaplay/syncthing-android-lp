package com.nutomic.syncthingandroid.http.retrofit

import android.util.Log
import com.nutomic.syncthingandroid.ApplicationScope
import java.net.ConnectException
import java.net.URL
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates Syncthing startup probing and post-Online config/status hydration on OkHttp/Retrofit,
 * replacing legacy `PollWebGuiAvailableTask`, `RestApi.readConfigFromRestApi()`, and
 * `RestApiConfigSyncer`.
 *
 * Startup probes run on a disposable [SyncthingClientHolder.ProbeHandle] so
 * [SyncthingConnectionState.Online] is only published once both `/rest/system/version` and
 * `/rest/system/status` have succeeded.
 */
@Singleton
class SyncthingStartupCoordinator(
    private val folderRepository: FolderRepository,
    private val deviceRepository: DeviceRepository,
    private val syncStatusRepository: SyncStatusRepository,
    private val systemRepository: SystemRepository,
    private val clientHolder: SyncthingClientHolder,
    private val appScope: CoroutineScope,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val retryDelayMs: Long = DEFAULT_RETRY_DELAY_MS,
    private val maxSyncAttempts: Int = DEFAULT_MAX_SYNC_ATTEMPTS,
) {
    @Inject
    constructor(
        folderRepository: FolderRepository,
        deviceRepository: DeviceRepository,
        syncStatusRepository: SyncStatusRepository,
        systemRepository: SystemRepository,
        clientHolder: SyncthingClientHolder,
        @ApplicationScope appScope: CoroutineScope,
    ) : this(
        folderRepository = folderRepository,
        deviceRepository = deviceRepository,
        syncStatusRepository = syncStatusRepository,
        systemRepository = systemRepository,
        clientHolder = clientHolder,
        appScope = appScope,
        pollIntervalMs = DEFAULT_POLL_INTERVAL_MS,
        retryDelayMs = DEFAULT_RETRY_DELAY_MS,
        maxSyncAttempts = DEFAULT_MAX_SYNC_ATTEMPTS,
    )

    fun interface OnStartupReadyListener {
        fun onReady(localDeviceId: String, version: String)
    }

    private val activeStartupJob = AtomicReference<Job?>(null)
    private val activeSyncJob = AtomicReference<Job?>(null)

    val isStartupInProgress: Boolean
        get() = activeStartupJob.get()?.isActive == true

    /**
     * Polls `/rest/system/version` until the local Syncthing REST API responds, then fetches
     * `/rest/system/status` (retrying on transient failures so `SyncthingService` cannot get
     * stranded in `State.STARTING`), and invokes [onReady] on `Dispatchers.Main.immediate`.
     */
    fun startStartup(
        webGuiUrl: URL,
        apiKey: String,
        sslSocketFactory: SSLSocketFactory?,
        trustManager: X509TrustManager?,
        onReady: OnStartupReadyListener,
    ): Job {
        cancel()
        val job =
            appScope.launch(start = CoroutineStart.LAZY) {
                val probe =
                    clientHolder.createProbeHandle(
                        baseUrl = webGuiUrl,
                        apiKey = apiKey,
                        sslSocketFactory = sslSocketFactory,
                        trustManager = trustManager,
                    )
                try {
                    Log.i(TAG, "Starting to poll for Syncthing API availability at ${probe.baseUrl}")
                    var version: String? = null
                    var pollAttempts = 0
                    while (version == null) {
                        currentCoroutineContext().ensureActive()
                        try {
                            version = probe.systemApi.getVersion().version.takeIf { it.isNotBlank() }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            pollAttempts++
                            val cause = e.cause ?: e
                            if (cause is ConnectException) {
                                if (pollAttempts == 1 || pollAttempts % 10 == 0) {
                                    Log.v(TAG, "Polling Syncthing API ... ($pollAttempts)")
                                }
                            } else if (pollAttempts == 1 || pollAttempts % 10 == 0) {
                                Log.w(TAG, "Polling Syncthing API attempt $pollAttempts failed", e)
                            }
                        }
                        if (version == null) {
                            delay(pollIntervalMs)
                        }
                    }

                    var localDeviceId: String? = null
                    var statusAttempts = 0
                    while (localDeviceId == null) {
                        currentCoroutineContext().ensureActive()
                        try {
                            localDeviceId = probe.systemApi.getStatus().myID.takeIf { it.isNotBlank() }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            statusAttempts++
                            Log.w(
                                TAG,
                                "Failed to fetch system status during startup (attempt $statusAttempts); retrying in ${statusRetryDelayMs()}ms",
                                e,
                            )
                        }
                        if (localDeviceId == null) {
                            delay(statusRetryDelayMs())
                        }
                    }

                    currentCoroutineContext().ensureActive()
                    Log.i(TAG, "Syncthing API is online at ${probe.baseUrl}")
                    withContext(Dispatchers.Main.immediate) {
                        currentCoroutineContext().ensureActive()
                        onReady.onReady(localDeviceId, version)
                    }
                } finally {
                    probe.close()
                }
            }

        activeStartupJob.getAndSet(job)?.cancel()
        job.invokeOnCompletion { activeStartupJob.compareAndSet(job, null) }
        job.start()
        return job
    }

    /**
     * Reloads folders, devices, local device, runtime caches, initial remote completions, and
     * available debug facilities after [SyncthingConnectionState.Online] is published.
     */
    fun syncConfigOnOnline(
        localDeviceId: String,
        version: String,
        forceRefresh: Boolean = false,
    ): Job {
        val job =
            appScope.launch(start = CoroutineStart.LAZY) {
                try {
                    for (attempt in 0 until maxSyncAttempts) {
                        currentCoroutineContext().ensureActive()
                        val online = clientHolder.onlineOrNull ?: return@launch
                        val force = forceRefresh || attempt > 0
                        val (foldersResult, devicesResult) =
                            coroutineScope {
                                val foldersDeferred =
                                    async { folderRepository.reloadFolders(force = force) }
                                val devicesDeferred =
                                    async { deviceRepository.reloadDevices(force = force) }
                                val localDeviceDeferred =
                                    async { deviceRepository.reloadLocalDevice(force = force) }
                                localDeviceDeferred.await()
                                foldersDeferred.await() to devicesDeferred.await()
                            }
                        val folders = foldersResult.getOrNull()
                        val devices = devicesResult.getOrNull()
                        if (folders != null && devices != null) {
                            currentCoroutineContext().ensureActive()
                            if (clientHolder.onlineOrNull !== online) {
                                return@launch
                            }
                            withContext(Dispatchers.Main.immediate) {
                                if (clientHolder.onlineOrNull === online) {
                                    syncStatusRepository.updateFromConfig(folders, devices)
                                    syncStatusRepository.refreshRemoteDeviceStatusAsync()
                                    syncStatusRepository.fetchInitialRemoteCompletions(
                                        folders,
                                        localDeviceId,
                                    )
                                }
                            }
                            if (clientHolder.onlineOrNull !== online) {
                                return@launch
                            }
                            systemRepository.updateDebugFacilitiesIfNeeded(
                                systemApi = online.systemApi,
                                version = version,
                            )
                            return@launch
                        }
                        val failure =
                            foldersResult.exceptionOrNull() ?: devicesResult.exceptionOrNull()
                        if (
                            attempt + 1 < maxSyncAttempts &&
                                clientHolder.onlineOrNull === online
                        ) {
                            Log.w(
                                TAG,
                                "Failed to sync config snapshots (attempt ${attempt + 1}/$maxSyncAttempts); retrying in ${retryDelayMs}ms",
                                failure,
                            )
                            delay(retryDelayMs)
                        } else {
                            Log.w(
                                TAG,
                                "Failed to sync config snapshots after ${attempt + 1} attempts",
                                failure,
                            )
                            return@launch
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to sync config snapshots on online", e)
                }
            }
        activeSyncJob.getAndSet(job)?.cancel()
        job.invokeOnCompletion { activeSyncJob.compareAndSet(job, null) }
        job.start()
        return job
    }

    fun cancel() {
        activeStartupJob.getAndSet(null)?.cancel()
        activeSyncJob.getAndSet(null)?.cancel()
    }

    private fun statusRetryDelayMs(): Long = minOf(retryDelayMs, DEFAULT_STATUS_RETRY_DELAY_MS)

    companion object {
        private const val TAG = "SyncthingStartupCoord"
        const val DEFAULT_POLL_INTERVAL_MS = 150L
        const val DEFAULT_STATUS_RETRY_DELAY_MS = 500L
        const val DEFAULT_RETRY_DELAY_MS = 2_000L
        const val DEFAULT_MAX_SYNC_ATTEMPTS = 5
    }
}
