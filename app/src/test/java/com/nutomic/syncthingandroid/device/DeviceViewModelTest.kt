package com.nutomic.syncthingandroid.device

import android.content.SharedPreferences
import android.os.Bundle
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.SavedStateHandle
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.http.retrofit.DeviceRepository
import com.nutomic.syncthingandroid.http.retrofit.FolderRepository
import com.nutomic.syncthingandroid.http.retrofit.OptionsRepository
import com.nutomic.syncthingandroid.http.retrofit.data.dto.CreateDeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConnectionDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DiscoveredDeviceDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderDeviceDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.OptionsConfigDto
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var sharedPreferences: SharedPreferences
    private lateinit var prefsEditor: SharedPreferences.Editor
    private lateinit var deviceRepository: DeviceRepository
    private lateinit var folderRepository: FolderRepository
    private lateinit var optionsRepository: OptionsRepository
    private val discoveredFlow = MutableStateFlow<Map<String, DiscoveredDeviceDto>>(emptyMap())
    private val optionsFlow = MutableStateFlow<OptionsConfigDto?>(OptionsConfigDto())

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)

        mockkStatic(Log::class)
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0

        prefsEditor = mockk(relaxed = true)
        every { prefsEditor.putBoolean(any(), any()) } returns prefsEditor
        every { prefsEditor.remove(any()) } returns prefsEditor
        sharedPreferences = mockk(relaxed = true)
        every { sharedPreferences.getBoolean(any(), any()) } answers { secondArg() }
        every { sharedPreferences.edit() } returns prefsEditor

        deviceRepository = mockk(relaxed = true)
        every { deviceRepository.discoveredDevices } returns discoveredFlow
        every { deviceRepository.observeDeviceConnection(any()) } returns
            flowOf<DeviceConnectionDto?>(null)
        coEvery { deviceRepository.refreshDiscoveredDevices() } returns Result.success(emptyMap())

        folderRepository = mockk(relaxed = true)
        coEvery { folderRepository.getFolders() } returns Result.success(emptyList())

        optionsRepository = mockk(relaxed = true)
        every { optionsRepository.options } returns optionsFlow
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkStatic(Log::class)
    }

    private fun createVm(
        launchArgs: DeviceLaunchArgs,
        savedStateHandle: SavedStateHandle = SavedStateHandle(),
    ): DeviceViewModel =
        DeviceViewModel(
            savedStateHandle = savedStateHandle,
            sharedPreferences = sharedPreferences,
            launchArgs = launchArgs,
            deviceRepository = deviceRepository,
            folderRepository = folderRepository,
            optionsRepository = optionsRepository,
        )

    @Test
    fun save_canonicalizesDeviceIdBeforeAddAndFolderSharingRetry() = runTest(testDispatcher) {
        val rawLowercaseId = "a".repeat(56)
        val folder1 = FolderConfigDto(id = "f1", label = "Photos")
        val folder2 = FolderConfigDto(id = "f2", label = "Docs")
        coEvery { folderRepository.getFolders() } returns Result.success(listOf(folder1, folder2))

        val capturedCreate = slot<CreateDeviceConfigDto>()
        coEvery { deviceRepository.addDevice(capture(capturedCreate)) } returns Result.success(Unit)
        coEvery { deviceRepository.getDevice(CANONICAL_ID) } returns
            Result.success(DeviceConfigDto(deviceID = CANONICAL_ID, name = "Peer"))

        val updatedFolders = mutableListOf<FolderConfigDto>()
        var failFolder2 = true
        coEvery { folderRepository.updateFolder(any()) } answers {
            val f = firstArg<FolderConfigDto>()
            if (f.id == "f2" && failFolder2) {
                Result.failure(IOException("transient"))
            } else {
                updatedFolders += f
                Result.success(Unit)
            }
        }

        val vm = createVm(DeviceLaunchArgs(isCreateMode = true))
        runCurrent()

        vm.onDeviceIdChanged(rawLowercaseId)
        vm.onNameChanged("Peer")
        vm.onFolderToggled("f1", true)
        vm.onFolderToggled("f2", true)
        vm.save()
        runCurrent()

        // Bug #1: addDevice and folder1 must both receive the canonical ID.
        assertThat(capturedCreate.captured.deviceID).isEqualTo(CANONICAL_ID)
        assertThat(updatedFolders).hasSize(1)
        assertThat(updatedFolders.single().id).isEqualTo("f1")
        assertThat(updatedFolders.single().devices.map { it.deviceID }).containsExactly(CANONICAL_ID)
        assertThat(vm.effects.first()).isEqualTo(DeviceUiEffect.ShowToast(R.string.generic_error))

        // Retry save after folder2 recovers: must NOT re-call addDevice or duplicate f1.
        failFolder2 = false
        vm.save()
        runCurrent()

        coVerify(exactly = 1) { deviceRepository.addDevice(any()) }
        assertThat(updatedFolders.map { it.id }).containsExactly("f1", "f2").inOrder()
        assertThat(updatedFolders[1].devices.map { it.deviceID }).containsExactly(CANONICAL_ID)
        assertThat(vm.effects.first()).isEqualTo(DeviceUiEffect.Finish(AppCompatActivity.RESULT_OK))
    }

    @Test
    fun reloadFolders_cancelsDuringSaveAndReconcilesExternalFolderChanges() =
        runTest(testDispatcher) {
            val initialFolder = FolderConfigDto(id = "f1", label = "Docs", devices = emptyList())
            val externallySharedFolder =
                initialFolder.copy(devices = listOf(FolderDeviceDto(deviceID = CANONICAL_ID)))
            val device = DeviceConfigDto(deviceID = CANONICAL_ID, name = "OldName")

            var getFoldersCall = 0
            val slowReloadGate = CompletableDeferred<Unit>()
            coEvery { deviceRepository.getDevice(CANONICAL_ID) } returns Result.success(device)
            coEvery { deviceRepository.updateDevice(any()) } returns Result.success(Unit)
            coEvery { folderRepository.getFolders() } coAnswers {
                getFoldersCall++
                when (getFoldersCall) {
                    1 -> Result.success(listOf(initialFolder))
                    2 -> Result.success(listOf(externallySharedFolder))
                    else -> {
                        slowReloadGate.await()
                        Result.success(listOf(initialFolder))
                    }
                }
            }
            coEvery { folderRepository.updateFolder(any()) } returns Result.success(Unit)

            val vm = createVm(DeviceLaunchArgs(isCreateMode = false, deviceId = CANONICAL_ID))
            runCurrent()

            // External change shared f1 with this device; reloadFolders must reconcile it so
            // saving an unrelated rename does NOT revert f1 back to unshared.
            vm.reloadFolders()
            runCurrent()

            val content = vm.uiState.value as DeviceUiState.Content
            assertThat(content.folders.single().isShared).isTrue()
            assertThat(vm.hasUnsavedChanges).isFalse()

            // Start a slow reload, then trigger save — save must cancel the stale reload and only
            // update the device name without touching f1.
            vm.reloadFolders()
            vm.onNameChanged("NewName")
            vm.save()
            slowReloadGate.complete(Unit)
            runCurrent()

            coVerify(exactly = 1) { deviceRepository.updateDevice(match { it.name == "NewName" }) }
            coVerify(exactly = 0) { folderRepository.updateFolder(any()) }
            assertThat(vm.effects.first())
                .isEqualTo(DeviceUiEffect.Finish(AppCompatActivity.RESULT_OK))
        }

    @Test
    fun onQrScanned_waitsForInitialLoadAfterProcessDeath() = runTest(testDispatcher) {
        val foldersGate = CompletableDeferred<Unit>()
        coEvery { folderRepository.getFolders() } coAnswers {
            foldersGate.await()
            Result.success(emptyList())
        }

        val vm = createVm(DeviceLaunchArgs(isCreateMode = true))
        // QR result arrives while loadInitialData is still suspended on getFolders().
        vm.onQrScanned(CANONICAL_ID)
        runCurrent()

        foldersGate.complete(Unit)
        runCurrent()

        val content = vm.uiState.value as DeviceUiState.Content
        assertThat(content.draft.deviceId).isEqualTo(CANONICAL_ID)
    }

    @Test
    fun save_usesValidatedSnapshotAndIgnoresMutationsWhileSaving() = runTest(testDispatcher) {
        val writeGate = CompletableDeferred<Unit>()
        val device = DeviceConfigDto(deviceID = CANONICAL_ID, name = "Initial")
        coEvery { deviceRepository.getDevice(CANONICAL_ID) } returns Result.success(device)
        coEvery { deviceRepository.updateDevice(any()) } coAnswers {
            writeGate.await()
            Result.success(Unit)
        }

        val vm = createVm(DeviceLaunchArgs(isCreateMode = false, deviceId = CANONICAL_ID))
        runCurrent()

        vm.onNameChanged("ValidName")
        vm.save()
        // Mutate before saveJob runs and while suspended — must be ignored because isSaving == true.
        vm.onAddressesChanged("not-a-valid-address")
        vm.onNameChanged("MutatedDuringSave")
        runCurrent()

        writeGate.complete(Unit)
        runCurrent()

        coVerify(exactly = 1) {
            deviceRepository.updateDevice(
                match { it.name == "ValidName" && it.addresses == listOf("dynamic") },
            )
        }
        assertThat(vm.effects.first()).isEqualTo(DeviceUiEffect.Finish(AppCompatActivity.RESULT_OK))
    }

    @Test
    fun restoreFromSavedState_prunesDeletedFoldersSoHasUnsavedChangesIsFalse() =
        runTest(testDispatcher) {
            val device = DeviceConfigDto(deviceID = CANONICAL_ID, name = "Peer")
            coEvery { deviceRepository.getDevice(CANONICAL_ID) } returns Result.success(device)
            // Folder "deleted-folder" was removed externally while process was dead.
            coEvery { folderRepository.getFolders() } returns Result.success(emptyList())

            val savedState =
                DeviceSavedState(
                    isCreateMode = false,
                    initialDraft =
                        DeviceDraft(
                            deviceId = CANONICAL_ID,
                            name = "Peer",
                            sharedFolderIds = setOf("deleted-folder"),
                            folderEncryptionPasswords = mapOf("deleted-folder" to "secret"),
                        ),
                    draft =
                        DeviceDraft(
                            deviceId = CANONICAL_ID,
                            name = "Peer",
                            sharedFolderIds = emptySet(),
                        ),
                )
            val bundle = mockk<Bundle>()
            val jsonPayload =
                """{"isCreateMode":false,"initialDraft":{"deviceId":"$CANONICAL_ID","name":"Peer","sharedFolderIds":["deleted-folder"],"folderEncryptionPasswords":{"deleted-folder":"secret"}},"draft":{"deviceId":"$CANONICAL_ID","name":"Peer","sharedFolderIds":[]}}"""
            every { bundle.getString(DeviceSavedState.KEY_JSON) } returns jsonPayload
            val handle = SavedStateHandle(mapOf(DeviceSavedState.PROVIDER_KEY to bundle))

            val vm =
                createVm(
                    launchArgs = DeviceLaunchArgs(isCreateMode = false, deviceId = CANONICAL_ID),
                    savedStateHandle = handle,
                )
            runCurrent()

            assertThat(savedState.isCreateMode).isFalse()
            assertThat(vm.hasUnsavedChanges).isFalse()
            val content = vm.uiState.value as DeviceUiState.Content
            assertThat(content.draft.sharedFolderIds).isEmpty()
            assertThat(content.draft.folderEncryptionPasswords).isEmpty()
        }

    @Test
    fun init_createModeRefreshesDiscoveredDevicesOnEntry() = runTest(testDispatcher) {
        createVm(DeviceLaunchArgs(isCreateMode = true))
        runCurrent()

        coVerify(exactly = 1) { deviceRepository.refreshDiscoveredDevices() }
    }

    @Test
    fun partialSaveThenBackOrDiscard_finishesWithResultOk() = runTest(testDispatcher) {
        val folder = FolderConfigDto(id = "f1", label = "Photos")
        coEvery { folderRepository.getFolders() } returns Result.success(listOf(folder))
        coEvery { deviceRepository.addDevice(any()) } returns Result.success(Unit)
        coEvery { deviceRepository.getDevice(CANONICAL_ID) } returns
            Result.success(DeviceConfigDto(deviceID = CANONICAL_ID))
        coEvery { folderRepository.updateFolder(any()) } returns
            Result.failure(IOException("disk error"))

        val vm = createVm(DeviceLaunchArgs(isCreateMode = true))
        runCurrent()

        vm.onDeviceIdChanged(CANONICAL_ID)
        vm.onFolderToggled("f1", true)
        vm.save()
        runCurrent()

        // Drain failure toast from failed folder update.
        assertThat(vm.effects.first()).isEqualTo(DeviceUiEffect.ShowToast(R.string.generic_error))

        // User chooses Back -> Discard: because device was already created, caller MUST get RESULT_OK.
        vm.onBackPressed()
        runCurrent()
        val content = vm.uiState.value as DeviceUiState.Content
        assertThat(content.activeDialog).isEqualTo(DeviceDialog.DISCARD)

        vm.onDiscardConfirmed()
        assertThat(vm.effects.first()).isEqualTo(DeviceUiEffect.Finish(AppCompatActivity.RESULT_OK))
    }

    @Test
    fun restoredHasPersistedChanges_returnsResultOkOnBackWhileLoadingAndOnLoadFailure() =
        runTest(testDispatcher) {
            val foldersGate = CompletableDeferred<Unit>()
            coEvery { folderRepository.getFolders() } coAnswers {
                foldersGate.await()
                Result.failure(IOException("read failed"))
            }

            val bundle = mockk<Bundle>()
            val jsonPayload =
                """{"isCreateMode":false,"hasPersistedChanges":true,"initialDraft":{"deviceId":"$CANONICAL_ID"},"draft":{"deviceId":"$CANONICAL_ID"}}"""
            every { bundle.getString(DeviceSavedState.KEY_JSON) } returns jsonPayload
            val handle = SavedStateHandle(mapOf(DeviceSavedState.PROVIDER_KEY to bundle))

            val vm =
                createVm(
                    launchArgs = DeviceLaunchArgs(isCreateMode = true),
                    savedStateHandle = handle,
                )

            // Back pressed while still loading must return RESULT_OK when hasPersistedChanges=true.
            vm.onBackPressed()
            assertThat(vm.effects.first())
                .isEqualTo(DeviceUiEffect.Finish(AppCompatActivity.RESULT_OK))

            // Load failure after restore must also exit with RESULT_OK (not RESULT_CANCELED).
            foldersGate.complete(Unit)
            runCurrent()
            assertThat(vm.effects.first())
                .isEqualTo(DeviceUiEffect.ShowToast(R.string.generic_error))
            assertThat(vm.effects.first())
                .isEqualTo(DeviceUiEffect.Finish(AppCompatActivity.RESULT_OK))
        }

    companion object {
        private const val CANONICAL_ID =
            "AAAAAAA-AAAAAAA-AAAAAAA-AAAAAAA-AAAAAAA-AAAAAAA-AAAAAAA-AAAAAAA"
    }
}
