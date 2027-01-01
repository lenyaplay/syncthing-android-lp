package com.nutomic.syncthingandroid.http.retrofit.data.remote

import com.nutomic.syncthingandroid.http.retrofit.data.dto.CreateDeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.CreateFolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.GuiConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.OptionsConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchDeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchFolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchGuiConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchOptionsConfigDto
import kotlinx.serialization.json.JsonObject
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
    suspend fun getFolder(
        @Path("id") folderId: String,
    ): FolderConfigDto

    @POST("rest/config/folders")
    suspend fun addFolder(
        @Body folder: CreateFolderConfigDto,
    )

    /** Upserts a full folder config via body so IDs unsafe in URL path segments work cleanly. */
    @POST("rest/config/folders")
    suspend fun upsertFolder(
        @Body folder: FolderConfigDto,
    )

    /** Fetches the raw full config JSON (used to delete folders whose IDs are unsafe in URL paths). */
    @GET("rest/config")
    suspend fun getConfig(): JsonObject

    /** Replaces the full config JSON so omitted folders are actually removed (PUT /folders only upserts). */
    @PUT("rest/config")
    suspend fun replaceConfig(
        @Body config: JsonObject,
    )

    /** Apply partial updates to the folder configuration. */
    @PATCH("rest/config/folders/{id}")
    suspend fun patchFolder(
        @Path("id") folderId: String,
        @Body changes: PatchFolderConfigDto,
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

    @DELETE("rest/config/folders/{id}")
    suspend fun deleteFolder(
        @Path("id") folderId: String,
    )

    @GET("rest/config/devices") suspend fun getDevices(): List<DeviceConfigDto>

    @GET("rest/config/devices/{id}")
    suspend fun getDevice(
        @Path("id") deviceId: String,
    ): DeviceConfigDto

    @GET("rest/config/options") suspend fun getOptions(): OptionsConfigDto

    @PATCH("rest/config/options")
    suspend fun patchOptions(
        @Body changes: PatchOptionsConfigDto,
    )

    @GET("rest/config/gui") suspend fun getGui(): GuiConfigDto

    @PATCH("rest/config/gui")
    suspend fun patchGui(
        @Body changes: PatchGuiConfigDto,
    )

    @PATCH("rest/config/devices/{id}")
    suspend fun patchDevice(
        @Path("id") deviceId: String,
        @Body changes: PatchDeviceConfigDto,
    )

    @POST("rest/config/devices")
    suspend fun addDevice(@Body device: CreateDeviceConfigDto)

    @PUT("rest/config/devices/{id}")
    suspend fun replaceDevice(
        @Path("id") deviceId: String,
        @Body device: DeviceConfigDto,
    )

    @DELETE("rest/config/devices/{id}")
    suspend fun deleteDevice(@Path("id") deviceId: String)
}
