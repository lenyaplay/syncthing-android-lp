package com.nutomic.syncthingandroid.http.retrofit.data.local

import android.content.Context
import com.nutomic.syncthingandroid.http.retrofit.data.dto.CreateDeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.CreateFolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.GuiConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.OptionsConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchDeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchGuiConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchOptionsConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.toDeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.toFolderConfigDto
import com.nutomic.syncthingandroid.util.ConfigXml
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

interface LocalConfigDataSource {
    /** Emits whenever `config.xml` / app config was replaced externally (e.g. `importConfig`). */
    val configReplaced: Flow<Unit>
        get() = emptyFlow()

    fun notifyConfigReplaced() {}

    suspend fun getOptions(): Result<OptionsConfigDto>

    suspend fun patchOptions(patch: PatchOptionsConfigDto): Result<Unit>

    suspend fun getGui(): Result<GuiConfigDto>

    suspend fun patchGui(patch: PatchGuiConfigDto): Result<Unit>

    suspend fun getDevices(): Result<List<DeviceConfigDto>>

    suspend fun patchDevice(deviceId: String, patch: PatchDeviceConfigDto): Result<Unit>

    suspend fun getFolders(): Result<List<FolderConfigDto>>

    suspend fun addFolder(folder: CreateFolderConfigDto): Result<Unit>

    suspend fun updateFolder(folder: FolderConfigDto): Result<Unit>

    suspend fun deleteFolder(folderId: String): Result<Unit>

    suspend fun addDevice(device: CreateDeviceConfigDto): Result<Unit>

    suspend fun updateDevice(device: DeviceConfigDto): Result<Unit>

    suspend fun deleteDevice(deviceId: String): Result<Unit>

    suspend fun applyPausedStates(
        folderPauses: Map<String, Boolean>,
        devicePauses: Map<String, Boolean>,
    ): Result<Unit>

    /**
     * Atomically loads `config.xml`, invokes [diffProvider] with the current folders and devices,
     * checks [canWrite] immediately before saving (while holding the config lock), and persists any
     * changed `<paused>` flags in a single read-modify-write cycle.
     */
    suspend fun applyPausedStatesAtomic(
        canWrite: () -> Boolean = { true },
        diffProvider:
            (folders: List<FolderConfigDto>, devices: List<DeviceConfigDto>) -> Pair<
                Map<String, Boolean>,
                Map<String, Boolean>,
            >,
    ): Result<Boolean>

    /**
     * Atomically loads `config.xml`, invokes [diffProvider] with the current folders, checks
     * [canWrite] immediately before saving (while holding the config lock), and persists any
     * changed `<versioning><cleanupIntervalS>` values in a single read-modify-write cycle.
     */
    suspend fun applyVersioningCleanupIntervalsAtomic(
        canWrite: () -> Boolean = { true },
        diffProvider: (folders: List<FolderConfigDto>) -> Map<String, Int>,
    ): Result<Boolean>

    /**
     * Serializes startup `config.xml` load + migrations with offline mutations, invoking
     * [beforeLoad] under `ConfigXml.FILE_LOCK` before parsing/migrating the file.
     */
    suspend fun prepareStartupConfig(beforeLoad: () -> Unit = {}): Result<GuiConfigDto> =
        getGui()

    fun prepareStartupConfigBlocking(beforeLoad: Runnable? = null): GuiConfigDto =
        runBlocking {
            prepareStartupConfig { beforeLoad?.run() }.getOrThrow()
        }

    fun getFoldersBlocking(): List<FolderConfigDto> =
        runBlocking { getFolders().getOrThrow() }
}

/**
 * [LocalConfigDataSource] implementation backed by [ConfigXml] and serialized via a single internal
 * [Mutex].
 *
 * Intentionally has no `@Inject` / `@Singleton` annotations: it is provided exclusively as
 * [LocalConfigDataSource] by `NetworkModule.provideLocalConfigDataSource`. Adding `@Inject` would
 * allow Dagger to instantiate a separate instance directly, splitting the [Mutex] and breaking
 * synchronization across repositories.
 */
class ConfigXmlDataSource(
    private val openConfig: () -> ConfigXml,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val openReadOnlyConfig: () -> ConfigXml = openConfig,
) : LocalConfigDataSource {

    private val mutex = Mutex()
    private val _configReplaced =
        MutableSharedFlow<Unit>(
            extraBufferCapacity = 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    override val configReplaced: Flow<Unit> = _configReplaced.asSharedFlow()

    constructor(
        context: Context,
    ) : this(
        openConfig = { ConfigXml(context).apply { loadConfig() } },
        ioDispatcher = Dispatchers.IO,
        openReadOnlyConfig = { ConfigXml(context).apply { loadConfigReadOnly() } },
    )

    override fun notifyConfigReplaced() {
        _configReplaced.tryEmit(Unit)
    }

    override suspend fun getOptions(): Result<OptionsConfigDto> = read { it.options }

    override suspend fun patchOptions(patch: PatchOptionsConfigDto): Result<Unit> = mutate {
        it.patchOptions(patch)
    }

    override suspend fun getGui(): Result<GuiConfigDto> = read { it.gui }

    override suspend fun patchGui(patch: PatchGuiConfigDto): Result<Unit> = mutate {
        it.patchGui(patch)
    }

    override suspend fun getDevices(): Result<List<DeviceConfigDto>> = read {
        it.getDevices(true)
    }

    override suspend fun patchDevice(deviceId: String, patch: PatchDeviceConfigDto): Result<Unit> =
        mutate {
            it.patchDevice(deviceId, patch)
        }

    override suspend fun getFolders(): Result<List<FolderConfigDto>> = read { it.folders }

    override suspend fun addFolder(folder: CreateFolderConfigDto): Result<Unit> =
        mutate { configXml ->
            if (configXml.folders.any { it.id == folder.id }) {
                throw IllegalStateException("Folder '${folder.id}' already exists")
            }
            configXml.addFolder(folder.toFolderConfigDto())
            true
        }

    override suspend fun updateFolder(folder: FolderConfigDto): Result<Unit> = mutate { configXml ->
        if (configXml.folders.none { it.id == folder.id }) {
            throw NoSuchElementException("Folder '${folder.id}' not found")
        }
        configXml.updateFolder(folder)
        true
    }

    override suspend fun deleteFolder(folderId: String): Result<Unit> = mutate { configXml ->
        configXml.removeFolder(folderId)
        true
    }

    override suspend fun addDevice(device: CreateDeviceConfigDto): Result<Unit> =
        mutate { configXml ->
            if (configXml.getDevices(true).any { it.deviceID == device.deviceID }) {
                throw IllegalStateException("Device '${device.deviceID}' already exists")
            }
            configXml.updateDevice(device.toDeviceConfigDto())
            true
        }

    override suspend fun updateDevice(device: DeviceConfigDto): Result<Unit> = mutate { configXml ->
        if (configXml.getDevices(true).none { it.deviceID == device.deviceID }) {
            throw NoSuchElementException("Device '${device.deviceID}' not found")
        }
        configXml.updateDevice(device)
        true
    }

    override suspend fun deleteDevice(deviceId: String): Result<Unit> = mutate { configXml ->
        configXml.removeDevice(deviceId)
        true
    }

    override suspend fun applyPausedStates(
        folderPauses: Map<String, Boolean>,
        devicePauses: Map<String, Boolean>,
    ): Result<Unit> {
        if (folderPauses.isEmpty() && devicePauses.isEmpty()) {
            return Result.success(Unit)
        }
        return mutate { configXml ->
            configXml.applyPausedStates(folderPauses, devicePauses)
        }
    }

    override suspend fun applyPausedStatesAtomic(
        canWrite: () -> Boolean,
        diffProvider:
            (folders: List<FolderConfigDto>, devices: List<DeviceConfigDto>) -> Pair<
                Map<String, Boolean>,
                Map<String, Boolean>,
            >,
    ): Result<Boolean> = mutex.withLock {
        withContext(ioDispatcher) {
            try {
                var applied = false
                synchronized(ConfigXml.FILE_LOCK) {
                    if (!canWrite()) {
                        return@synchronized
                    }
                    val configXml = openReadOnlyConfig()
                    val folders = configXml.folders
                    val devices = configXml.getDevices(true)
                    val (folderPauses, devicePauses) = diffProvider(folders, devices)
                    if (folderPauses.isEmpty() && devicePauses.isEmpty()) {
                        applied = true
                        return@synchronized
                    }
                    if (!canWrite()) {
                        return@synchronized
                    }
                    if (configXml.applyPausedStates(folderPauses, devicePauses)) {
                        configXml.saveChangesOrThrow()
                    }
                    applied = true
                }
                Result.success(applied)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    override suspend fun applyVersioningCleanupIntervalsAtomic(
        canWrite: () -> Boolean,
        diffProvider: (folders: List<FolderConfigDto>) -> Map<String, Int>,
    ): Result<Boolean> = mutex.withLock {
        withContext(ioDispatcher) {
            try {
                var applied = false
                synchronized(ConfigXml.FILE_LOCK) {
                    if (!canWrite()) {
                        return@synchronized
                    }
                    val configXml = openReadOnlyConfig()
                    val folders = configXml.folders
                    val updates = diffProvider(folders)
                    if (updates.isEmpty()) {
                        applied = true
                        return@synchronized
                    }
                    if (!canWrite()) {
                        return@synchronized
                    }
                    if (configXml.applyVersioningCleanupIntervals(updates)) {
                        configXml.saveChangesOrThrow()
                    }
                    applied = true
                }
                Result.success(applied)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    override suspend fun prepareStartupConfig(beforeLoad: () -> Unit): Result<GuiConfigDto> =
        mutex.withLock {
            withContext(ioDispatcher) {
                try {
                    synchronized(ConfigXml.FILE_LOCK) {
                        beforeLoad()
                        Result.success(openConfig().gui)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
        }

    private suspend fun <T> read(block: (ConfigXml) -> T): Result<T> = mutex.withLock {
        withContext(ioDispatcher) {
            try {
                Result.success(block(openReadOnlyConfig()))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    /**
     * Loads `config.xml`, applies [block] under [mutex], and persists changes to disk if [block]
     * returns `true`. Returning `false` means the file already matches the requested state (no-op),
     * so disk write is skipped and [Result.success] is returned. Any exception is caught and
     * wrapped in [Result.failure] (except [CancellationException]).
     */
    private suspend fun mutate(block: (ConfigXml) -> Boolean): Result<Unit> = mutex.withLock {
        withContext(ioDispatcher) {
            try {
                synchronized(ConfigXml.FILE_LOCK) {
                    val configXml = openConfig()
                    if (block(configXml)) {
                        configXml.saveChangesOrThrow()
                    }
                }
                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }
}
