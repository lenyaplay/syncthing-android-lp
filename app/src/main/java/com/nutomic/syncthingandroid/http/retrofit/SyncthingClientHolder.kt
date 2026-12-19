package com.nutomic.syncthingandroid.http.retrofit

import android.net.TrafficStats
import com.nutomic.syncthingandroid.http.retrofit.TrafficTags.addStatsTagInterceptor
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingConfigApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingDbApi
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

object TrafficTags {
    const val SYNCTHING_REST_API = 0x1001

    fun OkHttpClient.Builder.addStatsTagInterceptor(tag: Int) =
        addInterceptor { chain ->
            try {
                TrafficStats.setThreadStatsTag(tag)
                chain.proceed(chain.request())
            } finally {
                TrafficStats.clearThreadStatsTag()
            }
        }
}

@Singleton
class SyncthingClientHolder @Inject constructor(private val json: Json) {

    @Volatile
    var client: OkHttpClient = OkHttpClient.Builder().build()
        private set

    @Volatile
    private var _dbApi: SyncthingDbApi? = null

    @Volatile
    private var _configApi: SyncthingConfigApi? = null

    val dbApi: SyncthingDbApi
        get() = _dbApi ?: error("SyncthingClientHolder is not configured yet")

    val configApi: SyncthingConfigApi
        get() = _configApi ?: error("SyncthingClientHolder is not configured yet")

    @Synchronized
    fun reconfigure(
        baseUrl: URL,
        apiKey: String,
        sslSocketFactory: SSLSocketFactory? = null,
        trustManager: X509TrustManager? = null
    ) {
        val oldClient = client

        val builder = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request().newBuilder()
                    .addHeader("X-API-Key", apiKey)
                    .build()
                chain.proceed(request)
            }.addStatsTagInterceptor(TrafficTags.SYNCTHING_REST_API)

        if (sslSocketFactory != null && trustManager != null) {
            builder.sslSocketFactory(sslSocketFactory, trustManager)
            builder.hostnameVerifier { _, _ -> true }
        }
        client = builder.build()

        val retrofit = Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(client)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
        _dbApi = retrofit.create(SyncthingDbApi::class.java)
        _configApi = retrofit.create(SyncthingConfigApi::class.java)
        shutdownClient(oldClient)
    }

    private fun shutdownClient(oldClient: OkHttpClient) {
        oldClient.dispatcher.executorService.shutdown()
        oldClient.connectionPool.evictAll()
    }
}
