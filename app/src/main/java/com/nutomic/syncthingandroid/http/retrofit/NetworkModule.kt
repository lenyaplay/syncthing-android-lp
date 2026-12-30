package com.nutomic.syncthingandroid.http.retrofit

import android.content.Context
import com.android.volley.RequestQueue
import com.nutomic.syncthingandroid.http.ApiRequest
import com.nutomic.syncthingandroid.http.retrofit.data.local.ConfigXmlDataSource
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource
import dagger.Module
import dagger.Provides
import kotlinx.serialization.json.Json
import javax.inject.Singleton

@Module
class NetworkModule {
    @Provides
    @Singleton
    fun provideJson(): Json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        encodeDefaults = true
        explicitNulls = false
    }

    @Provides
    @Singleton
    fun provideApi(json: Json): SyncthingClientHolder = SyncthingClientHolder(json)

    @Provides
    @Singleton
    fun provideVolleyQueue(context: Context): RequestQueue = ApiRequest.createVolleyQueue(context)

    @Provides
    @Singleton
    fun provideLocalConfigDataSource(context: Context): LocalConfigDataSource =
        ConfigXmlDataSource(context)
}
