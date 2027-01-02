package com.nutomic.syncthingandroid.service

import android.content.Context
import android.content.SharedPreferences
import android.os.Environment
import android.util.Log
import com.nutomic.syncthingandroid.http.retrofit.VersioningCleanupManager
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource
import com.nutomic.syncthingandroid.util.ConfigXml
import com.nutomic.syncthingandroid.util.FileUtils
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionLevel
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Handles exporting and importing Syncthing configuration archives (config, keys, certificates,
 * index database, and app SharedPreferences).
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
) {
    @Inject
    constructor(
        context: Context,
        preferences: SharedPreferences,
        localConfigDataSource: LocalConfigDataSource,
        versioningCleanupManager: VersioningCleanupManager,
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
    )

    class ValidatedBackup internal constructor(
        internal val zipFile: File,
        internal val password: String,
    )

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
        var failSuccess = true
        Log.d(TAG, "exportConfig BEGIN")

        val restoreError = versioningCleanupManager.restorePendingForStoppedBinaryBlocking()
        if (restoreError != null) {
            Log.w(
                TAG,
                "exportConfig: Failed to restore pending versioning cleanup intervals",
                restoreError,
            )
        }

        // Create export dir if non-existent.
        val targetZip = getBackupZipFile()
        targetZip.parentFile?.mkdirs()

        val sharedPreferencesFile = File(filesDir, Constants.SHARED_PREFS_FILE)
        try {
            // Export SharedPreferences.
            try {
                if (!sharedPreferencesFile.exists()) {
                    sharedPreferencesFile.createNewFile()
                }
                FileOutputStream(sharedPreferencesFile).use { fileOutputStream ->
                    ObjectOutputStream(fileOutputStream).use { objectOutputStream ->
                        objectOutputStream.writeObject(preferences.all)
                        objectOutputStream.flush()
                        fileOutputStream.flush()
                    }
                }
            } catch (e: IOException) {
                Log.e(TAG, "exportConfig: Failed to export SharedPreferences", e)
                failSuccess = false
            }

            // Make a list of files to backup.
            val includePaths = listOf(
                File(filesDir, Constants.CONFIG_FILE),
                File(filesDir, Constants.PRIVATE_KEY_FILE),
                File(filesDir, Constants.PUBLIC_KEY_FILE),
                File(filesDir, Constants.HTTPS_CERT_FILE),
                File(filesDir, Constants.HTTPS_KEY_FILE),
                sharedPreferencesFile,
                indexDbFolder,
            )

            // If user set one, apply a password and encrypt the zip file.
            val zipEncryptionPassword =
                preferences.getString(Constants.PREF_BACKUP_PASSWORD, "").orEmpty()

            // Compress files to zip file.
            try {
                // Delete existing ZIP file to ensure we create a fresh archive instead of appending.
                if (targetZip.exists()) {
                    targetZip.delete()
                }

                val parameters = ZipParameters().apply {
                    compressionMethod = CompressionMethod.DEFLATE
                    compressionLevel = CompressionLevel.NORMAL
                }

                val zipFile = if (zipEncryptionPassword.isEmpty()) {
                    parameters.isEncryptFiles = false
                    ZipFile(targetZip)
                } else {
                    parameters.isEncryptFiles = true
                    parameters.encryptionMethod = EncryptionMethod.AES
                    parameters.aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                    ZipFile(targetZip, zipEncryptionPassword.toCharArray())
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
            } catch (e: Exception) {
                Log.w(TAG, "exportConfig: Failed to export config, ${e.message}")
                failSuccess = false
            }
        } finally {
            if (sharedPreferencesFile.exists()) {
                sharedPreferencesFile.delete()
            }
        }

        Log.d(TAG, "exportConfig END")
        return failSuccess
    }

    fun validateBackupZip(): ValidatedBackup? {
        Log.d(TAG, "importConfig PRECHECK")

        val zipFilePath = getBackupZipFile()
        if (!zipFilePath.exists()) {
            Log.e(
                TAG,
                "importConfig: ZIP file is missing. Please check if it is present at " +
                    "'${zipFilePath.absolutePath}' as specified in the settings screen.",
            )
            return null
        }

        val zipEncryptionPassword =
            preferences.getString(Constants.PREF_BACKUP_PASSWORD, "").orEmpty()
        try {
            val zipFile = if (zipEncryptionPassword.isEmpty()) {
                ZipFile(zipFilePath)
            } else {
                ZipFile(zipFilePath, zipEncryptionPassword.toCharArray())
            }
            zipFile.use { archive ->
                if (zipEncryptionPassword.isNotEmpty() && !archive.isEncrypted) {
                    Log.e(
                        TAG,
                        "importConfig: ZIP file is not encrypted, but password was specified in " +
                            "settings screen. Try to specify an empty password temporarily.",
                    )
                    return null
                }

                // Check if ZIP archive contains required files.
                val checkFiles = listOf(
                    Constants.CONFIG_FILE,
                    Constants.PRIVATE_KEY_FILE,
                    Constants.PUBLIC_KEY_FILE,
                )
                for (checkFile in checkFiles) {
                    if (archive.getFileHeader(checkFile) == null) {
                        Log.e(
                            TAG,
                            "importConfig: Required file not found inside zip [$checkFile]",
                        )
                        return null
                    }
                }

                // Test if supplied encryption password is correct.
                val probeFile = File(cacheDir, Constants.PUBLIC_KEY_FILE)
                try {
                    archive.extractFile(Constants.PUBLIC_KEY_FILE, cacheDir.absolutePath)
                } finally {
                    if (probeFile.exists()) {
                        probeFile.delete()
                    }
                }
            }
        } catch (e: ZipException) {
            Log.e(TAG, "importConfig: Failed to open zip, ${e.message}")
            return null
        }

        return ValidatedBackup(zipFilePath, zipEncryptionPassword)
    }

    fun extractImportedConfig(validated: ValidatedBackup): Boolean {
        var failSuccess = true
        Log.d(TAG, "importConfig BEGIN")

        // Remove database folder if it exists.
        if (indexDbFolder.exists()) {
            Log.d(TAG, "importConfig: Clearing index database")
            try {
                FileUtils.deleteDirectoryRecursively(indexDbFolder)
            } catch (e: IOException) {
                Log.e(
                    TAG,
                    "Failed to delete directory '${indexDbFolder.absolutePath}'$e",
                )
            }
        }

        // Decompress zip file.
        try {
            val zipFile = if (validated.password.isEmpty()) {
                ZipFile(validated.zipFile)
            } else {
                ZipFile(validated.zipFile, validated.password.toCharArray())
            }
            zipFile.use { archive ->
                archive.extractAll(filesDir.absolutePath)
            }
        } catch (e: ZipException) {
            Log.e(TAG, "importConfig: Failed to extract zip, ${e.message}")
            failSuccess = false
        }

        // Check if necessary files are present after extraction.
        val checkPaths = listOf(
            File(filesDir, Constants.CONFIG_FILE),
            File(filesDir, Constants.PRIVATE_KEY_FILE),
            File(filesDir, Constants.PUBLIC_KEY_FILE),
            File(filesDir, Constants.HTTPS_CERT_FILE),
            File(filesDir, Constants.HTTPS_KEY_FILE),
            File(filesDir, Constants.SHARED_PREFS_FILE),
        )
        for (checkPath in checkPaths) {
            if (!checkPath.exists()) {
                Log.e(
                    TAG,
                    "importConfig: Missing file after extraction [${checkPath.name}]",
                )
                failSuccess = false
            }
        }

        // Import shared preferences.
        val sharedPreferencesFile = File(filesDir, Constants.SHARED_PREFS_FILE)
        if (sharedPreferencesFile.exists()) {
            Log.d(TAG, "importConfig: Importing shared preferences")
            try {
                failSuccess = failSuccess && importConfigSharedPrefs(sharedPreferencesFile)
            } finally {
                sharedPreferencesFile.delete()
            }
        } else {
            preferences.edit().remove(Constants.PREF_LOCAL_DEVICE_ID).apply()
        }

        try {
            cleanupImportedFolderDatabases()
        } catch (e: Exception) {
            Log.e(TAG, "importConfig: Failed to cleanup invalid folder databases", e)
        }

        versioningCleanupManager.invalidatePendingForReplacedConfig()
        localConfigDataSource.notifyConfigReplaced()
        return failSuccess
    }

    private fun cleanupImportedFolderDatabases() {
        val folders = try {
            localConfigDataSource.getFoldersBlocking()
        } catch (e: ConfigXml.OpenConfigException) {
            Log.w(TAG, "importConfig: Unable to parse imported config for DB cleanup")
            return
        }

        if (folders.isEmpty()) {
            return
        }

        for (folder in folders) {
            if (folder.id.isEmpty()) {
                continue
            }

            val folderPathValue = folder.path
            val folderPath = if (folderPathValue.isEmpty()) null else File(folderPathValue)
            val folderPathMissing = folderPath == null || !folderPath.isDirectory

            val markerName = folder.markerName.ifEmpty { Constants.FILENAME_STFOLDER }
            val markerMissing = folderPathMissing || !File(folderPath, markerName).exists()

            if (folderPathMissing || markerMissing) {
                Log.i(
                    TAG,
                    "importConfig: Folder path or marker missing for folder id \"${folder.id}\". " +
                        "Resetting Syncthing database.",
                )
                resetDatabaseRunner()
                break
            }
        }
    }

    private fun importConfigSharedPrefs(file: File): Boolean {
        var failSuccess = true
        try {
            val objectFromInputStream = FileInputStream(file).use { fileInputStream ->
                ObjectInputStream(fileInputStream).use { objectInputStream ->
                    objectInputStream.readObject()
                }
            }
            if (objectFromInputStream is Map<*, *>) {
                // Store backup settings to restore them back after clearing prefs.
                val relPathToZip =
                    preferences.getString(Constants.PREF_BACKUP_REL_PATH_TO_ZIP, "").orEmpty()
                val backupPassword =
                    preferences.getString(Constants.PREF_BACKUP_PASSWORD, "").orEmpty()

                val editor = preferences.edit()
                editor.clear()
                for ((rawKey, value) in objectFromInputStream.entries) {
                    val prefKey = rawKey as? String
                    if (prefKey == null) {
                        Log.w(TAG, "importConfig: Ignoring non-string SharedPref key")
                        continue
                    }
                    when (prefKey) {
                        // Preferences that are no longer used and left-overs from previous
                        // versions of the app.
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
                        -> logV("importConfig: Ignoring deprecated pref \"$prefKey\".")

                        // Cached information which is not available on SettingsActivity.
                        Constants.PREF_APP_START_COUNTER,
                        Constants.PREF_PENDING_VERSIONING_CLEANUP_RESTORE,
                        Constants.PREF_BTNSTATE_FORCE_START_STOP,
                        Constants.PREF_DEBUG_FACILITIES_AVAILABLE,
                        Constants.PREF_EVENT_PROCESSOR_LAST_SYNC_ID,
                        Constants.PREF_LAST_BINARY_VERSION,
                        Constants.PREF_LOCAL_DEVICE_ID,
                        Constants.PREF_LAST_RUN_TIME,
                        -> logV("importConfig: Ignoring cache pref \"$prefKey\".")

                        else -> {
                            Log.i(TAG, "importConfig: Adding pref \"$prefKey\" to commit ...")
                            if (value == null) {
                                Log.w(
                                    TAG,
                                    "importConfig: Ignoring null value for SharedPref \"$prefKey\"",
                                )
                            } else if (Constants.PREF_APP_THEME == prefKey) {
                                // Legacy backups may store PREF_APP_THEME as Integer; normalize to String.
                                editor.putString(prefKey, value.toString())
                            } else {
                                when (value) {
                                    is Boolean -> editor.putBoolean(prefKey, value)
                                    is String -> editor.putString(prefKey, value)
                                    is Int -> editor.putInt(prefKey, value)
                                    is Float -> editor.putFloat(prefKey, value)
                                    is Long -> editor.putLong(prefKey, value)
                                    is Set<*> -> editor.putStringSet(prefKey, asStringSet(value))
                                    else -> Log.w(
                                        TAG,
                                        "importConfig: SharedPref type ${value.javaClass.name} is unknown",
                                    )
                                }
                            }
                        }
                    }
                }
                editor.putString(Constants.PREF_BACKUP_REL_PATH_TO_ZIP, relPathToZip)
                editor.putString(Constants.PREF_BACKUP_PASSWORD, backupPassword)

                failSuccess = failSuccess && editor.commit()
            } else {
                Log.e(TAG, "importConfig: Invalid object stream")
                failSuccess = false
            }
        } catch (e: IOException) {
            Log.e(TAG, "importConfig: Failed to import SharedPreferences", e)
            failSuccess = false
        } catch (e: ClassNotFoundException) {
            Log.e(TAG, "importConfig: Failed to import SharedPreferences", e)
            failSuccess = false
        } catch (e: ClassCastException) {
            Log.e(TAG, "importConfig: Failed to import SharedPreferences", e)
            failSuccess = false
        }
        return failSuccess
    }

    private fun asStringSet(set: Set<*>): Set<String> {
        val result = HashSet<String>(set.size)
        for (element in set) {
            if (element !is String) {
                throw ClassCastException("Expected String element in SharedPref Set, got ${element?.javaClass?.name}")
            }
            result.add(element)
        }
        return result
    }

    private fun logV(message: String) {
        if (AppPrefs.getPrefVerboseLog(preferences)) {
            Log.v(TAG, message)
        }
    }

    companion object {
        private const val TAG = "ConfigBackupManager"
        private const val DEFAULT_BACKUP_REL_PATH = "backups/syncthing/config.zip"
    }
}
