package com.nutomic.syncthingandroid.http.retrofit

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.mapper.toDeviceConfigDto
import com.nutomic.syncthingandroid.model.Device
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.service.SyncthingRunnable
import com.nutomic.syncthingandroid.util.ConfigXml
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Singleton
class DeviceRepository(
    private val clientHolder: SyncthingClientHolder,
    private val readLocalDevices: () -> List<DeviceConfigDto>,
    private val getCachedLocalDeviceId: () -> String?,
    private val cacheLocalDeviceId: (String) -> Unit = {},
    private val resolveOfflineLocalDeviceId: () -> String? = { null },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    @Inject
    constructor(
        clientHolder: SyncthingClientHolder,
        context: Context,
        sharedPreferences: SharedPreferences,
    ) : this(
        clientHolder = clientHolder,
        readLocalDevices = {
            val configXml = ConfigXml(context)
            configXml.loadConfig()
            configXml.getDevices(true).map { it.toDeviceConfigDto() }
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
        ioDispatcher = Dispatchers.IO,
    )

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

    companion object {
        private const val TAG = "DeviceRepository"

        private val DEVICES_COMPARATOR =
            compareBy<DeviceConfigDto, String>(String.CASE_INSENSITIVE_ORDER) {
                    it.displayName
                }
                .thenBy { it.deviceID }
    }
}
