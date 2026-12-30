package com.nutomic.syncthingandroid.device

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.theme.ApplicationTheme
import com.nutomic.syncthingandroid.ui.components.ThemePreviews

@Composable
fun DeviceDialogs(
    activeDialog: DeviceDialog?,
    selectedCompression: CompressionUi,
    onCompressionSelected: (CompressionUi) -> Unit,
    onDeleteConfirmed: () -> Unit,
    onDiscardConfirmed: () -> Unit,
    onDismiss: () -> Unit,
) {
    when (activeDialog) {
        DeviceDialog.COMPRESSION -> {
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text(stringResource(R.string.compression)) },
                text = {
                    Column(modifier = Modifier.selectableGroup()) {
                        CompressionUi.entries.forEach { option ->
                            val selected = option == selectedCompression
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .selectable(
                                        selected = selected,
                                        role = Role.RadioButton,
                                        onClick = { onCompressionSelected(option) },
                                    )
                                    .padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(
                                    selected = selected,
                                    onClick = null,
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Text(
                                    text = stringResource(option.titleRes),
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(android.R.string.cancel))
                    }
                },
            )
        }
        DeviceDialog.DELETE -> {
            AlertDialog(
                onDismissRequest = onDismiss,
                text = { Text(stringResource(R.string.remove_device_confirm)) },
                confirmButton = {
                    TextButton(onClick = onDeleteConfirmed) {
                        Text(stringResource(android.R.string.yes))
                    }
                },
                dismissButton = {
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(android.R.string.no))
                    }
                },
            )
        }
        DeviceDialog.DISCARD -> {
            AlertDialog(
                onDismissRequest = onDismiss,
                text = { Text(stringResource(R.string.dialog_discard_changes)) },
                confirmButton = {
                    TextButton(onClick = onDiscardConfirmed) {
                        Text(stringResource(android.R.string.ok))
                    }
                },
                dismissButton = {
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(android.R.string.cancel))
                    }
                },
            )
        }
        null -> Unit
    }
}

@ThemePreviews
@Composable
private fun CompressionDialogPreview() {
    ApplicationTheme {
        DeviceDialogs(
            activeDialog = DeviceDialog.COMPRESSION,
            selectedCompression = CompressionUi.METADATA,
            onCompressionSelected = {},
            onDeleteConfirmed = {},
            onDiscardConfirmed = {},
            onDismiss = {},
        )
    }
}
