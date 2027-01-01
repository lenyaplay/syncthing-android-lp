package com.nutomic.syncthingandroid.http.retrofit

import android.util.Log
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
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
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates asynchronous online config refreshes for `RestApi` without blocking the main thread.
 *
 * Retries transient load failures while still [SyncthingConnectionState.Online]. Superseded syncs
 * are cancelled when a newer `ConfigSaved` or online transition starts, and [cancel] aborts any
 * in-flight sync during `RestApi.shutdown()`.
 */
@Singleton
class RestApiConfigSyncer(
    private val folderRepository: FolderRepository,
    private val deviceRepository: DeviceRepository,
    private val clientHolder: SyncthingClientHolder,
    private val appScope: CoroutineScope,
    private val retryDelayMs: Long = DEFAULT_RETRY_DELAY_MS,
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
) {
    @Inject
    constructor(
        folderRepository: FolderRepository,
        deviceRepository: DeviceRepository,
        clientHolder: SyncthingClientHolder,
        @ApplicationScope appScope: CoroutineScope,
    ) : this(
        folderRepository = folderRepository,
        deviceRepository = deviceRepository,
        clientHolder = clientHolder,
        appScope = appScope,
        retryDelayMs = DEFAULT_RETRY_DELAY_MS,
        maxAttempts = DEFAULT_MAX_ATTEMPTS,
    )

    private val activeJob = AtomicReference<Job?>(null)

    fun sync(
        forceRefresh: Boolean = false,
        onResult: (List<FolderConfigDto>, List<DeviceConfigDto>) -> Unit,
    ): Job {
        val job =
            appScope.launch(start = CoroutineStart.LAZY) {
                try {
                    for (attempt in 0 until maxAttempts) {
                        currentCoroutineContext().ensureActive()
                        if (clientHolder.connectionState.value !is SyncthingConnectionState.Online) {
                            return@launch
                        }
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
                            if (clientHolder.connectionState.value !is SyncthingConnectionState.Online) {
                                return@launch
                            }
                            withContext(Dispatchers.Main.immediate) {
                                onResult(folders, devices)
                            }
                            return@launch
                        }
                        val failure = foldersResult.exceptionOrNull() ?: devicesResult.exceptionOrNull()
                        if (attempt + 1 < maxAttempts && clientHolder.connectionState.value is SyncthingConnectionState.Online) {
                            Log.w(
                                TAG,
                                "Failed to sync config snapshots (attempt ${attempt + 1}/$maxAttempts); retrying in ${retryDelayMs}ms",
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
                    Log.w(TAG, "Failed to sync config snapshots for RestApi", e)
                }
            }
        activeJob.getAndSet(job)?.cancel()
        job.invokeOnCompletion { activeJob.compareAndSet(job, null) }
        job.start()
        return job
    }

    fun cancel() {
        activeJob.getAndSet(null)?.cancel()
    }

    companion object {
        private const val TAG = "RestApiConfigSyncer"
        const val DEFAULT_RETRY_DELAY_MS = 2_000L
        const val DEFAULT_MAX_ATTEMPTS = 5
    }
}
