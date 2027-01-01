package com.nutomic.syncthingandroid.http.retrofit.data.remote

import com.nutomic.syncthingandroid.http.retrofit.data.dto.DiskEventDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.SyncthingEventDto
import retrofit2.http.GET
import retrofit2.http.Query

interface SyncthingEventsApi {
    @GET("rest/events")
    suspend fun getEvents(
        @Query("since") since: Long,
        @Query("limit") limit: Int? = null,
        @Query("timeout") timeout: Int = DEFAULT_TIMEOUT_SECONDS,
        @Query("events") events: String? = null,
    ): List<SyncthingEventDto>

    @GET("rest/events/disk")
    suspend fun getDiskEvents(
        @Query("limit") limit: Int,
        @Query("timeout") timeout: Int = DEFAULT_DISK_EVENTS_TIMEOUT_SECONDS,
    ): List<DiskEventDto>

    companion object {
        const val DEFAULT_TIMEOUT_SECONDS = 60
        const val DEFAULT_DISK_EVENTS_TIMEOUT_SECONDS = 1
    }
}
