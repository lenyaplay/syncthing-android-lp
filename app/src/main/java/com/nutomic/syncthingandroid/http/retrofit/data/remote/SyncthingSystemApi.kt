package com.nutomic.syncthingandroid.http.retrofit.data.remote

import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceStatDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DiscoveredDeviceDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.SystemConnectionsDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.SystemLogLevelsDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.SystemStatusDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.SystemVersionDto
import kotlinx.serialization.json.JsonElement
import okhttp3.ResponseBody
import retrofit2.http.GET
import retrofit2.http.Streaming

interface SyncthingSystemApi {
    @GET("rest/system/version") suspend fun getVersion(): SystemVersionDto

    @GET("rest/system/status") suspend fun getStatus(): SystemStatusDto

    @GET("rest/system/discovery")
    suspend fun getDiscoveredDevices(): Map<String, DiscoveredDeviceDto>

    @GET("rest/system/connections") suspend fun getConnections(): SystemConnectionsDto

    @GET("rest/system/loglevels") suspend fun getLogLevels(): SystemLogLevelsDto

    @GET("rest/stats/device") suspend fun getDeviceStats(): Map<String, DeviceStatDto>

    @Streaming @GET("rest/debug/support") suspend fun getSupportBundle(): ResponseBody

    @GET("rest/svc/report") suspend fun getUsageReport(): JsonElement
}
