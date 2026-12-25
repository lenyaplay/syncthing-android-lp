package com.nutomic.syncthingandroid.folder.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.ui.components.FormSwitchRow

@Composable
fun FolderCustomSyncConditionsSection(
    checked: Boolean,
    detailsEnabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    onOpenDialogClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        FormSwitchRow(
            iconRes = R.drawable.outline_autorenew_24,
            title = stringResource(R.string.custom_sync_conditions_title),
            description = stringResource(R.string.custom_sync_conditions_description),
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 56.dp)
                .clickable(
                    enabled = detailsEnabled,
                    role = Role.Button,
                    onClick = onOpenDialogClick,
                )
                .padding(start = 72.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                text = stringResource(R.string.custom_sync_conditions_dialog),
                style = MaterialTheme.typography.bodyLarge,
                color = if (detailsEnabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                },
            )
        }
    }
}
