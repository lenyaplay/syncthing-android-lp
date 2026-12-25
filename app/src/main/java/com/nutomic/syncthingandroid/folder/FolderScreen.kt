@file:JvmName("FolderScreen")

package com.nutomic.syncthingandroid.folder

import android.os.Build
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import com.nutomic.syncthingandroid.folder.components.*
import com.nutomic.syncthingandroid.theme.ApplicationTheme
import com.nutomic.syncthingandroid.ui.components.SavingOverlay

fun bind(
    composeView: ComposeView,
    viewModel: FolderViewModel,
    onAddDeviceClick: Runnable,
    onCustomSyncConditionsDialogClick: Runnable,
    onPullOrderClick: Runnable,
    onVersioningClick: Runnable,
    onDirectoryClick: Runnable,
    onAdvancedDirectoryClick: Runnable,
    onSaveClick: Runnable,
    onDeleteConfirmed: Runnable,
) {
    composeView.setViewCompositionStrategy(
        ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed,
    )
    composeView.setContent {
        ApplicationTheme {
            val state by viewModel.uiState.collectAsState()
            val isSaving by viewModel.savingFlow.collectAsState()

            FolderScreenContent(
                state = state,
                isSaving = isSaving,
                onBackClick = viewModel::onBackPressed,
                onSaveClick = onSaveClick::run,
                onDeleteClick = viewModel::onDeleteClicked,
                onDeleteConfirmed = onDeleteConfirmed::run,
                onDiscardConfirmed = viewModel::onDiscardConfirmed,
                onDialogDismissed = viewModel::onDialogDismissed,
                onLabelChanged = viewModel::onLabelChanged,
                onIdChanged = viewModel::onIdChanged,
                onDirectoryClick = onDirectoryClick::run,
                onAdvancedDirectoryClick = onAdvancedDirectoryClick::run,
                onDeviceToggled = viewModel::onDeviceToggled,
                onPasswordChanged = viewModel::onDeviceEncryptionPasswordChanged,
                onAddDeviceClick = onAddDeviceClick::run,
                onFolderTypeClick = viewModel::onFolderTypeClicked,
                onFsWatcherChanged = viewModel::onFsWatcherEnabledChanged,
                onPausedChanged = viewModel::onPausedChanged,
                onCustomSyncConditionChanged = viewModel::onCustomSyncConditionChanged,
                onCustomSyncConditionsDialogClick = onCustomSyncConditionsDialogClick::run,
                onPullOrderClick = onPullOrderClick::run,
                onVersioningClick = onVersioningClick::run,
                onIgnoreDeleteChanged = viewModel::onIgnoreDeleteChanged,
                onRunScriptChanged = viewModel::onRunScriptChanged,
                onIgnoreListChanged = viewModel::onIgnoreListChanged,
            )
        }
    }
}

@Composable
fun FolderScreenContent(
    state: FolderUiState,
    isSaving: Boolean,
    onBackClick: () -> Unit,
    onSaveClick: () -> Unit,
    onDeleteClick: () -> Unit,
    onDeleteConfirmed: () -> Unit,
    onDiscardConfirmed: () -> Unit,
    onDialogDismissed: () -> Unit,
    onLabelChanged: (String) -> Unit,
    onIdChanged: (String) -> Unit,
    onDirectoryClick: () -> Unit,
    onAdvancedDirectoryClick: () -> Unit,
    onDeviceToggled: (String, Boolean) -> Unit,
    onPasswordChanged: (String, String) -> Unit,
    onAddDeviceClick: () -> Unit,
    onFolderTypeClick: () -> Unit,
    onFsWatcherChanged: (Boolean) -> Unit,
    onPausedChanged: (Boolean) -> Unit,
    onCustomSyncConditionChanged: (Boolean) -> Unit,
    onCustomSyncConditionsDialogClick: () -> Unit,
    onPullOrderClick: () -> Unit,
    onVersioningClick: () -> Unit,
    onIgnoreDeleteChanged: (Boolean) -> Unit,
    onRunScriptChanged: (Boolean) -> Unit,
    onIgnoreListChanged: (String) -> Unit,
) {
    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            topBar = {
                FolderTopAppBar(
                    isCreateMode = state.isCreateMode,
                    isSaving = isSaving,
                    onBackClick = onBackClick,
                    onSaveClick = onSaveClick,
                    onDeleteClick = onDeleteClick,
                )
            },
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 8.dp),
            ) {
                FolderLabelRow(label = state.label, onLabelChanged = onLabelChanged)
                HorizontalDivider()
                FolderIdRow(id = state.id, enabled = state.isIdEditable, onIdChanged = onIdChanged)
                HorizontalDivider()
                FolderDirectoryRow(
                    path = state.path,
                    enabled = state.isPathEditable,
                    showAdvancedPicker = state.isPathEditable && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
                    onDirectoryClick = onDirectoryClick,
                    onAdvancedDirectoryClick = onAdvancedDirectoryClick,
                )
                HorizontalDivider()
                FolderDevicesHeader()
                FolderDevicesContent(
                    devices = state.devices,
                    onDeviceToggled = onDeviceToggled,
                    onPasswordChanged = onPasswordChanged,
                    onAddDeviceClick = onAddDeviceClick,
                )
                HorizontalDivider()
                FolderTypeRow(
                    folderType = state.folderType,
                    accessExplanationRes = state.accessExplanationRes,
                    enabled = state.isFolderTypeContainerEnabled,
                    isTypeEnabled = state.isFolderTypeViewEnabled,
                    onClick = onFolderTypeClick,
                )
                HorizontalDivider()
                FolderFileWatcherRow(
                    checked = state.fsWatcherEnabled,
                    onCheckedChange = onFsWatcherChanged,
                )
                HorizontalDivider()
                FolderFilePausedRow(
                    checked = state.paused,
                    onCheckedChange = onPausedChanged,
                )
                if (state.isCustomSyncConditionsVisible) {
                    HorizontalDivider()
                    FolderCustomSyncConditionsSection(
                        checked = state.customSyncConditionsEnabled,
                        detailsEnabled = state.isCustomSyncConditionsDetailsEnabled,
                        onCheckedChange = onCustomSyncConditionChanged,
                        onOpenDialogClick = onCustomSyncConditionsDialogClick,
                    )
                }
                if (state.isPullOrderVisible) {
                    HorizontalDivider()
                    FolderPullOrderRow(
                        pullOrder = state.pullOrder,
                        onClick = onPullOrderClick,
                    )
                }
                HorizontalDivider()
                FolderVersioningRow(
                    versioning = state.versioning,
                    onClick = onVersioningClick,
                )
                if (state.isExpertOptionsVisible) {
                    HorizontalDivider()
                    FolderIgnoreDeleteRow(
                        checked = state.ignoreDelete,
                        onCheckedChange = onIgnoreDeleteChanged,
                    )
                    HorizontalDivider()
                    FolderRunScriptRow(
                        checked = state.runScriptEnabled,
                        onCheckedChange = onRunScriptChanged,
                    )
                }
                if (state.isIgnoreListVisible) {
                    HorizontalDivider()
                    FolderIgnoreListSection(
                        ignoreListText = state.ignoreListText,
                        enabled = state.isIgnoreListEnabled,
                        onIgnoreListChanged = onIgnoreListChanged,
                    )
                }
            }
        }
        SavingOverlay(visible = isSaving)
        FolderDialogs(
            activeDialog = state.activeDialog,
            onDeleteConfirmed = onDeleteConfirmed,
            onDiscardConfirmed = onDiscardConfirmed,
            onDismiss = onDialogDismissed,
        )
    }
}

