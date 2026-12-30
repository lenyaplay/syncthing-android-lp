package com.nutomic.syncthingandroid.device.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.device.DeviceFolderUi
import com.nutomic.syncthingandroid.theme.ApplicationTheme
import com.nutomic.syncthingandroid.ui.components.ThemePreviews

@Composable
fun DeviceFoldersHeader(
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 56.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_device_hub_black_24dp_active),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(24.dp),
        )
        Spacer(modifier = Modifier.width(32.dp))
        Text(
            text = stringResource(R.string.folders),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
fun DeviceFoldersContent(
    folders: List<DeviceFolderUi>,
    onFolderToggled: (folderId: String, isShared: Boolean) -> Unit,
    onPasswordChanged: (folderId: String, password: String) -> Unit,
    onAddFolderClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val startInset = dimensionResource(R.dimen.material_divider_inset)

    if (folders.isEmpty()) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClick = onAddFolderClick)
                .padding(start = startInset, end = 16.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                text = stringResource(R.string.folders_list_empty),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        return
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        folders.forEach { folder ->
            key(folder.folderId) {
                DeviceFolderRow(
                    folder = folder,
                    startInset = startInset,
                    onToggled = { checked -> onFolderToggled(folder.folderId, checked) },
                    onPasswordChanged = { password -> onPasswordChanged(folder.folderId, password) },
                )
            }
        }
    }
}

@Composable
private fun DeviceFolderRow(
    folder: DeviceFolderUi,
    startInset: Dp,
    onToggled: (Boolean) -> Unit,
    onPasswordChanged: (String) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .toggleable(
                    value = folder.isShared,
                    role = Role.Switch,
                    onValueChange = onToggled,
                )
                .padding(start = startInset, end = 16.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = folder.displayName,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 12.dp),
            )
            Switch(
                checked = folder.isShared,
                onCheckedChange = null,
            )
        }

        if (folder.isShared) {
            OutlinedTextField(
                value = folder.encryptionPassword,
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
                    .padding(start = startInset, end = 16.dp, top = 4.dp, bottom = 8.dp),
            )
        }
    }
}

@ThemePreviews
@Composable
private fun DeviceFoldersSectionPreview() {
    ApplicationTheme {
        Surface {
            Column {
                DeviceFoldersHeader()
                DeviceFoldersContent(
                    folders = listOf(
                        DeviceFolderUi(
                            folderId = "camera",
                            displayName = "Camera",
                            isShared = true,
                            encryptionPassword = "secret",
                        ),
                        DeviceFolderUi(
                            folderId = "docs",
                            displayName = "Documents",
                            isShared = false,
                            encryptionPassword = "",
                        ),
                    ),
                    onFolderToggled = { _, _ -> },
                    onPasswordChanged = { _, _ -> },
                    onAddFolderClick = {},
                )
                HorizontalDivider()
                DeviceFoldersContent(
                    folders = emptyList(),
                    onFolderToggled = { _, _ -> },
                    onPasswordChanged = { _, _ -> },
                    onAddFolderClick = {},
                )
            }
        }
    }
}
