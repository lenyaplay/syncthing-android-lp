package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable

/**
 * DTO models for Syncthing `GET /rest/cluster/pending/folders`.
 *
 * Returns folders offered by remote devices that are not yet configured locally.
 * - Top-level key: `folderId`
 * - `offeredBy` key: `deviceId` (multiple devices may offer the same folder)
 *
 * Example:
 * ```json
 * {
 *   "0jcxb-r4lj6": {
 *     "offeredBy": {
 *       "DEVICE-ID": {
 *         "time": "2026-12-21T11:37:57Z",
 *         "label": "MyPics",
 *         "receiveEncrypted": false,
 *         "remoteEncrypted": false
 *       }
 *     }
 *   }
 * }
 * ```
 *
 * @see <a href="https://docs.syncthing.net/rest/cluster-pending-folders-get.html">Syncthing REST API</a>
 */
typealias PendingFoldersDto = Map<String, PendingFolderDto>

@Serializable
data class PendingFolderDto(
    val offeredBy: Map<String, PendingFolderOfferDto> = emptyMap(),
)

@Serializable
data class PendingFolderOfferDto(
    val time: String = "",
    val label: String = "",
    val receiveEncrypted: Boolean = false,
    val remoteEncrypted: Boolean = false,
)