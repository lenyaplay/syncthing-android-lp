package com.nutomic.syncthingandroid.service

import android.content.SharedPreferences
import android.util.Log
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.http.retrofit.VersioningCleanupManager
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.serialization.json.Json
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.ObjectOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Focused regression tests for transactional `importConfig` / `exportConfig`, backup schema
 * versioning, crash recovery, Zip Slip protection, and legacy pref migration.
 */
class ConfigBackupManagerBugRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private lateinit var externalDir: File
    private lateinit var indexDbDir: File
    private lateinit var backupZip: File
    private lateinit var prefs: InMemorySharedPreferences
    private lateinit var localConfig: LocalConfigDataSource
    private lateinit var versioningCleanupManager: VersioningCleanupManager
    private val json = ConfigBackupManager.DEFAULT_JSON

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.i(any(), any()) } returns 0
        every { Log.d(any(), any()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0
        every { Log.v(any(), any()) } returns 0

        filesDir = tempFolder.newFolder("files")
        cacheDir = tempFolder.newFolder("cache")
        externalDir = tempFolder.newFolder("external")
        indexDbDir = File(filesDir, "index-v2")
        backupZip = File(externalDir, "backups/syncthing/config.zip").apply {
            parentFile?.mkdirs()
        }
        prefs = InMemorySharedPreferences()
        prefs.data[Constants.PREF_BACKUP_REL_PATH_TO_ZIP] = "backups/syncthing/config.zip"
        prefs.data[Constants.PREF_BACKUP_PASSWORD] = ""
        localConfig = mockk(relaxed = true)
        versioningCleanupManager = mockk(relaxed = true)
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
    }

    private fun createManager(
        movePath: (File, File) -> Boolean = { src, dst ->
            dst.parentFile?.mkdirs()
            src.renameTo(dst)
        },
        appVersionCode: Int = 2020002,
    ): ConfigBackupManager = ConfigBackupManager(
        preferences = prefs,
        localConfigDataSource = localConfig,
        versioningCleanupManager = versioningCleanupManager,
        externalStorageDirProvider = { externalDir },
        filesDir = filesDir,
        cacheDir = cacheDir,
        indexDbFolder = indexDbDir,
        resetDatabaseRunner = {},
        json = json,
        appVersionCode = appVersionCode,
        movePath = movePath,
    )

    private fun writeLiveFiles(
        configXml: String = validConfigXml("live-folder", "/nonexistent/live-folder"),
        certPem: String = VALID_CERT_PEM_A,
        keyPem: String = VALID_KEY_PEM,
        httpsCertPem: String? = VALID_CERT_PEM_B,
        httpsKeyPem: String? = VALID_KEY_PEM,
        indexDbContent: String? = "live-db",
    ) {
        File(filesDir, Constants.CONFIG_FILE).writeText(configXml, StandardCharsets.UTF_8)
        File(filesDir, Constants.PUBLIC_KEY_FILE).writeText(certPem, StandardCharsets.US_ASCII)
        File(filesDir, Constants.PRIVATE_KEY_FILE).writeText(keyPem, StandardCharsets.US_ASCII)
        if (httpsCertPem != null) {
            File(filesDir, Constants.HTTPS_CERT_FILE).writeText(httpsCertPem, StandardCharsets.US_ASCII)
        }
        if (httpsKeyPem != null) {
            File(filesDir, Constants.HTTPS_KEY_FILE).writeText(httpsKeyPem, StandardCharsets.US_ASCII)
        }
        if (indexDbContent != null) {
            indexDbDir.mkdirs()
            File(indexDbDir, "CURRENT").writeText(indexDbContent, StandardCharsets.UTF_8)
        }
    }

    private fun writeZipEntries(entries: Map<String, ByteArray>) {
        backupZip.parentFile?.mkdirs()
        ZipOutputStream(backupZip.outputStream()).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
    }

    private fun validConfigXml(folderId: String, folderPath: String): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <configuration version="51">
            <folder id="$folderId" path="$folderPath" markerName=".stfolder"></folder>
            <gui enabled="true" tls="true"><address>127.0.0.1:8384</address></gui>
            <options><startBrowser>false</startBrowser></options>
        </configuration>
    """.trimIndent()

    private fun serializeLegacyPrefs(map: Map<String, Any?>): ByteArray =
        ByteArrayOutputStream().use { baos ->
            ObjectOutputStream(baos).use { oos -> oos.writeObject(HashMap(map)) }
            baos.toByteArray()
        }

    /** #374: Official app archive (config.xml + cert.pem + key.pem only) removes stale HTTPS pair so Syncthing regenerates a matching pair. */
    @Test
    fun importConfig_officialAppLegacyArchive_removesStaleHttpsPairAndDropsStaleIndex() {
        writeLiveFiles(httpsCertPem = VALID_CERT_PEM_B, httpsKeyPem = VALID_KEY_PEM, indexDbContent = "old-db")
        prefs.data[Constants.PREF_LOCAL_DEVICE_ID] = "OLD-DEVICE-ID"
        prefs.data[Constants.PREF_RUN_ON_WIFI] = true

        val importedXml = validConfigXml("imported-folder", tempFolder.newFolder("existing-folder").apply {
            File(this, ".stfolder").createNewFile()
        }.absolutePath)
        writeZipEntries(
            mapOf(
                Constants.CONFIG_FILE to importedXml.toByteArray(StandardCharsets.UTF_8),
                Constants.PUBLIC_KEY_FILE to VALID_CERT_PEM_A.toByteArray(StandardCharsets.US_ASCII),
                Constants.PRIVATE_KEY_FILE to VALID_KEY_PEM.toByteArray(StandardCharsets.US_ASCII),
            ),
        )

        val manager = createManager()
        val validation = manager.validateBackupZip()
        assertThat(validation).isInstanceOf(ConfigBackupManager.BackupValidationResult.Valid::class.java)
        val validated = (validation as ConfigBackupManager.BackupValidationResult.Valid).backup

        val result = manager.extractImportedConfig(validated)
        assertThat(result).isEqualTo(ImportConfigResult.SUCCESS)

        assertThat(File(filesDir, Constants.CONFIG_FILE).readText(StandardCharsets.UTF_8)).contains("imported-folder")
        assertThat(File(filesDir, Constants.HTTPS_CERT_FILE).exists()).isFalse()
        assertThat(File(filesDir, Constants.HTTPS_KEY_FILE).exists()).isFalse()
        assertThat(indexDbDir.exists()).isFalse()
        assertThat(prefs.data.containsKey(Constants.PREF_LOCAL_DEVICE_ID)).isFalse()
        assertThat(prefs.data[Constants.PREF_RUN_ON_WIFI]).isEqualTo(true)
        assertThat(File(filesDir, ConfigBackupManager.TXN_STATE_FILE).exists()).isFalse()
        verify { versioningCleanupManager.invalidatePendingForReplacedConfig() }
        verify { localConfig.notifyConfigReplaced() }
    }

    /** #374 variant: archive with only half of the HTTPS pair is rejected without touching live files. */
    @Test
    fun validateBackupZip_halfHttpsPair_isRejectedWithoutTouchingLiveState() {
        writeLiveFiles()
        writeZipEntries(
            mapOf(
                Constants.CONFIG_FILE to validConfigXml("new-folder", "/tmp").toByteArray(StandardCharsets.UTF_8),
                Constants.PUBLIC_KEY_FILE to VALID_CERT_PEM_A.toByteArray(StandardCharsets.US_ASCII),
                Constants.PRIVATE_KEY_FILE to VALID_KEY_PEM.toByteArray(StandardCharsets.US_ASCII),
                Constants.HTTPS_CERT_FILE to VALID_CERT_PEM_B.toByteArray(StandardCharsets.US_ASCII),
            ),
        )

        val manager = createManager()
        assertThat(manager.validateBackupZip()).isEqualTo(
            ConfigBackupManager.BackupValidationResult.Invalid(ImportConfigResult.INVALID_ARCHIVE),
        )
        assertThat(File(filesDir, Constants.CONFIG_FILE).readText()).contains("live-folder")
        assertThat(File(filesDir, Constants.HTTPS_CERT_FILE).exists()).isTrue()
        assertThat(File(filesDir, Constants.HTTPS_KEY_FILE).exists()).isTrue()
    }

    /** #374 variant: malformed config.xml inside archive is rejected in staging with zero live mutations. */
    @Test
    fun extractImportedConfig_malformedConfigXml_leavesLiveFilesAndPrefsUntouched() {
        writeLiveFiles()
        prefs.data[Constants.PREF_RUN_ON_WIFI] = false

        writeZipEntries(
            mapOf(
                Constants.CONFIG_FILE to "<configuration><broken".toByteArray(StandardCharsets.UTF_8),
                Constants.PUBLIC_KEY_FILE to VALID_CERT_PEM_A.toByteArray(StandardCharsets.US_ASCII),
                Constants.PRIVATE_KEY_FILE to VALID_KEY_PEM.toByteArray(StandardCharsets.US_ASCII),
            ),
        )

        val manager = createManager()
        val validated = (manager.validateBackupZip() as ConfigBackupManager.BackupValidationResult.Valid).backup
        assertThat(manager.extractImportedConfig(validated)).isEqualTo(ImportConfigResult.INVALID_ARCHIVE)

        assertThat(File(filesDir, Constants.CONFIG_FILE).readText()).contains("live-folder")
        assertThat(File(filesDir, Constants.HTTPS_CERT_FILE).exists()).isTrue()
        assertThat(File(indexDbDir, "CURRENT").readText()).isEqualTo("live-db")
        assertThat(prefs.data[Constants.PREF_RUN_ON_WIFI]).isEqualTo(false)
        assertThat(File(filesDir, ConfigBackupManager.STAGING_DIR_NAME).exists()).isFalse()
    }

    /** Rollback: failure mid-swap restores all original files, HTTPS pair, index DB, and prefs. */
    @Test
    fun extractImportedConfig_midSwapMoveFailure_rollsBackAllFilesAndPrefs() {
        writeLiveFiles(indexDbContent = "original-db")
        prefs.data[Constants.PREF_RUN_ON_WIFI] = true
        prefs.data[Constants.PREF_APP_THEME] = "dark"

        val existingFolder = tempFolder.newFolder("synced").apply {
            File(this, ".stfolder").createNewFile()
        }
        val newPrefs = ConfigBackupManager.TypedSharedPrefsBackup(
            mapOf(Constants.PREF_RUN_ON_WIFI to ConfigBackupManager.TypedPrefValue.BoolValue(false)),
        )
        writeZipEntries(
            mapOf(
                Constants.CONFIG_FILE to validConfigXml("new-folder", existingFolder.absolutePath).toByteArray(),
                Constants.PUBLIC_KEY_FILE to VALID_CERT_PEM_B.toByteArray(),
                Constants.PRIVATE_KEY_FILE to VALID_KEY_PEM.toByteArray(),
                ConfigBackupManager.SHARED_PREFS_JSON_FILE to json.encodeToString(newPrefs).toByteArray(),
                "index-v2/CURRENT" to "new-db".toByteArray(),
            ),
        )

        val manager = createManager(
            movePath = { src, dst ->
                // Fail when installing the staged private key after config.xml was already moved in.
                if (src.parentFile?.name == ConfigBackupManager.STAGING_DIR_NAME &&
                    src.name == Constants.PRIVATE_KEY_FILE
                ) {
                    false
                } else {
                    dst.parentFile?.mkdirs()
                    src.renameTo(dst)
                }
            },
        )
        val validated = (manager.validateBackupZip() as ConfigBackupManager.BackupValidationResult.Valid).backup
        assertThat(manager.extractImportedConfig(validated)).isEqualTo(ImportConfigResult.IO_ERROR)

        assertThat(File(filesDir, Constants.CONFIG_FILE).readText()).contains("live-folder")
        assertThat(File(filesDir, Constants.PUBLIC_KEY_FILE).readText()).isEqualTo(VALID_CERT_PEM_A)
        assertThat(File(filesDir, Constants.HTTPS_CERT_FILE).readText()).isEqualTo(VALID_CERT_PEM_B)
        assertThat(File(indexDbDir, "CURRENT").readText()).isEqualTo("original-db")
        assertThat(prefs.data[Constants.PREF_RUN_ON_WIFI]).isEqualTo(true)
        assertThat(prefs.data[Constants.PREF_APP_THEME]).isEqualTo("dark")
        assertThat(File(filesDir, ConfigBackupManager.TXN_STATE_FILE).exists()).isFalse()
        assertThat(File(filesDir, ConfigBackupManager.BACKUP_DIR_NAME).exists()).isFalse()
        assertThat(File(filesDir, ConfigBackupManager.STAGING_DIR_NAME).exists()).isFalse()
    }

    /** Rollback: SharedPreferences commit returning false rolls back swapped files and prefs. */
    @Test
    fun extractImportedConfig_prefsCommitFailure_rollsBackFilesAndPrefs() {
        writeLiveFiles(indexDbContent = "original-db")
        prefs.data[Constants.PREF_RUN_ON_WIFI] = true

        val newPrefs = ConfigBackupManager.TypedSharedPrefsBackup(
            mapOf(Constants.PREF_RUN_ON_WIFI to ConfigBackupManager.TypedPrefValue.BoolValue(false)),
        )
        writeZipEntries(
            mapOf(
                Constants.CONFIG_FILE to validConfigXml("new-folder", "/nonexistent").toByteArray(),
                Constants.PUBLIC_KEY_FILE to VALID_CERT_PEM_B.toByteArray(),
                Constants.PRIVATE_KEY_FILE to VALID_KEY_PEM.toByteArray(),
                ConfigBackupManager.SHARED_PREFS_JSON_FILE to json.encodeToString(newPrefs).toByteArray(),
            ),
        )

        // Fail the first commit (import apply), succeed the second (rollback restore).
        prefs.failNextCommitCount = 1
        val manager = createManager()
        val validated = (manager.validateBackupZip() as ConfigBackupManager.BackupValidationResult.Valid).backup
        assertThat(manager.extractImportedConfig(validated)).isEqualTo(ImportConfigResult.IO_ERROR)

        assertThat(File(filesDir, Constants.CONFIG_FILE).readText()).contains("live-folder")
        assertThat(File(filesDir, Constants.HTTPS_CERT_FILE).exists()).isTrue()
        assertThat(File(indexDbDir, "CURRENT").readText()).isEqualTo("original-db")
        assertThat(prefs.data[Constants.PREF_RUN_ON_WIFI]).isEqualTo(true)
    }

    /** Crash recovery: SWAPPING marker with .import_backup restores live files and prev_prefs.json. */
    @Test
    fun recoverInterruptedImportIfNeeded_swappingState_restoresBackupAndCleansArtifacts() {
        // Simulate partial live state after crash mid-swap.
        writeLiveFiles(
            configXml = validConfigXml("partial-new", "/tmp"),
            certPem = VALID_CERT_PEM_B,
            httpsCertPem = null,
            httpsKeyPem = null,
            indexDbContent = "partial-db",
        )
        prefs.data[Constants.PREF_RUN_ON_WIFI] = false

        val backupDir = File(filesDir, ConfigBackupManager.BACKUP_DIR_NAME).apply { mkdirs() }
        File(backupDir, Constants.CONFIG_FILE).writeText(validConfigXml("orig-folder", "/orig"))
        File(backupDir, Constants.PUBLIC_KEY_FILE).writeText(VALID_CERT_PEM_A)
        File(backupDir, Constants.PRIVATE_KEY_FILE).writeText(VALID_KEY_PEM)
        File(backupDir, Constants.HTTPS_CERT_FILE).writeText(VALID_CERT_PEM_B)
        File(backupDir, Constants.HTTPS_KEY_FILE).writeText(VALID_KEY_PEM)
        File(backupDir, "index-v2").mkdirs()
        File(backupDir, "index-v2/CURRENT").writeText("orig-db")
        val prevPrefs = ConfigBackupManager.TypedSharedPrefsBackup(
            mapOf(
                Constants.PREF_RUN_ON_WIFI to ConfigBackupManager.TypedPrefValue.BoolValue(true),
                Constants.PREF_APP_THEME to ConfigBackupManager.TypedPrefValue.StringValue("-1"),
            ),
        )
        File(backupDir, ConfigBackupManager.PREV_PREFS_BACKUP_FILE)
            .writeText(json.encodeToString(prevPrefs))
        File(filesDir, ConfigBackupManager.TXN_STATE_FILE).writeText(ConfigBackupManager.TXN_STATE_SWAPPING)
        File(filesDir, ConfigBackupManager.STAGING_DIR_NAME).mkdirs()

        val manager = createManager()
        manager.recoverInterruptedImportIfNeeded()

        assertThat(File(filesDir, Constants.CONFIG_FILE).readText()).contains("orig-folder")
        assertThat(File(filesDir, Constants.PUBLIC_KEY_FILE).readText()).isEqualTo(VALID_CERT_PEM_A)
        assertThat(File(filesDir, Constants.HTTPS_CERT_FILE).readText()).isEqualTo(VALID_CERT_PEM_B)
        assertThat(File(indexDbDir, "CURRENT").readText()).isEqualTo("orig-db")
        assertThat(prefs.data[Constants.PREF_RUN_ON_WIFI]).isEqualTo(true)
        assertThat(prefs.data[Constants.PREF_APP_THEME]).isEqualTo("-1")
        assertThat(File(filesDir, ConfigBackupManager.TXN_STATE_FILE).exists()).isFalse()
        assertThat(backupDir.exists()).isFalse()
        assertThat(File(filesDir, ConfigBackupManager.STAGING_DIR_NAME).exists()).isFalse()
        verify { versioningCleanupManager.invalidatePendingForReplacedConfig() }
        verify { localConfig.notifyConfigReplaced() }
    }

    /** Security: Zip Slip entry (../../evil.txt) is rejected before extraction. */
    @Test
    fun validateBackupZip_zipSlipEntry_isRejectedFailClosed() {
        writeZipEntries(
            mapOf(
                Constants.CONFIG_FILE to validConfigXml("f", "/tmp").toByteArray(),
                Constants.PUBLIC_KEY_FILE to VALID_CERT_PEM_A.toByteArray(),
                Constants.PRIVATE_KEY_FILE to VALID_KEY_PEM.toByteArray(),
                "../../evil.txt" to "pwned".toByteArray(),
            ),
        )

        val manager = createManager()
        assertThat(manager.validateBackupZip()).isEqualTo(
            ConfigBackupManager.BackupValidationResult.Invalid(ImportConfigResult.INVALID_ARCHIVE),
        )
        assertThat(File(tempFolder.root, "evil.txt").exists()).isFalse()
    }

    /** #219: legacy v0 sharedpreferences.dat with Int PREF_APP_THEME is normalized to String. */
    @Test
    fun importConfig_legacyPrefsDatWithIntTheme_normalizesToString() {
        writeLiveFiles()
        writeZipEntries(
            mapOf(
                Constants.CONFIG_FILE to validConfigXml("legacy", "/nonexistent").toByteArray(),
                Constants.PUBLIC_KEY_FILE to VALID_CERT_PEM_A.toByteArray(),
                Constants.PRIVATE_KEY_FILE to VALID_KEY_PEM.toByteArray(),
                Constants.SHARED_PREFS_FILE to serializeLegacyPrefs(
                    mapOf(
                        Constants.PREF_APP_THEME to 2,
                        Constants.PREF_RUN_ON_MOBILE_DATA to true,
                    ),
                ),
            ),
        )

        val manager = createManager()
        val validated = (manager.validateBackupZip() as ConfigBackupManager.BackupValidationResult.Valid).backup
        assertThat(manager.extractImportedConfig(validated)).isEqualTo(ImportConfigResult.SUCCESS)
        assertThat(prefs.data[Constants.PREF_APP_THEME]).isEqualTo("2")
        assertThat(prefs.data[Constants.PREF_RUN_ON_MOBILE_DATA]).isEqualTo(true)
    }

    /** #219: corrupt legacy sharedpreferences.dat fails in staging without touching live files or prefs. */
    @Test
    fun importConfig_corruptLegacyPrefsDat_leavesLiveStateUntouched() {
        writeLiveFiles()
        prefs.data[Constants.PREF_RUN_ON_WIFI] = true
        writeZipEntries(
            mapOf(
                Constants.CONFIG_FILE to validConfigXml("new", "/tmp").toByteArray(),
                Constants.PUBLIC_KEY_FILE to VALID_CERT_PEM_A.toByteArray(),
                Constants.PRIVATE_KEY_FILE to VALID_KEY_PEM.toByteArray(),
                Constants.SHARED_PREFS_FILE to "not-a-java-serialized-stream".toByteArray(),
            ),
        )

        val manager = createManager()
        val validated = (manager.validateBackupZip() as ConfigBackupManager.BackupValidationResult.Valid).backup
        assertThat(manager.extractImportedConfig(validated)).isEqualTo(ImportConfigResult.INVALID_ARCHIVE)
        assertThat(File(filesDir, Constants.CONFIG_FILE).readText()).contains("live-folder")
        assertThat(prefs.data[Constants.PREF_RUN_ON_WIFI]).isEqualTo(true)
    }

    /** Schema versioning: v1 export writes backup-meta.json + typed sharedpreferences.json and round-trips cleanly. */
    @Test
    fun exportAndImport_schemaV1_roundTripsTypedPrefsWithoutObjectStream() {
        val syncedDir = tempFolder.newFolder("synced-v1").apply {
            File(this, ".stfolder").createNewFile()
        }
        writeLiveFiles(
            configXml = validConfigXml("v1-folder", syncedDir.absolutePath),
            indexDbContent = "v1-db",
        )
        prefs.data[Constants.PREF_RUN_ON_WIFI] = true
        prefs.data[Constants.PREF_MINIMUM_BATTERY_LEVEL] = 25
        prefs.data["custom_long"] = 1234567890123L
        prefs.data["custom_float"] = 3.5f
        prefs.data[Constants.PREF_WIFI_SSID_WHITELIST] = setOf("Home", "Work")
        prefs.data[Constants.PREF_LOCAL_DEVICE_ID] = "CACHE-SHOULD-NOT-EXPORT"
        prefs.data[Constants.PREF_BACKUP_PASSWORD] = "super-secret-password"

        val manager = createManager()
        assertThat(manager.exportConfigFiles()).isTrue()

        ZipFile(backupZip, "super-secret-password".toCharArray()).use { archive ->
            val names = archive.fileHeaders.map { it.fileName }
            assertThat(names).contains(ConfigBackupManager.BACKUP_META_FILE)
            assertThat(names).contains(ConfigBackupManager.SHARED_PREFS_JSON_FILE)
            assertThat(names).doesNotContain(Constants.SHARED_PREFS_FILE)
            val prefsHeader = archive.getFileHeader(ConfigBackupManager.SHARED_PREFS_JSON_FILE)
            val prefsJson = archive.getInputStream(prefsHeader).use { it.readBytes().toString(StandardCharsets.UTF_8) }
            assertThat(prefsJson).doesNotContain("super-secret-password")
            assertThat(prefsJson).doesNotContain(Constants.PREF_BACKUP_PASSWORD)
        }

        // Wipe live state & prefs and import back using the device's configured password.
        filesDir.listFiles()?.forEach { it.deleteRecursively() }
        prefs.data.clear()
        prefs.data[Constants.PREF_BACKUP_REL_PATH_TO_ZIP] = "backups/syncthing/config.zip"
        prefs.data[Constants.PREF_BACKUP_PASSWORD] = "super-secret-password"

        val validated = (manager.validateBackupZip() as ConfigBackupManager.BackupValidationResult.Valid).backup
        assertThat(validated.meta?.schemaVersion).isEqualTo(ConfigBackupManager.CURRENT_SCHEMA_VERSION)
        assertThat(manager.extractImportedConfig(validated)).isEqualTo(ImportConfigResult.SUCCESS)

        assertThat(File(filesDir, Constants.CONFIG_FILE).readText()).contains("v1-folder")
        assertThat(File(indexDbDir, "CURRENT").readText()).isEqualTo("v1-db")
        assertThat(prefs.data[Constants.PREF_RUN_ON_WIFI]).isEqualTo(true)
        assertThat(prefs.data[Constants.PREF_MINIMUM_BATTERY_LEVEL]).isEqualTo(25)
        assertThat(prefs.data["custom_long"]).isEqualTo(1234567890123L)
        assertThat(prefs.data["custom_float"]).isEqualTo(3.5f)
        assertThat(prefs.data[Constants.PREF_WIFI_SSID_WHITELIST]).isEqualTo(setOf("Home", "Work"))
        assertThat(prefs.data.containsKey(Constants.PREF_LOCAL_DEVICE_ID)).isFalse()
    }

    /** Schema versioning: backup with future schemaVersion is rejected before touching live files. */
    @Test
    fun validateBackupZip_futureSchemaVersion_isRejected() {
        writeLiveFiles()
        val futureMeta = ConfigBackupManager.BackupMeta(schemaVersion = 99)
        writeZipEntries(
            mapOf(
                Constants.CONFIG_FILE to validConfigXml("future", "/tmp").toByteArray(),
                Constants.PUBLIC_KEY_FILE to VALID_CERT_PEM_A.toByteArray(),
                Constants.PRIVATE_KEY_FILE to VALID_KEY_PEM.toByteArray(),
                ConfigBackupManager.BACKUP_META_FILE to json.encodeToString(futureMeta).toByteArray(),
            ),
        )

        val manager = createManager()
        assertThat(manager.validateBackupZip()).isEqualTo(
            ConfigBackupManager.BackupValidationResult.Invalid(ImportConfigResult.UNSUPPORTED_SCHEMA_VERSION),
        )
        assertThat(File(filesDir, Constants.CONFIG_FILE).readText()).contains("live-folder")
    }

    /** Reviewer #1: if rollback itself fails, .import_backup and .import_txn_state MUST stay on disk for retry. */
    @Test
    fun extractImportedConfig_rollbackMoveFailure_preservesBackupAndTxnMarker() {
        writeLiveFiles(indexDbContent = "original-db")
        prefs.data[Constants.PREF_RUN_ON_WIFI] = true

        writeZipEntries(
            mapOf(
                Constants.CONFIG_FILE to validConfigXml("new-folder", "/nonexistent").toByteArray(),
                Constants.PUBLIC_KEY_FILE to VALID_CERT_PEM_B.toByteArray(),
                Constants.PRIVATE_KEY_FILE to VALID_KEY_PEM.toByteArray(),
            ),
        )

        val manager = createManager(
            movePath = { src, dst ->
                when {
                    // Fail forward swap when installing staged private key.
                    src.parentFile?.name == ConfigBackupManager.STAGING_DIR_NAME &&
                        src.name == Constants.PRIVATE_KEY_FILE -> false
                    // Also fail rollback when restoring config.xml from .import_backup.
                    src.parentFile?.name == ConfigBackupManager.BACKUP_DIR_NAME &&
                        src.name == Constants.CONFIG_FILE -> false
                    else -> {
                        dst.parentFile?.mkdirs()
                        src.renameTo(dst)
                    }
                }
            },
        )
        val validated = (manager.validateBackupZip() as ConfigBackupManager.BackupValidationResult.Valid).backup
        assertThat(manager.extractImportedConfig(validated)).isEqualTo(ImportConfigResult.IO_ERROR)

        assertThat(File(filesDir, ConfigBackupManager.TXN_STATE_FILE).exists()).isTrue()
        assertThat(File(filesDir, ConfigBackupManager.BACKUP_DIR_NAME).isDirectory).isTrue()
        assertThat(
            File(File(filesDir, ConfigBackupManager.BACKUP_DIR_NAME), Constants.CONFIG_FILE).exists(),
        ).isTrue()
    }

    /** Reviewer #2: index-v2 containing only empty subdirs must not set includesIndexDb=true and break re-import. */
    @Test
    fun exportAndValidate_emptySubdirInIndexDb_remainsImportable() {
        writeLiveFiles(indexDbContent = null)
        File(indexDbDir, "empty-subdir").mkdirs()

        val manager = createManager()
        assertThat(manager.exportConfigFiles()).isTrue()

        val validated = (manager.validateBackupZip() as ConfigBackupManager.BackupValidationResult.Valid).backup
        assertThat(validated.meta?.includesIndexDb).isFalse()
    }

    /** Reviewer #4: entry like index-v2/../config.xml must not bypass whitelist/path validation. */
    @Test
    fun validateBackupZip_dotDotInsideAllowedPrefix_isRejected() {
        writeZipEntries(
            mapOf(
                Constants.CONFIG_FILE to validConfigXml("f", "/tmp").toByteArray(),
                Constants.PUBLIC_KEY_FILE to VALID_CERT_PEM_A.toByteArray(),
                Constants.PRIVATE_KEY_FILE to VALID_KEY_PEM.toByteArray(),
                "index-v2/../extra.txt" to "bypass".toByteArray(),
            ),
        )

        val manager = createManager()
        assertThat(manager.validateBackupZip()).isEqualTo(
            ConfigBackupManager.BackupValidationResult.Invalid(ImportConfigResult.INVALID_ARCHIVE),
        )
    }

    /** Reviewer #5: exportConfigFiles must fail and preserve existing backup zip if required live file is missing. */
    @Test
    fun exportConfigFiles_missingRequiredLiveFile_preservesExistingBackupZip() {
        backupZip.writeText("existing-good-backup")
        writeLiveFiles()
        File(filesDir, Constants.PRIVATE_KEY_FILE).delete()

        val manager = createManager()
        assertThat(manager.exportConfigFiles()).isFalse()
        assertThat(backupZip.readText()).isEqualTo("existing-good-backup")
    }

    /** Reviewer #6: folder path starting with ~ resolves to <externalStorage>/syncthing and preserves staged index-v2. */
    @Test
    fun extractImportedConfig_tildeFolderPathWithValidMarker_preservesStagedIndexDb() {
        val tildeFolder = File(externalDir, "syncthing/notes").apply {
            mkdirs()
            File(this, ".stfolder").createNewFile()
        }
        writeLiveFiles(indexDbContent = "old-db")
        writeZipEntries(
            mapOf(
                Constants.CONFIG_FILE to validConfigXml("notes", "~/notes").toByteArray(),
                Constants.PUBLIC_KEY_FILE to VALID_CERT_PEM_A.toByteArray(),
                Constants.PRIVATE_KEY_FILE to VALID_KEY_PEM.toByteArray(),
                "index-v2/CURRENT" to "preserved-db".toByteArray(),
            ),
        )

        val manager = createManager()
        val validated = (manager.validateBackupZip() as ConfigBackupManager.BackupValidationResult.Valid).backup
        assertThat(tildeFolder.isDirectory).isTrue()
        assertThat(manager.extractImportedConfig(validated)).isEqualTo(ImportConfigResult.SUCCESS)
        assertThat(File(indexDbDir, "CURRENT").readText()).isEqualTo("preserved-db")
    }

    /** Reviewer #7: legacy sharedpreferences.dat containing an unauthorized class must be rejected. */
    @Test
    fun importConfig_legacyPrefsDatWithUnauthorizedClass_isRejectedWithoutTouchingLiveState() {
        writeLiveFiles()
        prefs.data[Constants.PREF_RUN_ON_WIFI] = true

        val baos = ByteArrayOutputStream()
        ObjectOutputStream(baos).use { oos ->
            oos.writeObject(hashMapOf("bad" to java.util.Date()))
        }
        writeZipEntries(
            mapOf(
                Constants.CONFIG_FILE to validConfigXml("new", "/tmp").toByteArray(),
                Constants.PUBLIC_KEY_FILE to VALID_CERT_PEM_A.toByteArray(),
                Constants.PRIVATE_KEY_FILE to VALID_KEY_PEM.toByteArray(),
                Constants.SHARED_PREFS_FILE to baos.toByteArray(),
            ),
        )

        val manager = createManager()
        val validated = (manager.validateBackupZip() as ConfigBackupManager.BackupValidationResult.Valid).backup
        assertThat(manager.extractImportedConfig(validated)).isEqualTo(ImportConfigResult.INVALID_ARCHIVE)
        assertThat(File(filesDir, Constants.CONFIG_FILE).readText()).contains("live-folder")
        assertThat(prefs.data[Constants.PREF_RUN_ON_WIFI]).isEqualTo(true)
    }

    /** Reviewer #9: duplicate normalized file entries in archive must be rejected. */
    @Test
    fun validateBackupZip_duplicateEntry_isRejected() {
        backupZip.parentFile?.mkdirs()
        java.util.zip.ZipOutputStream(backupZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry(Constants.CONFIG_FILE))
            zos.write(validConfigXml("f", "/tmp").toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry(Constants.PUBLIC_KEY_FILE))
            zos.write(VALID_CERT_PEM_A.toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry(Constants.PRIVATE_KEY_FILE))
            zos.write(VALID_KEY_PEM.toByteArray())
            zos.closeEntry()
        }
        // Append a duplicate via zip4j isn't trivial, so test via a raw crafted ZipOutputStream isn't allowed;
        // verify our normalizeEntryName catches backslash/slash collisions using zip4j? Instead write two raw entries
        // with distinct raw names that normalize identically ("config.xml" and "./config.xml").
        backupZip.delete()
        java.util.zip.ZipOutputStream(backupZip.outputStream()).use { zos ->
            for ((name, bytes) in listOf(
                Constants.CONFIG_FILE to validConfigXml("good", "/tmp").toByteArray(),
                "./${Constants.CONFIG_FILE}" to validConfigXml("evil", "/tmp").toByteArray(),
                Constants.PUBLIC_KEY_FILE to VALID_CERT_PEM_A.toByteArray(),
                Constants.PRIVATE_KEY_FILE to VALID_KEY_PEM.toByteArray(),
            )) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }

        val manager = createManager()
        assertThat(manager.validateBackupZip()).isEqualTo(
            ConfigBackupManager.BackupValidationResult.Invalid(ImportConfigResult.INVALID_ARCHIVE),
        )
    }

    /** Reviewer #9: if backup zip changes between validateBackupZip() and extractImportedConfig(), abort safely. */
    @Test
    fun extractImportedConfig_archiveModifiedAfterValidation_isRejected() {
        writeLiveFiles()
        writeZipEntries(
            mapOf(
                Constants.CONFIG_FILE to validConfigXml("new", "/nonexistent").toByteArray(),
                Constants.PUBLIC_KEY_FILE to VALID_CERT_PEM_A.toByteArray(),
                Constants.PRIVATE_KEY_FILE to VALID_KEY_PEM.toByteArray(),
            ),
        )

        val manager = createManager()
        val validated = (manager.validateBackupZip() as ConfigBackupManager.BackupValidationResult.Valid).backup

        // Replace zip with different size after validation.
        writeZipEntries(
            mapOf(
                Constants.CONFIG_FILE to validConfigXml("tampered-folder-name", "/nonexistent").toByteArray(),
                Constants.PUBLIC_KEY_FILE to VALID_CERT_PEM_A.toByteArray(),
                Constants.PRIVATE_KEY_FILE to VALID_KEY_PEM.toByteArray(),
            ),
        )

        assertThat(manager.extractImportedConfig(validated)).isEqualTo(ImportConfigResult.INVALID_ARCHIVE)
        assertThat(File(filesDir, Constants.CONFIG_FILE).readText()).contains("live-folder")
    }

    /** #1: fast-path recoverInterruptedImportSyncIfNeeded() skips staging cleanup when no marker exists. */
    @Test
    fun recoverInterruptedImportSyncIfNeeded_fastPathSkipsStagingCleanupWhenNoMarker() {
        val staging = File(filesDir, ConfigBackupManager.STAGING_DIR_NAME).apply { mkdirs() }
        assertThat(File(filesDir, ConfigBackupManager.TXN_STATE_FILE).exists()).isFalse()

        val manager = createManager()
        manager.recoverInterruptedImportSyncIfNeeded()
        assertThat(staging.exists()).isTrue()

        manager.recoverInterruptedImportIfNeeded()
        assertThat(staging.exists()).isFalse()
    }

    /** #2: exact error codes for missing zip and password/encryption mismatch. */
    @Test
    fun validateBackupZip_returnsExactErrorCodesForMissingAndPasswordMismatch() {
        val manager = createManager()
        backupZip.delete()
        assertThat(manager.validateBackupZip()).isEqualTo(
            ConfigBackupManager.BackupValidationResult.Invalid(ImportConfigResult.ZIP_NOT_FOUND),
        )

        writeZipEntries(
            mapOf(
                Constants.CONFIG_FILE to validConfigXml("f", "/tmp").toByteArray(),
                Constants.PUBLIC_KEY_FILE to VALID_CERT_PEM_A.toByteArray(),
                Constants.PRIVATE_KEY_FILE to VALID_KEY_PEM.toByteArray(),
            ),
        )
        prefs.data[Constants.PREF_BACKUP_PASSWORD] = "some-password"
        assertThat(manager.validateBackupZip()).isEqualTo(
            ConfigBackupManager.BackupValidationResult.Invalid(
                ImportConfigResult.WRONG_PASSWORD_OR_ENCRYPTION,
            ),
        )

        writeLiveFiles()
        backupZip.delete()
        prefs.data[Constants.PREF_BACKUP_PASSWORD] = "correct-pass"
        assertThat(manager.exportConfigFiles()).isTrue()

        prefs.data[Constants.PREF_BACKUP_PASSWORD] = ""
        assertThat(manager.validateBackupZip()).isEqualTo(
            ConfigBackupManager.BackupValidationResult.Invalid(
                ImportConfigResult.WRONG_PASSWORD_OR_ENCRYPTION,
            ),
        )

        prefs.data[Constants.PREF_BACKUP_PASSWORD] = "wrong-pass"
        assertThat(manager.validateBackupZip()).isEqualTo(
            ConfigBackupManager.BackupValidationResult.Invalid(
                ImportConfigResult.WRONG_PASSWORD_OR_ENCRYPTION,
            ),
        )
    }

    private class InMemorySharedPreferences : SharedPreferences {
        val data = LinkedHashMap<String, Any?>()
        var failNextCommitCount = 0

        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? =
            if (key != null && data.containsKey(key)) data[key] as? String else defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            if (key != null && data.containsKey(key)) (data[key] as? Set<String>)?.toMutableSet() else defValues
        override fun getInt(key: String?, defValue: Int): Int =
            if (key != null && data.containsKey(key)) data[key] as Int else defValue
        override fun getLong(key: String?, defValue: Long): Long =
            if (key != null && data.containsKey(key)) data[key] as Long else defValue
        override fun getFloat(key: String?, defValue: Float): Float =
            if (key != null && data.containsKey(key)) data[key] as Float else defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            if (key != null && data.containsKey(key)) data[key] as Boolean else defValue
        override fun contains(key: String?): Boolean = key != null && data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private var clearAll = false
            private val removals = HashSet<String>()
            private val updates = LinkedHashMap<String, Any?>()

            override fun putString(key: String?, value: String?) = apply { if (key != null) updates[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) updates[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) updates[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) updates[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) updates[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) updates[key] = value }
            override fun remove(key: String?) = apply { if (key != null) { removals.add(key); updates.remove(key) } }
            override fun clear() = apply { clearAll = true }

            override fun commit(): Boolean {
                if (failNextCommitCount > 0) {
                    failNextCommitCount--
                    return false
                }
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                data.putAll(updates)
                return true
            }

            override fun apply() {
                commit()
            }
        }
    }

    companion object {
        // Two distinct minimal self-signed X.509 PEM certificates for testing.
        private val VALID_CERT_PEM_A: String = """
            -----BEGIN CERTIFICATE-----
            MIICwzCCAaugAwIBAgIIAUOjjNXeOScwDQYJKoZIhvcNAQEMBQAwEDEOMAwGA1UE
            AxMFQ2VydEEwHhcNMjcwMTAyMDY0NjMwWhcNMzYxMjMwMDY0NjMwWjAQMQ4wDAYD
            VQQDEwVDZXJ0QTCCASIwDQYJKoZIhvcNAQEBBQADggEPADCCAQoCggEBAOnw7cZp
            dqM1RvOE0wmU/6nNW3b8HKerShU70SH1eloYaSNVQ/hrJpJ5QbiYTCQuy4CRnL6b
            69tbS9NxifBmImri+OSWP85egdEs9Nu04AHTA5qSOuDjChShbgElQ0EkMCoZlRCV
            0KNJfIQoWXDZdGKN9o8nssQm+AEDsqTlTUVCa92ryTTrvShNp2HFAdUio1aaXBKA
            gyP6NLEB/EqM6pW9ah4bveEWTsXaPZus3wLHCmjBdwxwj3ksuC/PsqGu+KLlbEr1
            qzYV8DyTenL/8ytDY8X2divUlt43BgpmktSpVmwuXfn/IugirxDqZeMBLApbR6d7
            EAJA8ZVcWqeA7nUCAwEAAaMhMB8wHQYDVR0OBBYEFPnApiiPKp78aFPQdHkKCWzq
            nIagMA0GCSqGSIb3DQEBDAUAA4IBAQBepRZLzCrc5SWT10CWAiaUvVoxaaWnfwdS
            4kFsQAdw4ywE+pAfpq0acLEW66EVQHDuYB/IYm9OZQDV9jEjezQ2HFAP5HzmpCMW
            fBW2UuRGpzzJExLWg2Cy8f5EOuxMSa2WG/6kmLJ9zU9lgF+wxOvt9fiA5gMuUwjb
            JgtDuxefnNGqTiufzsRvwVZ1FnPRPVBcvzeWjeW8AdZw/67WCabjwHmG/LtbLlL9
            KpFhV+6E4aEx6xnjVn3kETfHm5yejWi2N4VTufM8AN8Ya/9mphRpDvNvGrDbVjpd
            cMxcMr7nsYmzPxMQPJvULH2M4DHpa2idnVJ2VapkYQuGYBmaAhZ6
            -----END CERTIFICATE-----
        """.trimIndent() + "\n"

        private val VALID_CERT_PEM_B: String = """
            -----BEGIN CERTIFICATE-----
            MIICxDCCAaygAwIBAgIJALc/12jzD6cPMA0GCSqGSIb3DQEBDAUAMBAxDjAMBgNV
            BAMTBUNlcnRCMB4XDTI3MDEwMjA2NDYzMVoXDTM2MTIzMDA2NDYzMVowEDEOMAwG
            A1UEAxMFQ2VydEIwggEiMA0GCSqGSIb3DQEBAQUAA4IBDwAwggEKAoIBAQCB/kKM
            3Da019KwHbcOoEhk2BY72ojRlfGjTvwI+7xlGbyhnBv3Htpa2RZEmkfo0/eo6OqT
            TOCE40HGfCf+46ElujP0MjyIxNkDiXkHNYjnJ6+21JEUDyDfT+1I34FpkXw5yOjR
            2Vg4mSQbMgfeLO9koY9eeZPz8YNT3I+kuVPdU5/AZVLUB6rLpY+YbJnlhl3AL9ZL
            wnYK1PyrDloCfjUWQzDbw5/SP/FNk7F3TvFX3KqDgBCS79LzOVHcivu4ai+CV4PA
            nCX2CdBlf8PmmnkLhdw0iAbNMXYOiN+TkNgbKspCyjb8KDQpzph3Hwx2+/Fc9ww4
            OwQUblFxSbWNcLvRAgMBAAGjITAfMB0GA1UdDgQWBBTLJpR1w2Wuuag/+N+cK35s
            gkRKfzANBgkqhkiG9w0BAQwFAAOCAQEAajfkpTlqI1ogEJP6ASKciFJ8lcJgSAxk
            MX73B5bFjB5YHF5GmcOGl77A0tN3YEv54SNio5r6bLorCYmPfSG+FqUNzdU51qI8
            i93iqTfvzie0tk2BBr2cBa7722GwS/hQihKUY7tcnLtSoOiJwC4G8EVjocTpqyIR
            4NeoqU/lqzXuK1JLy6HrpeTMh8jgihsdJUxjOrXOMPSmqkFRIx+FPlvFUoatdHSq
            4DVdxeeUr37THK846pX2dkwjbh/BwbRBXM51AYS6u+WgDNgT/5qpFVj+7xJDecyl
            kz3Jb6lCGBwiv8U3nXznzJqnj+uxnEMPsvNBtIcaJKJVMIxZQixLbg==
            -----END CERTIFICATE-----
        """.trimIndent() + "\n"

        private const val VALID_KEY_PEM =
            "-----BEGIN PRIVATE KEY-----\nMIIBVQIBADANBgkqhkiG9w0BAQEFAASCAT8wggE7AgEAAkEA\n-----END PRIVATE KEY-----\n"
    }
}
