package com.nutomic.syncthingandroid.http.retrofit

import android.content.Context
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.data.local.ConfigXmlDataSource
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource
import dagger.Module
import dagger.Provides
import kotlinx.coroutines.CoroutineScope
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
    fun provideApi(
        json: Json,
        @ApplicationScope appScope: CoroutineScope,
    ): SyncthingClientHolder = SyncthingClientHolder(json, appScope)

    @Provides
    @Singleton
    fun provideLocalConfigDataSource(context: Context): LocalConfigDataSource =
        ConfigXmlDataSource(context)
}
