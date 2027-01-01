package com.nutomic.syncthingandroid.http.retrofit.data.remote

import com.nutomic.syncthingandroid.http.retrofit.data.dto.PendingDevicesDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PendingFoldersDto
import retrofit2.http.GET
import retrofit2.http.Query

interface SyncthingClusterApi {
    @GET("rest/cluster/pending/devices")
    suspend fun getPendingDevices(): PendingDevicesDto

    @GET("rest/cluster/pending/folders")
    suspend fun getPendingFolders(
        @Query("device") deviceId: String? = null,
    ): PendingFoldersDto
}