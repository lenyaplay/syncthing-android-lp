package com.nutomic.syncthingandroid.folder

import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import androidx.lifecycle.SavedStateHandle
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.http.retrofit.DeviceRepository
import com.nutomic.syncthingandroid.http.retrofit.FolderRepository
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderDeviceDto
import com.nutomic.syncthingandroid.service.Constants
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class FolderViewModelBugRegressionTest {

    @Rule @JvmField val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var prefs: SharedPreferences
    private lateinit var prefsEditor: SharedPreferences.Editor
    private lateinit var folderRepository: FolderRepository
    private lateinit var deviceRepository: DeviceRepository

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        mockkStatic(Log::class)
        every { Log.v(any(), any<String>()) } returns 0
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0
        mockkStatic(Uri::class)
        every { Uri.parse(any()) } answers { mockk(relaxed = true) }

        prefsEditor = mockk(relaxed = true)
        every { prefsEditor.putBoolean(any(), any()) } returns prefsEditor
        every { prefsEditor.remove(any()) } returns prefsEditor
        prefs = mockk(relaxed = true)
        every { prefs.getBoolean(any(), any()) } answers { secondArg() }
        every { prefs.edit() } returns prefsEditor

        folderRepository = mockk(relaxed = true)
        deviceRepository = mockk(relaxed = true)
        coEvery { deviceRepository.getRemoteDevices() } returns Result.success(emptyList())
        coEvery { folderRepository.getFolderIgnoreList(any(), any()) } returns
            Result.success(emptyList())
        coEvery { folderRepository.updateFolder(any()) } returns Result.success(Unit)
        coEvery { folderRepository.addFolder(any()) } returns Result.success(Unit)
        coEvery { folderRepository.deleteFolder(any()) } returns Result.success(Unit)
        coEvery { folderRepository.saveFolderIgnoreList(any(), any(), any()) } returns
            Result.success(Unit)
    }

    @After
    fun tearDown() {
        unmockkStatic(Uri::class)
        unmockkStatic(Log::class)
        Dispatchers.resetMain()
    }

    private fun createVm(
        launchArgs: FolderLaunchArgs,
        savedStateHandle: SavedStateHandle = SavedStateHandle(),
        checkCanWrite: suspend (String) -> Boolean = { true },
        fromTreeUri: (Uri) -> androidx.documentfile.provider.DocumentFile? = { null },
    ): FolderViewModel =
        FolderViewModel(
            savedStateHandle = savedStateHandle,
            sharedPreferences = prefs,
            fromTreeUri = fromTreeUri,
            safCreateFile = { _, _, _ -> },
            launchArgs = launchArgs,
            checkCanWriteToPath = checkCanWrite,
            folderRepository = folderRepository,
            deviceRepository = deviceRepository,
        )

    /** Verifies S1-Bug3: failed .stignore load disables editor and never overwrites .stignore. */
    @Test
    fun editMode_failedIgnoreListLoad_disablesEditorAndDoesNotOverwriteOnSave() =
        runTest(testDispatcher) {
            coEvery { folderRepository.getFolder("f1") } returns
                Result.success(FolderConfigDto(id = "f1", label = "Docs", path = "/docs"))
            coEvery { folderRepository.getFolderIgnoreList("f1", "/docs") } returns
                Result.failure(IOException("cannot read .stignore"))

            val vm = createVm(FolderLaunchArgs(isCreateMode = false, folderId = "f1"))
            runCurrent()

            val content = vm.uiState.value as FolderUiState.Content
            assertThat(content.isIgnoreListLoadFailed).isTrue()
            assertThat(content.isIgnoreListEnabled).isFalse()

            vm.onIgnoreListChanged("*.tmp")
            vm.onLabelChanged("Docs Renamed")
            vm.save()
            runCurrent()

            coVerify(exactly = 1) { folderRepository.updateFolder(any()) }
            coVerify(exactly = 0) { folderRepository.saveFolderIgnoreList(any(), any(), any()) }
        }

    /** Verifies S1-Bug4: edit-mode RECEIVE_ENCRYPTED on read-only path is not corrupted to SEND_ONLY. */
    @Test
    fun editMode_receiveEncryptedOnReadOnlyPath_preservesReceiveEncryptedType() =
        runTest(testDispatcher) {
            coEvery { folderRepository.getFolder("enc") } returns
                Result.success(
                    FolderConfigDto(
                        id = "enc",
                        label = "Encrypted",
                        path = "/ro",
                        type = Constants.FOLDER_TYPE_RECEIVE_ENCRYPTED,
                    ),
                )

            val vm =
                createVm(
                    launchArgs = FolderLaunchArgs(isCreateMode = false, folderId = "enc"),
                    checkCanWrite = { false },
                )
            runCurrent()

            val content = vm.uiState.value as FolderUiState.Content
            assertThat(content.draft.folderType).isEqualTo(FolderTypeUi.RECEIVE_ENCRYPTED)
            assertThat(vm.hasUnsavedChanges).isFalse()
        }

    /** Verifies S1-Bug4: create-mode RECEIVE_ENCRYPTED stays RECEIVE_ENCRYPTED on read-only path. */
    @Test
    fun createMode_receiveEncrypted_readOnlyPath_keepsReceiveEncrypted() =
        runTest(testDispatcher) {
            val vm =
                createVm(
                    launchArgs =
                        FolderLaunchArgs(
                            isCreateMode = true,
                            folderId = "enc-new",
                            folderLabel = "Enc",
                            receiveEncrypted = true,
                        ),
                    checkCanWrite = { false },
                )
            runCurrent()

            vm.onPathChanged("/ro", folderUri = null)
            runCurrent()

            val content = vm.uiState.value as FolderUiState.Content
            assertThat(content.writeAccess).isEqualTo(PathWriteAccess.READ_ONLY)
            assertThat(content.draft.folderType).isEqualTo(FolderTypeUi.RECEIVE_ENCRYPTED)
        }

    /** Verifies S1-Bug9: editing only .stignore skips unnecessary PUT /rest/config/folders/{id}. */
    @Test
    fun save_editMode_ignoreListOnly_doesNotCallUpdateFolder() = runTest(testDispatcher) {
        coEvery { folderRepository.getFolder("f1") } returns
            Result.success(FolderConfigDto(id = "f1", label = "Docs", path = "/docs"))
        coEvery { folderRepository.getFolderIgnoreList("f1", "/docs") } returns
            Result.success(listOf("*.log"))

        val vm = createVm(FolderLaunchArgs(isCreateMode = false, folderId = "f1"))
        runCurrent()

        vm.onIgnoreListChanged("*.tmp")
        vm.save()
        runCurrent()

        coVerify(exactly = 0) { folderRepository.updateFolder(any()) }
        coVerify(exactly = 1) { folderRepository.saveFolderIgnoreList("f1", "/docs", "*.tmp") }
    }

    /** Verifies S1-Bug9: after config saves and .stignore fails, discard returns RESULT_OK. */
    @Test
    fun save_editMode_partialFailure_discardReturnsResultOk() = runTest(testDispatcher) {
        coEvery { folderRepository.getFolder("f1") } returns
            Result.success(FolderConfigDto(id = "f1", label = "Docs", path = "/docs"))
        coEvery { folderRepository.saveFolderIgnoreList(any(), any(), any()) } returns
            Result.failure(IOException("disk error"))

        val vm = createVm(FolderLaunchArgs(isCreateMode = false, folderId = "f1"))
        runCurrent()

        vm.onLabelChanged("Docs 2")
        vm.onIgnoreListChanged("*.tmp")
        vm.save()
        runCurrent()

        val effects = mutableListOf<FolderUiEffect>()
        val collectJob = launch { vm.effects.collect { effects += it } }
        vm.onDiscardConfirmed()
        runCurrent()
        collectJob.cancel()

        assertThat(effects.filterIsInstance<FolderUiEffect.Finish>().last().resultCode)
            .isEqualTo(AppCompatActivity.RESULT_OK)
    }

    /** Verifies S1-Bug9: deleteFolder finishes with RESULT_OK. */
    @Test
    fun deleteFolder_emitsResultOk() = runTest(testDispatcher) {
        coEvery { folderRepository.getFolder("f1") } returns
            Result.success(FolderConfigDto(id = "f1", label = "Docs", path = "/docs"))

        val vm = createVm(FolderLaunchArgs(isCreateMode = false, folderId = "f1"))
        runCurrent()

        val effects = mutableListOf<FolderUiEffect>()
        val collectJob = launch { vm.effects.collect { effects += it } }
        vm.onDeleteConfirmed()
        runCurrent()
        collectJob.cancel()

        assertThat(effects.filterIsInstance<FolderUiEffect.Finish>().last().resultCode)
            .isEqualTo(AppCompatActivity.RESULT_OK)
    }

    /** Verifies S1-Bug6: delete is ignored in create mode even if initialDraft.id is non-blank. */
    @Test
    fun deleteFolder_blockedInCreateMode() = runTest(testDispatcher) {
        val vm = createVm(FolderLaunchArgs(isCreateMode = true, folderId = "new-id"))
        runCurrent()

        vm.onDeleteClicked()
        vm.onDeleteConfirmed()
        runCurrent()

        val content = vm.uiState.value as FolderUiState.Content
        assertThat(content.activeDialog).isNull()
        coVerify(exactly = 0) { folderRepository.deleteFolder(any()) }
    }

    /** Verifies S1-Bug6: onIdChanged is ignored in edit mode and onDiscardConfirmed while saving. */
    @Test
    fun editMode_guardsIdChangeAndDiscardWhileSaving() = runTest(testDispatcher) {
        val updateGate = CompletableDeferred<Unit>()
        coEvery { folderRepository.getFolder("f1") } returns
            Result.success(FolderConfigDto(id = "f1", label = "Docs", path = "/docs"))
        coEvery { folderRepository.updateFolder(any()) } coAnswers {
            updateGate.await()
            Result.success(Unit)
        }

        val vm = createVm(FolderLaunchArgs(isCreateMode = false, folderId = "f1"))
        runCurrent()

        vm.onIdChanged("hacked-id")
        assertThat((vm.uiState.value as FolderUiState.Content).draft.id).isEqualTo("f1")

        val effects = mutableListOf<FolderUiEffect>()
        val collectJob = launch { vm.effects.collect { effects += it } }
        vm.onLabelChanged("New")
        vm.save()
        runCurrent()
        vm.onDiscardConfirmed()
        runCurrent()

        assertThat(effects.filterIsInstance<FolderUiEffect.Finish>()).isEmpty()
        updateGate.complete(Unit)
        runCurrent()
        assertThat(effects.filterIsInstance<FolderUiEffect.Finish>())
            .containsExactly(FolderUiEffect.Finish(AppCompatActivity.RESULT_OK))
        collectJob.cancel()
    }

    /**
     * Verifies P1-Bug1: isIgnoreListLoadFailed survives process death via FolderSavedState so the
     * empty editor cannot overwrite the real .stignore file.
     */
    @Test
    fun loadInitialData_restoredEditMode_preservesIsIgnoreListLoadFailed() =
        runTest(testDispatcher) {
            val savedDraft = FolderDraft(id = "f1", label = "Docs", path = "/docs")
            val savedState =
                FolderSavedState(
                    initialDraft = savedDraft,
                    draft = savedDraft,
                    isIgnoreListLoadFailed = true,
                )
            val jsonPayload =
                kotlinx.serialization.json.Json.encodeToString(
                    FolderSavedState.serializer(),
                    savedState,
                )
            val bundle = mockk<android.os.Bundle>()
            every { bundle.getString(FolderSavedState.KEY_JSON) } returns jsonPayload
            val savedHandle = SavedStateHandle(mapOf(FolderSavedState.PROVIDER_KEY to bundle))

            coEvery { folderRepository.getFolder("f1") } returns
                Result.success(FolderConfigDto(id = "f1", label = "Docs", path = "/docs"))

            val vm =
                createVm(
                    launchArgs = FolderLaunchArgs(isCreateMode = false, folderId = "f1"),
                    savedStateHandle = savedHandle,
                )
            runCurrent()

            val content = vm.uiState.value as FolderUiState.Content
            assertThat(content.isIgnoreListLoadFailed).isTrue()
            assertThat(content.isIgnoreListEnabled).isFalse()

            vm.onIgnoreListChanged("should be ignored")
            assertThat((vm.uiState.value as FolderUiState.Content).draft.ignoreListText).isEmpty()
            assertThat(vm.hasUnsavedChanges).isFalse()
        }

    /**
     * Verifies S1-Bug7 & P1-Bug9a: restored edit mode prunes externally deleted remote devices,
     * syncs unedited server additions/passwords, preserves local edits, keeps local device, and
     * ignores malformed empty device IDs.
     */
    @Test
    fun loadInitialData_restoredEditMode_reconcilesDeletedDevicesAndPreservesLocalDevice() =
        runTest(testDispatcher) {
            val initialDraft =
                FolderDraft(
                    id = "f1",
                    label = "Docs",
                    path = "/docs",
                    sharedDeviceIds = setOf("LOCAL", "DEV_KEPT", "DEV_DELETED"),
                    devicePasswords = mapOf("DEV_KEPT" to "old-pw", "DEV_DELETED" to "secret"),
                )
            val editedDraft =
                initialDraft.copy(
                    sharedDeviceIds = initialDraft.sharedDeviceIds + "DEV_LOCAL_EDIT",
                    devicePasswords =
                        initialDraft.devicePasswords + ("DEV_LOCAL_EDIT" to "local-pw"),
                )
            val savedState = FolderSavedState(initialDraft = initialDraft, draft = editedDraft)
            val jsonPayload =
                kotlinx.serialization.json.Json.encodeToString(
                    FolderSavedState.serializer(),
                    savedState,
                )
            val bundle = mockk<android.os.Bundle>()
            every { bundle.getString(FolderSavedState.KEY_JSON) } returns jsonPayload
            val savedHandle = SavedStateHandle(mapOf(FolderSavedState.PROVIDER_KEY to bundle))

            coEvery { folderRepository.getFolder("f1") } returns
                Result.success(
                    FolderConfigDto(
                        id = "f1",
                        label = "Docs",
                        path = "/docs",
                        devices =
                            listOf(
                                FolderDeviceDto(deviceID = ""),
                                FolderDeviceDto(deviceID = "LOCAL"),
                                FolderDeviceDto(deviceID = "DEV_KEPT", encryptionPassword = "new-pw"),
                                FolderDeviceDto(deviceID = "DEV_EXT_ADDED"),
                            ),
                    ),
                )
            coEvery { deviceRepository.getRemoteDevices() } returns
                Result.success(
                    listOf(
                        DeviceConfigDto(deviceID = "DEV_KEPT", name = "Kept"),
                        DeviceConfigDto(deviceID = "DEV_EXT_ADDED", name = "Added"),
                        DeviceConfigDto(deviceID = "DEV_LOCAL_EDIT", name = "Edited"),
                    ),
                )

            val vm =
                createVm(
                    launchArgs = FolderLaunchArgs(isCreateMode = false, folderId = "f1"),
                    savedStateHandle = savedHandle,
                )
            runCurrent()

            val content = vm.uiState.value as FolderUiState.Content
            assertThat(content.draft.sharedDeviceIds)
                .containsExactly("LOCAL", "DEV_KEPT", "DEV_EXT_ADDED", "DEV_LOCAL_EDIT")
            assertThat(content.draft.devicePasswords["DEV_KEPT"]).isEqualTo("new-pw")
            assertThat(content.draft.devicePasswords["DEV_LOCAL_EDIT"]).isEqualTo("local-pw")
            assertThat(content.draft.devicePasswords).doesNotContainKey("DEV_DELETED")
            assertThat(content.draft.sharedDeviceIds).doesNotContain("")
        }

    /** Verifies S1-Bug8: picker callbacks wait for initJob before updating draft. */
    @Test
    fun pickerCallbacks_awaitInitBeforeApplyingDraft() = runTest(testDispatcher) {
        val folderGate = CompletableDeferred<Unit>()
        coEvery { folderRepository.getFolder("f1") } coAnswers {
            folderGate.await()
            Result.success(FolderConfigDto(id = "f1", label = "Docs", path = "/docs"))
        }

        val vm = createVm(FolderLaunchArgs(isCreateMode = false, folderId = "f1"))
        runCurrent()

        vm.onVersioningChanged("simple", mapOf("keep" to "5"))
        vm.onPullOrderChanged("newestFirst")
        vm.onFolderTypeSelected(Constants.FOLDER_TYPE_RECEIVE_ONLY)
        runCurrent()

        folderGate.complete(Unit)
        runCurrent()

        val content = vm.uiState.value as FolderUiState.Content
        assertThat(content.draft.versioning.type).isEqualTo("simple")
        assertThat(content.draft.versioning.params["keep"]).isEqualTo("5")
        assertThat(content.draft.pullOrder).isEqualTo(PullOrderUi.NEWEST_FIRST)
        assertThat(content.draft.folderType).isEqualTo(FolderTypeUi.RECEIVE_ONLY)
    }

    /** Verifies P1-Bug6: onFolderTypeSelected rejects receiveonly after init resolves READ_ONLY. */
    @Test
    fun onFolderTypeSelected_afterInitResolvesReadOnly_rejectsReceiveOnlyWithToast() =
        runTest(testDispatcher) {
            val folderGate = CompletableDeferred<Unit>()
            coEvery { folderRepository.getFolder("f1") } coAnswers {
                folderGate.await()
                Result.success(
                    FolderConfigDto(
                        id = "f1",
                        label = "Docs",
                        path = "/readonly",
                        type = Constants.FOLDER_TYPE_SEND_ONLY,
                    ),
                )
            }

            val vm =
                createVm(
                    launchArgs = FolderLaunchArgs(isCreateMode = false, folderId = "f1"),
                    checkCanWrite = { false },
                )
            val effects = mutableListOf<FolderUiEffect>()
            val collectJob = launch { vm.effects.collect { effects += it } }
            runCurrent()

            vm.onFolderTypeSelected(Constants.FOLDER_TYPE_RECEIVE_ONLY)
            runCurrent()
            folderGate.complete(Unit)
            runCurrent()

            val content = vm.uiState.value as FolderUiState.Content
            assertThat(content.draft.folderType).isEqualTo(FolderTypeUi.SEND_ONLY)
            assertThat(effects).contains(FolderUiEffect.ShowToast(R.string.folder_path_readonly))
            collectJob.cancel()
        }

    /**
     * Verifies P1-Bug6: onFolderTypeSelected awaits an active checkWriteJob and rejects
     * receiveonly when the path resolves to READ_ONLY.
     */
    @Test
    fun onFolderTypeSelected_whileCheckWriteJobActive_awaitsAndRejectsReadOnly() =
        runTest(testDispatcher) {
            val writeCheckGate = CompletableDeferred<Boolean>()
            val vm =
                createVm(
                    launchArgs = FolderLaunchArgs(isCreateMode = true, folderId = "new-f"),
                    checkCanWrite = { writeCheckGate.await() },
                )
            val effects = mutableListOf<FolderUiEffect>()
            val collectJob = launch { vm.effects.collect { effects += it } }
            runCurrent()

            vm.onPathChanged("/readonly", folderUri = null)
            runCurrent()
            vm.onFolderTypeSelected(Constants.FOLDER_TYPE_RECEIVE_ONLY)
            runCurrent()

            writeCheckGate.complete(false)
            runCurrent()

            val content = vm.uiState.value as FolderUiState.Content
            assertThat(content.draft.folderType).isEqualTo(FolderTypeUi.SEND_ONLY)
            assertThat(effects).contains(FolderUiEffect.ShowToast(R.string.folder_path_readonly))
            collectJob.cancel()
        }

    /** Verifies P1-Bug7: reloadDevices prunes deleted remote devices and keeps local device. */
    @Test
    fun reloadDevices_prunesDeletedRemoteDeviceAndPreservesLocalDevice() =
        runTest(testDispatcher) {
            coEvery { folderRepository.getFolder("f1") } returns
                Result.success(
                    FolderConfigDto(
                        id = "f1",
                        label = "Docs",
                        path = "/docs",
                        devices =
                            listOf(
                                FolderDeviceDto(deviceID = "LOCAL"),
                                FolderDeviceDto(deviceID = "DEV_A"),
                                FolderDeviceDto(deviceID = "DEV_B"),
                            ),
                    ),
                )
            coEvery { deviceRepository.getRemoteDevices() } returns
                Result.success(
                    listOf(
                        DeviceConfigDto(deviceID = "DEV_A", name = "A"),
                        DeviceConfigDto(deviceID = "DEV_B", name = "B"),
                    ),
                )

            val vm = createVm(FolderLaunchArgs(isCreateMode = false, folderId = "f1"))
            runCurrent()

            // Simulate DEV_B deleted while user was in DeviceActivity.
            coEvery { deviceRepository.getRemoteDevices() } returns
                Result.success(listOf(DeviceConfigDto(deviceID = "DEV_A", name = "A")))
            vm.reloadDevices()
            runCurrent()

            val content = vm.uiState.value as FolderUiState.Content
            assertThat(content.draft.sharedDeviceIds).containsExactly("LOCAL", "DEV_A")
        }

    /** Verifies S1-Bug5: SAF SecurityException in preCreateFolderStruct falls back to File API. */
    @Test
    fun preCreateFolderStruct_safSecurityException_fallsBackToFilePath() =
        runTest(testDispatcher) {
            val targetDir = tempFolder.newFolder("syncroot")
            val vm =
                createVm(
                    launchArgs = FolderLaunchArgs(isCreateMode = true),
                    fromTreeUri = { throw SecurityException("lost transient SAF grant") },
                )

            vm.preCreateFolderStruct(
                uriFolderRoot = mockk(relaxed = true),
                absolutePath = targetDir.absolutePath,
                ioDispatcher = testDispatcher,
            )

            assertThat(File(targetDir, ".stfolder/DO_NOT_DELETE").exists()).isTrue()
            assertThat(File(targetDir, ".stversions/.nomedia").exists()).isTrue()
        }

    /** Verifies P1-Bug12: fromTreeUri returning null in preCreateFolderStruct falls back to File API. */
    @Test
    fun preCreateFolderStruct_safReturnsNull_fallsBackToFilePath() =
        runTest(testDispatcher) {
            val targetDir = tempFolder.newFolder("syncroot-null")
            val vm =
                createVm(
                    launchArgs = FolderLaunchArgs(isCreateMode = true),
                    fromTreeUri = { null },
                )

            vm.preCreateFolderStruct(
                uriFolderRoot = mockk(relaxed = true),
                absolutePath = targetDir.absolutePath,
                ioDispatcher = testDispatcher,
            )

            assertThat(File(targetDir, ".stfolder/DO_NOT_DELETE").exists()).isTrue()
            assertThat(File(targetDir, ".stversions/.nomedia").exists()).isTrue()
        }
}
