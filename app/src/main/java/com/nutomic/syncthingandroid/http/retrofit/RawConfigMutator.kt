package com.nutomic.syncthingandroid.http.retrofit

import com.nutomic.syncthingandroid.ApplicationScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Serializes online Syncthing config writes across repositories against raw
 * `GET /rest/config -> transform -> PUT /rest/config` read-modify-write operations so concurrent
 * full-config replacements cannot overwrite committed PATCH/POST/PUT/DELETE changes.
 *
 * Lock ordering rule: always acquire a repository's own `writeMutex` BEFORE [mutex]; never
 * acquire any repository mutex while holding [mutex].
 */
@Singleton
class RawConfigMutator @Inject constructor(
    private val clientHolder: SyncthingClientHolder,
    @ApplicationScope private val appScope: CoroutineScope,
) {
    private val mutex = Mutex()

    /**
     * Runs an online config write (or online GET+PATCH/POST sequence) exclusively with respect to
     * [mutateOnline] and all other online config writes, aborting if [SyncthingClientHolder.connectionState]
     * changed while waiting to acquire [mutex].
     */
    suspend fun withOnlineWriteLock(
        expectedState: SyncthingConnectionState.Online,
        block: suspend () -> Result<Unit>,
    ): Result<Unit> =
        mutex.withLock {
            val currentState = clientHolder.connectionState.value
            if (currentState is SyncthingConnectionState.Transitioning) {
                return@withLock Result.failure(SyncthingTransitioningException(currentState))
            }
            if (currentState !== expectedState) {
                return@withLock Result.failure(
                    IllegalStateException("Syncthing connection state changed"),
                )
            }
            block()
        }

    suspend fun <T> withOnlineReadModifyWrite(
        read: suspend (SyncthingConnectionState.Online) -> T,
        write: suspend (SyncthingConnectionState.Online, T) -> Result<Unit>,
    ): Result<Unit> =
        appScope
            .async {
                mutex.withLock {
                    val state =
                        when (val current = clientHolder.connectionState.value) {
                            is SyncthingConnectionState.Online -> current
                            is SyncthingConnectionState.Offline ->
                                return@withLock Result.failure(
                                    IllegalStateException("Syncthing is not online"),
                                )
                            is SyncthingConnectionState.Transitioning ->
                                return@withLock Result.failure(
                                    SyncthingTransitioningException(current),
                                )
                        }

                    val value =
                        try {
                            read(state)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            return@withLock Result.failure(e)
                        }

                    val currentState = clientHolder.connectionState.value
                    if (currentState is SyncthingConnectionState.Transitioning) {
                        return@withLock Result.failure(
                            SyncthingTransitioningException(currentState),
                        )
                    }
                    if (currentState !== state) {
                        return@withLock Result.failure(
                            IllegalStateException("Syncthing connection state changed"),
                        )
                    }

                    write(state, value)
                }
            }
            .await()

    suspend fun mutateOnline(
        transform: (JsonObject) -> Result<JsonObject?>,
    ): Result<Unit> =
        withOnlineReadModifyWrite(
            read = { state -> state.configApi.getConfig() },
            write = { state, config ->
                val updated =
                    transform(config).getOrElse {
                        return@withOnlineReadModifyWrite Result.failure(it)
                    } ?: return@withOnlineReadModifyWrite Result.success(Unit)

                try {
                    state.configApi.replaceConfig(updated)
                    Result.success(Unit)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            },
        )
}
