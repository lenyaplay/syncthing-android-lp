package com.nutomic.syncthingandroid.folder.components

import androidx.annotation.StringRes
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.folder.*
import com.nutomic.syncthingandroid.ui.components.FormClickableRow
import com.nutomic.syncthingandroid.ui.components.FormTextFieldRow

@Composable
fun FolderLabelRow(
    label: String,
    onLabelChanged: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    FormTextFieldRow(
        iconRes = R.drawable.baseline_sort_by_alpha_24,
        value = label,
        onValueChange = onLabelChanged,
        placeholder = stringResource(R.string.folder_label),
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.Words,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Done,
        ),
        modifier = modifier,
    )
}
@Composable
fun FolderIdRow(
    id: String,
    enabled: Boolean,
    onIdChanged: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    FormTextFieldRow(
        iconRes = R.drawable.ic_id,
        value = id,
        onValueChange = onIdChanged,
        placeholder = stringResource(R.string.folder_id),
        enabled = enabled,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Done,
        ),
        modifier = modifier,
    )
}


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

    FormClickableRow(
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
    FormClickableRow(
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

    FormClickableRow(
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
