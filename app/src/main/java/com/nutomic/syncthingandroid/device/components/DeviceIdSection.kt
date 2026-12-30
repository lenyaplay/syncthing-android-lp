package com.nutomic.syncthingandroid.device.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.theme.ApplicationTheme
import com.nutomic.syncthingandroid.ui.components.ThemePreviews

@Composable
fun DeviceIdRow(
    deviceId: String,
    isEditable: Boolean,
    showQrScanner: Boolean,
    onDeviceIdChanged: (String) -> Unit,
    onScanQrClick: () -> Unit,
    onShowQrClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val focusManager = LocalFocusManager.current
    val iconTint =
        if (isEditable) {
            MaterialTheme.colorScheme.onSurfaceVariant
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
        }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 56.dp)
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_id),
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(24.dp),
        )
        Spacer(modifier = Modifier.width(32.dp))
        OutlinedTextField(
            value = deviceId,
            onValueChange = { raw ->
                onDeviceIdChanged(raw.replace("\n", "").replace("\r", ""))
            },
            enabled = isEditable,
            singleLine = false,
            maxLines = 3,
            placeholder = { Text(stringResource(R.string.device_id)) },
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Characters,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(
                onDone = { focusManager.clearFocus() },
            ),
            modifier = Modifier.weight(1f),
        )
        if (isEditable) {
            if (showQrScanner) {
                Spacer(modifier = Modifier.width(4.dp))
                IconButton(onClick = onScanQrClick) {
                    Icon(
                        painter = painterResource(R.drawable.outline_qr_code_2_24),
                        contentDescription = stringResource(R.string.scan_qr_code_description),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                Spacer(modifier = Modifier.width(8.dp))
            }
        } else {
            Spacer(modifier = Modifier.width(4.dp))
            IconButton(onClick = onShowQrClick) {
                Icon(
                    painter = painterResource(R.drawable.baseline_share_24),
                    contentDescription = stringResource(R.string.share_device_id),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@ThemePreviews
@Composable
private fun DeviceIdRowPreview() {
    ApplicationTheme {
        Surface {
            Column {
                DeviceIdRow(
                    deviceId = "",
                    isEditable = true,
                    showQrScanner = true,
                    onDeviceIdChanged = {},
                    onScanQrClick = {},
                    onShowQrClick = {},
                )
                HorizontalDivider()
                DeviceIdRow(
                    deviceId = "AAAAAAA-BBBBBBB-CCCCCCC-DDDDDDD-EEEEEEE-FFFFFFF-GGGGGGG-HHHHHHH",
                    isEditable = false,
                    showQrScanner = true,
                    onDeviceIdChanged = {},
                    onScanQrClick = {},
                    onShowQrClick = {},
                )
            }
        }
    }
}
