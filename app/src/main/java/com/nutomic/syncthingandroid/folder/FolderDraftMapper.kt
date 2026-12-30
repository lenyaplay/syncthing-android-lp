package com.nutomic.syncthingandroid.folder

import com.nutomic.syncthingandroid.http.retrofit.data.dto.CreateFolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderDeviceDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.MinDiskFreeDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.VersioningDto

fun FolderDraft.applyTo(base: FolderConfigDto): FolderConfigDto {
    val existingById = base.devices.associateBy { it.deviceID }
    val updatedDevices = sharedDeviceIds.map { deviceId ->
        val existing = existingById[deviceId]
        FolderDeviceDto(
            deviceID = deviceId,
            introducedBy = existing?.introducedBy.orEmpty(),
            encryptionPassword = devicePasswords[deviceId].orEmpty(),
        )
    }
    return base.copy(
        id = base.id,
        label = label.trim(),
        type = folderType.apiValue,
        path = path,
        fsWatcherEnabled = fsWatcherEnabled,
        versioning = versioning.toDto(),
        order = pullOrder.apiValue,
        ignoreDelete = ignoreDelete,
        paused = paused,
        devices = updatedDevices,
    )
}

fun FolderDraft.toCreateFolderConfigDto(): CreateFolderConfigDto =
    CreateFolderConfigDto(
        id = id,
        path = path,
        label = label.trim(),
        type = folderType.apiValue,
        devices =
            sharedDeviceIds.map { deviceId ->
                FolderDeviceDto(
                    deviceID = deviceId,
                    introducedBy = "",
                    encryptionPassword = devicePasswords[deviceId].orEmpty(),
                )
            },
        paused = paused,
        // TODO() - перевести на англ разобраться
        // На Android обязательно true (chmod на FUSE/exFAT падает), hashers = 1 как в ConfigXml
        ignorePerms = true,
        ignoreDelete = ignoreDelete,
        fsWatcherEnabled = fsWatcherEnabled,
        order = pullOrder.apiValue,
        hashers = 1,
        minDiskFree = MinDiskFreeDto(),
        versioning = versioning.toDto(),
    )

fun VersioningDto.toDraft(): VersioningDraft =
    VersioningDraft(
        type = type,
        params = if (type.isEmpty()) emptyMap() else params,
        cleanupIntervalS = cleanupIntervalS,
        fsPath = fsPath,
        fsType = fsType.ifEmpty { "basic" },
    )

fun VersioningDraft.toDto(): VersioningDto =
    VersioningDto(
        type = type,
        params = if (type.isEmpty()) emptyMap() else params,
        cleanupIntervalS = cleanupIntervalS,
        fsPath = fsPath,
        fsType = fsType.ifEmpty { "basic" },
    )

fun FolderDraft.Companion.fromDto(
    dto: FolderConfigDto,
    runScriptEnabled: Boolean,
    customSyncConditionsEnabled: Boolean,
): FolderDraft {
    val sharedDeviceIds = LinkedHashSet<String>()
    val devicePasswords = LinkedHashMap<String, String>()
    dto.devices.forEach { device ->
        if (device.deviceID.isNotEmpty()) {
            sharedDeviceIds += device.deviceID
            devicePasswords[device.deviceID] = device.encryptionPassword
        }
    }
    return FolderDraft(
        id = dto.id,
        label = dto.label,
        path = dto.path,
        folderType = FolderTypeUi.fromApiValueOrDefault(dto.type),
        sharedDeviceIds = sharedDeviceIds,
        devicePasswords = devicePasswords,
        fsWatcherEnabled = dto.fsWatcherEnabled,
        versioning = dto.versioning.toDraft(),
        pullOrder = PullOrderUi.fromApiValueOrDefault(dto.order),
        ignoreDelete = dto.ignoreDelete,
        paused = dto.paused,
        runScriptEnabled = runScriptEnabled,
        customSyncConditionsEnabled = customSyncConditionsEnabled,
    )
}
