package com.nutomic.syncthingandroid.activities.folderactivity

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.nutomic.syncthingandroid.R

@Composable
fun FolderDialogs(
    activeDialog: FolderDialog?,
    onDeleteConfirmed: () -> Unit,
    onDiscardConfirmed: () -> Unit,
    onDismiss: () -> Unit,
) {
    when (activeDialog) {
        FolderDialog.DELETE -> {
            AlertDialog(
                onDismissRequest = onDismiss,
                text = { Text(stringResource(R.string.remove_folder_confirm)) },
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
        FolderDialog.DISCARD -> {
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
