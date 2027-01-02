package com.nutomic.syncthingandroid.http.retrofit

import android.net.TrafficStats
import androidx.core.util.Consumer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.TrafficTags.addStatsTagInterceptor
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingClusterApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingConfigApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingDbApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingEventsApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingSystemApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.Closeable
import java.net.Proxy
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

object TrafficTags {
    const val SYNCTHING_REST_API = 0x1001

    fun OkHttpClient.Builder.addStatsTagInterceptor(tag: Int) = addInterceptor { chain ->
        TrafficStats.setThreadStatsTag(tag)
        try {
            chain.proceed(chain.request())
        } finally {
            TrafficStats.clearThreadStatsTag()
        }
    }
}

@Singleton
class SyncthingClientHolder @Inject constructor(
    private val json: Json,
    @ApplicationScope private val appScope: CoroutineScope,
) {
    constructor(json: Json) : this(
        json = json,
        appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    )

    @Volatile
    var client: OkHttpClient? = null
        private set

    private var eventsClient: OkHttpClient? = null
    private var restartHandler: Runnable? = null
    private val _connectionState =
        MutableStateFlow<SyncthingConnectionState>(SyncthingConnectionState.Offline.Disabled)
    val connectionState: StateFlow<SyncthingConnectionState> = _connectionState.asStateFlow()

    val onlineOrNull: SyncthingConnectionState.Online?
        get() = _connectionState.value as? SyncthingConnectionState.Online

    val isOnline: Boolean
        get() = onlineOrNull != null

    val isOffline: Boolean
        get() = _connectionState.value is SyncthingConnectionState.Offline

    val isError: Boolean
        get() = _connectionState.value is SyncthingConnectionState.Offline.Error

    val isStarting: Boolean
        get() = _connectionState.value is SyncthingConnectionState.Transitioning.Starting

    val isRestarting: Boolean
        get() = _connectionState.value is SyncthingConnectionState.Transitioning.Restarting

    val isMaintenance: Boolean
        get() = _connectionState.value is SyncthingConnectionState.Transitioning.Maintenance

    val isTransitioning: Boolean
        get() = _connectionState.value is SyncthingConnectionState.Transitioning

    fun observeConnectionState(
        owner: LifecycleOwner,
        onState: Consumer<SyncthingConnectionState>,
    ): Job =
        owner.lifecycleScope.launch(Dispatchers.Main) {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                connectionState.collect { state ->
                    onState.accept(state)
                }
            }
        }

    @JvmOverloads
    fun observeConnectionState(
        onState: Consumer<SyncthingConnectionState>,
        dispatcher: CoroutineDispatcher = Dispatchers.Main,
    ): Job =
        appScope.launch(dispatcher) {
            connectionState.collect { state ->
                onState.accept(state)
            }
        }

    val dbApi: SyncthingDbApi?
        get() = onlineOrNull?.dbApi

    val configApi: SyncthingConfigApi?
        get() = onlineOrNull?.configApi

    val systemApi: SyncthingSystemApi?
        get() = onlineOrNull?.systemApi

    val clusterApi: SyncthingClusterApi?
        get() = onlineOrNull?.clusterApi

    val eventsApi: SyncthingEventsApi?
        get() = onlineOrNull?.eventsApi

    /**
     * Disposable OkHttp/Retrofit handle used during startup to probe the local Syncthing instance
     * before publishing [SyncthingConnectionState.Online].
     */
    class ProbeHandle internal constructor(
        val client: OkHttpClient,
        val baseUrl: URL,
        val systemApi: SyncthingSystemApi,
        private val onClose: (OkHttpClient) -> Unit,
    ) : Closeable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                onClose(client)
            }
        }
    }

    /**
     * Creates a short-lived [ProbeHandle] with the same loopback normalization, `NO_PROXY`,
     * `X-API-Key`, and TLS pinning configuration as [reconfigure], without transitioning
     * [connectionState] to [SyncthingConnectionState.Online].
     */
    @JvmOverloads
    fun createProbeHandle(
        baseUrl: URL,
        apiKey: String,
        sslSocketFactory: SSLSocketFactory? = null,
        trustManager: X509TrustManager? = null,
    ): ProbeHandle {
        val normalizedBaseUrl = normalizeWildcardHost(baseUrl)
        val probeClient = buildClient(apiKey, sslSocketFactory, trustManager)
        val converterFactory = json.asConverterFactory("application/json".toMediaType())
        val retrofit =
            Retrofit.Builder()
                .baseUrl(normalizedBaseUrl)
                .client(probeClient)
                .addConverterFactory(converterFactory)
                .build()
        return ProbeHandle(
            client = probeClient,
            baseUrl = normalizedBaseUrl,
            systemApi = retrofit.create(SyncthingSystemApi::class.java),
            onClose = ::shutdownClient,
        )
    }

    @Synchronized
    fun setRestartHandler(handler: Runnable?) {
        restartHandler = handler
    }

    @Synchronized
    @JvmOverloads
    fun reconfigure(
        baseUrl: URL,
        apiKey: String,
        sslSocketFactory: SSLSocketFactory? = null,
        trustManager: X509TrustManager? = null,
    ) {
        val normalizedBaseUrl = normalizeWildcardHost(baseUrl)
        val oldClient = client
        val oldEventsClient = eventsClient
        val newClient = buildClient(apiKey, sslSocketFactory, trustManager)
        client = newClient

        val converterFactory = json.asConverterFactory("application/json".toMediaType())
        val retrofit =
            Retrofit.Builder()
                .baseUrl(normalizedBaseUrl)
                .client(newClient)
                .addConverterFactory(converterFactory)
                .build()

        // Share connectionPool, TLS, and interceptors with newClient, but use a dedicated
        // Dispatcher so the long-poll `/rest/events` request cannot consume a REST host slot.
        val newEventsClient =
            newClient
                .newBuilder()
                .dispatcher(Dispatcher())
                .readTimeout(EVENTS_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()
        eventsClient = newEventsClient
        val eventsRetrofit =
            Retrofit.Builder()
                .baseUrl(normalizedBaseUrl)
                .client(newEventsClient)
                .addConverterFactory(converterFactory)
                .build()

        _connectionState.value =
            SyncthingConnectionState.Online(
                configApi = retrofit.create(SyncthingConfigApi::class.java),
                dbApi = retrofit.create(SyncthingDbApi::class.java),
                systemApi = retrofit.create(SyncthingSystemApi::class.java),
                clusterApi = retrofit.create(SyncthingClusterApi::class.java),
                eventsApi = eventsRetrofit.create(SyncthingEventsApi::class.java),
            )
        oldClient?.let { shutdownClient(it) }
        oldEventsClient?.let { shutdownClient(it) }
    }

    @Synchronized fun markStarting() = transitionTo(SyncthingConnectionState.Transitioning.Starting)

    @Synchronized fun markStopping() = transitionTo(SyncthingConnectionState.Transitioning.Stopping)

    @Synchronized
    fun markRestarting() = transitionTo(SyncthingConnectionState.Transitioning.Restarting)

    @Synchronized
    fun markMaintenance() = transitionTo(SyncthingConnectionState.Transitioning.Maintenance)

    @Synchronized fun markOffline() = transitionTo(SyncthingConnectionState.Offline.Disabled)

    @Synchronized fun markError() = transitionTo(SyncthingConnectionState.Offline.Error)

    @Synchronized
    fun resetErrorIfStopped() {
        if (_connectionState.value is SyncthingConnectionState.Offline.Error) {
            transitionTo(SyncthingConnectionState.Offline.Disabled)
        }
    }

    @Synchronized
    fun requestRestartIfOnline(): Boolean {
        val handler = restartHandler ?: return false
        if (_connectionState.value !is SyncthingConnectionState.Online) return false
        transitionTo(SyncthingConnectionState.Transitioning.Restarting)
        handler.run()
        return true
    }

    private fun transitionTo(next: SyncthingConnectionState) {
        val oldClient = client
        val oldEventsClient = eventsClient
        client = null
        eventsClient = null
        _connectionState.value = next
        oldClient?.let { shutdownClient(it) }
        oldEventsClient?.let { shutdownClient(it) }
    }

    private fun buildClient(
        apiKey: String,
        sslSocketFactory: SSLSocketFactory?,
        trustManager: X509TrustManager?,
    ): OkHttpClient {
        val builder =
            OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor { chain ->
                    val request =
                        chain.request().newBuilder().addHeader("X-API-Key", apiKey).build()
                    chain.proceed(request)
                }
                .addStatsTagInterceptor(TrafficTags.SYNCTHING_REST_API)

        if (sslSocketFactory != null && trustManager != null) {
            builder.sslSocketFactory(sslSocketFactory, trustManager)
            builder.hostnameVerifier { _, _ -> true }
        }
        return builder.build()
    }

    /**
     * Evicts pooled connections on the client's own executor before shutting it down.
     *
     * Must NOT call `evictAll()` directly on the caller's thread: callers such as
     * `SyncthingService` invoke state transitions on the main thread, where closing TLS sockets
     * synchronously can block the UI or trigger `NetworkOnMainThreadException`. Must also enqueue
     * the task before calling `shutdown()` to avoid `RejectedExecutionException`.
     */
    private fun shutdownClient(oldClient: OkHttpClient) {
        oldClient.dispatcher.cancelAll()
        oldClient.dispatcher.executorService.execute {
            oldClient.connectionPool.evictAll()
        }
        oldClient.dispatcher.executorService.shutdown()
    }

    companion object {
        const val EVENTS_READ_TIMEOUT_SECONDS = 70L

        /**
         * Normalizes wildcard bind hosts so OkHttp receives a valid loopback URL:
         * - `""` (from Go `:port`) and `"0.0.0.0"` -> `"127.0.0.1"`
         * - `"::"` and `"[::]"` -> `"[::1]"`
         * Explicit hosts (including `[::1]`) are preserved.
         */
        @JvmStatic
        fun normalizeWildcardHost(url: URL): URL {
            val normalizedHost =
                when (url.host) {
                    "",
                    "0.0.0.0" -> "127.0.0.1"
                    "::",
                    "[::]" -> "[::1]"
                    else -> return url
                }
            val portSuffix = if (url.port != -1) ":${url.port}" else ""
            val file = url.file.orEmpty()
            return URL("${url.protocol}://$normalizedHost$portSuffix$file")
        }
    }
}
