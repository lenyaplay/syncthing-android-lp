package com.nutomic.syncthingandroid.http.retrofit

import dagger.Module
import dagger.Provides
import javax.inject.Singleton
import kotlinx.serialization.json.Json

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
}
