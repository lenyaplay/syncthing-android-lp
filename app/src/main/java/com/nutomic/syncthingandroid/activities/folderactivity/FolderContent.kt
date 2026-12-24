package com.nutomic.syncthingandroid.activities.folderactivity

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.nutomic.syncthingandroid.R

@Composable
fun FolderFileWatcherRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    FolderSwitchRow(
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
    FolderSwitchRow(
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
    FolderSwitchRow(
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
    FolderSwitchRow(
        iconRes = R.drawable.terminal_24dp,
        title = stringResource(R.string.folder_run_script_caption),
        description = stringResource(R.string.folder_run_script_description),
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
    )
}
@Composable
fun FolderSwitchRow(
    @DrawableRes iconRes: Int,
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    description: String? = null,
    enabled: Boolean = true,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 56.dp)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(24.dp),
        )
        // В XML было drawablePadding=32dp; если хочешь вровень с оставшимися XML-строками на время
        // переезда — поставь 32.dp, для чистого Material 3 — 16.dp.
        Spacer(modifier = Modifier.width(32.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (!description.isNullOrEmpty()) {
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(modifier = Modifier.width(16.dp))
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
        )
    }
}
