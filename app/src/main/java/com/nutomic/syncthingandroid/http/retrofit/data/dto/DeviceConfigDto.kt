package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable

@Serializable
data class DeviceConfigDto(
    val deviceID: String,
    val name: String = "",
    val addresses: List<String> = listOf("dynamic"),
    val compression: String = "metadata",
    val certName: String = "",
    val introducer: Boolean = false,
    val skipIntroductionRemovals: Boolean = false,
    val introducedBy: String = "",
    val paused: Boolean = false,
    val allowedNetworks: List<String> = emptyList(),
    val autoAcceptFolders: Boolean = false,
    val maxSendKbps: Int = 0,
    val maxRecvKbps: Int = 0,
    val ignoredFolders: List<IgnoredFolderDto> = emptyList(),
    val maxRequestKiB: Int = 0,
    val untrusted: Boolean = false,
    val remoteGUIPort: Int = 0,
    val numConnections: Int = 0,
    val group: String = "",
) {
    val displayName: String
        get() = name.ifEmpty { deviceID.take(7) }
}

@Serializable
data class IgnoredFolderDto(
    val id: String = "",
    val label: String = "",
    val time: String = "",
)
