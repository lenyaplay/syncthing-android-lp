package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable

/**
 * Partial update payload for `PATCH /rest/config/folders/{id}`.
 *
 * Every field (including nested [PatchVersioningDto]) MUST stay nullable with default `null`
 * because `NetworkModule.provideJson()` enables `encodeDefaults = true` with
 * `explicitNulls = false`.
 *
 * Note: [devices] replaces the full slice on the server, so callers must pass complete
 * [FolderDeviceDto] entries when setting it.
 */
@Serializable
data class PatchFolderConfigDto(
    val label: String? = null,
    val type: String? = null,
    val paused: Boolean? = null,
    val fsWatcherEnabled: Boolean? = null,
    val ignoreDelete: Boolean? = null,
    val order: String? = null,
    val versioning: PatchVersioningDto? = null,
    val devices: List<FolderDeviceDto>? = null,
) {
    fun isEmpty(): Boolean =
        label == null &&
            type == null &&
            paused == null &&
            fsWatcherEnabled == null &&
            ignoreDelete == null &&
            order == null &&
            versioning == null &&
            devices == null
}

/**
 * Partial update payload for `versioning` inside [PatchFolderConfigDto].
 *
 * Separate from [VersioningDto] so unset fields are omitted instead of emitting default values.
 */
@Serializable
data class PatchVersioningDto(
    val type: String? = null,
    val params: Map<String, String>? = null,
    val cleanupIntervalS: Int? = null,
    val fsPath: String? = null,
    val fsType: String? = null,
) {
    fun isEmpty(): Boolean =
        type == null &&
            params == null &&
            cleanupIntervalS == null &&
            fsPath == null &&
            fsType == null
}
