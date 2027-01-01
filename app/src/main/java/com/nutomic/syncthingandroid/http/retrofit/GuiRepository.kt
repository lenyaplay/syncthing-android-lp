package com.nutomic.syncthingandroid.http.retrofit

import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.data.dto.GuiConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchGuiConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource
import com.nutomic.syncthingandroid.service.Constants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.mindrot.jbcrypt.BCrypt
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "GuiRepository"

/**
 * Reads and updates Syncthing Web GUI settings (`gui` config).
 *
 * - Reads use REST when [SyncthingConnectionState.Online] and fall back to local `config.xml`
 *   otherwise (or on I/O / HTTP 5xx).
 * - Writes apply optimistically (with rollback on failure): via REST when `Online`, directly to
 *   `config.xml` when `Offline`, and fail with [SyncthingTransitioningException] while
 *   `Transitioning`. Changing `address` while `Online` restarts `SyncthingService`.
 */
@Singleton
class GuiRepository(
    private val clientHolder: SyncthingClientHolder,
    private val localConfig: LocalConfigDataSource,
    private val readLocalPassword: () -> String,
    private val writeLocalPassword: (String) -> Unit,
    private val restartService: () -> Unit,
    private val appScope: CoroutineScope,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val hashPassword: (String) -> String = { BCrypt.hashpw(it, BCrypt.gensalt(10)) },
    private val rawConfigMutator: RawConfigMutator = RawConfigMutator(clientHolder, appScope),
) {
    private val _gui = MutableStateFlow<GuiConfigDto?>(null)
    val gui: StateFlow<GuiConfigDto?> = _gui.asStateFlow()

    private val _webGuiPassword = MutableStateFlow(readLocalPassword())

    /**
     * Plaintext copy of the Web GUI password stored in SharedPreferences so `WebGuiActivity` can
     * send Basic Auth headers (`gui.password` in Syncthing only stores the bcrypt hash).
     */
    val webGuiPassword: StateFlow<String> = _webGuiPassword.asStateFlow()

    private val writeMutex = Mutex()
    private val writeVersion = AtomicLong(0L)
    private val inFlightWrites = AtomicInteger(0)
    private val pendingThemeJob = AtomicReference<Job?>(null)

    @Inject
    constructor(
        clientHolder: SyncthingClientHolder,
        localConfig: LocalConfigDataSource,
        sharedPreferences: SharedPreferences,
        rawConfigMutator: RawConfigMutator,
        @ApplicationScope appScope: CoroutineScope,
    ) : this(
        clientHolder = clientHolder,
        localConfig = localConfig,
        readLocalPassword = {
            sharedPreferences.getString(Constants.PREF_WEBUI_PASSWORD, "") ?: ""
        },
        writeLocalPassword = { password ->
            sharedPreferences.edit {
                putString(Constants.PREF_WEBUI_PASSWORD, password)
            }
        },
        restartService = { clientHolder.requestRestartIfOnline() },
        appScope = appScope,
        defaultDispatcher = Dispatchers.Default,
        rawConfigMutator = rawConfigMutator,
    )

    init {
        appScope.launch {
            clientHolder.connectionState
                .filter { it !is SyncthingConnectionState.Transitioning }
                .collectLatest {
                    reloadGui()
                }
        }
        appScope.launch {
            localConfig.configReplaced.collectLatest {
                invalidateCache()
                if (clientHolder.connectionState.value !is SyncthingConnectionState.Transitioning) {
                    reloadGui()
                }
            }
        }
    }

    private suspend fun invalidateCache() {
        pendingThemeJob.getAndSet(null)?.cancel()
        writeMutex.withLock {
            writeVersion.incrementAndGet()
            _gui.value = null
            _webGuiPassword.value = readLocalPassword()
        }
    }

    suspend fun reloadGui(): Result<GuiConfigDto> {
        val versionBefore = writeVersion.get()
        val configApi =
            when (val state = clientHolder.connectionState.value) {
                is SyncthingConnectionState.Online -> state.configApi
                is SyncthingConnectionState.Offline -> null
                is SyncthingConnectionState.Transitioning ->
                    return Result.failure(SyncthingTransitioningException(state))
            }
        val result =
            if (configApi == null) {
                localConfig.getGui()
            } else {
                runRestWithFallback(
                    restCall = { Result.success(configApi.getGui()) },
                    shouldFallbackOnHttp = { it.code() in 500..599 },
                    canFallback = {
                        val current = clientHolder.connectionState.value
                        if (current is SyncthingConnectionState.Transitioning) {
                            SyncthingTransitioningException(current)
                        } else {
                            null
                        }
                    },
                    fallback = { localConfig.getGui() },
                )
            }

        result.onSuccess { loaded ->
            // Skip writing stale GET result if a patchGui() or cache invalidation ran concurrently.
            if (inFlightWrites.get() == 0 && writeVersion.get() == versionBefore) {
                writeMutex.withLock {
                    if (inFlightWrites.get() == 0 && writeVersion.get() == versionBefore) {
                        _gui.value = loaded
                        _webGuiPassword.value = readLocalPassword()
                    }
                }
            }
        }
        return result
    }

    fun setThemeWhenReady(theme: String) {
        val job = appScope.launch(start = CoroutineStart.LAZY) {
            while (true) {
                clientHolder.connectionState.first {
                    it !is SyncthingConnectionState.Transitioning
                }
                val result = patchGui(PatchGuiConfigDto(theme = theme))
                if (result.exceptionOrNull() !is SyncthingTransitioningException) {
                    result.onFailure { Log.w(TAG, "Failed to update Web GUI theme", it) }
                    break
                }
            }
        }
        pendingThemeJob.getAndSet(job)?.cancel()
        job.start()
    }
    suspend fun patchGui(patch: PatchGuiConfigDto): Result<Unit> {
        if (patch.isEmpty()) return Result.success(Unit)
        return appScope.async { writeMutex.withLock { applyPatchLocked(patch) } }.await()
    }

    suspend fun setPort(port: Int): Result<Unit> =
        appScope
            .async {
                writeMutex.withLock {
                    val current =
                        _gui.value
                            ?: return@withLock Result.failure(
                                IllegalStateException("GUI config is not loaded"),
                            )
                    if (port == current.bindPort) return@withLock Result.success(Unit)
                    applyPatchLocked(PatchGuiConfigDto(address = current.addressWithPort(port)))
                }
            }
            .await()

    suspend fun setRemoteAccess(enabled: Boolean): Result<Unit> =
        appScope
            .async {
                writeMutex.withLock {
                    val current =
                        _gui.value
                            ?: return@withLock Result.failure(
                                IllegalStateException("GUI config is not loaded"),
                            )
                    if (enabled == current.isRemoteAccess) return@withLock Result.success(Unit)
                    applyPatchLocked(
                        PatchGuiConfigDto(address = current.addressWithRemoteAccess(enabled)),
                    )
                }
            }
            .await()

    /**
     * Updates the Web GUI password.
     *
     * Intentionally does not skip writes when [plainPassword] equals [webGuiPassword]:
     * [webGuiPassword] is only a local SharedPreferences cache and may be stale if the password was
     * changed directly in the Syncthing Web UI.
     */
    suspend fun setPassword(plainPassword: String): Result<Unit> =
        appScope
            .async {
                writeMutex.withLock {
                    val hashed =
                        if (plainPassword.isEmpty()) {
                            ""
                        } else {
                            withContext(defaultDispatcher) { hashPassword(plainPassword) }
                        }
                    val result = applyPatchLocked(PatchGuiConfigDto(password = hashed))
                    if (result.isSuccess) {
                        writeLocalPassword(plainPassword)
                        _webGuiPassword.value = plainPassword
                    }
                    result
                }
            }
            .await()

    private suspend fun applyPatchLocked(patch: PatchGuiConfigDto): Result<Unit> {
        val state = clientHolder.connectionState.value
        if (state is SyncthingConnectionState.Transitioning) {
            return Result.failure(SyncthingTransitioningException(state))
        }

        inFlightWrites.incrementAndGet()
        writeVersion.incrementAndGet()
        val previous = _gui.value
        if (previous != null) {
            _gui.value = previous.applyPatch(patch)
        }

        return try {
            val priorAddress =
                if (previous != null) {
                    previous.address
                } else if (state is SyncthingConnectionState.Online && patch.address != null) {
                    try {
                        state.configApi.getGui().address
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        localConfig.getGui().getOrNull()?.address
                    }
                } else {
                    null
                }
            val addressWasChanged =
                patch.address != null && priorAddress != null && patch.address != priorAddress
            val result =
                when (state) {
                    is SyncthingConnectionState.Online ->
                        rawConfigMutator.withOnlineWriteLock(state) {
                            try {
                                state.configApi.patchGui(patch)
                                Result.success(Unit)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: java.io.IOException) {
                                // Syncthing may commit the new GUI address and close the old listener
                                // before replying; check config.xml so we restart onto the new port
                                // instead of leaving the client stranded on the dead one.
                                val committed =
                                    addressWasChanged &&
                                        localConfig.getGui().getOrNull()?.address == patch.address
                                if (committed) {
                                    Result.success(Unit)
                                } else {
                                    Result.failure(e)
                                }
                            } catch (e: Exception) {
                                Result.failure(e)
                            }
                        }
                    is SyncthingConnectionState.Offline -> localConfig.patchGui(patch)
                    is SyncthingConnectionState.Transitioning ->
                        Result.failure(SyncthingTransitioningException(state))
                }
            if (result.isFailure) {
                _gui.value = previous
            } else if (state is SyncthingConnectionState.Online && addressWasChanged) {
                restartService()
            }
            result
        } finally {
            writeVersion.incrementAndGet()
            inFlightWrites.decrementAndGet()
        }
    }

    fun refreshAsync() {
        appScope.launch { reloadGui() }
    }

    fun currentWebGuiPassword(): String = readLocalPassword()
}

private fun GuiConfigDto.applyPatch(patch: PatchGuiConfigDto): GuiConfigDto =
    copy(
        address = patch.address ?: address,
        user = patch.user ?: user,
        password = patch.password ?: password,
        theme = patch.theme ?: theme,
    )
