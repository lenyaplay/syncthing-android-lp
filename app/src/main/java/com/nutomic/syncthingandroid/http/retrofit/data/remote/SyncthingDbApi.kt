package com.nutomic.syncthingandroid.http.retrofit.data.remote

import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderIgnoresDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderStatusDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.SetFolderIgnoresDto
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Query

interface SyncthingDbApi {
    @GET("rest/db/status")
    suspend fun getFolderStatus(@Query("folder") folderId: String): FolderStatusDto

    @GET("rest/db/ignores")
    suspend fun getFolderIgnores(@Query("folder") folderId: String): FolderIgnoresDto

    @POST("rest/db/ignores")
    suspend fun postFolderIgnores(
        @Query("folder") folderId: String,
        @Body body: SetFolderIgnoresDto,
    ): FolderIgnoresDto
}
