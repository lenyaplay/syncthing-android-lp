package com.nutomic.syncthingandroid.http.retrofit

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchDeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.mapper.toDeviceConfigDto
import com.nutomic.syncthingandroid.model.Device
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.service.SyncthingRunnable
import com.nutomic.syncthingandroid.util.ConfigXml
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DeviceRepository(
    private val clientHolder: SyncthingClientHolder,
    private val readLocalDevices: () -> List<DeviceConfigDto>,
    private val writeLocalDevice: (String, PatchDeviceConfigDto) -> Unit = { _, _ -> },
    private val getCachedLocalDeviceId: () -> String?,
    private val cacheLocalDeviceId: (String) -> Unit = {},
    private val resolveOfflineLocalDeviceId: () -> String? = { null },
    private val appScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val configXmlLock: ConfigXmlLock = ConfigXmlLock(),
) {
    private val _localDevice = MutableStateFlow<DeviceConfigDto?>(null)
    val localDevice: StateFlow<DeviceConfigDto?> = _localDevice.asStateFlow()

    private val writeMutex = Mutex()
    private val writeVersion = AtomicLong(0L)
    private val inFlightWrites = AtomicInteger(0)

    @Inject
    constructor(
        clientHolder: SyncthingClientHolder,
        context: Context,
        sharedPreferences: SharedPreferences,
        @ApplicationScope appScope: CoroutineScope,
        configXmlLock: ConfigXmlLock,
    ) : this(
        clientHolder = clientHolder,
        readLocalDevices = {
            val configXml = ConfigXml(context)
            configXml.loadConfig()
            configXml.getDevices(true).map { it.toDeviceConfigDto() }
        },
        writeLocalDevice = { deviceId, patch ->
            val configXml = ConfigXml(context)
            configXml.loadConfig()
            if (configXml.patchDevice(deviceId, patch)) {
                configXml.saveChanges()
            }
        },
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
        configXmlLock = configXmlLock,
    )

    init {
        appScope.launch {
            clientHolder.configApiFlow.collectLatest {
                reloadLocalDevice()
            }
        }
    }

    /**
     * Loads the local device configuration via Syncthing REST API when available, falling back to
     * local `config.xml` if offline, on I/O failure, or on HTTP 5xx.
     */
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

    /**
     * Updates the local device's display name (`PATCH /rest/config/devices/{id}`) with optimistic
     * state update and rollback on failure.
     */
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

    /**
     * Applies partial changes to a device (`PATCH /rest/config/devices/{id}`).
     *
     * Falls back to local `config.xml` only when offline (`configApi == null`), avoiding racing
     * against a live Syncthing Core process on transient I/O or 503 errors.
     */
    suspend fun patchDevice(deviceId: String, patch: PatchDeviceConfigDto): Result<Unit> {
        if (patch.isEmpty()) return Result.success(Unit)
        return appScope
            .async {
                writeMutex.withLock {
                    applyDevicePatchLocked(deviceId = deviceId, patch = patch)
                }
            }
            .await()
    }

    /**
     * Loads all devices (including the local device) via Syncthing REST API when available, falling
     * back to local `config.xml` if offline, on I/O failure, or on HTTP 5xx.
     */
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
     * Loads a single device by [deviceId] via REST API when available, falling back to local
     * `config.xml` if offline, on I/O failure, or on HTTP 5xx.
     *
     * Returns `Result.success(null)` if the device does not exist (including HTTP 404).
     */
    suspend fun getDevice(deviceId: String): Result<DeviceConfigDto?> {
        if (deviceId.isBlank()) {
            return Result.success(null)
        }

        val configApi =
            clientHolder.configApiFlow.value
                ?: return readDevicesFromXml().map { devices ->
                    devices.firstOrNull { it.deviceID == deviceId }
                }

        return runRestWithFallback(
            restCall = { Result.success(configApi.getDevice(deviceId)) },
            onHttpError = { if (it.code() == 404) Result.success(null) else null },
            shouldFallbackOnHttp = { it.code() in 500..599 },
            fallback = {
                readDevicesFromXml().map { devices ->
                    devices.firstOrNull { it.deviceID == deviceId }
                }
            },
        )
    }

    /**
     * Resolves the local device ID using:
     * 1. Cached value in `SharedPreferences`
     * 2. REST `GET /rest/system/status` (`myID`)
     * 3. Native binary `syncthing device-id` (offline fallback)
     */
    suspend fun getLocalDeviceId(): Result<String> {
        getCachedLocalDeviceId()
            ?.takeIf { it.isNotBlank() }
            ?.let {
                return Result.success(it)
            }

        val systemApi = clientHolder.systemApiFlow.value ?: return readOfflineLocalDeviceId()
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
            val configApi = clientHolder.configApiFlow.value
            val result =
                if (configApi == null) {
                    mutateConfigXml { writeLocalDevice(deviceId, patch) }
                } else {
                    try {
                        configApi.patchDevice(deviceId, patch)
                        Result.success(Unit)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Result.failure(e)
                    }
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
        val configApi = clientHolder.configApiFlow.value ?: return readDevicesFromXml()
        return runRestWithFallback(
            restCall = { Result.success(configApi.getDevices()) },
            shouldFallbackOnHttp = { it.code() in 500..599 },
            fallback = { readDevicesFromXml() },
        )
    }

    private suspend fun readDevicesFromXml(): Result<List<DeviceConfigDto>> =
        withContext(ioDispatcher) {
            try {
                Result.success(readLocalDevices())
            } catch (e: CancellationException) {
                throw e
            } catch (e: ConfigXml.OpenConfigException) {
                Result.failure(e)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    private suspend fun mutateConfigXml(action: () -> Unit): Result<Unit> = configXmlLock.withLock {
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
