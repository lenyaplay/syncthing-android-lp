package com.nutomic.syncthingandroid.http.retrofit.data.remote

import com.nutomic.syncthingandroid.http.retrofit.data.dto.DiscoveredDeviceDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.SystemConnectionsDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.SystemStatusDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.SystemVersionDto
import kotlinx.serialization.json.JsonElement
import retrofit2.http.GET

interface SyncthingSystemApi {
    @GET("rest/system/version") suspend fun getVersion(): SystemVersionDto

    @GET("rest/system/status") suspend fun getStatus(): SystemStatusDto

    @GET("rest/system/discovery")
    suspend fun getDiscoveredDevices(): Map<String, DiscoveredDeviceDto>

    @GET("rest/system/connections") suspend fun getConnections(): SystemConnectionsDto

    @GET("rest/svc/report") suspend fun getUsageReport(): JsonElement
}
