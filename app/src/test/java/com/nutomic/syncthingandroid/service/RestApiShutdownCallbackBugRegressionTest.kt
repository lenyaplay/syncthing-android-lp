package com.nutomic.syncthingandroid.service

import android.content.SharedPreferences
import android.util.Log
import androidx.preference.PreferenceManager
import com.android.volley.RequestQueue
import com.nutomic.syncthingandroid.DaggerComponent
import com.nutomic.syncthingandroid.SyncthingApp
import com.nutomic.syncthingandroid.http.retrofit.SyncStatusRepository
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder
import com.nutomic.syncthingandroid.http.retrofit.SyncthingConnectionState
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderStatusDto
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingApiBridge
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingClusterApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingConfigApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingDbApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingSystemApi
import com.nutomic.syncthingandroid.model.CachedFolderStatus
import com.nutomic.syncthingandroid.model.FolderStatus
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.net.URL
import java.util.AbstractMap.SimpleEntry

class RestApiShutdownCallbackBugRegressionTest {

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.v(any(), any<String>()) } returns 0
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        mockkStatic(PreferenceManager::class)
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
        unmockkStatic(PreferenceManager::class)
    }

    private fun newOnlineState(): SyncthingConnectionState.Online =
        SyncthingConnectionState.Online(
            configApi = mockk<SyncthingConfigApi>(relaxed = true),
            dbApi = mockk<SyncthingDbApi>(relaxed = true),
            systemApi = mockk<SyncthingSystemApi>(relaxed = true),
            clusterApi = mockk<SyncthingClusterApi>(relaxed = true),
        )

    private fun createRestApi(
        connectionState: MutableStateFlow<SyncthingConnectionState>,
        syncStatusRepo: SyncStatusRepository,
        apiBridge: SyncthingApiBridge,
    ): RestApi {
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getBoolean(any(), any()) } returns false
        every { PreferenceManager.getDefaultSharedPreferences(any()) } returns prefs

        val clientHolder = mockk<SyncthingClientHolder>()
        every { clientHolder.connectionState } returns connectionState
        every { clientHolder.onlineOrNull } answers {
            connectionState.value as? SyncthingConnectionState.Online
        }

        val app = mockk<SyncthingApp>(relaxed = true)
        val component = mockk<DaggerComponent>(relaxed = true)
        every { app.applicationContext } returns app
        every { app.component() } returns component
        every { component.inject(any<RestApi>()) } answers {
            val api = firstArg<RestApi>()
            api.mVolleyQueue = mockk<RequestQueue>(relaxed = true)
            api.syncthingClientHolder = clientHolder
            api.apiBridge = apiBridge
            api.mSyncStatusRepository = syncStatusRepo
            api.mConfigSyncer = mockk(relaxed = true)
        }

        return RestApi(app, URL("http://127.0.0.1:8384"), "key") {}
    }

    /**
     * Guards Review Bug #3 (session switch): a late `getFolderStatus` callback issued under
     * `Online(A)` must not overwrite the `@Singleton` `SyncStatusRepository` after switching to
     * `Online(B)`.
     */
    @Test
    fun getFolderStatus_lateCallbackAfterSessionSwitch_doesNotMutateSyncStatusRepository() {
        val connectionState = MutableStateFlow<SyncthingConnectionState>(newOnlineState())
        val syncStatusRepo = mockk<SyncStatusRepository>(relaxed = true)
        every { syncStatusRepo.getFolderStatus("f1") } returns
            SimpleEntry(FolderStatus(), CachedFolderStatus())

        val onSuccessSlot = slot<(FolderStatusDto, FolderConfigDto) -> Unit>()
        val apiBridge = mockk<SyncthingApiBridge>()
        every {
            apiBridge.getFolderStatusWithConfig(
                eq("f1"),
                any(),
                any(),
                capture(onSuccessSlot),
                any(),
            )
        } returns Unit

        val restApi = createRestApi(connectionState, syncStatusRepo, apiBridge)
        restApi.getFolderStatus("f1")

        // Switch to Online(B) before Online(A)'s callback returns.
        connectionState.value = newOnlineState()

        onSuccessSlot.captured.invoke(
            FolderStatusDto(state = "idle", stateChanged = "2027-01-01T00:00:00Z"),
            FolderConfigDto(id = "f1", path = "/storage/f1", type = "sendreceive"),
        )

        verify(exactly = 0) {
            syncStatusRepo.setLocalFolderStatus(any(), any<Boolean>(), any())
        }
    }

    /**
     * Guards Review Bug #3 (`hasShutdown`): a late `getFolderStatus` callback after `RestApi`
     * marks itself shut down (even if `connectionState` is still `Online(A)`) must not mutate
     * the `@Singleton` `SyncStatusRepository`.
     */
    @Test
    fun getFolderStatus_lateCallbackAfterHasShutdown_doesNotMutateSyncStatusRepository() {
        val connectionState = MutableStateFlow<SyncthingConnectionState>(newOnlineState())
        val syncStatusRepo = mockk<SyncStatusRepository>(relaxed = true)
        every { syncStatusRepo.getFolderStatus("f1") } returns
            SimpleEntry(FolderStatus(), CachedFolderStatus())

        val onSuccessSlot = slot<(FolderStatusDto, FolderConfigDto) -> Unit>()
        val apiBridge = mockk<SyncthingApiBridge>()
        every {
            apiBridge.getFolderStatusWithConfig(
                eq("f1"),
                any(),
                any(),
                capture(onSuccessSlot),
                any(),
            )
        } returns Unit

        val restApi = createRestApi(connectionState, syncStatusRepo, apiBridge)
        restApi.getFolderStatus("f1")

        // Set hasShutdown directly to avoid Volley PostRequest static initialization on pure JVM.
        val hasShutdownField = RestApi::class.java.getDeclaredField("hasShutdown")
        hasShutdownField.isAccessible = true
        hasShutdownField.set(restApi, true)

        onSuccessSlot.captured.invoke(
            FolderStatusDto(state = "idle", stateChanged = "2027-01-01T00:00:00Z"),
            FolderConfigDto(id = "f1", path = "/storage/f1", type = "sendreceive"),
        )

        verify(exactly = 0) {
            syncStatusRepo.setLocalFolderStatus(any(), any<Boolean>(), any())
        }
    }
}
