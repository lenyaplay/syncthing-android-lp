package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable

/**
 * DTO for Syncthing `GET /rest/system/version`.
 *
 * Example response:
 * ```json
 * {
 *   "arch": "amd64",
 *   "codename": "Hafnium Hornet",
 *   "container": false,
 *   "date": "2026-12-08T12:51:34+03:00",
 *   "extra": "",
 *   "isBeta": false,
 *   "isCandidate": false,
 *   "isRelease": true,
 *   "longVersion": "syncthing v2.2.0 \"Hafnium Hornet\" (go1.27.4 windows-amd64) builder@github.syncthing.net 2026-12-08 09:51:34 UTC",
 *   "os": "windows",
 *   "stamp": "1796723494",
 *   "tags": [],
 *   "user": "builder",
 *   "version": "v2.2.0"
 * }
 * ```
 *
 * @see <a href="https://docs.syncthing.net/rest/system-version-get.html">Syncthing REST API</a>
 */
@Serializable
data class SystemVersionDto(
    val arch: String = "",
    val codename: String = "",
    val container: Boolean = false,
    val date: String = "",
    val extra: String = "",
    val isBeta: Boolean = false,
    val isCandidate: Boolean = false,
    val isRelease: Boolean = false,
    val longVersion: String = "",
    val os: String = "",
    val stamp: String = "",
    val tags: List<String> = emptyList(),
    val user: String = "",
    val version: String = "",
)