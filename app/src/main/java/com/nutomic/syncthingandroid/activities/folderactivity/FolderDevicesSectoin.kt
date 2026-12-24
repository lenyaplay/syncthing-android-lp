@file:JvmName("FolderDevicesSection")
package com.nutomic.syncthingandroid.activities.folderactivity

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.theme.ApplicationTheme

fun bind(
    composeView: ComposeView,
    viewModel: FolderViewModel,
    onAddDeviceClick: Runnable,
    onCustomSyncConditionsDialogClick: Runnable,
    onPullOrderClick: Runnable,
    onVersioningClick: Runnable,
) {
    composeView.setViewCompositionStrategy(
        ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed
    )
    composeView.setContent {
        ApplicationTheme {
            val state by viewModel.uiState.collectAsState()
            Column {
                FolderDevicesContent(
                    devices = state.devices,
                    onDeviceToggled = viewModel::onDeviceToggled,
                    onPasswordChanged = viewModel::onDeviceEncryptionPasswordChanged,
                    onAddDeviceClick = onAddDeviceClick::run,
                )
                FolderTypeRow(
                    folderType = state.folderType,
                    accessExplanationRes = state.accessExplanationRes,
                    enabled = state.isFolderTypeContainerEnabled,
                    isTypeEnabled = state.isFolderTypeViewEnabled,
                    onClick = viewModel::onFolderTypeClicked,
                )
                FolderFileWatcherRow(
                    checked = state.fsWatcherEnabled,
                    onCheckedChange = viewModel::onFsWatcherEnabledChanged,
                )
                FolderFilePausedRow(
                    checked = state.paused,
                    onCheckedChange = viewModel::onPausedChanged,
                )
                if (state.isCustomSyncConditionsVisible) {
                    FolderCustomSyncConditionsSection(
                        checked = state.customSyncConditionsEnabled,
                        detailsEnabled = state.isCustomSyncConditionsDetailsEnabled,
                        onCheckedChange = viewModel::onCustomSyncConditionChanged,
                        onOpenDialogClick = onCustomSyncConditionsDialogClick::run,
                    )
                }
                if (state.isPullOrderVisible) {
                    FolderPullOrderRow(
                        pullOrder = state.pullOrder,
                        onClick = onPullOrderClick::run,
                    )
                }
                FolderVersioningRow(
                    versioning = state.versioning,
                    onClick = onVersioningClick::run,
                )
                if (state.isExpertOptionsVisible) {
                    FolderIgnoreDeleteRow(
                        checked = state.ignoreDelete,
                        onCheckedChange = viewModel::onIgnoreDeleteChanged,
                    )
                    HorizontalDivider()
                    FolderRunScriptRow(
                        checked = state.runScriptEnabled,
                        onCheckedChange = viewModel::onRunScriptChanged,
                    )
                }
                if (state.isIgnoreListVisible) {
                    FolderIgnoreListSection(
                        ignoreListText = state.ignoreListText,
                        enabled = state.isIgnoreListEnabled,
                        onIgnoreListChanged = viewModel::onIgnoreListChanged,
                    )
                }
            }
        }
    }
}

@Composable
fun FolderDevicesContent(
    devices: List<FolderDeviceUi>,
    onDeviceToggled: (deviceId: String, isShared: Boolean) -> Unit,
    onPasswordChanged: (deviceId: String, password: String) -> Unit,
    onAddDeviceClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val startInset = dimensionResource(R.dimen.material_divider_inset)

    if (devices.isEmpty()) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(onClick = onAddDeviceClick)
                .padding(start = startInset, end = 16.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                text = stringResource(R.string.devices_list_empty),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        return
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        devices.forEach { device ->
            key(device.deviceId) {
                DeviceRow(
                    device = device,
                    startInset = startInset,
                    onToggled = { checked -> onDeviceToggled(device.deviceId, checked) },
                    onPasswordChanged = { password -> onPasswordChanged(device.deviceId, password) },
                )
            }
        }
    }
}

@Composable
private fun DeviceRow(
    device: FolderDeviceUi,
    startInset: androidx.compose.ui.unit.Dp,
    onToggled: (Boolean) -> Unit,
    onPasswordChanged: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = startInset, end = 16.dp, top = 4.dp, bottom = 4.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onToggled(!device.isShared) },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = device.displayName,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 12.dp),
            )
            Switch(
                checked = device.isShared,
                onCheckedChange = onToggled,
            )
        }

        if (device.isShared) {
            OutlinedTextField(
                value = device.encryptionPassword,
                onValueChange = onPasswordChanged,
                placeholder = { Text(stringResource(R.string.deviceEncryptionPasswordHint)) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    autoCorrectEnabled = false,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 8.dp),
            )
        }
    }
}
