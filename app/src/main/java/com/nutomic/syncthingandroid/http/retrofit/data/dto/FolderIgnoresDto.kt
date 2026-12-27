package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable

@Serializable
data class FolderIgnoresDto(
    val ignore: List<String>? = null,
    val expanded: List<String>? = null,
    val error: String? = null,
)

@Serializable
data class SetFolderIgnoresDto(
    val ignore: List<String>,
)
