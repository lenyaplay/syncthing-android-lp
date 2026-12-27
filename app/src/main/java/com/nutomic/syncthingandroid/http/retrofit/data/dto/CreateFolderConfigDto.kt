package com.nutomic.syncthingandroid.http.retrofit.data.dto



import kotlinx.serialization.Serializable

@Serializable
data class CreateFolderConfigDto(
    val id: String,
    val path: String,
    val label: String? = null,
    val type: String? = null,
    val devices: List<FolderDeviceDto>? = null,
    val paused: Boolean? = null,
    val ignorePerms: Boolean? = null,
    val ignoreDelete: Boolean? = null,
    val rescanIntervalS: Int? = null,
    val fsWatcherEnabled: Boolean? = null,
    val fsWatcherDelayS: Double? = null,
    val order: String? = null,
    val hashers: Int? = null,
    val minDiskFree: MinDiskFreeDto? = null,
    val versioning: VersioningDto? = null,
    val group: String? = null,
)
