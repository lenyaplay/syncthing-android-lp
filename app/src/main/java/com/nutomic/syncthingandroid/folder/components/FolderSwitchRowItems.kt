package com.nutomic.syncthingandroid.folder.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.ui.components.FormSwitchRow

@Composable
fun FolderFileWatcherRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    FormSwitchRow(
        iconRes = R.drawable.outline_autorenew_24,
        title = stringResource(R.string.folder_fileWatcher),
        description = stringResource(R.string.folder_fileWatcherDescription),
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
    )
}

@Composable
fun FolderFilePausedRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    FormSwitchRow(
        iconRes = R.drawable.baseline_pause_circle_outline_24,
        title = stringResource(R.string.folder_pause),
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
    )
}
@Composable
fun FolderIgnoreDeleteRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    FormSwitchRow(
        iconRes = R.drawable.baseline_delete_forever_24,
        title = stringResource(R.string.folder_ignore_delete_caption),
        description = stringResource(R.string.folder_ignore_delete_description),
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
    )
}
@Composable
fun FolderRunScriptRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    FormSwitchRow(
        iconRes = R.drawable.terminal_24dp,
        title = stringResource(R.string.folder_run_script_caption),
        description = stringResource(R.string.folder_run_script_description),
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
    )
}
