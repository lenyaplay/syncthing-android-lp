package com.nutomic.syncthingandroid.events

import android.util.Log
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder
import com.nutomic.syncthingandroid.http.retrofit.SyncthingConnectionState
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingEventsApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Application-scoped long-poll event processor driven by [SyncthingClientHolder.connectionState].
 *
 * - Idle with zero background work while `Offline` or `Transitioning`.
 * - Starts a fresh session (`since = 0L`) on each `Online` transition so event IDs from a previous
 *   native binary run can never skip or replay events in the new session.
 * - Cancels the in-flight long-poll immediately via `collectLatest` when leaving `Online`.
 * - Dispatches every parsed event sequentially through the explicit ordered [handlers] list.
 */
@Singleton
class SyncthingEventProcessor(
    private val clientHolder: SyncthingClientHolder,
    private val parser: SyncthingEventParser,
    private val handlers: List<SyncthingEventHandler>,
    private val appScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val pollTimeoutSeconds: Int = SyncthingEventsApi.DEFAULT_TIMEOUT_SECONDS,
    private val retryInitialDelayMs: Long = DEFAULT_RETRY_INITIAL_DELAY_MS,
    private val retryMaxDelayMs: Long = DEFAULT_RETRY_MAX_DELAY_MS,
    private val fastPollBackoffMs: Long = DEFAULT_FAST_POLL_BACKOFF_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val started = AtomicBoolean(false)

    @Inject
    constructor(
        clientHolder: SyncthingClientHolder,
        parser: SyncthingEventParser,
        handlers: List<@JvmSuppressWildcards SyncthingEventHandler>,
        @ApplicationScope appScope: CoroutineScope,
    ) : this(
        clientHolder = clientHolder,
        parser = parser,
        handlers = handlers,
        appScope = appScope,
        ioDispatcher = Dispatchers.IO,
        pollTimeoutSeconds = SyncthingEventsApi.DEFAULT_TIMEOUT_SECONDS,
        retryInitialDelayMs = DEFAULT_RETRY_INITIAL_DELAY_MS,
        retryMaxDelayMs = DEFAULT_RETRY_MAX_DELAY_MS,
        fastPollBackoffMs = DEFAULT_FAST_POLL_BACKOFF_MS,
        clockMs = { System.nanoTime() / 1_000_000L },
    )

    fun start() {
        if (!started.compareAndSet(false, true)) {
            return
        }
        appScope.launch {
            clientHolder.connectionState.collectLatest { state ->
                if (state !is SyncthingConnectionState.Online) {
                    return@collectLatest
                }
                val eventsApi = state.eventsApi
                if (eventsApi == null) {
                    Log.w(TAG, "Online state has no eventsApi; skipping event polling")
                    return@collectLatest
                }
                pollEventsForSession(state, eventsApi)
            }
        }
    }

    private suspend fun pollEventsForSession(
        session: SyncthingConnectionState.Online,
        eventsApi: SyncthingEventsApi,
    ) {
        var lastEventId = 0L
        var retryDelayMs = retryInitialDelayMs
        Log.d(TAG, "Starting event poll loop for new Online session")

        while (currentCoroutineContext().isActive && clientHolder.connectionState.value === session) {
            val pollStartedAtMs = clockMs()
            val batch =
                try {
                    withContext(ioDispatcher) {
                        eventsApi.getEvents(
                            since = lastEventId,
                            limit = null,
                            timeout = pollTimeoutSeconds,
                            events = SyncthingEventParser.SUBSCRIBED_EVENT_TYPES,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SocketTimeoutException) {
                    val elapsedMs = (clockMs() - pollStartedAtMs).coerceAtLeast(0L)
                    if (elapsedMs < MIN_NORMAL_LONG_POLL_MS) {
                        Log.d(TAG, "Event long-poll timed out quickly (${elapsedMs}ms); backing off")
                        delay(fastPollBackoffMs)
                    }
                    continue
                } catch (e: Exception) {
                    Log.w(TAG, "Event poll failed; retrying in ${retryDelayMs}ms", e)
                    delay(retryDelayMs)
                    retryDelayMs = (retryDelayMs * 2).coerceAtMost(retryMaxDelayMs)
                    continue
                }

            currentCoroutineContext().ensureActive()
            if (clientHolder.connectionState.value !== session) {
                return
            }

            retryDelayMs = retryInitialDelayMs
            if (batch.isEmpty()) {
                val elapsedMs = (clockMs() - pollStartedAtMs).coerceAtLeast(0L)
                if (elapsedMs < MIN_NORMAL_LONG_POLL_MS) {
                    delay(fastPollBackoffMs)
                }
                continue
            }

            for (dto in batch) {
                currentCoroutineContext().ensureActive()
                if (clientHolder.connectionState.value !== session) {
                    return
                }
                if (dto.id > lastEventId) {
                    lastEventId = dto.id
                }
                val event = parser.parse(dto) ?: continue
                if (event is SyncthingEvent.Ignored) {
                    continue
                }
                dispatchEvent(session, event)
            }
        }
    }

    private suspend fun dispatchEvent(
        session: SyncthingConnectionState.Online,
        event: SyncthingEvent,
    ) {
        for (handler in handlers) {
            currentCoroutineContext().ensureActive()
            if (clientHolder.connectionState.value !== session) {
                return
            }
            try {
                handler.handle(event)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(
                    TAG,
                    "Handler ${handler::class.simpleName} failed for event ${event::class.simpleName} (id=${event.id})",
                    e,
                )
            }
        }
    }

    companion object {
        private const val TAG = "SyncthingEventProcessor"
        internal const val DEFAULT_RETRY_INITIAL_DELAY_MS = 1_000L
        internal const val DEFAULT_RETRY_MAX_DELAY_MS = 30_000L
        internal const val DEFAULT_FAST_POLL_BACKOFF_MS = 1_000L
        internal const val MIN_NORMAL_LONG_POLL_MS = 1_000L
    }
}
