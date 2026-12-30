package com.nutomic.syncthingandroid.device.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.device.DiscoveredDeviceUi
import com.nutomic.syncthingandroid.theme.ApplicationTheme
import com.nutomic.syncthingandroid.ui.components.ThemePreviews

@Composable
fun DeviceDiscoveredSection(
    discoveredDevices: List<DiscoveredDeviceUi>,
    isLocalDiscoveryEnabled: Boolean,
    onRefreshClick: () -> Unit,
    onDeviceSelected: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val startInset = dimensionResource(R.dimen.material_divider_inset)

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 56.dp)
                .clickable(role = Role.Button, onClick = onRefreshClick)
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
                text = stringResource(R.string.discovered_devices_title),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Icon(
                painter = painterResource(R.drawable.baseline_refresh_24),
                contentDescription = stringResource(R.string.refresh),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        }

        if (discoveredDevices.isEmpty()) {
            val emptyMessage =
                if (isLocalDiscoveryEnabled) {
                    stringResource(
                        R.string.discovered_device_list_empty,
                        stringResource(R.string.url_syncthing_homepage),
                    )
                } else {
                    stringResource(R.string.local_discovery_disabled)
                }
            Text(
                text = emptyMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = startInset, end = 16.dp, top = 4.dp, bottom = 12.dp),
            )
        } else {
            discoveredDevices.forEach { device ->
                key(device.deviceId) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .clickable(role = Role.Button) { onDeviceSelected(device.deviceId) }
                            .padding(start = startInset, end = 16.dp, top = 8.dp, bottom = 8.dp),
                    ) {
                        Text(
                            text = device.deviceId,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        if (device.addresses.isNotEmpty()) {
                            Text(
                                text = device.addresses.joinToString(", "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@ThemePreviews
@Composable
private fun DeviceDiscoveredSectionPreview() {
    ApplicationTheme {
        Surface {
            Column {
                DeviceDiscoveredSection(
                    discoveredDevices = listOf(
                        DiscoveredDeviceUi(
                            deviceId = "AAAAAAA-BBBBBBB-CCCCCCC-DDDDDDD-EEEEEEE-FFFFFFF-GGGGGGG-HHHHHHH",
                            addresses = listOf("tcp://192.168.1.42:22000", "quic://192.168.1.42:22000"),
                        ),
                        DiscoveredDeviceUi(
                            deviceId = "1111111-2222222-3333333-4444444-5555555-6666666-7777777-8888888",
                            addresses = emptyList(),
                        ),
                    ),
                    isLocalDiscoveryEnabled = true,
                    onRefreshClick = {},
                    onDeviceSelected = {},
                )
                HorizontalDivider()
                DeviceDiscoveredSection(
                    discoveredDevices = emptyList(),
                    isLocalDiscoveryEnabled = true,
                    onRefreshClick = {},
                    onDeviceSelected = {},
                )
                HorizontalDivider()
                DeviceDiscoveredSection(
                    discoveredDevices = emptyList(),
                    isLocalDiscoveryEnabled = false,
                    onRefreshClick = {},
                    onDeviceSelected = {},
                )
            }
        }
    }
}
