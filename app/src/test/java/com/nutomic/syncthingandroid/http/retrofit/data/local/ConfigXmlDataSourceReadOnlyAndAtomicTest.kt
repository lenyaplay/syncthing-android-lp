package com.nutomic.syncthingandroid.http.retrofit.data.local

import android.content.Context
import android.content.SharedPreferences
import android.text.TextUtils
import android.util.Log
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchOptionsConfigDto
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.util.ConfigXml
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class ConfigXmlDataSourceReadOnlyAndAtomicTest {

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

        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getBoolean(any(), any()) } answers { secondArg() }
        every { prefs.getString(any(), any()) } answers { secondArg() }

        context = mockk(relaxed = true)
        every { context.filesDir } returns tempFolder.root
        every { context.packageName } returns "com.nutomic.syncthingandroid.test"
        every { context.getSharedPreferences(any(), any()) } returns prefs

        val configFile = Constants.getConfigFile(context)
        configFile.parentFile?.mkdirs()
        configFile.writeText(MINIMAL_CONFIG_XML, Charsets.UTF_8)
    }

    @After
    fun tearDown() {
        unmockkStatic(TextUtils::class)
        unmockkStatic(Log::class)
    }

    /** Verifies S2-Bug4: read operations invoke openReadOnlyConfig and never rewrite config.xml. */
    @Test
    fun read_usesReadOnlyConfigLoader() = runTest {
        val configFile = Constants.getConfigFile(context)
        val original = configFile.readText(Charsets.UTF_8)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val rwCalls = AtomicInteger(0)
        val roCalls = AtomicInteger(0)
        val ds =
            ConfigXmlDataSource(
                openConfig = {
                    rwCalls.incrementAndGet()
                    ConfigXml(context).apply { loadConfig() }
                },
                ioDispatcher = dispatcher,
                openReadOnlyConfig = {
                    roCalls.incrementAndGet()
                    ConfigXml(context).apply { loadConfigReadOnly() }
                },
            )

        val result = ds.getOptions()

        assertThat(result.isSuccess).isTrue()
        assertThat(roCalls.get()).isEqualTo(1)
        assertThat(rwCalls.get()).isEqualTo(0)
        assertThat(configFile.readText(Charsets.UTF_8)).isEqualTo(original)
    }

    /** Verifies P1-Bug2: mutate acquires ConfigXml.FILE_LOCK before invoking openConfig(). */
    @Test
    fun mutate_acquiresFileLockBeforeOpenConfig() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var heldBeforeOpenConfig = false
        val ds =
            ConfigXmlDataSource(
                openConfig = {
                    // FILE_LOCK must already be acquired by mutate() before loadConfig() runs.
                    heldBeforeOpenConfig = Thread.holdsLock(ConfigXml.FILE_LOCK)
                    ConfigXml(context).apply { loadConfigReadOnly() }
                },
                ioDispatcher = dispatcher,
            )

        val result = ds.patchOptions(PatchOptionsConfigDto(localAnnounceEnabled = false))

        assertThat(result.isSuccess).isTrue()
        assertThat(heldBeforeOpenConfig).isTrue()
    }

    /** Verifies S2-Bug7: saveChangesOrThrow fails loudly when config.xml cannot be written. */
    @Test
    fun saveChangesOrThrow_whenConfigNotWritable_throwsAndLeavesOriginalIntact() {
        val configFile = Constants.getConfigFile(context)
        val original = configFile.readText(Charsets.UTF_8)
        val configXml = ConfigXml(context).apply { loadConfigReadOnly() }
        configXml.patchOptions(PatchOptionsConfigDto(localAnnounceEnabled = false))
        configFile.setReadOnly()
        try {
            var caught: IOException? = null
            try {
                configXml.saveChangesOrThrow()
            } catch (e: IOException) {
                caught = e
            }
            assertThat(caught).isNotNull()
            assertThat(configFile.readText(Charsets.UTF_8)).isEqualTo(original)
            assertThat(Constants.getConfigTempFile(context).exists()).isFalse()
        } finally {
            configFile.setWritable(true)
        }
    }

    /** Verifies S2-Bug7: mutate returns Result.failure when saveChangesOrThrow throws. */
    @Test
    fun mutate_whenSaveChangesThrows_returnsFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val configFile = Constants.getConfigFile(context)
        configFile.setReadOnly()
        try {
            val ds =
                ConfigXmlDataSource(
                    openConfig = { ConfigXml(context).apply { loadConfigReadOnly() } },
                    ioDispatcher = dispatcher,
                )

            val result = ds.patchOptions(PatchOptionsConfigDto(localAnnounceEnabled = false))

            assertThat(result.isFailure).isTrue()
            assertThat(result.exceptionOrNull()).isInstanceOf(IOException::class.java)
        } finally {
            configFile.setWritable(true)
        }
    }

    companion object {
        private val MINIMAL_CONFIG_XML =
            """
            <configuration version="37">
                <gui enabled="true" tls="false">
                    <address>127.0.0.1:8384</address>
                    <apikey>test-key</apikey>
                </gui>
                <options>
                    <localAnnounceEnabled>true</localAnnounceEnabled>
                </options>
            </configuration>
            """
                .trimIndent()
    }
}
