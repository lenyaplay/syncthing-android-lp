package com.nutomic.syncthingandroid.activities.folderactivity

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
fun FolderTypeRow(
    folderType: FolderTypeUi?,
    @StringRes accessExplanationRes: Int?,
    enabled: Boolean,
    isTypeEnabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val captionColor = MaterialTheme.colorScheme.onSurfaceVariant
    val disabledCaptionColor = captionColor.copy(alpha = 0.38f)

    FolderClickableRow(
        iconRes = folderType?.iconRes ?: R.drawable.filled_lock_24,
        title = stringResource(R.string.folder_type),
        enabled = enabled,
        onClick = onClick,
        modifier = modifier,
    ) {
        if (folderType != null) {
            Text(
                text = stringResource(folderType.titleRes),
                style = MaterialTheme.typography.bodySmall,
                color = if (enabled && isTypeEnabled) captionColor else disabledCaptionColor,
            )
            Text(
                text = stringResource(folderType.descriptionRes),
                style = MaterialTheme.typography.bodySmall,
                color = if (enabled) captionColor else disabledCaptionColor,
            )
        }
        if (accessExplanationRes != null) {
            Text(
                text = stringResource(accessExplanationRes),
                style = MaterialTheme.typography.bodySmall,
                color = if (enabled) captionColor else disabledCaptionColor,
            )
        }
    }
}

@Composable
fun FolderPullOrderRow(
    pullOrder: PullOrderUi?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    FolderClickableRow(
        iconRes = R.drawable.baseline_content_copy_24,
        title = stringResource(R.string.pull_order),
        onClick = onClick,
        modifier = modifier,
    ) {
        if (pullOrder != null) {
            Text(
                text = stringResource(pullOrder.titleRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(pullOrder.descriptionRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
@Composable
fun FolderVersioningRow(
    versioning: VersioningUi?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val captionColor = MaterialTheme.colorScheme.onSurfaceVariant

    val typeText: String?
    val descriptionText: String?
    when (versioning) {
        is VersioningUi.None -> {
            typeText = stringResource(R.string.none)
            descriptionText = null
        }
        is VersioningUi.Simple -> {
            typeText = stringResource(R.string.type_simple)
            descriptionText = stringResource(R.string.simple_versioning_info, versioning.keep.orEmpty())
        }
        is VersioningUi.Trashcan -> {
            typeText = stringResource(R.string.type_trashcan)
            descriptionText = stringResource(R.string.trashcan_versioning_info, versioning.cleanoutDays.orEmpty())
        }
        is VersioningUi.Staggered -> {
            typeText = stringResource(R.string.type_staggered)
            descriptionText = stringResource(
                R.string.staggered_versioning_info,
                versioning.maxAgeDays,
                versioning.versionsPath.orEmpty(),
            )
        }
        is VersioningUi.External -> {
            typeText = stringResource(R.string.type_external)
            descriptionText = stringResource(R.string.external_versioning_info, versioning.command.orEmpty())
        }
        null -> {
            typeText = null
            descriptionText = null
        }
    }

    FolderClickableRow(
        iconRes = R.drawable.outline_restore_24,
        title = stringResource(R.string.file_versioning),
        onClick = onClick,
        modifier = modifier,
    ) {
        Text(
            text = stringResource(R.string.file_versioning_generic_description),
            style = MaterialTheme.typography.bodySmall,
            color = captionColor,
        )
        if (typeText != null) {
            Text(
                text = typeText,
                style = MaterialTheme.typography.bodySmall,
                color = captionColor,
            )
        }
        if (!descriptionText.isNullOrEmpty()) {
            Text(
                text = descriptionText,
                style = MaterialTheme.typography.bodySmall,
                color = captionColor,
            )
        }
    }
}
@Composable
fun FolderClickableRow(
    @DrawableRes iconRes: Int,
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    subtitleContent: @Composable ColumnScope.() -> Unit,
) {
    val titleColor = if (enabled) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    }
    val iconTint = if (enabled) {
        MaterialTheme.colorScheme.onSurfaceVariant
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 56.dp)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(24.dp),
        )
        Spacer(modifier = Modifier.width(32.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = titleColor,
            )
            subtitleContent()
        }
    }
}
