package com.nutomic.syncthingandroid.http.retrofit

import android.net.TrafficStats
import com.nutomic.syncthingandroid.http.retrofit.TrafficTags.addStatsTagInterceptor
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingClusterApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingConfigApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingDbApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingSystemApi
import java.net.Proxy
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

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

    @Volatile private var _clusterApi: SyncthingClusterApi? = null

    private val _dbApiFlow = MutableStateFlow<SyncthingDbApi?>(null)
    val dbApiFlow: StateFlow<SyncthingDbApi?> = _dbApiFlow.asStateFlow()
    private val _systemApiFlow = MutableStateFlow<SyncthingSystemApi?>(null)
    val systemApiFlow: StateFlow<SyncthingSystemApi?> = _systemApiFlow.asStateFlow()
    private val _configApiFlow = MutableStateFlow<SyncthingConfigApi?>(null)
    val configApiFlow: StateFlow<SyncthingConfigApi?> = _configApiFlow.asStateFlow()

    val dbApi: SyncthingDbApi
        get() = _dbApiFlow.value ?: error("SyncthingClientHolder is not configured yet")

    val configApi: SyncthingConfigApi
        get() = _configApiFlow.value ?: error("SyncthingClientHolder is not configured yet")

    val clusterApi: SyncthingClusterApi
        get() = _clusterApi ?: error("SyncthingClientHolder is not configured yet")

    @Synchronized
    fun reconfigure(
        baseUrl: URL,
        apiKey: String,
        sslSocketFactory: SSLSocketFactory? = null,
        trustManager: X509TrustManager? = null,
    ) {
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

        val newClient = builder.build()
        val retrofit =
            Retrofit.Builder()
                .baseUrl(baseUrl)
                .client(newClient)
                .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
                .build()

        _clusterApi = retrofit.create(SyncthingClusterApi::class.java)
        _systemApiFlow.value = retrofit.create(SyncthingSystemApi::class.java)
        _dbApiFlow.value = retrofit.create(SyncthingDbApi::class.java)
        _configApiFlow.value = retrofit.create(SyncthingConfigApi::class.java)

        val oldClient = client
        client = newClient
        oldClient?.let(::shutdownClient)
    }

    @Synchronized
    fun clear() {
        val oldClient = client
        client = null
        _clusterApi = null
        _systemApiFlow.value = null
        _dbApiFlow.value = null
        _configApiFlow.value = null
        oldClient?.let(::shutdownClient)
    }

    private fun shutdownClient(oldClient: OkHttpClient) {
        oldClient.dispatcher.executorService.execute {
            oldClient.connectionPool.evictAll()
        }
        oldClient.dispatcher.executorService.shutdown()
    }
}
