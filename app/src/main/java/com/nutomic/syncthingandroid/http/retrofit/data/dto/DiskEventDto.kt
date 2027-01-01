package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable

/**
 * DTOs for Syncthing `GET /rest/events/disk`.
 */
@Serializable
data class DiskEventDto(
    val id: Long = 0L,
    val globalID: Long = 0L,
    val time: String = "",
    val type: String = "",
    val data: DiskEventDataDto? = null,
)

@Serializable
data class DiskEventDataDto(
    val action: String = "",
    val folder: String = "",
    val folderID: String = "",
    val label: String = "",
    val modifiedBy: String = "",
    val path: String = "",
    val type: String = "",
)
