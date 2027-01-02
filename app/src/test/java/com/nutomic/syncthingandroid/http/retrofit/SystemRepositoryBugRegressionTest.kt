package com.nutomic.syncthingandroid.http.retrofit

import android.content.SharedPreferences
import android.util.Log
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingClusterApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingConfigApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingDbApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingSystemApi
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class SystemRepositoryBugRegressionTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private val connectionState =
        MutableStateFlow<SyncthingConnectionState>(SyncthingConnectionState.Offline.Disabled)
    private lateinit var clientHolder: SyncthingClientHolder
    private lateinit var preferences: SharedPreferences

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        mockkStatic(Log::class)
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0

        clientHolder = mockk()
        every { clientHolder.connectionState } returns connectionState
        every { clientHolder.onlineOrNull } answers {
            connectionState.value as? SyncthingConnectionState.Online
        }
        preferences = mockk(relaxed = true)
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
        Dispatchers.resetMain()
    }

    private fun onlineState(systemApi: SyncthingSystemApi) =
        SyncthingConnectionState.Online(
            configApi = mockk<SyncthingConfigApi>(relaxed = true),
            dbApi = mockk<SyncthingDbApi>(relaxed = true),
            systemApi = systemApi,
            clusterApi = mockk<SyncthingClusterApi>(relaxed = true),
        )

    /**
     * Verifies fix for legacy `RestApi.downloadSupportBundle` bug where binary ZIP data went
     * through Volley `StringRequest` + `ISO_8859_1` re-encoding. Raw bytes including `0x80..0xFF`
     * must be preserved verbatim.
     */
    @Test
    fun downloadSupportBundle_preservesRawBinaryBytes() = runTest(testDispatcher) {
        val rawZipBytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00, 0x7F, 0x80.toByte(), 0xFF.toByte())
        val systemApi = mockk<SyncthingSystemApi>()
        coEvery { systemApi.getSupportBundle() } returns
            rawZipBytes.toResponseBody("application/zip".toMediaType())

        connectionState.value = onlineState(systemApi)
        val repo =
            SystemRepository(
                clientHolder = clientHolder,
                appScope = backgroundScope,
                preferences = preferences,
                ioDispatcher = testDispatcher,
            )

        val target = File(tempFolder.root, "bundle.zip")
        val ok = repo.downloadSupportBundle(target)

        assertThat(ok).isTrue()
        assertThat(target.readBytes()).isEqualTo(rawZipBytes)
        assertThat(tempFolder.root.listFiles().orEmpty().filter { it.name.endsWith(".tmp") })
            .isEmpty()
    }

    /**
     * Verifies fix for legacy `RestApi.downloadSupportBundle` bug where network errors were
     * swallowed (`error -> {}`) leaving the UI stuck in DOWNLOADING. Errors must return `false`
     * and clean up any partial temp file.
     */
    @Test
    fun downloadSupportBundle_onError_returnsFalseAndCleansTempFile() = runTest(testDispatcher) {
        val systemApi = mockk<SyncthingSystemApi>()
        coEvery { systemApi.getSupportBundle() } throws IOException("boom")

        connectionState.value = onlineState(systemApi)
        val repo =
            SystemRepository(
                clientHolder = clientHolder,
                appScope = backgroundScope,
                preferences = preferences,
                ioDispatcher = testDispatcher,
            )

        val target = File(tempFolder.root, "bundle.zip")
        val ok = repo.downloadSupportBundle(target)

        assertThat(ok).isFalse()
        assertThat(target.exists()).isFalse()
        assertThat(tempFolder.root.listFiles().orEmpty().filter { it.name.endsWith(".tmp") })
            .isEmpty()
    }
}
