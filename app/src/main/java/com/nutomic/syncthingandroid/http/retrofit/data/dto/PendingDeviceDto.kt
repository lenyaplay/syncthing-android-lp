package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable

/**
 * DTO models for Syncthing `GET /rest/cluster/pending/devices`.
 *
 * Returns devices that attempted to connect but are not yet configured locally, keyed by `deviceId`.
 */
typealias PendingDevicesDto = Map<String, PendingDeviceDto>

@Serializable
data class PendingDeviceDto(
    val time: String = "",
    val name: String = "",
    val address: String = "",
)
