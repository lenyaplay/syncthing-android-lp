package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable

@Serializable
data class PatchDeviceConfigDto(
    val name: String? = null,
    val paused: Boolean? = null,
    val ignoredFolders: List<IgnoredFolderDto>? = null,
) {
    fun isEmpty(): Boolean = name == null && paused == null && ignoredFolders == null
}
