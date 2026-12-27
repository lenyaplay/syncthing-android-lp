package com.nutomic.syncthingandroid.http.retrofit.data.dto


import kotlinx.serialization.Serializable

@Serializable
data class FolderConfigDto(
    val id: String,
    val label: String = "",
    val filesystemType: String = "basic",
    val path: String = "",
    val type: String = "sendreceive",
    val devices: List<FolderDeviceDto> = emptyList(),
    val group: String = "",
    val rescanIntervalS: Int = 3600,
    val fsWatcherEnabled: Boolean = true,
    val fsWatcherDelayS: Double = 10.0,
    val fsWatcherTimeoutS: Double = 0.0,
    val ignorePerms: Boolean = true,
    val autoNormalize: Boolean = true,
    val minDiskFree: MinDiskFreeDto = MinDiskFreeDto(),
    val versioning: VersioningDto = VersioningDto(),
    val copiers: Int = 0,
    val pullerMaxPendingKiB: Int = 0,
    val hashers: Int = 0,
    val order: String = "random",
    val ignoreDelete: Boolean = false,
    val scanProgressIntervalS: Int = 0,
    val pullerPauseS: Int = 0,
    val pullerDelayS: Double = 1.0,
    val maxConflicts: Int = 10,
    val disableSparseFiles: Boolean = false,
    val paused: Boolean = false,
    val markerName: String = ".stfolder",
    val copyOwnershipFromParent: Boolean = false,
    val modTimeWindowS: Int = 0,
    val maxConcurrentWrites: Int = 16,
    val disableFsync: Boolean = false,
    val blockPullOrder: String = "standard",
    val copyRangeMethod: String = "standard",
    val caseSensitiveFS: Boolean = false,
    val junctionsAsDirs: Boolean = false,
    val syncOwnership: Boolean = false,
    val sendOwnership: Boolean = false,
    val syncXattrs: Boolean = false,
    val sendXattrs: Boolean = false,
    val blockIndexing: Boolean = true,
    val xattrFilter: XattrFilterDto = XattrFilterDto()
)

@Serializable
data class FolderDeviceDto(
    val deviceID: String,
    val introducedBy: String = "",
    val encryptionPassword: String = ""
)

@Serializable
data class MinDiskFreeDto(
    val value: Double = 1.0, // Double, since Syncthing allows fractional values (e.g., 1.5)
    val unit: String = "%"
)

@Serializable
data class VersioningDto(
    val type: String = "",
    val params: Map<String, String> = emptyMap(),
    val cleanupIntervalS: Int = 3600,
    val fsPath: String = "",
    val fsType: String = "basic"
)

@Serializable
data class XattrFilterDto(
    val entries: List<XattrFilterEntryDto> = emptyList(),
    val maxSingleEntrySize: Int = 1024,
    val maxTotalSize: Int = 4096
)

@Serializable
data class XattrFilterEntryDto(
    val match: String = "",
    val permit: Boolean = false
)
