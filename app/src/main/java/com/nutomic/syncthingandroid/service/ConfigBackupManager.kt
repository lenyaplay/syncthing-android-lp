package com.nutomic.syncthingandroid.service

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.util.Log
import com.nutomic.syncthingandroid.http.retrofit.VersioningCleanupManager
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource
import com.nutomic.syncthingandroid.util.FileUtils
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.model.FileHeader
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionLevel
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.SAXException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InvalidClassException
import java.io.ObjectInputStream
import java.io.ObjectStreamClass
import java.nio.charset.StandardCharsets
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import javax.inject.Inject
import javax.inject.Singleton
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException

/**
 * Explicit outcome of importing a configuration backup archive.
 */
enum class ImportConfigResult {
    SUCCESS,
    BUSY,
    ZIP_NOT_FOUND,
    WRONG_PASSWORD_OR_ENCRYPTION,
    UNSUPPORTED_SCHEMA_VERSION,
    INVALID_ARCHIVE,
    IO_ERROR,
}

/**
 * Handles exporting and importing Syncthing configuration archives (config, keys, certificates,
 * index database, backup metadata, and app SharedPreferences) with atomic staging, rollback, and
 * crash recovery.
 */
@Singleton
class ConfigBackupManager internal constructor(
    private val preferences: SharedPreferences,
    private val localConfigDataSource: LocalConfigDataSource,
    private val versioningCleanupManager: VersioningCleanupManager,
    private val externalStorageDirProvider: () -> File,
    private val filesDir: File,
    private val cacheDir: File,
    private val indexDbFolder: File,
    private val resetDatabaseRunner: () -> Unit,
    private val json: Json = DEFAULT_JSON,
    private val appVersionCode: Int = 0,
    private val movePath: (File, File) -> Boolean = ::defaultMovePath,
) {
    @Inject
    constructor(
        context: Context,
        preferences: SharedPreferences,
        localConfigDataSource: LocalConfigDataSource,
        versioningCleanupManager: VersioningCleanupManager,
        json: Json,
    ) : this(
        preferences = preferences,
        localConfigDataSource = localConfigDataSource,
        versioningCleanupManager = versioningCleanupManager,
        externalStorageDirProvider = { Environment.getExternalStorageDirectory() },
        filesDir = context.filesDir,
        cacheDir = context.cacheDir,
        indexDbFolder = Constants.getIndexDbFolder(context),
        resetDatabaseRunner = {
            SyncthingRunnable(context, SyncthingRunnable.Command.resetdatabase).run()
        },
        json = json,
        appVersionCode = resolveAppVersionCode(context),
    )

    @Serializable
    internal data class BackupMeta(
        val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
        val appVersionCode: Int = 0,
        val includesHttpsCert: Boolean = false,
        val includesIndexDb: Boolean = false,
    )

    @Serializable
    internal sealed interface TypedPrefValue {
        @Serializable
        @SerialName("bool")
        data class BoolValue(val value: Boolean) : TypedPrefValue

        @Serializable
        @SerialName("int")
        data class IntValue(val value: Int) : TypedPrefValue

        @Serializable
        @SerialName("long")
        data class LongValue(val value: Long) : TypedPrefValue

        @Serializable
        @SerialName("float")
        data class FloatValue(val value: Float) : TypedPrefValue

        @Serializable
        @SerialName("string")
        data class StringValue(val value: String) : TypedPrefValue

        @Serializable
        @SerialName("stringSet")
        data class StringSetValue(val value: Set<String>) : TypedPrefValue
    }

    @Serializable
    internal data class TypedSharedPrefsBackup(
        val entries: Map<String, TypedPrefValue> = emptyMap(),
    )

    private data class StagedFolderEntry(
        val id: String,
        val path: String,
        val markerName: String,
    )

    class ValidatedBackup internal constructor(
        internal val zipFile: File,
        internal val password: String,
        internal val meta: BackupMeta? = null,
        internal val expectedSizeBytes: Long = -1L,
        internal val expectedLastModified: Long = -1L,
    )

    sealed interface BackupValidationResult {
        data class Valid(val backup: ValidatedBackup) : BackupValidationResult
        data class Invalid(val error: ImportConfigResult) : BackupValidationResult
    }

    private val recoveryLock = Any()

    private val indexDbDirName: String
        get() = indexDbFolder.name.ifBlank { DEFAULT_INDEX_DB_DIR_NAME }

    private val stagingDir: File
        get() = File(filesDir, STAGING_DIR_NAME)

    private val backupDir: File
        get() = File(filesDir, BACKUP_DIR_NAME)

    private val txnStateFile: File
        get() = File(filesDir, TXN_STATE_FILE)

    /**
     * Get backup zip file.
     * Default: /storage/emulated/0/backups/syncthing/config.zip
     */
    fun getBackupZipFile(): File {
        var relPathToZip = preferences.getString(
            Constants.PREF_BACKUP_REL_PATH_TO_ZIP,
            DEFAULT_BACKUP_REL_PATH,
        )
        // NOTE: somehow we get empty string from the prefs, which crashes the app, use default
        // when that happens.
        if (relPathToZip.isNullOrEmpty()) {
            relPathToZip = DEFAULT_BACKUP_REL_PATH
        }
        return File(externalStorageDirProvider(), relPathToZip)
    }

    fun exportConfigFiles(): Boolean {
        Log.d(TAG, "exportConfig BEGIN")

        val restoreError = versioningCleanupManager.restorePendingForStoppedBinaryBlocking()
        if (restoreError != null) {
            Log.w(
                TAG,
                "exportConfig: Failed to restore pending versioning cleanup intervals",
                restoreError,
            )
        }

        val targetZip = getBackupZipFile()
        val targetParent = targetZip.parentFile
        if (targetParent != null && !targetParent.exists() && !targetParent.mkdirs()) {
            Log.e(TAG, "exportConfig: Failed to create backup directory '${targetParent.absolutePath}'")
            return false
        }
        val tempZip = File(targetParent ?: filesDir, "${targetZip.name}.tmp")
        val tempMetaFile = File(cacheDir, BACKUP_META_FILE)
        val tempPrefsFile = File(cacheDir, SHARED_PREFS_JSON_FILE)

        var success = false
        try {
            val configFile = File(filesDir, Constants.CONFIG_FILE)
            val privateKeyFile = File(filesDir, Constants.PRIVATE_KEY_FILE)
            val publicKeyFile = File(filesDir, Constants.PUBLIC_KEY_FILE)
            for (required in listOf(configFile, privateKeyFile, publicKeyFile)) {
                if (!required.isFile || required.length() == 0L) {
                    Log.e(
                        TAG,
                        "exportConfig: Required live file missing or empty [${required.name}]",
                    )
                    return false
                }
            }

            val prefsBackup = snapshotPrefs(includeOnlyImportable = true)
            writeTextFileSynced(tempPrefsFile, json.encodeToString(prefsBackup))

            val httpsCertFile = File(filesDir, Constants.HTTPS_CERT_FILE)
            val httpsKeyFile = File(filesDir, Constants.HTTPS_KEY_FILE)
            val includesHttpsCert = httpsCertFile.isFile && httpsKeyFile.isFile
            val includesIndexDb = hasAnyRegularFile(indexDbFolder)

            val meta = BackupMeta(
                schemaVersion = CURRENT_SCHEMA_VERSION,
                appVersionCode = appVersionCode,
                includesHttpsCert = includesHttpsCert,
                includesIndexDb = includesIndexDb,
            )
            writeTextFileSynced(tempMetaFile, json.encodeToString(meta))

            val includePaths = buildList {
                add(configFile)
                add(privateKeyFile)
                add(publicKeyFile)
                if (includesHttpsCert) {
                    add(httpsCertFile)
                    add(httpsKeyFile)
                }
                add(tempMetaFile)
                add(tempPrefsFile)
                if (includesIndexDb) {
                    add(indexDbFolder)
                }
            }

            if (tempZip.exists()) {
                tempZip.delete()
            }

            val zipEncryptionPassword =
                preferences.getString(Constants.PREF_BACKUP_PASSWORD, "").orEmpty()

            val parameters = ZipParameters().apply {
                compressionMethod = CompressionMethod.DEFLATE
                compressionLevel = CompressionLevel.NORMAL
            }

            val zipFile = if (zipEncryptionPassword.isEmpty()) {
                parameters.isEncryptFiles = false
                ZipFile(tempZip)
            } else {
                parameters.isEncryptFiles = true
                parameters.encryptionMethod = EncryptionMethod.AES
                parameters.aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                ZipFile(tempZip, zipEncryptionPassword.toCharArray())
            }

            zipFile.use { archive ->
                for (includePath in includePaths) {
                    if (includePath.exists()) {
                        if (includePath.isFile) {
                            archive.addFile(includePath, parameters)
                        } else if (includePath.isDirectory) {
                            archive.addFolder(includePath, parameters)
                        }
                    }
                }
            }

            if (!replaceFileWithBackup(tempZip, targetZip)) {
                throw IOException("Failed to move temp backup zip into '${targetZip.absolutePath}'")
            }
            success = true
        } catch (e: Exception) {
            Log.w(TAG, "exportConfig: Failed to export config", e)
            success = false
        } finally {
            if (tempMetaFile.exists()) {
                tempMetaFile.delete()
            }
            if (tempPrefsFile.exists()) {
                tempPrefsFile.delete()
            }
            if (!success && tempZip.exists()) {
                tempZip.delete()
            }
        }

        Log.d(TAG, "exportConfig END (success=$success)")
        return success
    }

    fun validateBackupZip(): BackupValidationResult {
        Log.d(TAG, "importConfig PRECHECK")

        val zipFilePath = getBackupZipFile()
        if (!zipFilePath.exists()) {
            Log.e(
                TAG,
                "importConfig: ZIP file is missing. Please check if it is present at " +
                    "'${zipFilePath.absolutePath}' as specified in the settings screen.",
            )
            return BackupValidationResult.Invalid(ImportConfigResult.ZIP_NOT_FOUND)
        }

        val expectedSize = zipFilePath.length()
        val expectedLastModified = zipFilePath.lastModified()
        val zipEncryptionPassword =
            preferences.getString(Constants.PREF_BACKUP_PASSWORD, "").orEmpty()
        try {
            val zipFile = openZipFile(zipFilePath, zipEncryptionPassword)
            zipFile.use { archive ->
                return when (val result = validateArchiveContents(archive, zipEncryptionPassword)) {
                    is ArchiveValidationResult.Valid -> BackupValidationResult.Valid(
                        ValidatedBackup(
                            zipFile = zipFilePath,
                            password = zipEncryptionPassword,
                            meta = result.backupMeta,
                            expectedSizeBytes = expectedSize,
                            expectedLastModified = expectedLastModified,
                        ),
                    )
                    is ArchiveValidationResult.Invalid -> BackupValidationResult.Invalid(result.error)
                }
            }
        } catch (e: ZipException) {
            Log.e(TAG, "importConfig: Failed to open zip, ${e.message}")
            return BackupValidationResult.Invalid(mapZipException(e))
        } catch (e: IOException) {
            Log.e(TAG, "importConfig: Failed to validate zip, ${e.message}")
            return BackupValidationResult.Invalid(ImportConfigResult.IO_ERROR)
        }
    }

    private sealed interface ArchiveValidationResult {
        data class Valid(val backupMeta: BackupMeta?) : ArchiveValidationResult
        data class Invalid(val error: ImportConfigResult) : ArchiveValidationResult
    }

    private fun mapZipException(e: ZipException): ImportConfigResult =
        if (e.type == ZipException.Type.WRONG_PASSWORD) {
            ImportConfigResult.WRONG_PASSWORD_OR_ENCRYPTION
        } else {
            ImportConfigResult.INVALID_ARCHIVE
        }

    private fun validateArchiveContents(
        archive: ZipFile,
        zipEncryptionPassword: String,
    ): ArchiveValidationResult {
        if (zipEncryptionPassword.isNotEmpty() && !archive.isEncrypted) {
            Log.e(
                TAG,
                "importConfig: ZIP file is not encrypted, but password was specified in " +
                    "settings screen. Try to specify an empty password temporarily.",
            )
            return ArchiveValidationResult.Invalid(ImportConfigResult.WRONG_PASSWORD_OR_ENCRYPTION)
        }
        if (zipEncryptionPassword.isEmpty() && archive.isEncrypted) {
            Log.e(
                TAG,
                "importConfig: ZIP file is encrypted, but no password was specified in settings screen.",
            )
            return ArchiveValidationResult.Invalid(ImportConfigResult.WRONG_PASSWORD_OR_ENCRYPTION)
        }

        val probeDir = File(cacheDir, ".import_probe")
        val fileEntries = HashSet<String>()
        var hasIndexDbEntry = false

        for (header in archive.fileHeaders) {
            val safeTarget = resolveSafeTarget(probeDir, header.fileName)
            if (safeTarget == null) {
                Log.e(
                    TAG,
                    "importConfig: Unsafe archive entry rejected [${header.fileName}]",
                )
                return ArchiveValidationResult.Invalid(ImportConfigResult.INVALID_ARCHIVE)
            }
            val normalized = normalizeEntryName(header.fileName)
            if (!header.isDirectory) {
                if (!fileEntries.add(normalized)) {
                    Log.e(TAG, "importConfig: Duplicate archive entry rejected [$normalized]")
                    return ArchiveValidationResult.Invalid(ImportConfigResult.INVALID_ARCHIVE)
                }
                if (normalized.startsWith("$indexDbDirName/")) {
                    hasIndexDbEntry = true
                }
            }
        }

        // Check if ZIP archive contains required files.
        val requiredFiles = listOf(
            Constants.CONFIG_FILE,
            Constants.PRIVATE_KEY_FILE,
            Constants.PUBLIC_KEY_FILE,
        )
        for (required in requiredFiles) {
            if (required !in fileEntries) {
                Log.e(
                    TAG,
                    "importConfig: Required file not found inside zip [$required]",
                )
                return ArchiveValidationResult.Invalid(ImportConfigResult.INVALID_ARCHIVE)
            }
        }

        val hasHttpsCert = Constants.HTTPS_CERT_FILE in fileEntries
        val hasHttpsKey = Constants.HTTPS_KEY_FILE in fileEntries
        if (hasHttpsCert != hasHttpsKey) {
            Log.e(
                TAG,
                "importConfig: Incomplete HTTPS certificate pair inside zip " +
                    "(cert=$hasHttpsCert, key=$hasHttpsKey)",
            )
            return ArchiveValidationResult.Invalid(ImportConfigResult.INVALID_ARCHIVE)
        }

        // Test if supplied encryption password is correct.
        val publicKeyHeader = archive.fileHeaders.firstOrNull {
            !it.isDirectory && normalizeEntryName(it.fileName) == Constants.PUBLIC_KEY_FILE
        } ?: return ArchiveValidationResult.Invalid(ImportConfigResult.INVALID_ARCHIVE)
        if (!canReadArchiveEntry(archive, publicKeyHeader)) {
            Log.e(TAG, "importConfig: Failed to read [${Constants.PUBLIC_KEY_FILE}] from zip")
            return ArchiveValidationResult.Invalid(ImportConfigResult.INVALID_ARCHIVE)
        }

        val metaHeader = archive.fileHeaders.firstOrNull {
            !it.isDirectory && normalizeEntryName(it.fileName) == BACKUP_META_FILE
        }
        val meta: BackupMeta? = if (metaHeader != null) {
            val parsedMeta = try {
                val metaBytes = readArchiveEntryBytesBounded(archive, metaHeader, MAX_META_BYTES)
                    ?: run {
                        Log.e(TAG, "importConfig: $BACKUP_META_FILE exceeds size limit")
                        return ArchiveValidationResult.Invalid(ImportConfigResult.INVALID_ARCHIVE)
                    }
                val metaText = metaBytes.toString(StandardCharsets.UTF_8)
                json.decodeFromString<BackupMeta>(metaText)
            } catch (e: SerializationException) {
                Log.e(TAG, "importConfig: Invalid $BACKUP_META_FILE JSON", e)
                return ArchiveValidationResult.Invalid(ImportConfigResult.INVALID_ARCHIVE)
            } catch (e: IllegalArgumentException) {
                Log.e(TAG, "importConfig: Invalid $BACKUP_META_FILE content", e)
                return ArchiveValidationResult.Invalid(ImportConfigResult.INVALID_ARCHIVE)
            } catch (e: ZipException) {
                Log.e(TAG, "importConfig: Failed to read $BACKUP_META_FILE", e)
                return ArchiveValidationResult.Invalid(mapZipException(e))
            } catch (e: IOException) {
                Log.e(TAG, "importConfig: Failed to read $BACKUP_META_FILE", e)
                return ArchiveValidationResult.Invalid(ImportConfigResult.IO_ERROR)
            }

            if (parsedMeta.schemaVersion < 1 ||
                parsedMeta.schemaVersion > CURRENT_SCHEMA_VERSION
            ) {
                Log.e(
                    TAG,
                    "importConfig: Unsupported backup schemaVersion=" +
                        "${parsedMeta.schemaVersion} (max=$CURRENT_SCHEMA_VERSION)",
                )
                return ArchiveValidationResult.Invalid(ImportConfigResult.UNSUPPORTED_SCHEMA_VERSION)
            }
            if (parsedMeta.includesHttpsCert && !(hasHttpsCert && hasHttpsKey)) {
                Log.e(
                    TAG,
                    "importConfig: $BACKUP_META_FILE claims includesHttpsCert=true, " +
                        "but HTTPS certificate pair is missing",
                )
                return ArchiveValidationResult.Invalid(ImportConfigResult.INVALID_ARCHIVE)
            }
            if (parsedMeta.includesIndexDb && !hasIndexDbEntry) {
                Log.e(
                    TAG,
                    "importConfig: $BACKUP_META_FILE claims includesIndexDb=true, " +
                        "but '$indexDbDirName/' entries are missing",
                )
                return ArchiveValidationResult.Invalid(ImportConfigResult.INVALID_ARCHIVE)
            }
            parsedMeta
        } else {
            null
        }

        return ArchiveValidationResult.Valid(meta)
    }

    /**
     * Atomically extracts, validates, swaps, and commits [validated] backup into [filesDir].
     *
     * Must be invoked while the native Syncthing binary is stopped.
     */
    fun extractImportedConfig(validated: ValidatedBackup): ImportConfigResult {
        Log.d(TAG, "importConfig BEGIN")
        val staging = stagingDir
        val backup = backupDir
        val txnFile = txnStateFile

        // Phase 1: extract & deeply validate inside stagingDir without touching live filesDir.
        deleteQuietly(staging)
        if (!staging.mkdirs()) {
            Log.e(TAG, "importConfig: Failed to create staging dir '${staging.absolutePath}'")
            return ImportConfigResult.IO_ERROR
        }

        val importedPrefs: TypedSharedPrefsBackup?
        val hasStagedHttpsPair: Boolean
        val hasStagedIndexDb: Boolean

        try {
            val extractResult = extractWhitelistedEntries(validated, staging)
            if (extractResult != ImportConfigResult.SUCCESS) {
                deleteQuietly(staging)
                return extractResult
            }

            val stagedConfigFile = File(staging, Constants.CONFIG_FILE)
            val stagedCertFile = File(staging, Constants.PUBLIC_KEY_FILE)
            val stagedKeyFile = File(staging, Constants.PRIVATE_KEY_FILE)
            val stagedHttpsCertFile = File(staging, Constants.HTTPS_CERT_FILE)
            val stagedHttpsKeyFile = File(staging, Constants.HTTPS_KEY_FILE)
            val stagedIndexDbDir = File(staging, indexDbDirName)

            val folders = parseAndValidateConfigXml(stagedConfigFile) ?: run {
                deleteQuietly(staging)
                return ImportConfigResult.INVALID_ARCHIVE
            }

            if (!isValidPemCertificateFile(stagedCertFile)) {
                Log.e(TAG, "importConfig: Invalid certificate [${Constants.PUBLIC_KEY_FILE}]")
                deleteQuietly(staging)
                return ImportConfigResult.INVALID_ARCHIVE
            }
            if (!isValidPemPrivateKeyFile(stagedKeyFile)) {
                Log.e(TAG, "importConfig: Invalid private key [${Constants.PRIVATE_KEY_FILE}]")
                deleteQuietly(staging)
                return ImportConfigResult.INVALID_ARCHIVE
            }

            val httpsCertExists = stagedHttpsCertFile.isFile
            val httpsKeyExists = stagedHttpsKeyFile.isFile
            if (httpsCertExists != httpsKeyExists) {
                Log.e(
                    TAG,
                    "importConfig: Incomplete staged HTTPS pair " +
                        "(cert=$httpsCertExists, key=$httpsKeyExists)",
                )
                deleteQuietly(staging)
                return ImportConfigResult.INVALID_ARCHIVE
            }
            if (httpsCertExists) {
                if (!isValidPemCertificateFile(stagedHttpsCertFile) ||
                    !isValidPemPrivateKeyFile(stagedHttpsKeyFile)
                ) {
                    Log.e(TAG, "importConfig: Invalid staged HTTPS certificate/key pair")
                    deleteQuietly(staging)
                    return ImportConfigResult.INVALID_ARCHIVE
                }
            }
            hasStagedHttpsPair = httpsCertExists

            // Pre-parse SharedPreferences in memory BEFORE modifying live filesDir.
            val stagedPrefsJson = File(staging, SHARED_PREFS_JSON_FILE)
            val stagedPrefsDat = File(staging, Constants.SHARED_PREFS_FILE)
            importedPrefs = when {
                stagedPrefsJson.isFile -> {
                    parseTypedPrefsJson(stagedPrefsJson) ?: run {
                        deleteQuietly(staging)
                        return ImportConfigResult.INVALID_ARCHIVE
                    }
                }
                stagedPrefsDat.isFile -> {
                    parseLegacyPrefsDat(stagedPrefsDat) ?: run {
                        deleteQuietly(staging)
                        return ImportConfigResult.INVALID_ARCHIVE
                    }
                }
                else -> null
            }

            // Pre-swap check: drop staged index DB if any configured folder or marker is missing
            // so Syncthing rebuilds a fresh index on startup without needing a separate reset run.
            if (stagedIndexDbDir.isDirectory && hasMissingFolderOrMarker(folders)) {
                Log.i(
                    TAG,
                    "importConfig: Dropping staged '$indexDbDirName' due to missing folder or marker",
                )
                deleteQuietly(stagedIndexDbDir)
            }
            hasStagedIndexDb = hasAnyRegularFile(stagedIndexDbDir)
        } catch (e: ZipException) {
            Log.e(TAG, "importConfig: Zip error during staging", e)
            deleteQuietly(staging)
            return mapZipException(e)
        } catch (e: IOException) {
            Log.e(TAG, "importConfig: I/O error during staging", e)
            deleteQuietly(staging)
            return ImportConfigResult.IO_ERROR
        } catch (e: Exception) {
            Log.e(TAG, "importConfig: Staging validation failed", e)
            deleteQuietly(staging)
            return ImportConfigResult.INVALID_ARCHIVE
        }

        // Phase 2: snapshot live state, write SWAPPING marker, move live -> backup, staged -> live.
        val prevPrefsSnapshot = snapshotPrefs(includeOnlyImportable = false)
        try {
            deleteQuietly(backup)
            if (!backup.mkdirs()) {
                throw IOException("Failed to create backup dir '${backup.absolutePath}'")
            }
            writeTextFileSynced(
                File(backup, PREV_PREFS_BACKUP_FILE),
                json.encodeToString(prevPrefsSnapshot),
            )
            writeTextFileSynced(txnFile, TXN_STATE_SWAPPING)

            // Move existing live managed items to backupDir (never deleting before swap completes).
            for (name in managedItemNames()) {
                val liveItem = liveManagedItem(name)
                if (liveItem.exists()) {
                    val backupItem = File(backup, name)
                    if (!movePath(liveItem, backupItem)) {
                        throw IOException("Failed to back up '${liveItem.absolutePath}'")
                    }
                }
            }

            // Move validated staged items into live filesDir.
            val itemsToInstall = buildList {
                add(Constants.CONFIG_FILE)
                add(Constants.PUBLIC_KEY_FILE)
                add(Constants.PRIVATE_KEY_FILE)
                if (hasStagedHttpsPair) {
                    add(Constants.HTTPS_CERT_FILE)
                    add(Constants.HTTPS_KEY_FILE)
                }
                if (hasStagedIndexDb) {
                    add(indexDbDirName)
                }
            }
            for (name in itemsToInstall) {
                val stagedItem = File(staging, name)
                val liveItem = liveManagedItem(name)
                if (!movePath(stagedItem, liveItem)) {
                    throw IOException("Failed to install '${liveItem.absolutePath}'")
                }
            }

            // Commit SharedPreferences synchronously.
            val prefsCommitted = if (importedPrefs != null) {
                applyImportedPrefs(importedPrefs)
            } else {
                clearCachePrefsOnly()
            }
            if (!prefsCommitted) {
                throw IOException("SharedPreferences commit returned false")
            }
        } catch (e: Exception) {
            Log.e(TAG, "importConfig: Swap failed, rolling back", e)
            val rolledBack = rollbackFromBackup(backup, prevPrefsSnapshot)
            if (rolledBack) {
                deleteQuietly(txnFile)
                deleteQuietly(backup)
            } else {
                Log.e(
                    TAG,
                    "importConfig: Rollback incomplete; keeping backup and txn marker for recovery",
                )
            }
            deleteQuietly(staging)
            return ImportConfigResult.IO_ERROR
        }

        // Phase 3: Commit point — once txnStateFile is removed, crash recovery will not roll back.
        if (!txnFile.delete() && txnFile.exists()) {
            Log.w(TAG, "importConfig: Failed to delete transaction marker '${txnFile.absolutePath}'")
        }
        deleteQuietly(backup)
        deleteQuietly(staging)

        versioningCleanupManager.invalidatePendingForReplacedConfig()
        localConfigDataSource.notifyConfigReplaced()
        Log.d(TAG, "importConfig COMMITTED")
        return ImportConfigResult.SUCCESS
    }

    /**
     * Fast-path synchronous crash recovery intended for `Application.onCreate()`.
     *
     * On normal launches (99.999%) this executes a single `exists()` check and returns immediately
     * without reading or modifying any files. If a `SWAPPING` marker is present, it restores
     * `filesDir` and `SharedPreferences` before any Activity or repository reads `config.xml`.
     */
    fun recoverInterruptedImportSyncIfNeeded() {
        val txnFile = txnStateFile
        if (!txnFile.exists()) {
            return
        }
        synchronized(recoveryLock) {
            if (!txnFile.exists()) {
                return
            }
            val backup = backupDir
            val staging = stagingDir

            var markerReadFailed = false
            val markerState = if (txnFile.isFile) {
                try {
                    txnFile.readText(StandardCharsets.UTF_8).trim()
                } catch (e: IOException) {
                    markerReadFailed = true
                    Log.w(TAG, "recoverInterruptedImportSyncIfNeeded: Failed to read txn state", e)
                    null
                }
            } else {
                null
            }

            if (markerReadFailed && backup.isDirectory) {
                Log.e(
                    TAG,
                    "recoverInterruptedImportSyncIfNeeded: Preserving backup and txn marker due to read error",
                )
                return
            }

            if (markerState == TXN_STATE_SWAPPING && backup.isDirectory) {
                Log.w(TAG, "recoverInterruptedImportSyncIfNeeded: Detected interrupted import, rolling back")
                val prevPrefsFile = File(backup, PREV_PREFS_BACKUP_FILE)
                val prevPrefs = if (prevPrefsFile.isFile) {
                    parseTypedPrefsJson(prevPrefsFile)
                } else {
                    null
                }
                val rolledBack = rollbackFromBackup(backup, prevPrefs)
                if (rolledBack) {
                    deleteQuietly(txnFile)
                    deleteQuietly(backup)
                    deleteQuietly(staging)
                } else {
                    Log.e(
                        TAG,
                        "recoverInterruptedImportSyncIfNeeded: Rollback incomplete; preserving backup for retry",
                    )
                }
                versioningCleanupManager.invalidatePendingForReplacedConfig()
                localConfigDataSource.notifyConfigReplaced()
                return
            }

            deleteQuietly(txnFile)
        }
    }

    /**
     * Full crash recovery and orphaned temporary artifact cleanup, safe to run on a background
     * dispatcher before the native Syncthing binary launches.
     */
    fun recoverInterruptedImportIfNeeded() {
        synchronized(recoveryLock) {
            recoverInterruptedImportSyncIfNeeded()
            if (txnStateFile.exists()) {
                // Incomplete rollback or transient marker read error; keep artifacts for retry.
                return
            }
            val backup = backupDir
            val staging = stagingDir
            if (backup.exists()) {
                deleteQuietly(backup)
            }
            if (staging.exists()) {
                deleteQuietly(staging)
            }
        }
    }

    private fun rollbackFromBackup(
        backup: File,
        prevPrefs: TypedSharedPrefsBackup?,
    ): Boolean {
        var success = true

        // Remove any partially installed managed items from filesDir.
        for (name in managedItemNames()) {
            val liveItem = liveManagedItem(name)
            if (liveItem.exists()) {
                deleteQuietly(liveItem)
            }
        }

        // Restore original managed items from backupDir.
        for (name in managedItemNames()) {
            val backupItem = File(backup, name)
            if (backupItem.exists()) {
                val liveItem = liveManagedItem(name)
                if (!movePath(backupItem, liveItem)) {
                    success = false
                    Log.e(
                        TAG,
                        "rollbackFromBackup: Failed to restore '${backupItem.absolutePath}' -> " +
                            "'${liveItem.absolutePath}'",
                    )
                }
            }
        }

        // Restore SharedPreferences snapshot.
        if (prevPrefs != null) {
            val restored = applyPrefsExact(prevPrefs)
            if (!restored) {
                success = false
                Log.e(TAG, "rollbackFromBackup: Failed to restore SharedPreferences snapshot")
            }
        }
        return success
    }

    private fun managedItemNames(): List<String> = listOf(
        Constants.CONFIG_FILE,
        Constants.PUBLIC_KEY_FILE,
        Constants.PRIVATE_KEY_FILE,
        Constants.HTTPS_CERT_FILE,
        Constants.HTTPS_KEY_FILE,
        indexDbDirName,
    )

    private fun liveManagedItem(name: String): File =
        if (name == indexDbDirName) indexDbFolder else File(filesDir, name)

    private fun extractWhitelistedEntries(
        validated: ValidatedBackup,
        staging: File,
    ): ImportConfigResult {
        if (!validated.zipFile.isFile) {
            Log.e(TAG, "importConfig: Backup zip vanished before extraction")
            return ImportConfigResult.ZIP_NOT_FOUND
        }
        if (validated.expectedSizeBytes >= 0L &&
            validated.zipFile.length() != validated.expectedSizeBytes
        ) {
            Log.e(TAG, "importConfig: Backup zip size changed since validation")
            return ImportConfigResult.INVALID_ARCHIVE
        }
        if (validated.expectedLastModified >= 0L &&
            validated.zipFile.lastModified() != validated.expectedLastModified
        ) {
            Log.e(TAG, "importConfig: Backup zip timestamp changed since validation")
            return ImportConfigResult.INVALID_ARCHIVE
        }
        val zipFile = openZipFile(validated.zipFile, validated.password)
        zipFile.use { archive ->
            // Re-validate archive contents right before extraction to close TOCTOU window.
            val revalidation = validateArchiveContents(archive, validated.password)
            if (revalidation is ArchiveValidationResult.Invalid) {
                return revalidation.error
            }
            for (header in archive.fileHeaders) {
                val safeTarget = resolveSafeTarget(staging, header.fileName)
                if (safeTarget == null) {
                    Log.e(TAG, "importConfig: Unsafe archive entry rejected [${header.fileName}]")
                    return ImportConfigResult.INVALID_ARCHIVE
                }
                val normalized = normalizeEntryName(header.fileName)
                if (!isAllowedArchiveEntry(normalized, indexDbDirName)) {
                    logV("importConfig: Skipping non-whitelisted entry [$normalized]")
                    continue
                }
                if (header.isDirectory) {
                    if (!safeTarget.exists() && !safeTarget.mkdirs()) {
                        throw IOException("Failed to create staged dir '${safeTarget.absolutePath}'")
                    }
                    continue
                }
                val parent = safeTarget.parentFile
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    throw IOException("Failed to create staged parent dir '${parent.absolutePath}'")
                }
                archive.getInputStream(header).use { input ->
                    FileOutputStream(safeTarget).use { output ->
                        input.copyTo(output)
                        output.flush()
                    }
                }
            }
        }
        return ImportConfigResult.SUCCESS
    }

    private fun parseAndValidateConfigXml(configFile: File): List<StagedFolderEntry>? {
        if (!configFile.isFile || configFile.length() == 0L) {
            Log.e(TAG, "importConfig: Staged config.xml is missing or empty")
            return null
        }
        return try {
            val factory = DocumentBuilderFactory.newInstance()
            configureSecureXmlFactory(factory)
            val doc = FileInputStream(configFile).use { input ->
                factory.newDocumentBuilder().parse(input)
            }
            val root = doc.documentElement
            if (root == null || root.nodeName != "configuration") {
                Log.e(TAG, "importConfig: config.xml root element is not <configuration>")
                return null
            }

            var hasGui = false
            var hasOptions = false
            val folders = ArrayList<StagedFolderEntry>()
            val children = root.childNodes
            for (i in 0 until children.length) {
                val node = children.item(i)
                if (node.nodeType != Node.ELEMENT_NODE) continue
                val elem = node as Element
                when (elem.nodeName) {
                    "gui" -> hasGui = true
                    "options" -> hasOptions = true
                    "folder" -> {
                        val id = elem.getAttribute("id").orEmpty()
                        val path = elem.getAttribute("path").orEmpty()
                        val markerName = elem.getAttribute("markerName")
                            .orEmpty()
                            .ifEmpty { Constants.FILENAME_STFOLDER }
                        folders.add(StagedFolderEntry(id = id, path = path, markerName = markerName))
                    }
                }
            }
            if (!hasGui || !hasOptions) {
                Log.e(TAG, "importConfig: config.xml missing required <gui> or <options> element")
                return null
            }
            folders
        } catch (e: ParserConfigurationException) {
            Log.e(TAG, "importConfig: XML parser configuration error", e)
            null
        } catch (e: SAXException) {
            Log.e(TAG, "importConfig: Malformed config.xml", e)
            null
        } catch (e: IOException) {
            Log.e(TAG, "importConfig: Failed to read staged config.xml", e)
            null
        }
    }

    private fun configureSecureXmlFactory(factory: DocumentBuilderFactory) {
        val features = listOf(
            "http://apache.org/xml/features/disallow-doctype-decl" to true,
            "http://xml.org/sax/features/external-general-entities" to false,
            "http://xml.org/sax/features/external-parameter-entities" to false,
        )
        for ((feature, value) in features) {
            try {
                factory.setFeature(feature, value)
            } catch (_: ParserConfigurationException) {
                // Some older Android XML pull/DOM parser implementations do not support all flags.
            }
        }
        try {
            factory.isExpandEntityReferences = false
        } catch (_: Exception) {
        }
    }

    private fun isValidPemCertificateFile(file: File): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        return try {
            val factory = CertificateFactory.getInstance("X.509")
            FileInputStream(file).use { input ->
                factory.generateCertificates(input).isNotEmpty()
            }
        } catch (_: CertificateException) {
            false
        } catch (_: IOException) {
            false
        }
    }

    private fun isValidPemPrivateKeyFile(file: File): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        return try {
            val text = file.readText(StandardCharsets.US_ASCII)
            PEM_PRIVATE_KEY_BEGIN_REGEX.containsMatchIn(text) &&
                PEM_PRIVATE_KEY_END_REGEX.containsMatchIn(text)
        } catch (_: IOException) {
            false
        }
    }

    private fun hasMissingFolderOrMarker(folders: List<StagedFolderEntry>): Boolean {
        for (folder in folders) {
            if (folder.id.isEmpty()) continue
            val resolvedPath = expandSyncthingTildePath(folder.path)
            val folderPath = if (resolvedPath.isEmpty()) null else File(resolvedPath)
            if (folderPath == null || !folderPath.isDirectory) return true
            if (!File(folderPath, folder.markerName).exists()) return true
        }
        return false
    }

    private fun expandSyncthingTildePath(rawPath: String): String {
        val tildeRoot = File(externalStorageDirProvider(), "syncthing").absolutePath
        return when {
            rawPath == "~" -> tildeRoot
            rawPath.startsWith("~/") || rawPath.startsWith("~\\") ->
                tildeRoot + File.separator + rawPath.substring(2)
            else -> rawPath
        }
    }

    private fun hasAnyRegularFile(dir: File): Boolean =
        dir.isDirectory && dir.walkTopDown().any { it.isFile }

    private fun snapshotPrefs(includeOnlyImportable: Boolean): TypedSharedPrefsBackup {
        val entries = LinkedHashMap<String, TypedPrefValue>()
        for ((rawKey, value) in preferences.all) {
            if (includeOnlyImportable && shouldExcludePrefOnExport(rawKey)) {
                continue
            }
            val typed = toTypedPrefValue(value) ?: continue
            entries[rawKey] = typed
        }
        return TypedSharedPrefsBackup(entries)
    }

    private fun parseTypedPrefsJson(file: File): TypedSharedPrefsBackup? {
        return try {
            val bytes = FileInputStream(file).use { input ->
                readBytesBounded(input, MAX_PREFS_JSON_BYTES)
            } ?: run {
                Log.e(TAG, "importConfig: Typed prefs JSON '${file.name}' exceeds size limit")
                return null
            }
            val text = bytes.toString(StandardCharsets.UTF_8)
            json.decodeFromString<TypedSharedPrefsBackup>(text)
        } catch (e: SerializationException) {
            Log.e(TAG, "importConfig: Failed to parse typed prefs JSON '${file.name}'", e)
            null
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "importConfig: Invalid typed prefs JSON '${file.name}'", e)
            null
        } catch (e: IOException) {
            Log.e(TAG, "importConfig: Failed to read typed prefs JSON '${file.name}'", e)
            null
        }
    }

    private fun parseLegacyPrefsDat(file: File): TypedSharedPrefsBackup? {
        return try {
            val obj = FileInputStream(file).use { fis ->
                RestrictedPrefsObjectInputStream(fis).use { ois ->
                    ois.readObject()
                }
            }
            if (obj !is Map<*, *>) {
                Log.e(TAG, "importConfig: Legacy sharedpreferences.dat does not contain a Map")
                return null
            }
            val entries = LinkedHashMap<String, TypedPrefValue>()
            for ((rawKey, rawValue) in obj.entries) {
                val prefKey = rawKey as? String
                if (prefKey == null) {
                    Log.w(TAG, "importConfig: Ignoring non-string SharedPref key")
                    continue
                }
                if (shouldExcludePrefOnBackup(prefKey)) {
                    logV("importConfig: Ignoring excluded legacy pref \"$prefKey\".")
                    continue
                }
                if (rawValue == null) {
                    Log.w(TAG, "importConfig: Ignoring null value for SharedPref \"$prefKey\"")
                    continue
                }
                val typed = if (prefKey == Constants.PREF_APP_THEME) {
                    // Legacy backups may store PREF_APP_THEME as Integer; normalize to String.
                    TypedPrefValue.StringValue(rawValue.toString())
                } else {
                    toTypedPrefValue(rawValue)
                }
                if (typed != null) {
                    entries[prefKey] = typed
                }
            }
            TypedSharedPrefsBackup(entries)
        } catch (e: IOException) {
            Log.e(TAG, "importConfig: Failed to read legacy SharedPreferences", e)
            null
        } catch (e: ClassNotFoundException) {
            Log.e(TAG, "importConfig: Failed to deserialize legacy SharedPreferences", e)
            null
        } catch (e: ClassCastException) {
            Log.e(TAG, "importConfig: Invalid type in legacy SharedPreferences", e)
            null
        }
    }

    private fun toTypedPrefValue(value: Any?): TypedPrefValue? = when (value) {
        null -> null
        is Boolean -> TypedPrefValue.BoolValue(value)
        is Int -> TypedPrefValue.IntValue(value)
        is Long -> TypedPrefValue.LongValue(value)
        is Float -> TypedPrefValue.FloatValue(value)
        is String -> TypedPrefValue.StringValue(value)
        is Set<*> -> {
            val strings = HashSet<String>(value.size)
            for (elem in value) {
                if (elem !is String) {
                    throw ClassCastException(
                        "Expected String element in SharedPref Set, got ${elem?.javaClass?.name}",
                    )
                }
                strings.add(elem)
            }
            TypedPrefValue.StringSetValue(strings)
        }
        else -> {
            Log.w(TAG, "SharedPref type ${value.javaClass.name} is unknown")
            null
        }
    }

    private fun applyImportedPrefs(imported: TypedSharedPrefsBackup): Boolean {
        val relPathToZip =
            preferences.getString(Constants.PREF_BACKUP_REL_PATH_TO_ZIP, "").orEmpty()
        val backupPassword =
            preferences.getString(Constants.PREF_BACKUP_PASSWORD, "").orEmpty()

        val editor = preferences.edit()
        editor.clear()
        for ((key, typedValue) in imported.entries) {
            if (shouldExcludePrefOnBackup(key)) {
                continue
            }
            if (key == Constants.PREF_APP_THEME) {
                val normalized = when (typedValue) {
                    is TypedPrefValue.StringValue -> typedValue.value
                    is TypedPrefValue.IntValue -> typedValue.value.toString()
                    is TypedPrefValue.LongValue -> typedValue.value.toString()
                    is TypedPrefValue.FloatValue -> typedValue.value.toString()
                    is TypedPrefValue.BoolValue -> typedValue.value.toString()
                    is TypedPrefValue.StringSetValue -> null
                }
                if (normalized != null) {
                    editor.putString(key, normalized)
                }
                continue
            }
            putTypedPref(editor, key, typedValue)
        }
        editor.putString(Constants.PREF_BACKUP_REL_PATH_TO_ZIP, relPathToZip)
        editor.putString(Constants.PREF_BACKUP_PASSWORD, backupPassword)
        return editor.commit()
    }

    private fun applyPrefsExact(snapshot: TypedSharedPrefsBackup): Boolean {
        val editor = preferences.edit()
        editor.clear()
        for ((key, typedValue) in snapshot.entries) {
            putTypedPref(editor, key, typedValue)
        }
        return editor.commit()
    }

    private fun clearCachePrefsOnly(): Boolean {
        val editor = preferences.edit()
        for (cacheKey in CACHE_PREF_KEYS) {
            editor.remove(cacheKey)
        }
        return editor.commit()
    }

    private fun putTypedPref(
        editor: SharedPreferences.Editor,
        key: String,
        value: TypedPrefValue,
    ) {
        when (value) {
            is TypedPrefValue.BoolValue -> editor.putBoolean(key, value.value)
            is TypedPrefValue.IntValue -> editor.putInt(key, value.value)
            is TypedPrefValue.LongValue -> editor.putLong(key, value.value)
            is TypedPrefValue.FloatValue -> editor.putFloat(key, value.value)
            is TypedPrefValue.StringValue -> editor.putString(key, value.value)
            is TypedPrefValue.StringSetValue -> editor.putStringSet(key, HashSet(value.value))
        }
    }

    private fun shouldExcludePrefOnBackup(prefKey: String): Boolean =
        prefKey in DEPRECATED_PREF_KEYS || prefKey in CACHE_PREF_KEYS

    private fun shouldExcludePrefOnExport(prefKey: String): Boolean =
        shouldExcludePrefOnBackup(prefKey) || prefKey in EXPORT_EXCLUDED_PREF_KEYS

    private fun openZipFile(zipFilePath: File, password: String): ZipFile =
        if (password.isEmpty()) {
            ZipFile(zipFilePath)
        } else {
            ZipFile(zipFilePath, password.toCharArray())
        }

    private fun canReadArchiveEntry(archive: ZipFile, header: FileHeader): Boolean {
        archive.getInputStream(header).use { input ->
            val buf = ByteArray(1024)
            while (input.read(buf) != -1) {
                // Drain stream to verify decryption/CRC.
            }
        }
        return true
    }

    private fun readArchiveEntryBytesBounded(
        archive: ZipFile,
        header: FileHeader,
        maxBytes: Int,
    ): ByteArray? {
        archive.getInputStream(header).use { input ->
            return readBytesBounded(input, maxBytes)
        }
    }

    private fun readBytesBounded(input: InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            total += read
            if (total > maxBytes) {
                return null
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private class RestrictedPrefsObjectInputStream(input: InputStream) : ObjectInputStream(input) {
        override fun resolveClass(desc: ObjectStreamClass): Class<*> {
            if (desc.name !in ALLOWED_LEGACY_PREF_CLASSES) {
                throw InvalidClassException(desc.name, "Unauthorized deserialization attempt")
            }
            return super.resolveClass(desc)
        }
    }

    private fun writeTextFileSynced(file: File, content: String) {
        file.parentFile?.let { parent ->
            if (!parent.exists() && !parent.mkdirs()) {
                throw IOException("Failed to create parent directory '${parent.absolutePath}'")
            }
        }
        FileOutputStream(file).use { out ->
            out.write(content.toByteArray(StandardCharsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
    }

    private fun replaceFileWithBackup(source: File, target: File): Boolean {
        if (movePath(source, target)) {
            return true
        }
        val bak = File(target.parentFile, "${target.name}.bak")
        if (bak.exists()) {
            bak.delete()
        }
        val movedExisting = target.exists() && movePath(target, bak)
        if (target.exists() && !movedExisting) {
            return false
        }
        if (!movePath(source, target)) {
            if (movedExisting) {
                movePath(bak, target)
            }
            return false
        }
        if (movedExisting) {
            bak.delete()
        }
        return true
    }

    private fun deleteQuietly(file: File) {
        if (!file.exists()) return
        try {
            if (file.isDirectory) {
                FileUtils.deleteDirectoryRecursively(file)
            } else {
                file.delete()
            }
        } catch (e: IOException) {
            Log.w(TAG, "Failed to delete '${file.absolutePath}'", e)
        }
    }

    private fun logV(message: String) {
        if (AppPrefs.getPrefVerboseLog(preferences)) {
            Log.v(TAG, message)
        }
    }

    companion object {
        private const val TAG = "ConfigBackupManager"
        internal const val CURRENT_SCHEMA_VERSION = 1
        internal const val BACKUP_META_FILE = "backup-meta.json"
        internal const val SHARED_PREFS_JSON_FILE = "sharedpreferences.json"
        internal const val STAGING_DIR_NAME = ".import_staging"
        internal const val BACKUP_DIR_NAME = ".import_backup"
        internal const val TXN_STATE_FILE = ".import_txn_state"
        internal const val PREV_PREFS_BACKUP_FILE = "prev_prefs.json"
        internal const val TXN_STATE_SWAPPING = "SWAPPING"
        private const val DEFAULT_BACKUP_REL_PATH = "backups/syncthing/config.zip"
        private const val DEFAULT_INDEX_DB_DIR_NAME = "index-v2"

        private val WINDOWS_DRIVE_PREFIX_REGEX = Regex("^[A-Za-z]:")
        private val PEM_PRIVATE_KEY_BEGIN_REGEX = Regex("-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----")
        private val PEM_PRIVATE_KEY_END_REGEX = Regex("-----END [A-Z0-9 ]*PRIVATE KEY-----")

        internal val DEFAULT_JSON: Json = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            encodeDefaults = true
            explicitNulls = false
        }

        private val DEPRECATED_PREF_KEYS = setOf(
            "first_start",
            "advanced_folder_picker",
            "backup_folder_name",
            "bind_network",
            "log_to_file",
            "notification_type",
            "notify_crashes",
            "suggest_new_folder_root",
            "use_legacy_hashing",
            "pref_current_language",
            "restartOnWakeup",
            "wakelock_while_binary_running",
            "use_root",
            "important_news_shown_version",
        )

        internal val CACHE_PREF_KEYS = setOf(
            Constants.PREF_APP_START_COUNTER,
            Constants.PREF_PENDING_VERSIONING_CLEANUP_RESTORE,
            Constants.PREF_BTNSTATE_FORCE_START_STOP,
            Constants.PREF_DEBUG_FACILITIES_AVAILABLE,
            Constants.PREF_EVENT_PROCESSOR_LAST_SYNC_ID,
            Constants.PREF_LAST_BINARY_VERSION,
            Constants.PREF_LOCAL_DEVICE_ID,
            Constants.PREF_LAST_RUN_TIME,
        )

        private val EXPORT_EXCLUDED_PREF_KEYS = setOf(
            Constants.PREF_BACKUP_PASSWORD,
        )

        private val ALLOWED_ROOT_FILES = setOf(
            Constants.CONFIG_FILE,
            Constants.PUBLIC_KEY_FILE,
            Constants.PRIVATE_KEY_FILE,
            Constants.HTTPS_CERT_FILE,
            Constants.HTTPS_KEY_FILE,
            BACKUP_META_FILE,
            SHARED_PREFS_JSON_FILE,
            Constants.SHARED_PREFS_FILE,
        )

        private val ALLOWED_LEGACY_PREF_CLASSES = setOf(
            "java.util.HashMap",
            "java.util.LinkedHashMap",
            "java.util.HashSet",
            "java.util.LinkedHashSet",
            "java.util.TreeSet",
            "java.lang.String",
            "java.lang.Boolean",
            "java.lang.Integer",
            "java.lang.Long",
            "java.lang.Float",
            "java.lang.Double",
            "java.lang.Number",
            "java.lang.Object",
        )

        private const val MAX_META_BYTES = 64 * 1024
        private const val MAX_PREFS_JSON_BYTES = 4 * 1024 * 1024

        internal fun normalizeEntryName(entryName: String): String =
            entryName
                .replace('\\', '/')
                .split('/')
                .filter { it.isNotEmpty() && it != "." }
                .joinToString("/")

        internal fun isAllowedArchiveEntry(entryName: String, indexDbDirName: String): Boolean {
            val rawNormalized = entryName.replace('\\', '/').trimEnd('/')
            val rawSegments = rawNormalized.split('/')
            if (rawSegments.any { it == ".." || it == "." }) return false
            val normalized = normalizeEntryName(entryName)
            if (normalized in ALLOWED_ROOT_FILES) return true
            return normalized == indexDbDirName || normalized.startsWith("$indexDbDirName/")
        }

        internal fun resolveSafeTarget(stagingDir: File, entryName: String): File? {
            if (entryName.isBlank() || '\u0000' in entryName) return null
            val normalized = entryName.replace('\\', '/')
            if (normalized.startsWith("/") || WINDOWS_DRIVE_PREFIX_REGEX.containsMatchIn(normalized)) {
                return null
            }
            if (normalized.split('/').any { it == ".." || it == "." }) {
                return null
            }
            return try {
                val stagingCanonical = stagingDir.canonicalFile
                val targetCanonical = File(stagingCanonical, normalized).canonicalFile
                val basePrefix = stagingCanonical.path.let {
                    if (it.endsWith(File.separator)) it else it + File.separator
                }
                if (!targetCanonical.path.startsWith(basePrefix)) {
                    null
                } else {
                    targetCanonical
                }
            } catch (_: IOException) {
                null
            }
        }

        private fun defaultMovePath(source: File, target: File): Boolean {
            target.parentFile?.let { parent ->
                if (!parent.exists() && !parent.mkdirs()) {
                    return false
                }
            }
            return source.renameTo(target)
        }

        @Suppress("DEPRECATION")
        private fun resolveAppVersionCode(context: Context): Int = try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode.toInt()
            } else {
                info.versionCode
            }
        } catch (_: PackageManager.NameNotFoundException) {
            0
        }
    }
}
