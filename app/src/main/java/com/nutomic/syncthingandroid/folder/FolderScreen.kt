package com.nutomic.syncthingandroid.folder

import android.os.Build
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import com.nutomic.syncthingandroid.folder.components.*
import com.nutomic.syncthingandroid.theme.ApplicationTheme
import com.nutomic.syncthingandroid.ui.components.SavingOverlay

@Composable
fun FolderScreen(
    viewModel: FolderViewModel,
    onAddDeviceClick: () -> Unit,
    onCustomSyncConditionsDialogClick: (folderId: String, folderLabel: String) -> Unit,
    onPullOrderClick: (String) -> Unit,
    onVersioningClick: (Map<String, String>) -> Unit,
    onDirectoryClick: (String) -> Unit,
    onAdvancedDirectoryClick: (String) -> Unit,
    onSaveClick: () -> Unit,
    onDeleteConfirmed: () -> Unit,
) {
    ApplicationTheme {
        val state by viewModel.uiState.collectAsState()
        when (val currentState = state) {
            is FolderUiState.Loading -> Box {}
            is FolderUiState.Content ->
                FolderScreenContent(
                    state = currentState,
                    onBackClick = viewModel::onBackPressed,
                    onSaveClick = onSaveClick,
                    onDeleteClick = viewModel::onDeleteClicked,
                    onDeleteConfirmed = onDeleteConfirmed,
                    onDiscardConfirmed = viewModel::onDiscardConfirmed,
                    onDialogDismissed = viewModel::onDialogDismissed,
                    onLabelChanged = viewModel::onLabelChanged,
                    onIdChanged = viewModel::onIdChanged,
                    onDirectoryClick = onDirectoryClick,
                    onAdvancedDirectoryClick = onAdvancedDirectoryClick,
                    onDeviceToggled = viewModel::onDeviceToggled,
                    onPasswordChanged = viewModel::onDeviceEncryptionPasswordChanged,
                    onAddDeviceClick = onAddDeviceClick,
                    onFolderTypeClick = viewModel::onFolderTypeClicked,
                    onFsWatcherChanged = viewModel::onFsWatcherEnabledChanged,
                    onPausedChanged = viewModel::onPausedChanged,
                    onCustomSyncConditionChanged = viewModel::onCustomSyncConditionChanged,
                    onCustomSyncConditionsDialogClick = onCustomSyncConditionsDialogClick,
                    onPullOrderClick = onPullOrderClick,
                    onVersioningClick = onVersioningClick,
                    onIgnoreDeleteChanged = viewModel::onIgnoreDeleteChanged,
                    onRunScriptChanged = viewModel::onRunScriptChanged,
                    onIgnoreListChanged = viewModel::onIgnoreListChanged,
                )
        }
    }
}

@Composable
fun FolderScreenContent(
    state: FolderUiState.Content,
    onBackClick: () -> Unit,
    onSaveClick: () -> Unit,
    onDeleteClick: () -> Unit,
    onDeleteConfirmed: () -> Unit,
    onDiscardConfirmed: () -> Unit,
    onDialogDismissed: () -> Unit,
    onLabelChanged: (String) -> Unit,
    onIdChanged: (String) -> Unit,
    onDirectoryClick: (String) -> Unit,
    onAdvancedDirectoryClick: (String) -> Unit,
    onDeviceToggled: (String, Boolean) -> Unit,
    onPasswordChanged: (String, String) -> Unit,
    onAddDeviceClick: () -> Unit,
    onFolderTypeClick: () -> Unit,
    onFsWatcherChanged: (Boolean) -> Unit,
    onPausedChanged: (Boolean) -> Unit,
    onCustomSyncConditionChanged: (Boolean) -> Unit,
    onCustomSyncConditionsDialogClick: (folderId: String, folderLabel: String) -> Unit,
    onPullOrderClick: (String) -> Unit,
    onVersioningClick: (Map<String, String>) -> Unit,
    onIgnoreDeleteChanged: (Boolean) -> Unit,
    onRunScriptChanged: (Boolean) -> Unit,
    onIgnoreListChanged: (String) -> Unit,
) {

    val focusManager = LocalFocusManager.current
    LaunchedEffect(state.isSaving) {
        if (state.isSaving) {
            focusManager.clearFocus()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        val scaffoldModifier =
            Modifier.focusProperties {
                    if (state.isSaving) {
                        onEnter = { cancelFocusChange() }
                    }
                }
                .focusGroup()
                .let { mod -> if (state.isSaving) mod.clearAndSetSemantics {} else mod }
        Scaffold(
            modifier = scaffoldModifier,
            topBar = {
                FolderTopAppBar(
                    isCreateMode = state.isCreateMode,
                    isSaving = state.isSaving,
                    onBackClick = onBackClick,
                    onSaveClick = onSaveClick,
                    onDeleteClick = onDeleteClick,
                )
            },
        ) { innerPadding ->
            Column(
                modifier =
                    Modifier.fillMaxSize()
                        .padding(innerPadding)
                        .consumeWindowInsets(innerPadding)
                        .imePadding()
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 8.dp),
            ) {
                FolderLabelRow(label = state.draft.label, onLabelChanged = onLabelChanged)
                HorizontalDivider()
                FolderIdRow(
                    id = state.draft.id,
                    enabled = state.isIdEditable,
                    onIdChanged = onIdChanged,
                )
                HorizontalDivider()
                FolderDirectoryRow(
                    path = state.draft.path,
                    enabled = state.isPathEditable,
                    showAdvancedPicker =
                        state.isPathEditable && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
                    onDirectoryClick = { if (!state.isSaving) onDirectoryClick(state.draft.path) },
                    onAdvancedDirectoryClick = {
                        if (!state.isSaving) onAdvancedDirectoryClick(state.draft.path)
                    },
                )
                HorizontalDivider()
                FolderDevicesHeader()
                FolderDevicesContent(
                    devices = state.devices,
                    onDeviceToggled = onDeviceToggled,
                    onPasswordChanged = onPasswordChanged,
                    onAddDeviceClick = { if (!state.isSaving) onAddDeviceClick() },
                )
                HorizontalDivider()
                FolderTypeRow(
                    folderType = state.draft.folderType,
                    accessExplanationRes = state.accessExplanationRes,
                    enabled = state.isFolderTypeContainerEnabled,
                    isTypeEnabled = state.isFolderTypeViewEnabled,
                    onClick = onFolderTypeClick,
                )
                HorizontalDivider()
                FolderFileWatcherRow(
                    checked = state.draft.fsWatcherEnabled,
                    onCheckedChange = onFsWatcherChanged,
                )
                HorizontalDivider()
                FolderFilePausedRow(
                    checked = state.draft.paused,
                    onCheckedChange = onPausedChanged,
                )
                if (state.isCustomSyncConditionsVisible) {
                    HorizontalDivider()
                    FolderCustomSyncConditionsSection(
                        checked = state.draft.customSyncConditionsEnabled,
                        detailsEnabled = state.isCustomSyncConditionsDetailsEnabled,
                        onCheckedChange = onCustomSyncConditionChanged,
                        onOpenDialogClick = {
                            if (!state.isSaving) {
                                onCustomSyncConditionsDialogClick(
                                    state.draft.id,
                                    state.draft.label.trim(),
                                )
                            }
                        },
                    )
                }
                if (state.isPullOrderVisible) {
                    HorizontalDivider()
                    FolderPullOrderRow(
                        pullOrder = state.draft.pullOrder,
                        onClick = {
                            if (!state.isSaving) onPullOrderClick(state.draft.pullOrder.apiValue)
                        },
                    )
                }
                HorizontalDivider()
                FolderVersioningRow(
                    versioning = state.versioningUi,
                    onClick = {
                        if (!state.isSaving) onVersioningClick(state.draft.versioning.toExtras())
                    },
                )
                if (state.isExpertOptionsVisible) {
                    HorizontalDivider()
                    FolderIgnoreDeleteRow(
                        checked = state.draft.ignoreDelete,
                        onCheckedChange = onIgnoreDeleteChanged,
                    )
                    HorizontalDivider()
                    FolderRunScriptRow(
                        checked = state.draft.runScriptEnabled,
                        onCheckedChange = onRunScriptChanged,
                    )
                }
                if (state.isIgnoreListVisible) {
                    HorizontalDivider()
                    FolderIgnoreListSection(
                        ignoreListText = state.draft.ignoreListText,
                        enabled = state.isIgnoreListEnabled,
                        errorMessage = state.ignoreListError,
                        onIgnoreListChanged = onIgnoreListChanged,
                    )
                }
            }
        }
        SavingOverlay(visible = state.isSaving)
        FolderDialogs(
            activeDialog = state.activeDialog,
            onDeleteConfirmed = onDeleteConfirmed,
            onDiscardConfirmed = onDiscardConfirmed,
            onDismiss = onDialogDismissed,
        )
    }
}
