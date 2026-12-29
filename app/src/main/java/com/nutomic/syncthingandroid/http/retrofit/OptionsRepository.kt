package com.nutomic.syncthingandroid.http.retrofit

import android.content.Context
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.data.dto.OptionsConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchOptionsConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.mapper.toOptionsConfigDto
import com.nutomic.syncthingandroid.util.ConfigXml
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@Singleton
class OptionsRepository(
    private val clientHolder: SyncthingClientHolder,
    private val readLocalOptions: () -> OptionsConfigDto,
    private val writeLocalOptions: (PatchOptionsConfigDto) -> Unit,
    private val appScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val _options = MutableStateFlow<OptionsConfigDto?>(null)
    val options: StateFlow<OptionsConfigDto?> = _options.asStateFlow()

    private val writeMutex = Mutex()
    private val writeVersion = AtomicLong(0L)

    @Inject
    constructor(
        clientHolder: SyncthingClientHolder,
        context: Context,
        @ApplicationScope appScope: CoroutineScope,
    ) : this(
        clientHolder = clientHolder,
        readLocalOptions = {
            val configXml = ConfigXml(context)
            configXml.loadConfig()
            configXml.options.toOptionsConfigDto()
        },
        writeLocalOptions = { patch ->
            val configXml = ConfigXml(context)
            configXml.loadConfig()
            if (configXml.patchOptions(patch)) {
                configXml.saveChanges()
            }
        },
        appScope = appScope,
        ioDispatcher = Dispatchers.IO,
    )

    init {
        appScope.launch {
            clientHolder.configApiFlow.collectLatest {
                reloadOptions()
            }
        }
    }

    /**
     * Loads options via Syncthing REST API (`GET /rest/config/options`) when available, falling
     * back to local `config.xml` if offline, on I/O failure, or on HTTP 5xx.
     */
    suspend fun reloadOptions(): Result<OptionsConfigDto> {
        val versionBefore = writeVersion.get()
        val configApi = clientHolder.configApiFlow.value
        val result =
            if (configApi == null) {
                readOptionsFromXml()
            } else {
                runRestWithFallback(
                    restCall = { Result.success(configApi.getOptions()) },
                    shouldFallbackOnHttp = { it.code() in 500..599 },
                    fallback = { readOptionsFromXml() },
                )
            }
        result.onSuccess { loaded ->
            // Skip writing stale GET result if a patchOptions() ran concurrently.
            if (writeVersion.get() == versionBefore) {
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

        return writeMutex.withLock {
            writeVersion.incrementAndGet()
            val previous = _options.value
            if (previous != null) {
                _options.value = previous.applyPatch(patch)
            }

            val configApi = clientHolder.configApiFlow.value
            val result =
                if (configApi == null) {
                    mutateConfigXml { writeLocalOptions(patch) }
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
        }
    }

    private suspend fun readOptionsFromXml(): Result<OptionsConfigDto> =
        withContext(ioDispatcher) {
            try {
                Result.success(readLocalOptions())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    private suspend fun mutateConfigXml(action: () -> Unit): Result<Unit> =
        withContext(ioDispatcher) {
            try {
                action()
                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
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
