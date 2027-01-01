package com.nutomic.syncthingandroid.http.retrofit.data.local

import android.content.Context
import android.content.SharedPreferences
import android.text.TextUtils
import android.util.Log
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.http.retrofit.data.dto.CreateDeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.CreateFolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.IgnoredFolderDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.toDeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.toFolderConfigDto
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.util.ConfigXml
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ConfigXmlDataSourceDeviceTest {

    @Rule @JvmField val tempFolder = TemporaryFolder()

    private lateinit var context: Context

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.v(any(), any<String>()) } returns 0
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0

        mockkStatic(TextUtils::class)
        every { TextUtils.isEmpty(any()) } answers {
            val s = firstArg<CharSequence?>()
            s == null || s.isEmpty()
        }

        // Leave PREF_LOCAL_DEVICE_ID empty so any accidental call to getLocalDeviceIDfromPref()
        // would try to instantiate SyncthingRunnable and fail immediately.
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getBoolean(any(), any()) } answers { secondArg() }
        every { prefs.getString(any(), any()) } answers { secondArg() }

        context = mockk(relaxed = true)
        every { context.filesDir } returns tempFolder.root
        every { context.packageName } returns "com.nutomic.syncthingandroid.test"
        every { context.getSharedPreferences(any(), any()) } returns prefs

        val configFile = Constants.getConfigFile(context)
        configFile.parentFile?.mkdirs()
        configFile.writeText(BASE_CONFIG_XML, Charsets.UTF_8)
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
        unmockkStatic(TextUtils::class)
    }

    private fun createDataSource(dispatcher: CoroutineDispatcher) =
        ConfigXmlDataSource(
            openConfig = { ConfigXml(context).apply { loadConfig() } },
            ioDispatcher = dispatcher,
        )

    @Test
    fun getDevices_doesNotInvokeNativeBinaryWhenLocalDeviceIdPrefIsEmpty() = runTest {
        val dataSource = createDataSource(StandardTestDispatcher(testScheduler))

        val devices = dataSource.getDevices().getOrThrow()

        assertThat(devices.map { it.deviceID }).containsExactly("LOCAL-1", "REMOTE-1")
    }

    @Test
    fun updateDevice_persistsIgnoredFoldersAndSkipIntroductionRemovalsAttribute() = runTest {
        val dataSource = createDataSource(StandardTestDispatcher(testScheduler))
        val existing = dataSource.getDevices().getOrThrow().first { it.deviceID == "REMOTE-1" }
        assertThat(existing.skipIntroductionRemovals).isTrue()
        assertThat(existing.ignoredFolders).hasSize(1)

        val updated =
            existing.copy(
                name = "Renamed",
                skipIntroductionRemovals = true,
                ignoredFolders =
                    listOf(
                        IgnoredFolderDto(
                            id = "new-ignored",
                            label = "Secret",
                            time = "2026-12-30T12:00:00Z",
                        ),
                    ),
            )
        assertThat(dataSource.updateDevice(updated).isSuccess).isTrue()

        val rawXml = Constants.getConfigFile(context).readText(Charsets.UTF_8)
        assertThat(rawXml).contains("""skipIntroductionRemovals="true"""")
        assertThat(rawXml).doesNotContain("<skipIntroductionRemovals>")
        assertThat(rawXml).contains("""id="new-ignored"""")
        assertThat(rawXml).doesNotContain("""id="old-ignored"""")

        val reloaded = dataSource.getDevices().getOrThrow().first { it.deviceID == "REMOTE-1" }
        assertThat(reloaded.name).isEqualTo("Renamed")
        assertThat(reloaded.skipIntroductionRemovals).isTrue()
        assertThat(reloaded.ignoredFolders)
            .containsExactly(
                IgnoredFolderDto(
                    id = "new-ignored",
                    label = "Secret",
                    time = "2026-12-30T12:00:00Z",
                ),
            )
    }

    @Test
    fun updateDevice_cleansLegacySkipIntroductionRemovalsChildElement() = runTest {
        val noAttrXml =
            BASE_CONFIG_XML.replace(""" skipIntroductionRemovals="true"""", "")
                .replace(
                    "<ignoredFolder ",
                    "<skipIntroductionRemovals>true</skipIntroductionRemovals>\n<ignoredFolder ",
                )
        Constants.getConfigFile(context).writeText(noAttrXml, Charsets.UTF_8)

        val dataSource = createDataSource(StandardTestDispatcher(testScheduler))
        val fallbackRead = dataSource.getDevices().getOrThrow().first { it.deviceID == "REMOTE-1" }
        assertThat(fallbackRead.skipIntroductionRemovals).isTrue()

        assertThat(dataSource.updateDevice(fallbackRead.copy(skipIntroductionRemovals = true)).isSuccess)
            .isTrue()
        val rawXml = Constants.getConfigFile(context).readText(Charsets.UTF_8)
        assertThat(rawXml).contains("""skipIntroductionRemovals="true"""")
        assertThat(rawXml).doesNotContain("<skipIntroductionRemovals>")
    }

    @Test
    fun getDevices_blankCompressionFallsBackToMetadata() = runTest {
        val blankCompressionXml =
            BASE_CONFIG_XML.replaceFirst("""compression="metadata"""", """compression="   """")
        Constants.getConfigFile(context).writeText(blankCompressionXml, Charsets.UTF_8)

        val dataSource = createDataSource(StandardTestDispatcher(testScheduler))
        val devices = dataSource.getDevices().getOrThrow()

        assertThat(devices.first { it.deviceID == "LOCAL-1" }.compression).isEqualTo("metadata")
    }

    @Test
    fun createDeviceConfigDto_toDeviceConfigDto_ignoresBlankCompression() {
        val create =
            CreateDeviceConfigDto(
                deviceID = "DEV-NEW",
                compression = "   ",
            )

        assertThat(create.toDeviceConfigDto().compression).isEqualTo("metadata")
    }

    @Test
    fun createFolderConfigDto_toFolderConfigDto_normalizesBlankTypeAndOrder() {
        val create =
            CreateFolderConfigDto(
                id = "folder-new",
                path = "/storage/folder",
                type = "   ",
                order = "",
            )

        val dto = create.toFolderConfigDto()
        assertThat(dto.type).isEqualTo("sendreceive")
        assertThat(dto.order).isEqualTo("random")
    }

    companion object {
        private val BASE_CONFIG_XML =
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <configuration version="37">
                <folder id="default" label="Default" path="/storage/emulated/0/Sync" type="sendreceive" rescanIntervalS="3600" fsWatcherEnabled="true" fsWatcherDelayS="10" ignorePerms="true" autoNormalize="true">
                    <device id="LOCAL-1" introducedBy=""></device>
                    <device id="REMOTE-1" introducedBy=""></device>
                    <minDiskFree unit="%">1</minDiskFree>
                    <versioning>
                        <cleanupIntervalS>3600</cleanupIntervalS>
                    </versioning>
                    <hashers>1</hashers>
                </folder>
                <device id="LOCAL-1" name="LocalPhone" compression="metadata" introducer="false" skipIntroductionRemovals="false" introducedBy="">
                    <address>dynamic</address>
                    <paused>false</paused>
                    <autoAcceptFolders>false</autoAcceptFolders>
                    <maxSendKbps>0</maxSendKbps>
                    <maxRecvKbps>0</maxRecvKbps>
                    <maxRequestKiB>0</maxRequestKiB>
                    <untrusted>false</untrusted>
                    <remoteGUIPort>0</remoteGUIPort>
                </device>
                <device id="REMOTE-1" name="RemotePC" compression="metadata" introducer="false" skipIntroductionRemovals="true" introducedBy="">
                    <address>dynamic</address>
                    <paused>false</paused>
                    <autoAcceptFolders>false</autoAcceptFolders>
                    <maxSendKbps>0</maxSendKbps>
                    <maxRecvKbps>0</maxRecvKbps>
                    <maxRequestKiB>0</maxRequestKiB>
                    <untrusted>false</untrusted>
                    <remoteGUIPort>0</remoteGUIPort>
                    <ignoredFolder time="2025-01-01T00:00:00Z" id="old-ignored" label="Old"></ignoredFolder>
                </device>
                <gui enabled="true" tls="true">
                    <address>127.0.0.1:8384</address>
                    <apikey>test-key</apikey>
                </gui>
                <options>
                    <listenAddress>default</listenAddress>
                    <startBrowser>false</startBrowser>
                </options>
            </configuration>
            """
                .trimIndent()
    }
}
