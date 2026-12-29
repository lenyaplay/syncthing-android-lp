package com.nutomic.syncthingandroid.http.retrofit

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.core.content.edit
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.data.dto.GuiConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchGuiConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.mapper.toGuiConfigDto
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.service.SyncthingService
import com.nutomic.syncthingandroid.util.ConfigXml
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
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
import org.mindrot.jbcrypt.BCrypt

@Singleton
class GuiRepository(
    private val clientHolder: SyncthingClientHolder,
    private val readLocalGui: () -> GuiConfigDto,
    private val writeLocalGui: (PatchGuiConfigDto) -> Unit,
    private val readLocalPassword: () -> String,
    private val writeLocalPassword: (String) -> Unit,
    private val restartService: () -> Unit,
    private val appScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val hashPassword: (String) -> String = { BCrypt.hashpw(it, BCrypt.gensalt(4)) },
    private val configXmlLock: ConfigXmlLock = ConfigXmlLock(),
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

    @Inject
    constructor(
        clientHolder: SyncthingClientHolder,
        context: Context,
        sharedPreferences: SharedPreferences,
        @ApplicationScope appScope: CoroutineScope,
        configXmlLock: ConfigXmlLock,
    ) : this(
        clientHolder = clientHolder,
        readLocalGui = {
            val configXml = ConfigXml(context)
            configXml.loadConfig()
            configXml.gui.toGuiConfigDto()
        },
        writeLocalGui = { patch ->
            val configXml = ConfigXml(context)
            configXml.loadConfig()
            if (configXml.patchGui(patch)) {
                configXml.saveChanges()
            }
        },
        readLocalPassword = {
            sharedPreferences.getString(Constants.PREF_WEBUI_PASSWORD, "") ?: ""
        },
        writeLocalPassword = { password ->
            sharedPreferences.edit {
                putString(Constants.PREF_WEBUI_PASSWORD, password)
            }
        },
        restartService = {
            val intent = Intent(context, SyncthingService::class.java)
            intent.action = SyncthingService.ACTION_RESTART
            context.startService(intent)
        },
        appScope = appScope,
        ioDispatcher = Dispatchers.IO,
        defaultDispatcher = Dispatchers.Default,
        configXmlLock = configXmlLock,
    )

    init {
        appScope.launch {
            clientHolder.configApiFlow.collectLatest {
                reloadGui()
            }
        }
    }

    suspend fun reloadGui(): Result<GuiConfigDto> {
        val versionBefore = writeVersion.get()
        val configApi = clientHolder.configApiFlow.value
        val result =
            if (configApi == null) {
                readGuiFromXml()
            } else {
                runRestWithFallback(
                    restCall = { Result.success(configApi.getGui()) },
                    shouldFallbackOnHttp = { it.code() in 500..599 },
                    fallback = { readGuiFromXml() },
                )
            }

        result.onSuccess { loaded ->
            // Skip writing stale GET result if a patchGui() ran concurrently.
            if (inFlightWrites.get() == 0 && writeVersion.get() == versionBefore) {
                _gui.value = loaded
                _webGuiPassword.value = readLocalPassword()
            }
        }
        return result
    }

    suspend fun patchGui(patch: PatchGuiConfigDto): Result<Unit> {
        if (patch.isEmpty()) return Result.success(Unit)
        return appScope
            .async {
                writeMutex.withLock {
                    applyPatchLocked(patch)
                }
            }
            .await()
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
                    val host =
                        if (current.isRemoteAccess) {
                            GuiConfigDto.BIND_ALL
                        } else {
                            GuiConfigDto.BIND_LOCALHOST
                        }
                    applyPatchLocked(PatchGuiConfigDto(address = "$host:$port"))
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
                    val host = if (enabled) GuiConfigDto.BIND_ALL else GuiConfigDto.BIND_LOCALHOST
                    applyPatchLocked(PatchGuiConfigDto(address = "$host:${current.bindPort}"))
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
        inFlightWrites.incrementAndGet()
        writeVersion.incrementAndGet()
        val previous = _gui.value
        if (previous != null) {
            _gui.value = previous.applyPatch(patch)
        }

        return try {
            val configApi = clientHolder.configApiFlow.value
            val result =
                if (configApi == null) {
                    mutateConfigXml { writeLocalGui(patch) }
                } else {
                    try {
                        configApi.patchGui(patch)
                        Result.success(Unit)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Result.failure(e)
                    }
                }

            val addressWasChanged =
                configApi != null && patch.address != null && patch.address != previous?.address
            if (result.isFailure) {
                _gui.value = previous
            } else if (addressWasChanged) {
                restartService()
            }
            result
        } finally {
            writeVersion.incrementAndGet()
            inFlightWrites.decrementAndGet()
        }
    }

    private suspend fun readGuiFromXml(): Result<GuiConfigDto> =
        withContext(ioDispatcher) {
            try {
                Result.success(readLocalGui())
            } catch (e: CancellationException) {
                throw e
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

    fun refreshAsync() {
        appScope.launch { reloadGui() }
    }
}

private fun GuiConfigDto.applyPatch(patch: PatchGuiConfigDto): GuiConfigDto =
    copy(
        address = patch.address ?: address,
        user = patch.user ?: user,
        password = patch.password ?: password,
        theme = patch.theme ?: theme,
    )
