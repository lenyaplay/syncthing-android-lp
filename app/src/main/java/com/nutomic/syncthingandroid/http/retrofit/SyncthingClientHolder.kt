package com.nutomic.syncthingandroid.http.retrofit

import android.net.TrafficStats
import com.nutomic.syncthingandroid.http.retrofit.TrafficTags.addStatsTagInterceptor
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingClusterApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingConfigApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingDbApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingEventsApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingSystemApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.net.Proxy
import java.net.URL
import java.util.concurrent.TimeUnit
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
class SyncthingClientHolder @Inject constructor(private val json: Json) {

    @Volatile
    var client: OkHttpClient? = null
        private set

    private var restartHandler: Runnable? = null
    private val _connectionState =
        MutableStateFlow<SyncthingConnectionState>(SyncthingConnectionState.Offline)
    val connectionState: StateFlow<SyncthingConnectionState> = _connectionState.asStateFlow()

    val onlineOrNull: SyncthingConnectionState.Online?
        get() = _connectionState.value as? SyncthingConnectionState.Online

    val dbApi: SyncthingDbApi?
        get() = onlineOrNull?.dbApi

    val configApi: SyncthingConfigApi?
        get() = onlineOrNull?.configApi

    val clusterApi: SyncthingClusterApi?
        get() = onlineOrNull?.clusterApi

    val eventsApi: SyncthingEventsApi?
        get() = onlineOrNull?.eventsApi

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
        val newClient = buildClient(apiKey, sslSocketFactory, trustManager)
        client = newClient

        val converterFactory = json.asConverterFactory("application/json".toMediaType())
        val retrofit =
            Retrofit.Builder()
                .baseUrl(normalizedBaseUrl)
                .client(newClient)
                .addConverterFactory(converterFactory)
                .build()

        // Share dispatcher, connectionPool, TLS, and interceptors with newClient so
        // shutdownClient(oldClient) tears down both cleanly.
        val eventsClient =
            newClient
                .newBuilder()
                .readTimeout(EVENTS_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()
        val eventsRetrofit =
            Retrofit.Builder()
                .baseUrl(normalizedBaseUrl)
                .client(eventsClient)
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
    }

    @Synchronized fun markStarting() = transitionTo(SyncthingConnectionState.Transitioning.Starting)

    @Synchronized fun markStopping() = transitionTo(SyncthingConnectionState.Transitioning.Stopping)

    @Synchronized
    fun markRestarting() = transitionTo(SyncthingConnectionState.Transitioning.Restarting)

    @Synchronized fun markOffline() = transitionTo(SyncthingConnectionState.Offline)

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
        client = null
        _connectionState.value = next
        oldClient?.let { shutdownClient(it) }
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
