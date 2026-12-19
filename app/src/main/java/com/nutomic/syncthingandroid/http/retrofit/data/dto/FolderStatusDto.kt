package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable

@Serializable
data class FolderStatusDto(
    val errors: Int = 0,

    val globalFiles: Int = 0,
    val globalDirectories: Int = 0,
    val globalSymlinks: Int = 0,
    val globalDeleted: Int = 0,
    val globalBytes: Long = 0L,
    val globalTotalItems: Int = 0,

    val localFiles: Int = 0,
    val localDirectories: Int = 0,
    val localSymlinks: Int = 0,
    val localDeleted: Int = 0,
    val localTotalItems: Int = 0,
    val localBytes: Long = 0L,

    val needFiles: Int = 0,
    val needDirectories: Int = 0,
    val needSymlinks: Int = 0,
    val needDeletes: Int = 0,
    val needBytes: Long = 0L,
    val needTotalItems: Int = 0,

    val receiveOnlyChangedFiles: Int = 0,
    val receiveOnlyChangedDirectories: Int = 0,
    val receiveOnlyChangedSymlinks: Int = 0,
    val receiveOnlyChangedDeletes: Int = 0,
    val receiveOnlyChangedBytes: Long = 0L,
    val receiveOnlyTotalItems: Int = 0,

    val inSyncFiles: Int = 0,
    val inSyncBytes: Long = 0L,

    val state: String = "",
    val stateChanged: String = "", // RFC 3339 - 2019-11-12T20:59:04.9882373Z
    val error: String = "",

    val sequence: Long = 0L,
    val remoteSequence: Map<String, Long> = emptyMap(),

    val ignorePatterns: Boolean = false,
    val watchError: String = ""
)