package com.nutomic.syncthingandroid.http.retrofit.data.remote

import com.nutomic.syncthingandroid.http.retrofit.data.dto.SystemVersionDto
import retrofit2.http.GET

interface SyncthingSystemApi {
    @GET("/rest/system/version")
    suspend fun getVersion(): SystemVersionDto
}