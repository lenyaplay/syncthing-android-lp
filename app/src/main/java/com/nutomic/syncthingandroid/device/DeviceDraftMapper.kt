package com.nutomic.syncthingandroid.device

import com.nutomic.syncthingandroid.http.retrofit.data.dto.CreateDeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderDeviceDto

private val ADDRESS_DELIMITERS = charArrayOf(',', ';', ' ', '\t', '\n', '\r')

/**
 * Parses user-entered addresses separated by commas, semicolons, or whitespace.
 * Falls back to `["dynamic"]` when input is blank.
 */
fun parseDeviceAddresses(rawInput: String): List<String> =
    rawInput
        .split(*ADDRESS_DELIMITERS)
        .filter { it.isNotBlank() }
        .ifEmpty { listOf(DeviceDraft.DEFAULT_ADDRESS) }

fun formatDeviceAddresses(addresses: List<String>): String =
    addresses
        .filter { it.isNotBlank() }
        .ifEmpty { listOf(DeviceDraft.DEFAULT_ADDRESS) }
        .joinToString(", ")

fun DeviceDraft.Companion.fromDto(
    dto: DeviceConfigDto,
    folders: List<FolderConfigDto>,
    customSyncConditionsEnabled: Boolean,
): DeviceDraft {
    val sharedFolderIds = LinkedHashSet<String>()
    val folderPasswords = LinkedHashMap<String, String>()
    folders.forEach { folder ->
        val sharedDevice = folder.devices.firstOrNull { it.deviceID == dto.deviceID }
        if (sharedDevice != null) {
            sharedFolderIds += folder.id
            folderPasswords[folder.id] = sharedDevice.encryptionPassword
        }
    }
    return DeviceDraft(
        deviceId = dto.deviceID,
        name = dto.name,
        addressesText = formatDeviceAddresses(dto.addresses),
        compression = CompressionUi.fromApiValueOrDefault(dto.compression),
        introducer = dto.introducer,
        autoAcceptFolders = dto.autoAcceptFolders,
        paused = dto.paused,
        untrusted = dto.untrusted,
        customSyncConditionsEnabled = customSyncConditionsEnabled,
        sharedFolderIds = sharedFolderIds,
        folderEncryptionPasswords = folderPasswords,
    )
}

fun DeviceDraft.applyTo(base: DeviceConfigDto): DeviceConfigDto =
    base.copy(
        name = name,
        addresses = parseDeviceAddresses(addressesText),
        compression = compression.apiValue,
        introducer = introducer,
        autoAcceptFolders = autoAcceptFolders,
        paused = paused,
        untrusted = untrusted,
    )

fun DeviceDraft.toCreateDeviceConfigDto(canonicalDeviceId: String = deviceId.trim()): CreateDeviceConfigDto =
    CreateDeviceConfigDto(
        deviceID = canonicalDeviceId,
        name = name,
        addresses = parseDeviceAddresses(addressesText),
        compression = compression.apiValue,
        introducer = introducer,
        autoAcceptFolders = autoAcceptFolders,
        paused = paused,
        untrusted = untrusted,
    )

fun DeviceDraft.toFallbackDeviceConfigDto(canonicalDeviceId: String = deviceId.trim()): DeviceConfigDto =
    DeviceConfigDto(
        deviceID = canonicalDeviceId,
        name = name,
        addresses = parseDeviceAddresses(addressesText),
        compression = compression.apiValue,
        introducer = introducer,
        autoAcceptFolders = autoAcceptFolders,
        paused = paused,
        untrusted = untrusted,
    )

/**
 * Returns an updated [FolderConfigDto] if sharing state or encryption password for [deviceId]
 * differs from the current folder config, or `null` if no change is needed.
 */
fun FolderConfigDto.applyDeviceSharingOrNull(
    deviceId: String,
    isShared: Boolean,
    encryptionPassword: String,
): FolderConfigDto? {
    val existing = devices.firstOrNull { it.deviceID == deviceId }
    if (!isShared) {
        if (existing == null) return null
        return copy(devices = devices.filterNot { it.deviceID == deviceId })
    }
    if (existing != null && existing.encryptionPassword == encryptionPassword) {
        return null
    }
    val updatedDevice =
        FolderDeviceDto(
            deviceID = deviceId,
            introducedBy = existing?.introducedBy.orEmpty(),
            encryptionPassword = encryptionPassword,
        )
    val updatedDevices =
        if (existing != null) {
            devices.map { if (it.deviceID == deviceId) updatedDevice else it }
        } else {
            devices + updatedDevice
        }
    return copy(devices = updatedDevices)
}
