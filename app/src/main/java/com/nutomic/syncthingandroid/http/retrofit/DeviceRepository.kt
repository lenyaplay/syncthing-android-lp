package com.nutomic.syncthingandroid.http.retrofit

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.data.dto.CreateDeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConnectionDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DiscoveredDeviceDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchDeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingSystemApi
import com.nutomic.syncthingandroid.model.Device
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.service.SyncthingRunnable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import retrofit2.HttpException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reads and updates Syncthing device configs and caches the local device in [localDevice].
 *
 * - Reads use REST when [SyncthingConnectionState.Online] and fall back to local `config.xml`
 *   otherwise (or on I/O / HTTP 5xx).
 * - Writes go via REST when `Online`, directly to `config.xml` when `Offline`, and fail with
 *   [SyncthingTransitioningException] while `Transitioning` (with optimistic update + rollback for
 *   [localDevice]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class DeviceRepository(
    private val clientHolder: SyncthingClientHolder,
    private val localConfig: LocalConfigDataSource,
    private val getCachedLocalDeviceId: () -> String?,
    private val cacheLocalDeviceId: (String) -> Unit = {},
    private val resolveOfflineLocalDeviceId: () -> String? = { null },
    private val appScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val rawConfigMutator: RawConfigMutator = RawConfigMutator(clientHolder, appScope),
) {
    private val _localDevice = MutableStateFlow<DeviceConfigDto?>(null)
    val localDevice: StateFlow<DeviceConfigDto?> = _localDevice.asStateFlow()
    private val _discoveredDevices = MutableStateFlow<Map<String, DiscoveredDeviceDto>>(emptyMap())
    val discoveredDevices: StateFlow<Map<String, DiscoveredDeviceDto>> =
        _discoveredDevices.asStateFlow()
    private val connectionRefreshTrigger =
        MutableSharedFlow<Unit>(
            extraBufferCapacity = 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    private val writeMutex = Mutex()
    private val writeVersion = AtomicLong(0L)
    private val discoveryRequestSeq = AtomicLong(0L)
    private var lastAppliedDiscoverySeq = 0L
    private val inFlightWrites = AtomicInteger(0)

    @Inject
    constructor(
        clientHolder: SyncthingClientHolder,
        localConfig: LocalConfigDataSource,
        context: Context,
        sharedPreferences: SharedPreferences,
        rawConfigMutator: RawConfigMutator,
        @ApplicationScope appScope: CoroutineScope,
    ) : this(
        clientHolder = clientHolder,
        localConfig = localConfig,
        getCachedLocalDeviceId = {
            sharedPreferences.getString(Constants.PREF_LOCAL_DEVICE_ID, null)
        },
        cacheLocalDeviceId = { id ->
            sharedPreferences.edit {
                putString(Constants.PREF_LOCAL_DEVICE_ID, id)
            }
        },
        resolveOfflineLocalDeviceId = {
            val raw =
                SyncthingRunnable(context, SyncthingRunnable.Command.deviceid)
                    .run(true)
                    .replace("\n", "")
                    .trim()
            val candidate = Device().apply { deviceID = raw }
            when {
                raw.isBlank() -> {
                    Log.w(TAG, "Native binary returned empty device ID")
                    null
                }
                candidate.checkDeviceID() != true -> {
                    Log.w(TAG, "Native binary returned malformed device ID '$raw'")
                    null
                }
                else -> raw
            }
        },
        appScope = appScope,
        ioDispatcher = Dispatchers.IO,
        rawConfigMutator = rawConfigMutator,
    )

    init {
        appScope.launch {
            clientHolder.connectionState.collectLatest { state ->
                if (state is SyncthingConnectionState.Online) {
                    fetchAndCacheDiscoveredDevices(state.systemApi)
                }
            }
        }
        appScope.launch {
            clientHolder.connectionState
                .filter { it !is SyncthingConnectionState.Transitioning }
                .collectLatest {
                    reloadLocalDevice()
                }
        }
        appScope.launch {
            localConfig.configReplaced.collectLatest {
                invalidateCache()
                when (val state = clientHolder.connectionState.value) {
                    is SyncthingConnectionState.Online -> {
                        reloadLocalDevice()
                        fetchAndCacheDiscoveredDevices(state.systemApi)
                    }
                    is SyncthingConnectionState.Offline -> reloadLocalDevice()
                    is SyncthingConnectionState.Transitioning -> Unit
                }
            }
        }
    }

    private suspend fun invalidateCache() {
        writeMutex.withLock {
            writeVersion.incrementAndGet()
            lastAppliedDiscoverySeq = discoveryRequestSeq.incrementAndGet()
            _localDevice.value = null
            _discoveredDevices.value = emptyMap()
        }
    }

    suspend fun reloadLocalDevice(): Result<DeviceConfigDto> {
        val versionBefore = writeVersion.get()
        val localId =
            getLocalDeviceId().getOrElse {
                return Result.failure(it)
            }
        val result =
            getDevice(localId)
                .fold(
                    onSuccess = { device ->
                        if (device != null) {
                            Result.success(device)
                        } else {
                            Result.failure(
                                IllegalStateException("Local device not found: $localId"),
                            )
                        }
                    },
                    onFailure = { Result.failure(it) },
                )
        result.onSuccess { loaded ->
            // Skip writing stale GET result if a patch or cache invalidation ran concurrently.
            if (inFlightWrites.get() == 0 && writeVersion.get() == versionBefore) {
                writeMutex.withLock {
                    if (inFlightWrites.get() == 0 && writeVersion.get() == versionBefore) {
                        _localDevice.value = loaded
                    }
                }
            }
        }
        return result
    }

    /**
     * Refreshes [discoveredDevices] when [SyncthingConnectionState.Online]. When not online,
     * returns the last cached snapshot without error.
     */
    suspend fun refreshDiscoveredDevices(): Result<Map<String, DiscoveredDeviceDto>> {
        val systemApi =
            clientHolder.onlineOrNull?.systemApi ?: return Result.success(_discoveredDevices.value)
        return fetchAndCacheDiscoveredDevices(systemApi)
    }

    /**
     * Triggers active [observeDeviceConnection] collectors to re-fetch `/rest/system/connections`
     * while [SyncthingConnectionState.Online].
     */
    fun refreshDeviceConnections() {
        connectionRefreshTrigger.tryEmit(Unit)
    }

    /**
     * Emits connection info for [deviceId] whenever Syncthing becomes
     * [SyncthingConnectionState.Online] or [refreshDeviceConnections] is invoked, and `null` while
     * offline/transitioning or if the device has no active/recorded connection.
     */
    fun observeDeviceConnection(deviceId: String): Flow<DeviceConnectionDto?> {
        if (deviceId.isBlank()) return flowOf(null)
        val refreshSignals = connectionRefreshTrigger.onStart { emit(Unit) }
        return combine(clientHolder.connectionState, refreshSignals) { state, _ -> state }
            .mapLatest { state ->
                when (state) {
                    is SyncthingConnectionState.Online ->
                        try {
                            state.systemApi.getConnections().connections[deviceId]
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to load connection for '$deviceId'", e)
                            null
                        }
                    else -> null
                }
            }
            .distinctUntilChanged()
    }

    private suspend fun fetchAndCacheDiscoveredDevices(
        systemApi: SyncthingSystemApi,
    ): Result<Map<String, DiscoveredDeviceDto>> {
        val seq = discoveryRequestSeq.incrementAndGet()
        return try {
            val discovered = systemApi.getDiscoveredDevices()
            writeMutex.withLock {
                if (seq > lastAppliedDiscoverySeq) {
                    lastAppliedDiscoverySeq = seq
                    _discoveredDevices.value = discovered
                }
            }
            Result.success(discovered)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load discovered devices", e)
            Result.failure(e)
        }
    }

    suspend fun setLocalDeviceName(name: String): Result<Unit> =
        appScope
            .async {
                writeMutex.withLock {
                    val current =
                        _localDevice.value
                            ?: return@withLock Result.failure(
                                IllegalStateException("Local device config is not loaded"),
                            )
                    if (name == current.name) return@withLock Result.success(Unit)
                    applyDevicePatchLocked(
                        deviceId = current.deviceID,
                        patch = PatchDeviceConfigDto(name = name),
                    )
                }
            }
            .await()

    suspend fun patchDevice(deviceId: String, patch: PatchDeviceConfigDto): Result<Unit> {
        if (deviceId.isBlank()) {
            return Result.failure(IllegalArgumentException("Device ID is blank"))
        }
        if (patch.isEmpty()) return Result.success(Unit)
        return appScope
            .async {
                writeMutex.withLock {
                    applyDevicePatchLocked(deviceId = deviceId, patch = patch)
                }
            }
            .await()
    }

    suspend fun getAllDevices(): Result<List<DeviceConfigDto>> =
        fetchAllDevices().map { it.sortedWith(DEVICES_COMPARATOR) }

    /**
     * Loads all remote devices (strictly excluding the local device).
     *
     * Fails with [Result.failure] if the local device ID cannot be determined, rather than silently
     * returning the local device in the list.
     */
    suspend fun getRemoteDevices(): Result<List<DeviceConfigDto>> {
        val devices =
            fetchAllDevices().getOrElse {
                return Result.failure(it)
            }
        val localId =
            getLocalDeviceId().getOrElse {
                return Result.failure(it)
            }
        return Result.success(
            devices.filterNot { it.deviceID == localId }.sortedWith(DEVICES_COMPARATOR),
        )
    }

    /**
     * Returns `Result.success(null)` if the device does not exist (including HTTP 404), or
     * `Result.failure(IllegalArgumentException)` if [deviceId] is blank.
     */
    suspend fun getDevice(deviceId: String): Result<DeviceConfigDto?> {
        if (deviceId.isBlank()) {
            return Result.failure(IllegalArgumentException("Device ID is blank"))
        }

        val configApi =
            when (val state = clientHolder.connectionState.value) {
                is SyncthingConnectionState.Online -> state.configApi
                is SyncthingConnectionState.Offline ->
                    return localConfig.getDevices().map { devices ->
                        devices.firstOrNull { it.deviceID == deviceId }
                    }
                is SyncthingConnectionState.Transitioning ->
                    return Result.failure(SyncthingTransitioningException(state))
            }

        return runRestWithFallback(
            restCall = { Result.success(configApi.getDevice(deviceId)) },
            onHttpError = { if (it.code() == 404) Result.success(null) else null },
            shouldFallbackOnHttp = { it.code() in 500..599 },
            canFallback = {
                val current = clientHolder.connectionState.value
                if (current is SyncthingConnectionState.Transitioning) {
                    SyncthingTransitioningException(current)
                } else {
                    null
                }
            },
            fallback = {
                localConfig.getDevices().map { devices ->
                    devices.firstOrNull { it.deviceID == deviceId }
                }
            },
        )
    }

    suspend fun addDevice(device: CreateDeviceConfigDto): Result<Unit> {
        if (device.deviceID.isBlank()) {
            return Result.failure(IllegalArgumentException("Device ID is blank"))
        }
        return appScope
            .async {
                writeMutex.withLock {
                    val cachedLocalId =
                        _localDevice.value?.deviceID
                            ?: getCachedLocalDeviceId()?.takeIf { it.isNotBlank() }
                    if (cachedLocalId != null && device.deviceID == cachedLocalId) {
                        return@withLock Result.failure(
                            IllegalStateException("Device '${device.deviceID}' already exists"),
                        )
                    }
                    when (val state = clientHolder.connectionState.value) {
                        is SyncthingConnectionState.Online ->
                            rawConfigMutator.withOnlineWriteLock(state) {
                                addDeviceOnlineLocked(state, device)
                            }
                        is SyncthingConnectionState.Offline -> localConfig.addDevice(device)
                        is SyncthingConnectionState.Transitioning ->
                            Result.failure(SyncthingTransitioningException(state))
                    }
                }
            }
            .await()
    }

    private suspend fun addDeviceOnlineLocked(
        state: SyncthingConnectionState.Online,
        device: CreateDeviceConfigDto,
    ): Result<Unit> {
        try {
            state.configApi.getDevice(device.deviceID)
            return Result.failure(
                IllegalStateException("Device '${device.deviceID}' already exists"),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpException) {
            if (e.code() != 404) {
                return Result.failure(e)
            }
        } catch (e: Exception) {
            return Result.failure(e)
        }

        val currentState = clientHolder.connectionState.value
        if (currentState is SyncthingConnectionState.Transitioning) {
            return Result.failure(SyncthingTransitioningException(currentState))
        }
        if (currentState !== state) {
            return Result.failure(IllegalStateException("Syncthing connection state changed"))
        }

        return executeRestWrite { state.configApi.addDevice(device) }
    }

    suspend fun updateDevice(device: DeviceConfigDto): Result<Unit> {
        if (device.deviceID.isBlank()) {
            return Result.failure(IllegalArgumentException("Device ID is blank"))
        }
        return appScope
            .async {
                writeMutex.withLock {
                    val state = clientHolder.connectionState.value
                    if (state is SyncthingConnectionState.Transitioning) {
                        return@withLock Result.failure(SyncthingTransitioningException(state))
                    }

                    val knownLocalId =
                        _localDevice.value?.deviceID
                            ?: getCachedLocalDeviceId()?.takeIf { it.isNotBlank() }
                    val isConfirmedLocal = knownLocalId == device.deviceID
                    val guardLocalReload = knownLocalId == null || isConfirmedLocal
                    if (guardLocalReload) {
                        inFlightWrites.incrementAndGet()
                        writeVersion.incrementAndGet()
                    }
                    val previousLocal = _localDevice.value
                    if (isConfirmedLocal) {
                        _localDevice.value = device
                    }

                    try {
                        val result =
                            when (state) {
                                is SyncthingConnectionState.Online ->
                                    rawConfigMutator.withOnlineWriteLock(state) {
                                        executeRestWrite {
                                            state.configApi.replaceDevice(device.deviceID, device)
                                        }
                                    }
                                is SyncthingConnectionState.Offline ->
                                    localConfig.updateDevice(device)
                            }
                        if (result.isFailure && isConfirmedLocal) {
                            _localDevice.value = previousLocal
                        }
                        result
                    } finally {
                        if (guardLocalReload) {
                            writeVersion.incrementAndGet()
                            inFlightWrites.decrementAndGet()
                        }
                    }
                }
            }
            .await()
    }

    suspend fun deleteDevice(deviceId: String): Result<Unit> {
        if (deviceId.isBlank()) {
            return Result.failure(IllegalArgumentException("Device ID is blank"))
        }
        val initialState = clientHolder.connectionState.value
        if (initialState is SyncthingConnectionState.Transitioning) {
            return Result.failure(SyncthingTransitioningException(initialState))
        }
        val localId =
            getLocalDeviceId().getOrElse {
                return Result.failure(it)
            }
        if (deviceId == localId) {
            return Result.failure(IllegalArgumentException("Cannot delete local device"))
        }
        return appScope
            .async {
                writeMutex.withLock {
                    val cachedLocalId =
                        _localDevice.value?.deviceID
                            ?: getCachedLocalDeviceId()?.takeIf { it.isNotBlank() }
                    if (cachedLocalId != null && deviceId == cachedLocalId) {
                        return@withLock Result.failure(
                            IllegalArgumentException("Cannot delete local device"),
                        )
                    }
                    when (val state = clientHolder.connectionState.value) {
                        is SyncthingConnectionState.Online ->
                            rawConfigMutator.withOnlineWriteLock(state) {
                                executeRestWrite { state.configApi.deleteDevice(deviceId) }
                            }
                        is SyncthingConnectionState.Offline -> localConfig.deleteDevice(deviceId)
                        is SyncthingConnectionState.Transitioning ->
                            Result.failure(SyncthingTransitioningException(state))
                    }
                }
            }
            .await()
    }

    private suspend fun executeRestWrite(call: suspend () -> Unit): Result<Unit> =
        try {
            call()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    /**
     * Resolves the local device ID in order:
     * 1. Cached value in `SharedPreferences`
     * 2. REST `GET /rest/system/status` (`myID`) when [SyncthingConnectionState.Online]
     * 3. Native binary `syncthing device-id` (fallback when not online or on I/O / HTTP 5xx)
     */
    suspend fun getLocalDeviceId(): Result<String> {
        getCachedLocalDeviceId()
            ?.takeIf { it.isNotBlank() }
            ?.let {
                return Result.success(it)
            }

        val systemApi = clientHolder.onlineOrNull?.systemApi ?: return readOfflineLocalDeviceId()
        return runRestWithFallback(
            restCall = {
                val myId = systemApi.getStatus().myID.takeIf { it.isNotBlank() }
                if (myId != null) {
                    cacheLocalDeviceId(myId)
                    Result.success(myId)
                } else {
                    readOfflineLocalDeviceId()
                }
            },
            shouldFallbackOnHttp = { it.code() in 500..599 },
            fallback = { readOfflineLocalDeviceId() },
        )
    }

    fun refreshAsync() {
        appScope.launch { reloadLocalDevice() }
    }

    private suspend fun applyDevicePatchLocked(
        deviceId: String,
        patch: PatchDeviceConfigDto,
    ): Result<Unit> {
        val state = clientHolder.connectionState.value
        if (state is SyncthingConnectionState.Transitioning) {
            return Result.failure(SyncthingTransitioningException(state))
        }

        val knownLocalId =
            _localDevice.value?.deviceID
                ?: getCachedLocalDeviceId()?.takeIf { it.isNotBlank() }
        val isConfirmedLocal = knownLocalId == deviceId
        val guardLocalReload = knownLocalId == null || isConfirmedLocal
        if (guardLocalReload) {
            inFlightWrites.incrementAndGet()
            writeVersion.incrementAndGet()
        }
        val previousLocal = if (isConfirmedLocal) _localDevice.value else null
        if (previousLocal != null) {
            _localDevice.value = previousLocal.applyPatch(patch)
        }

        return try {
            val result =
                when (state) {
                    is SyncthingConnectionState.Online ->
                        rawConfigMutator.withOnlineWriteLock(state) {
                            executeRestWrite { state.configApi.patchDevice(deviceId, patch) }
                        }
                    is SyncthingConnectionState.Offline -> localConfig.patchDevice(deviceId, patch)
                }

            if (result.isFailure && previousLocal != null) {
                _localDevice.value = previousLocal
            }
            result
        } finally {
            if (guardLocalReload) {
                writeVersion.incrementAndGet()
                inFlightWrites.decrementAndGet()
            }
        }
    }

    private suspend fun readOfflineLocalDeviceId(): Result<String> =
        withContext(ioDispatcher) {
            try {
                val id = resolveOfflineLocalDeviceId()?.takeIf { it.isNotBlank() }
                if (id != null) {
                    cacheLocalDeviceId(id)
                    Result.success(id)
                } else {
                    Result.failure(IllegalStateException("Local device ID is unavailable"))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    private suspend fun fetchAllDevices(): Result<List<DeviceConfigDto>> {
        val configApi =
            when (val state = clientHolder.connectionState.value) {
                is SyncthingConnectionState.Online -> state.configApi
                is SyncthingConnectionState.Offline -> return localConfig.getDevices()
                is SyncthingConnectionState.Transitioning ->
                    return Result.failure(SyncthingTransitioningException(state))
            }
        return runRestWithFallback(
            restCall = { Result.success(configApi.getDevices()) },
            shouldFallbackOnHttp = { it.code() in 500..599 },
            canFallback = {
                val current = clientHolder.connectionState.value
                if (current is SyncthingConnectionState.Transitioning) {
                    SyncthingTransitioningException(current)
                } else {
                    null
                }
            },
            fallback = { localConfig.getDevices() },
        )
    }

    companion object {
        private const val TAG = "DeviceRepository"

        private val DEVICES_COMPARATOR =
            compareBy<DeviceConfigDto, String>(String.CASE_INSENSITIVE_ORDER) {
                    it.displayName
                }
                .thenBy { it.deviceID }
    }
}

private fun DeviceConfigDto.applyPatch(patch: PatchDeviceConfigDto): DeviceConfigDto =
    copy(
        name = patch.name ?: name,
        paused = patch.paused ?: paused,
        ignoredFolders = patch.ignoredFolders ?: ignoredFolders,
    )
