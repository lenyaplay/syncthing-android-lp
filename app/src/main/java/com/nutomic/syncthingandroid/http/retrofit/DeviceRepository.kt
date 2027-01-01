package com.nutomic.syncthingandroid.http.retrofit

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import androidx.core.util.Consumer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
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
 * Reads and updates Syncthing device configs and caches the local device in [localDevice] and all
 * devices in [devices].
 *
 * - Reads use REST when [SyncthingConnectionState.Online] and fall back to local `config.xml`
 *   otherwise (or on I/O / HTTP 5xx).
 * - Writes go via REST when `Online`, directly to `config.xml` when `Offline`, and fail with
 *   [SyncthingTransitioningException] while `Transitioning` (with optimistic update + rollback for
 *   [localDevice] and [devices]).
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
    observeState: Boolean = true,
) {
    private val _localDevice = MutableStateFlow<DeviceConfigDto?>(null)
    val localDevice: StateFlow<DeviceConfigDto?> = _localDevice.asStateFlow()
    private val _devices = MutableStateFlow<List<DeviceConfigDto>?>(null)
    val devices: StateFlow<List<DeviceConfigDto>?> = _devices.asStateFlow()
    private val _discoveredDevices = MutableStateFlow<Map<String, DiscoveredDeviceDto>>(emptyMap())
    val discoveredDevices: StateFlow<Map<String, DiscoveredDeviceDto>> =
        _discoveredDevices.asStateFlow()
    private val connectionRefreshTrigger =
        MutableSharedFlow<Unit>(
            extraBufferCapacity = 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    private class InFlightReload<T>(
        val state: SyncthingConnectionState,
        val gen: Long,
        val version: Long,
        val deferred: Deferred<Result<T>>,
    )

    private val writeMutex = Mutex()
    private val reloadLock = Any()
    private var inFlightDevicesReload: InFlightReload<List<DeviceConfigDto>>? = null
    private var inFlightLocalDeviceReload: InFlightReload<DeviceConfigDto>? = null
    private val writeVersion = AtomicLong(0L)
    private val cacheGeneration = AtomicLong(0L)
    private val devicesReloadSeq = AtomicLong(0L)
    private var lastAppliedDevicesReloadSeq = 0L
    private val localDeviceReloadSeq = AtomicLong(0L)
    private var lastAppliedLocalDeviceReloadSeq = 0L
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
        observeState = true,
    )

    init {
        if (observeState) {
            appScope.launch {
                clientHolder.connectionState.collectLatest { state ->
                    if (state is SyncthingConnectionState.Online) {
                        fetchAndCacheDiscoveredDevices(state.systemApi)
                    }
                }
            }
            appScope.launch {
                clientHolder.connectionState.collectLatest { state ->
                    cacheGeneration.incrementAndGet()
                    if (state is SyncthingConnectionState.Transitioning) {
                        return@collectLatest
                    }
                    coroutineScope {
                        launch { reloadLocalDevice() }
                        launch { reloadDevices() }
                    }
                }
            }
            appScope.launch {
                localConfig.configReplaced.collectLatest {
                    invalidateCache()
                    when (val state = clientHolder.connectionState.value) {
                        is SyncthingConnectionState.Online -> {
                            coroutineScope {
                                launch { reloadLocalDevice() }
                                launch { reloadDevices() }
                                launch { fetchAndCacheDiscoveredDevices(state.systemApi) }
                            }
                        }
                        is SyncthingConnectionState.Offline -> {
                            coroutineScope {
                                launch { reloadLocalDevice() }
                                launch { reloadDevices() }
                            }
                        }
                        is SyncthingConnectionState.Transitioning -> Unit
                    }
                }
            }
        }
    }

    private suspend fun invalidateCache() {
        writeMutex.withLock {
            writeVersion.incrementAndGet()
            cacheGeneration.incrementAndGet()
            lastAppliedDevicesReloadSeq = devicesReloadSeq.incrementAndGet()
            lastAppliedLocalDeviceReloadSeq = localDeviceReloadSeq.incrementAndGet()
            lastAppliedDiscoverySeq = discoveryRequestSeq.incrementAndGet()
            _localDevice.value = null
            _devices.value = null
            _discoveredDevices.value = emptyMap()
        }
    }

    fun getCachedLocalDevice(): DeviceConfigDto? = _localDevice.value

    fun getCachedDevices(includeLocal: Boolean): List<DeviceConfigDto> {
        val snapshot = _devices.value ?: return emptyList()
        if (includeLocal) return snapshot
        val localId = knownLocalDeviceIdOrNull() ?: return emptyList()
        return snapshot.filterNot { it.deviceID == localId }
    }

    fun observeDevices(
        owner: LifecycleOwner,
        includeLocal: Boolean,
        onDevices: Consumer<List<DeviceConfigDto>>,
    ) {
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                withContext(Dispatchers.Main.immediate) {
                    if (includeLocal) {
                        devices.collect { list ->
                            if (list != null) {
                                onDevices.accept(list)
                            }
                        }
                    } else {
                        combine(devices, localDevice) { list, local ->
                            if (list == null) {
                                null
                            } else {
                                val localId = local?.deviceID ?: knownLocalDeviceIdOrNull()
                                if (localId == null) {
                                    null
                                } else {
                                    list.filterNot { it.deviceID == localId }
                                }
                            }
                        }.distinctUntilChanged().collect { filtered ->
                            if (filtered != null) {
                                onDevices.accept(filtered)
                            }
                        }
                    }
                }
            }
        }
    }

    fun loadLocalDevice(
        owner: LifecycleOwner,
        onResult: Consumer<DeviceConfigDto?>,
    ) {
        owner.lifecycleScope.launch {
            val loaded = reloadLocalDevice().getOrNull()
            withContext(Dispatchers.Main.immediate) {
                onResult.accept(loaded)
            }
        }
    }

    private fun knownLocalDeviceIdOrNull(): String? =
        _localDevice.value?.deviceID ?: getCachedLocalDeviceId()?.takeIf { it.isNotBlank() }

    suspend fun reloadDevices(force: Boolean = false): Result<List<DeviceConfigDto>> {
        val stateAtStart = clientHolder.connectionState.value
        if (stateAtStart is SyncthingConnectionState.Transitioning) {
            return Result.failure(SyncthingTransitioningException(stateAtStart))
        }
        val versionBefore = writeVersion.get()
        val genBefore = cacheGeneration.get()
        val entry =
            synchronized(reloadLock) {
                val existing = inFlightDevicesReload
                if (
                    !force &&
                        inFlightWrites.get() == 0 &&
                        existing != null &&
                        existing.deferred.isActive &&
                        existing.state === stateAtStart &&
                        existing.gen == genBefore &&
                        existing.version == versionBefore
                ) {
                    existing
                } else {
                    val seq = devicesReloadSeq.incrementAndGet()
                    val createdDeferred =
                        appScope.async(start = CoroutineStart.LAZY) {
                            fetchAndStoreDevices(stateAtStart, genBefore, versionBefore, seq)
                        }
                    val created =
                        InFlightReload(stateAtStart, genBefore, versionBefore, createdDeferred)
                    inFlightDevicesReload = created
                    createdDeferred.invokeOnCompletion {
                        synchronized(reloadLock) {
                            if (inFlightDevicesReload === created) {
                                inFlightDevicesReload = null
                            }
                        }
                    }
                    created
                }
            }
        entry.deferred.start()
        return entry.deferred.await()
    }

    private suspend fun fetchAndStoreDevices(
        stateAtStart: SyncthingConnectionState,
        genBefore: Long,
        versionBefore: Long,
        seq: Long,
    ): Result<List<DeviceConfigDto>> {
        val result = fetchAllDevices(stateAtStart).map { it.sortedWith(DEVICES_COMPARATOR) }
        result.onSuccess { loaded ->
            if (
                clientHolder.connectionState.value === stateAtStart &&
                    cacheGeneration.get() == genBefore &&
                    inFlightWrites.get() == 0 &&
                    writeVersion.get() == versionBefore
            ) {
                writeMutex.withLock {
                    if (
                        seq > lastAppliedDevicesReloadSeq &&
                            clientHolder.connectionState.value === stateAtStart &&
                            cacheGeneration.get() == genBefore &&
                            inFlightWrites.get() == 0 &&
                            writeVersion.get() == versionBefore
                    ) {
                        lastAppliedDevicesReloadSeq = seq
                        _devices.value = loaded
                    }
                }
            }
        }
        return result
    }

    suspend fun reloadLocalDevice(force: Boolean = false): Result<DeviceConfigDto> {
        val stateAtStart = clientHolder.connectionState.value
        if (stateAtStart is SyncthingConnectionState.Transitioning) {
            return Result.failure(SyncthingTransitioningException(stateAtStart))
        }
        val versionBefore = writeVersion.get()
        val genBefore = cacheGeneration.get()
        val entry =
            synchronized(reloadLock) {
                val existing = inFlightLocalDeviceReload
                if (
                    !force &&
                        inFlightWrites.get() == 0 &&
                        existing != null &&
                        existing.deferred.isActive &&
                        existing.state === stateAtStart &&
                        existing.gen == genBefore &&
                        existing.version == versionBefore
                ) {
                    existing
                } else {
                    val seq = localDeviceReloadSeq.incrementAndGet()
                    val createdDeferred =
                        appScope.async(start = CoroutineStart.LAZY) {
                            fetchAndStoreLocalDevice(stateAtStart, genBefore, versionBefore, seq)
                        }
                    val created =
                        InFlightReload(stateAtStart, genBefore, versionBefore, createdDeferred)
                    inFlightLocalDeviceReload = created
                    createdDeferred.invokeOnCompletion {
                        synchronized(reloadLock) {
                            if (inFlightLocalDeviceReload === created) {
                                inFlightLocalDeviceReload = null
                            }
                        }
                    }
                    created
                }
            }
        entry.deferred.start()
        return entry.deferred.await()
    }

    private suspend fun fetchAndStoreLocalDevice(
        stateAtStart: SyncthingConnectionState,
        genBefore: Long,
        versionBefore: Long,
        seq: Long,
    ): Result<DeviceConfigDto> {
        val localId =
            getLocalDeviceId().getOrElse {
                return Result.failure(it)
            }
        val result =
            fetchDeviceForState(localId, stateAtStart)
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
            // Skip writing stale GET result if a state transition, patch, invalidation, or newer reload ran concurrently.
            if (
                clientHolder.connectionState.value === stateAtStart &&
                    cacheGeneration.get() == genBefore &&
                    inFlightWrites.get() == 0 &&
                    writeVersion.get() == versionBefore
            ) {
                writeMutex.withLock {
                    if (
                        seq > lastAppliedLocalDeviceReloadSeq &&
                            clientHolder.connectionState.value === stateAtStart &&
                            cacheGeneration.get() == genBefore &&
                            inFlightWrites.get() == 0 &&
                            writeVersion.get() == versionBefore
                    ) {
                        lastAppliedLocalDeviceReloadSeq = seq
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

    suspend fun getAllDevices(): Result<List<DeviceConfigDto>> = reloadDevices()

    /**
     * Loads all remote devices (strictly excluding the local device).
     *
     * Fails with [Result.failure] if the local device ID cannot be determined, rather than silently
     * returning the local device in the list.
     */
    suspend fun getRemoteDevices(): Result<List<DeviceConfigDto>> {
        val devices =
            reloadDevices().getOrElse {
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
        return fetchDeviceForState(deviceId, clientHolder.connectionState.value)
    }

    private suspend fun fetchDeviceForState(
        deviceId: String,
        stateAtStart: SyncthingConnectionState,
    ): Result<DeviceConfigDto?> {
        val configApi =
            when (stateAtStart) {
                is SyncthingConnectionState.Online -> stateAtStart.configApi
                is SyncthingConnectionState.Offline ->
                    return localConfig.getDevices().map { devices ->
                        devices.firstOrNull { it.deviceID == deviceId }
                    }
                is SyncthingConnectionState.Transitioning ->
                    return Result.failure(SyncthingTransitioningException(stateAtStart))
            }

        return runRestWithFallback(
            restCall = { Result.success(configApi.getDevice(deviceId)) },
            onHttpError = { if (it.code() == 404) Result.success(null) else null },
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
                    val state = clientHolder.connectionState.value
                    if (state is SyncthingConnectionState.Transitioning) {
                        return@withLock Result.failure(SyncthingTransitioningException(state))
                    }
                    inFlightWrites.incrementAndGet()
                    writeVersion.incrementAndGet()
                    try {
                        val result =
                            when (state) {
                                is SyncthingConnectionState.Online ->
                                    rawConfigMutator.withOnlineWriteLock(state) {
                                        addDeviceOnlineLocked(state, device)
                                    }
                                is SyncthingConnectionState.Offline -> localConfig.addDevice(device)
                            }
                        if (result.isSuccess && _devices.value != null && clientHolder.connectionState.value === state) {
                            refreshDevicesAfterWriteLocked(state)
                        }
                        result
                    } finally {
                        writeVersion.incrementAndGet()
                        inFlightWrites.decrementAndGet()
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
                    inFlightWrites.incrementAndGet()
                    writeVersion.incrementAndGet()
                    val previousLocal = _localDevice.value
                    val previousDevices = _devices.value
                    if (isConfirmedLocal) {
                        _localDevice.value = device
                    }
                    if (previousDevices != null) {
                        val updated = previousDevices.filterNot { it.deviceID == device.deviceID } + device
                        _devices.value = updated.sortedWith(DEVICES_COMPARATOR)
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
                        if (result.isFailure) {
                            if (isConfirmedLocal) {
                                _localDevice.value = previousLocal
                            }
                            if (previousDevices != null) {
                                _devices.value = previousDevices
                            }
                        }
                        result
                    } finally {
                        writeVersion.incrementAndGet()
                        inFlightWrites.decrementAndGet()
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
                    val state = clientHolder.connectionState.value
                    if (state is SyncthingConnectionState.Transitioning) {
                        return@withLock Result.failure(SyncthingTransitioningException(state))
                    }
                    inFlightWrites.incrementAndGet()
                    writeVersion.incrementAndGet()
                    try {
                        val result =
                            when (state) {
                                is SyncthingConnectionState.Online ->
                                    rawConfigMutator.withOnlineWriteLock(state) {
                                        executeRestWrite { state.configApi.deleteDevice(deviceId) }
                                    }
                                is SyncthingConnectionState.Offline ->
                                    localConfig.deleteDevice(deviceId)
                            }
                        if (result.isSuccess && _devices.value != null && clientHolder.connectionState.value === state) {
                            _devices.value = _devices.value.orEmpty().filterNot { it.deviceID == deviceId }
                        }
                        result
                    } finally {
                        writeVersion.incrementAndGet()
                        inFlightWrites.decrementAndGet()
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
        appScope.launch {
            coroutineScope {
                launch { reloadLocalDevice() }
                launch { reloadDevices() }
            }
        }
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
        inFlightWrites.incrementAndGet()
        writeVersion.incrementAndGet()
        val previousLocal = if (isConfirmedLocal) _localDevice.value else null
        val previousDevices = _devices.value
        if (previousLocal != null) {
            _localDevice.value = previousLocal.applyPatch(patch)
        }
        if (previousDevices != null) {
            val patched =
                previousDevices.map { d ->
                    if (d.deviceID == deviceId) d.applyPatch(patch) else d
                }
            _devices.value = patched.sortedWith(DEVICES_COMPARATOR)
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

            if (result.isFailure) {
                if (previousLocal != null) {
                    _localDevice.value = previousLocal
                }
                if (previousDevices != null) {
                    _devices.value = previousDevices
                }
            }
            result
        } finally {
            writeVersion.incrementAndGet()
            inFlightWrites.decrementAndGet()
        }
    }

    private suspend fun refreshDevicesAfterWriteLocked(state: SyncthingConnectionState) {
        if (clientHolder.connectionState.value !== state) return
        val refreshed = fetchAllDevices(state).map { it.sortedWith(DEVICES_COMPARATOR) }
        refreshed.onSuccess { loaded ->
            if (clientHolder.connectionState.value === state) {
                _devices.value = loaded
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

    private suspend fun fetchAllDevices(
        stateAtStart: SyncthingConnectionState = clientHolder.connectionState.value,
    ): Result<List<DeviceConfigDto>> {
        val configApi =
            when (stateAtStart) {
                is SyncthingConnectionState.Online -> stateAtStart.configApi
                is SyncthingConnectionState.Offline -> return localConfig.getDevices()
                is SyncthingConnectionState.Transitioning ->
                    return Result.failure(SyncthingTransitioningException(stateAtStart))
            }
        return runRestWithFallback(
            restCall = { Result.success(configApi.getDevices()) },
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
