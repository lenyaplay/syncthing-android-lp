package com.nutomic.syncthingandroid.http.retrofit.data.remote

import com.nutomic.syncthingandroid.http.retrofit.data.dto.CreateFolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import kotlinx.serialization.json.JsonObject
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path

interface SyncthingConfigApi {
    @GET("rest/config/folders") suspend fun getFolders(): List<FolderConfigDto>

    @GET("rest/config/folders/{id}")
    suspend fun getFolder(@Path("id") folderId: String): FolderConfigDto

    @POST("rest/config/folders")
    suspend fun addFolder(@Body folder: CreateFolderConfigDto): Response<Unit>

    /** Apply partial updates to the folder configuration. */
    @PATCH("rest/config/folders/{id}")
    suspend fun patchFolder(
        @Path("id") folderId: String,
        @Body changes: JsonObject,
    )

    /**
     * Change the entire folder configuration in a single call; there is also an alternative method
     * that allows for partial updates.
     */
    @PUT("rest/config/folders/{id}")
    suspend fun replaceFolder(
        @Path("id") folderId: String,
        @Body folder: FolderConfigDto,
    )

    @DELETE("rest/config/folders/{id}") suspend fun deleteFolder(@Path("id") folderId: String)

    @GET("rest/config/devices") suspend fun getDevices(): List<DeviceConfigDto>

    @GET("rest/config/devices/{id}")
    suspend fun getDevice(@Path("id") deviceId: String): DeviceConfigDto
}
