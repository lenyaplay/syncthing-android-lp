package com.nutomic.syncthingandroid.http.retrofit

import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchFolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchOptionsConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchVersioningDto
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingClusterApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingConfigApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingDbApi
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingSystemApi
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class IgnoredConfigBugRegressionTest {
    private val json = NetworkModule().provideJson()
    private val connectionState =
        MutableStateFlow<SyncthingConnectionState>(SyncthingConnectionState.Offline.Disabled)
    private lateinit var clientHolder: SyncthingClientHolder
    private lateinit var configApi: SyncthingConfigApi
    private lateinit var localConfig: LocalConfigDataSource

    @Before
    fun setUp() {
        configApi = mockk(relaxed = true)
        localConfig = mockk(relaxed = true)
        every { localConfig.configReplaced } returns emptyFlow()
        clientHolder = mockk()
        every { clientHolder.connectionState } returns connectionState
        every { clientHolder.onlineOrNull } answers {
            connectionState.value as? SyncthingConnectionState.Online
        }
        connectionState.value =
            SyncthingConnectionState.Online(
                configApi = configApi,
                dbApi = mockk<SyncthingDbApi>(relaxed = true),
                systemApi = mockk<SyncthingSystemApi>(relaxed = true),
                clusterApi = mockk<SyncthingClusterApi>(relaxed = true),
            )
    }

    /**
     * Verifies BUG-1: concurrent `ignoreDevice` (`PUT /rest/config`) and `ignoreFolder`
     * (`PATCH /rest/config/devices/{id}`) are serialized via the shared [RawConfigMutator] lock so
     * the full-config PUT cannot overwrite a concurrent PATCH with a stale snapshot.
     */
    @Test
    fun ignoreDevice_and_ignoreFolder_areSerializedBySharedRawConfigMutator() = runTest {
        val rawConfigMutator = RawConfigMutator(clientHolder, backgroundScope)
        val ignoredRepo =
            IgnoredConfigRepository(
                rawConfigMutator = rawConfigMutator,
                json = json,
                appScope = backgroundScope,
                nowIso = { "2027-01-01T00:00:00.000Z" },
            )

        val getConfigGate = CompletableDeferred<Unit>()
        var serverConfig =
            buildJsonObject {
                put(
                    "devices",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("deviceID", "DEV-X")
                                put("ignoredFolders", JsonArray(emptyList()))
                            },
                        )
                    },
                )
                put("remoteIgnoredDevices", JsonArray(emptyList()))
            }

        coEvery { configApi.getConfig() } coAnswers {
            getConfigGate.await()
            serverConfig
        }
        coEvery { configApi.replaceConfig(any()) } coAnswers {
            serverConfig = firstArg()
        }
        coEvery { configApi.getDevice("DEV-X") } returns DeviceConfigDto(deviceID = "DEV-X")
        coEvery { configApi.patchDevice(eq("DEV-X"), any()) } coAnswers {
            val patch = secondArg<com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchDeviceConfigDto>()
            val ignored = patch.ignoredFolders.orEmpty()
            serverConfig =
                buildJsonObject {
                    put(
                        "devices",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("deviceID", "DEV-X")
                                    put(
                                        "ignoredFolders",
                                        buildJsonArray {
                                            ignored.forEach { f ->
                                                add(
                                                    buildJsonObject {
                                                        put("id", f.id)
                                                        put("label", f.label)
                                                        put("time", f.time)
                                                    },
                                                )
                                            }
                                        },
                                    )
                                },
                            )
                        },
                    )
                    put(
                        "remoteIgnoredDevices",
                        serverConfig["remoteIgnoredDevices"] ?: JsonArray(emptyList()),
                    )
                }
        }

        val ignoreDeviceJob = async { ignoredRepo.ignoreDevice("DEV-1", "Phone", "dynamic") }
        runCurrent()
        val ignoreFolderJob = async { ignoredRepo.ignoreFolder("DEV-X", "F-1", "Photos") }
        runCurrent()

        // While ignoreDevice holds RawConfigMutator's lock awaiting GET /rest/config,
        // ignoreFolder must NOT have issued its GET/PATCH yet.
        coVerify(exactly = 0) { configApi.getDevice("DEV-X") }
        coVerify(exactly = 0) { configApi.patchDevice(eq("DEV-X"), any()) }

        getConfigGate.complete(Unit)
        runCurrent()

        assertThat(ignoreDeviceJob.await().isSuccess).isTrue()
        assertThat(ignoreFolderJob.await().isSuccess).isTrue()

        val remoteIgnored = serverConfig["remoteIgnoredDevices"] as JsonArray
        val deviceObj = (serverConfig["devices"] as JsonArray).first() as JsonObject
        val ignoredFolders = deviceObj["ignoredFolders"] as JsonArray
        assertThat(remoteIgnored).hasSize(1)
        assertThat(((remoteIgnored.first() as JsonObject)["deviceID"] as JsonPrimitive).content)
            .isEqualTo("DEV-1")
        assertThat(ignoredFolders).hasSize(1)
        assertThat(((ignoredFolders.first() as JsonObject)["id"] as JsonPrimitive).content)
            .isEqualTo("F-1")
    }

    /**
     * Verifies BUG-1: an online repository write queued behind `RawConfigMutator.mutateOnline`
     * aborts with [SyncthingTransitioningException] if connection state transitions while waiting
     * for the shared lock.
     */
    @Test
    fun optionsPatch_abortsIfStateTransitionsWhileWaitingForRawConfigMutatorLock() = runTest {
        val rawConfigMutator = RawConfigMutator(clientHolder, backgroundScope)
        val optionsRepo = OptionsRepository(clientHolder, localConfig, backgroundScope, rawConfigMutator)
        val getConfigGate = CompletableDeferred<Unit>()
        coEvery { configApi.getConfig() } coAnswers {
            getConfigGate.await()
            buildJsonObject { put("remoteIgnoredDevices", JsonArray(emptyList())) }
        }

        val rawJob = async { rawConfigMutator.mutateOnline { Result.success(null) } }
        runCurrent()
        val patchJob = async { optionsRepo.patchOptions(PatchOptionsConfigDto(natEnabled = true)) }
        runCurrent()

        connectionState.value = SyncthingConnectionState.Transitioning.Restarting
        getConfigGate.complete(Unit)
        runCurrent()

        assertThat(rawJob.await().exceptionOrNull())
            .isInstanceOf(SyncthingTransitioningException::class.java)
        assertThat(patchJob.await().exceptionOrNull())
            .isInstanceOf(SyncthingTransitioningException::class.java)
        coVerify(exactly = 0) { configApi.patchOptions(any()) }
    }

    /**
     * Verifies BUG-2: [PatchFolderConfigDto] with nested [PatchVersioningDto] does not emit
     * default values for unset versioning fields when serialized with `NetworkModule.provideJson()`.
     */
    @Test
    fun patchFolderConfigDto_nestedPatchVersioningDto_omitsUnsetFields() {
        val payload =
            PatchFolderConfigDto(
                versioning =
                    PatchVersioningDto(
                        type = "simple",
                        params = mapOf("keep" to "5"),
                    ),
            )

        val encoded = json.parseToJsonElement(json.encodeToString(payload)).jsonObject
        assertThat(encoded.keys).containsExactly("versioning")
        val versioning = encoded["versioning"]!!.jsonObject
        assertThat(versioning.keys).containsExactly("type", "params")
        assertThat(versioning["cleanupIntervalS"]).isNull()
        assertThat(versioning["fsPath"]).isNull()
        assertThat(versioning["fsType"]).isNull()
    }
}
