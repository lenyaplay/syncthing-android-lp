package com.nutomic.syncthingandroid.http.retrofit

import com.nutomic.syncthingandroid.http.retrofit.data.dto.DiskEventDto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Fetches recent disk events via Retrofit (`GET /rest/events/disk?timeout=1`) instead of Volley.
 */
@Singleton
class DiskEventsRepository(
    private val clientHolder: SyncthingClientHolder,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    @Inject
    constructor(
        clientHolder: SyncthingClientHolder,
    ) : this(
        clientHolder = clientHolder,
        ioDispatcher = Dispatchers.IO,
    )

    suspend fun getDiskEvents(limit: Int): Result<List<DiskEventDto>> {
        val state = clientHolder.connectionState.value
        if (state is SyncthingConnectionState.Transitioning) {
            return Result.failure(SyncthingTransitioningException(state))
        }
        val eventsApi =
            (state as? SyncthingConnectionState.Online)?.eventsApi
                ?: return Result.failure(IllegalStateException("Syncthing is not online"))
        return try {
            val events = withContext(ioDispatcher) { eventsApi.getDiskEvents(limit = limit) }
            Result.success(events.asReversed())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
