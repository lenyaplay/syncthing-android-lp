package com.nutomic.syncthingandroid.http.retrofit

import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.data.dto.OptionsConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchOptionsConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reads and updates Syncthing core `options` config.
 *
 * - Reads use REST when [SyncthingConnectionState.Online] and fall back to local `config.xml`
 *   otherwise (or on I/O / HTTP 5xx).
 * - Writes apply optimistically (with rollback on failure): via REST when `Online`, directly to
 *   `config.xml` when `Offline`, and fail with [SyncthingTransitioningException] while
 *   `Transitioning`.
 */
@Singleton
class OptionsRepository
@Inject
constructor(
    private val clientHolder: SyncthingClientHolder,
    private val localConfig: LocalConfigDataSource,
    @ApplicationScope private val appScope: CoroutineScope,
    private val rawConfigMutator: RawConfigMutator,
) {
    constructor(
        clientHolder: SyncthingClientHolder,
        localConfig: LocalConfigDataSource,
        appScope: CoroutineScope,
    ) : this(
        clientHolder = clientHolder,
        localConfig = localConfig,
        appScope = appScope,
        rawConfigMutator = RawConfigMutator(clientHolder, appScope),
    )
    private val prettyJson = Json { prettyPrint = true }

    private val _options = MutableStateFlow<OptionsConfigDto?>(null)
    val options: StateFlow<OptionsConfigDto?> = _options.asStateFlow()

    private val _urVersionMax = MutableStateFlow<Int?>(null)
    val urVersionMax: StateFlow<Int?> = _urVersionMax.asStateFlow()

    private val _syncedConnectionState = MutableStateFlow<SyncthingConnectionState?>(null)
    val syncedConnectionState: StateFlow<SyncthingConnectionState?> =
        _syncedConnectionState.asStateFlow()

    private val writeMutex = Mutex()
    private val writeVersion = AtomicLong(0L)
    private val cacheGeneration = AtomicLong(0L)
    private val inFlightWrites = AtomicInteger(0)

    init {
        appScope.launch {
            clientHolder.connectionState.collectLatest { state ->
                cacheGeneration.incrementAndGet()
                if (state is SyncthingConnectionState.Transitioning) {
                    _syncedConnectionState.value = null
                    return@collectLatest
                }
                reloadOptions()
            }
        }
        appScope.launch {
            localConfig.configReplaced.collectLatest {
                invalidateCache()
                if (clientHolder.connectionState.value !is SyncthingConnectionState.Transitioning) {
                    reloadOptions()
                }
            }
        }
    }

    private suspend fun invalidateCache() {
        writeMutex.withLock {
            writeVersion.incrementAndGet()
            cacheGeneration.incrementAndGet()
            _options.value = null
            _urVersionMax.value = null
            _syncedConnectionState.value = null
        }
    }

    suspend fun reloadOptions(): Result<OptionsConfigDto> {
        val stateAtStart = clientHolder.connectionState.value
        val versionBefore = writeVersion.get()
        val genBefore = cacheGeneration.get()
        val online =
            when (stateAtStart) {
                is SyncthingConnectionState.Online -> stateAtStart
                is SyncthingConnectionState.Offline -> null
                is SyncthingConnectionState.Transitioning ->
                    return Result.failure(SyncthingTransitioningException(stateAtStart))
            }

        var usedFallback = false
        val result =
            if (online == null) {
                localConfig.getOptions()
            } else {
                val shouldFetchUrVersionMax = _urVersionMax.value == null
                coroutineScope {
                    val urVersionDeferred =
                        if (shouldFetchUrVersionMax) {
                            async {
                                try {
                                    val maxVer =
                                        online.systemApi.getStatus().urVersionMax.takeIf { it > 0 }
                                    if (maxVer != null) {
                                        writeMutex.withLock {
                                            if (
                                                clientHolder.connectionState.value === online &&
                                                    cacheGeneration.get() == genBefore
                                            ) {
                                                _urVersionMax.value = maxVer
                                            }
                                        }
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    // Fallback to options.urSeen / DEFAULT_UR_VERSION_MAX
                                }
                            }
                        } else {
                            null
                        }
                    val optionsResult =
                        runRestWithFallback(
                            restCall = { Result.success(online.configApi.getOptions()) },
                            shouldFallbackOnHttp = { it.code() in 500..599 },
                            canFallback = {
                                val current = clientHolder.connectionState.value
                                when {
                                    current is SyncthingConnectionState.Transitioning ->
                                        SyncthingTransitioningException(current)
                                    current !== stateAtStart ->
                                        IllegalStateException("Connection state changed")
                                    else -> null
                                }
                            },
                            fallback = {
                                usedFallback = true
                                localConfig.getOptions()
                            },
                        )
                    if (optionsResult.isSuccess) {
                        urVersionDeferred?.await()
                    } else {
                        urVersionDeferred?.cancel()
                    }
                    optionsResult
                }
            }
        result.onSuccess { loaded ->
            // Skip writing stale GET result if state, generation, or writes changed concurrently.
            if (
                clientHolder.connectionState.value === stateAtStart &&
                    cacheGeneration.get() == genBefore &&
                    inFlightWrites.get() == 0 &&
                    writeVersion.get() == versionBefore
            ) {
                writeMutex.withLock {
                    if (
                        clientHolder.connectionState.value === stateAtStart &&
                            cacheGeneration.get() == genBefore &&
                            inFlightWrites.get() == 0 &&
                            writeVersion.get() == versionBefore
                    ) {
                        _options.value = loaded
                        if (!usedFallback) {
                            _syncedConnectionState.value = stateAtStart
                        }
                    }
                }
            }
        }
        return result
    }

    suspend fun getUsageReport(): Result<String> {
        val state = clientHolder.connectionState.value
        val online =
            when (state) {
                is SyncthingConnectionState.Online -> state
                is SyncthingConnectionState.Offline ->
                    return Result.failure(IllegalStateException("Syncthing is offline"))
                is SyncthingConnectionState.Transitioning ->
                    return Result.failure(SyncthingTransitioningException(state))
            }
        return try {
            val report = online.systemApi.getUsageReport()
            Result.success(prettyJson.encodeToString(JsonElement.serializer(), report))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun patchOptions(patch: PatchOptionsConfigDto): Result<Unit> {
        if (patch.isEmpty()) return Result.success(Unit)
        return appScope.async { writeMutex.withLock { applyPatchLocked(patch) } }.await()
    }

    private suspend fun applyPatchLocked(patch: PatchOptionsConfigDto): Result<Unit> {
        val state = clientHolder.connectionState.value
        if (state is SyncthingConnectionState.Transitioning) {
            return Result.failure(SyncthingTransitioningException(state))
        }

        inFlightWrites.incrementAndGet()
        writeVersion.incrementAndGet()
        val previous = _options.value
        if (previous != null) {
            _options.value = previous.applyPatch(patch)
        }
        return try {
            val result =
                when (state) {
                    is SyncthingConnectionState.Online ->
                        rawConfigMutator.withOnlineWriteLock(state) {
                            try {
                                state.configApi.patchOptions(patch)
                                Result.success(Unit)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Result.failure(e)
                            }
                        }
                    is SyncthingConnectionState.Offline -> localConfig.patchOptions(patch)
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
