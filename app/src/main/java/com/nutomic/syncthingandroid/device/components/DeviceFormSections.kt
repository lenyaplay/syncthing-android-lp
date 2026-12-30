package com.nutomic.syncthingandroid.device.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.device.CompressionUi
import com.nutomic.syncthingandroid.device.DeviceConnectionUi
import com.nutomic.syncthingandroid.ui.components.FormClickableRow
import com.nutomic.syncthingandroid.ui.components.FormSwitchRow
import com.nutomic.syncthingandroid.ui.components.FormTextFieldRow

@Composable
fun DeviceNameRow(
    name: String,
    onNameChanged: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    FormTextFieldRow(
        iconRes = R.drawable.baseline_sort_by_alpha_24,
        value = name,
        onValueChange = onNameChanged,
        placeholder = stringResource(R.string.name),
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.Words,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Done,
        ),
        modifier = modifier,
    )
}

@Composable
fun DeviceAddressesRow(
    addressesText: String,
    onAddressesChanged: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    FormTextFieldRow(
        iconRes = R.drawable.baseline_link_24,
        value = addressesText,
        onValueChange = onAddressesChanged,
        placeholder = stringResource(R.string.addresses),
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Done,
        ),
        modifier = modifier,
    )
}

@Composable
fun DeviceCompressionRow(
    compression: CompressionUi,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    FormClickableRow(
        iconRes = R.drawable.ic_zip_box_black_24dp_active,
        title = stringResource(R.string.compression),
        onClick = onClick,
        modifier = modifier,
    ) {
        Text(
            text = stringResource(compression.titleRes),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
fun DeviceIntroducerRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    FormSwitchRow(
        iconRes = R.drawable.ic_phonelink_black_24dp_active,
        title = stringResource(R.string.introducer),
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
    )
}

@Composable
fun DeviceAutoAcceptFoldersRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    FormSwitchRow(
        iconRes = R.drawable.baseline_auto_fix_high_24,
        title = stringResource(R.string.autoAcceptFolders),
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
    )
}

@Composable
fun DevicePausedRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    FormSwitchRow(
        iconRes = R.drawable.baseline_pause_circle_outline_24,
        title = stringResource(R.string.pause_device),
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
    )
}

@Composable
fun DeviceUntrustedRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    FormSwitchRow(
        iconRes = R.drawable.filled_lock_24,
        title = stringResource(R.string.untrusted_device),
        description = stringResource(R.string.untrusted_device_explanation),
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
    )
}

@Composable
fun DeviceCustomSyncConditionsSection(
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

@Composable
fun DeviceConnectionInfoSection(
    connection: DeviceConnectionUi,
    onRefreshClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hasAddress = connection.address.isNotBlank()
    val hasVersion = connection.clientVersion.isNotBlank()
    if (!hasAddress && !hasVersion) return

    val primaryLabelRes =
        if (hasAddress) R.string.current_address else R.string.syncthing_version_title
    val primaryValue = if (hasAddress) connection.address else connection.clientVersion

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 56.dp)
                .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_info_black_24dp_inactive),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
            Spacer(modifier = Modifier.width(32.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(primaryLabelRes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = primaryValue,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            IconButton(onClick = onRefreshClick) {
                Icon(
                    painter = painterResource(R.drawable.baseline_refresh_24),
                    contentDescription = stringResource(R.string.refresh),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (hasAddress && hasVersion) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .padding(start = 72.dp, end = 16.dp, top = 4.dp, bottom = 8.dp),
            ) {
                Text(
                    text = stringResource(R.string.syncthing_version_title),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = connection.clientVersion,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}
