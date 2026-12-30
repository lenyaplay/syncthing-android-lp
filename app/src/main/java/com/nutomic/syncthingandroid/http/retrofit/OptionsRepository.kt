package com.nutomic.syncthingandroid.http.retrofit

import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.data.dto.OptionsConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchOptionsConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class OptionsRepository
@Inject
constructor(
    private val clientHolder: SyncthingClientHolder,
    private val localConfig: LocalConfigDataSource,
    @ApplicationScope private val appScope: CoroutineScope,
) {
    private val _options = MutableStateFlow<OptionsConfigDto?>(null)
    val options: StateFlow<OptionsConfigDto?> = _options.asStateFlow()

    private val _urVersionMax = MutableStateFlow<Int?>(null)
    val urVersionMax: StateFlow<Int?> = _urVersionMax.asStateFlow()

    private val writeMutex = Mutex()
    private val writeVersion = AtomicLong(0L)
    private val inFlightWrites = AtomicInteger(0)

    init {
        appScope.launch {
            clientHolder.configApiFlow.collectLatest {
                reloadOptions()
            }
        }
        appScope.launch {
            localConfig.configReplaced.collectLatest {
                invalidateCache()
                reloadOptions()
            }
        }
    }

    private suspend fun invalidateCache() {
        writeMutex.withLock {
            writeVersion.incrementAndGet()
            _options.value = null
            _urVersionMax.value = null
        }
    }
    /**
     * Loads options via Syncthing REST API (`GET /rest/config/options`) when available, falling
     * back to local `config.xml` if offline, on I/O failure, or on HTTP 5xx.
     */
    suspend fun reloadOptions(): Result<OptionsConfigDto> {
        val versionBefore = writeVersion.get()
        val configApi = clientHolder.configApiFlow.value
        val systemApi = clientHolder.systemApiFlow.value
        if (systemApi != null && _urVersionMax.value == null) {
            appScope.launch {
                try {
                    val maxVer = systemApi.getStatus().urVersionMax
                    if (maxVer > 0) {
                        _urVersionMax.value = maxVer
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Fallback to options.urSeen / DEFAULT_UR_VERSION_MAX
                }
            }
        }

        val result =
            if (configApi == null) {
                localConfig.getOptions()
            } else {
                runRestWithFallback(
                    restCall = { Result.success(configApi.getOptions()) },
                    shouldFallbackOnHttp = { it.code() in 500..599 },
                    fallback = { localConfig.getOptions() },
                )
            }
        result.onSuccess { loaded ->
            // Skip writing stale GET result if a patchOptions() ran concurrently.
            if (inFlightWrites.get() == 0 && writeVersion.get() == versionBefore) {
                _options.value = loaded
            }
        }
        return result
    }

    /**
     * Applies partial changes to Syncthing options (`PATCH /rest/config/options`) with optimistic
     * state update and rollback on failure.
     *
     * Falls back to local `config.xml` only when offline (`configApi == null`), avoiding racing
     * against a live Syncthing Core process on transient I/O or 503 errors.
     */
    suspend fun patchOptions(patch: PatchOptionsConfigDto): Result<Unit> {
        if (patch.isEmpty()) return Result.success(Unit)
        return appScope
            .async {
                writeMutex.withLock {
                    applyPatchLocked(patch)
                }
            }
            .await()
    }

    suspend fun setUsageReporting(accepted: Boolean): Result<Unit> =
        appScope
            .async {
                writeMutex.withLock {
                    val current =
                        _options.value
                            ?: return@withLock Result.failure(
                                IllegalStateException("Options config is not loaded"),
                            )
                    val targetVersion =
                        if (accepted) {
                            current.resolveUrVersionMax(_urVersionMax.value)
                        } else {
                            OptionsConfigDto.USAGE_REPORTING_DENIED
                        }
                    if (targetVersion == current.urAccepted) {
                        return@withLock Result.success(Unit)
                    }
                    applyPatchLocked(PatchOptionsConfigDto(urAccepted = targetVersion))
                }
            }
            .await()

    private suspend fun applyPatchLocked(patch: PatchOptionsConfigDto): Result<Unit> {
        inFlightWrites.incrementAndGet()
        writeVersion.incrementAndGet()
        val previous = _options.value
        if (previous != null) {
            _options.value = previous.applyPatch(patch)
        }
        return try {
            val configApi = clientHolder.configApiFlow.value
            val result =
                if (configApi == null) {
                    localConfig.patchOptions(patch)
                } else {
                    try {
                        configApi.patchOptions(patch)
                        Result.success(Unit)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Result.failure(e)
                    }
                }

            if (result.isFailure) {
                _options.value = previous
            }
            result
        } finally {
            writeVersion.incrementAndGet()
            inFlightWrites.decrementAndGet()
        }
    }

    fun refreshAsync() {
        appScope.launch { reloadOptions() }
    }
}

private fun OptionsConfigDto.applyPatch(patch: PatchOptionsConfigDto): OptionsConfigDto =
    copy(
        listenAddresses = patch.listenAddresses ?: listenAddresses,
        globalAnnounceServers = patch.globalAnnounceServers ?: globalAnnounceServers,
        globalAnnounceEnabled = patch.globalAnnounceEnabled ?: globalAnnounceEnabled,
        localAnnounceEnabled = patch.localAnnounceEnabled ?: localAnnounceEnabled,
        maxSendKbps = patch.maxSendKbps ?: maxSendKbps,
        maxRecvKbps = patch.maxRecvKbps ?: maxRecvKbps,
        relaysEnabled = patch.relaysEnabled ?: relaysEnabled,
        natEnabled = patch.natEnabled ?: natEnabled,
        urAccepted = patch.urAccepted ?: urAccepted,
        crashReportingEnabled = patch.crashReportingEnabled ?: crashReportingEnabled,
    )
