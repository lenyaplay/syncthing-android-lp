package com.nutomic.syncthingandroid.http.retrofit

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchDeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource
import com.nutomic.syncthingandroid.model.Device
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.service.SyncthingRunnable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
@Singleton
class DeviceRepository(
    private val clientHolder: SyncthingClientHolder,
    private val localConfig: LocalConfigDataSource,
    private val getCachedLocalDeviceId: () -> String?,
    private val cacheLocalDeviceId: (String) -> Unit = {},
    private val resolveOfflineLocalDeviceId: () -> String? = { null },
    private val appScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val _localDevice = MutableStateFlow<DeviceConfigDto?>(null)
    val localDevice: StateFlow<DeviceConfigDto?> = _localDevice.asStateFlow()

    private val writeMutex = Mutex()
    private val writeVersion = AtomicLong(0L)
    private val inFlightWrites = AtomicInteger(0)

    @Inject
    constructor(
        clientHolder: SyncthingClientHolder,
        localConfig: LocalConfigDataSource,
        context: Context,
        sharedPreferences: SharedPreferences,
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
    )

    init {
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
                if (clientHolder.connectionState.value !is SyncthingConnectionState.Transitioning) {
                    reloadLocalDevice()
                }
            }
        }
    }

    private suspend fun invalidateCache() {
        writeMutex.withLock {
            writeVersion.incrementAndGet()
            _localDevice.value = null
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
            // Skip writing stale GET result if a patch ran concurrently.
            if (inFlightWrites.get() == 0 && writeVersion.get() == versionBefore) {
                _localDevice.value = loaded
            }
        }
        return result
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
            clientHolder.onlineOrNull?.configApi
                ?: return localConfig.getDevices().map { devices ->
                    devices.firstOrNull { it.deviceID == deviceId }
                }

        return runRestWithFallback(
            restCall = { Result.success(configApi.getDevice(deviceId)) },
            onHttpError = { if (it.code() == 404) Result.success(null) else null },
            shouldFallbackOnHttp = { it.code() in 500..599 },
            fallback = {
                localConfig.getDevices().map { devices ->
                    devices.firstOrNull { it.deviceID == deviceId }
                }
            },
        )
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

        val isLocal = _localDevice.value?.deviceID == deviceId
        if (isLocal) {
            inFlightWrites.incrementAndGet()
            writeVersion.incrementAndGet()
        }
        val previousLocal = if (isLocal) _localDevice.value else null
        if (previousLocal != null) {
            _localDevice.value = previousLocal.applyPatch(patch)
        }

        return try {
            val result =
                when (state) {
                    is SyncthingConnectionState.Online ->
                        try {
                            state.configApi.patchDevice(deviceId, patch)
                            Result.success(Unit)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Result.failure(e)
                        }
                    is SyncthingConnectionState.Offline -> localConfig.patchDevice(deviceId, patch)
                }

            if (result.isFailure && isLocal) {
                _localDevice.value = previousLocal
            }
            result
        } finally {
            if (isLocal) {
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
        val configApi = clientHolder.onlineOrNull?.configApi ?: return localConfig.getDevices()
        return runRestWithFallback(
            restCall = { Result.success(configApi.getDevices()) },
            shouldFallbackOnHttp = { it.code() in 500..599 },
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
    )
