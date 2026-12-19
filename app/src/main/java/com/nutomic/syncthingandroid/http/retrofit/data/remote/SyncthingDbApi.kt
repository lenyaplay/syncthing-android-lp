package com.nutomic.syncthingandroid.http.retrofit.data.remote

import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderStatusDto
import retrofit2.http.GET
import retrofit2.http.Query

interface SyncthingDbApi {
    @GET("rest/db/status")
    suspend fun getFolderStatus(@Query("folder") folderId: String): FolderStatusDto
}