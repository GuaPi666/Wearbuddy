package com.wear.wearbuddy.presentation.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.RadioButton
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.wear.wearbuddy.data.ExecEnv
import com.wear.wearbuddy.data.RemoteDevice
import com.wear.wearbuddy.presentation.BackEdgeButton
import com.wear.wearbuddy.presentation.EmptyHint
import com.wear.wearbuddy.presentation.LocalStrings
import com.wear.wearbuddy.presentation.LocalizedStrings
import com.wear.wearbuddy.presentation.plus
import com.wear.wearbuddy.vm.AppViewModel

/** 执行环境选择：云端工作 / 连接电脑（与手机端同一官方通道）。 */
@Composable
fun ExecEnvScreen(actions: AppViewModel, modifier: Modifier = Modifier) {
    val state by actions.ui.collectAsState()
    val s = LocalStrings.current
    val listState = rememberTransformingLazyColumnState()

    ScreenScaffold(
        scrollState = listState,
        modifier = modifier,
        contentPadding = PaddingValues(0.dp),
        edgeButton = { BackEdgeButton(actions::closeOverlay) }
    ) { padding ->
        TransformingLazyColumn(
            state = listState,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = padding + PaddingValues(start = 14.dp, end = 14.dp, top = 26.dp, bottom = 8.dp)
        ) {
            item {
                ListHeader(modifier = Modifier.fillMaxWidth(), transformation = null) {
                    Text(s.execEnvTitle)
                }
            }
            item {
                RadioButton(
                    selected = state.execEnv == ExecEnv.CLOUD,
                    onSelect = actions::useCloudEnv,
                    modifier = Modifier.fillMaxWidth(),
                    icon = { Icon(Icons.Rounded.Cloud, contentDescription = null) },
                    label = { Text(s.envCloud, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    secondaryLabel = { Text(s.envCloudHint, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                )
            }
            item {
                val localValue = state.selectedDeviceName.takeIf { it.isNotBlank() }
                    ?.let { "$s.envLocal · $it" } ?: s.envLocal
                RadioButton(
                    selected = state.execEnv == ExecEnv.LOCAL,
                    onSelect = actions::openDevices,
                    modifier = Modifier.fillMaxWidth(),
                    icon = { Icon(Icons.Rounded.Computer, contentDescription = null) },
                    label = { Text(localValue, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    secondaryLabel = { Text(s.envLocalHint, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                )
            }
        }
    }
}

/** 已授权在线设备列表（`/v2/as/conversation-sync/devices/online`）。 */
@Composable
fun DevicesScreen(actions: AppViewModel, modifier: Modifier = Modifier) {
    val state by actions.ui.collectAsState()
    val s = LocalStrings.current
    val listState = rememberTransformingLazyColumnState()

    ScreenScaffold(
        scrollState = listState,
        modifier = modifier,
        contentPadding = PaddingValues(0.dp),
        edgeButton = { BackEdgeButton(actions::closeOverlay) }
    ) { padding ->
        TransformingLazyColumn(
            state = listState,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = padding + PaddingValues(start = 14.dp, end = 14.dp, top = 26.dp, bottom = 8.dp)
        ) {
            item {
                ListHeader(modifier = Modifier.fillMaxWidth(), transformation = null) {
                    Text(s.devicesTitle)
                }
            }
            when {
                state.devicesLoading && state.devices.isEmpty() -> item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.size(8.dp))
                        Text(s.loading, style = MaterialTheme.typography.labelSmall)
                    }
                }
                state.devices.isEmpty() -> item {
                    EmptyHint(
                        state.devicesError ?: s.devicesEmpty,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                else -> items(state.devices, key = { it.id }) { device ->
                    DeviceCard(
                        device = device,
                        selected = state.execEnv == ExecEnv.LOCAL && state.selectedDeviceId == device.id,
                        s = s,
                        actions = actions
                    )
                }
            }
            item {
                Button(
                    onClick = actions::refreshDevices,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.filledTonalButtonColors(),
                    icon = { Icon(Icons.Rounded.Refresh, contentDescription = null) },
                    label = { Text(s.refresh, maxLines = 1) }
                )
            }
            if (state.execEnv == ExecEnv.LOCAL) item {
                Button(
                    onClick = actions::useCloudEnv,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.filledTonalButtonColors(),
                    icon = { Icon(Icons.Rounded.Cloud, contentDescription = null) },
                    label = { Text(s.switchToCloud, maxLines = 1) }
                )
            }
        }
    }
}

@Composable
private fun DeviceCard(
    device: RemoteDevice,
    selected: Boolean,
    s: LocalizedStrings,
    actions: AppViewModel
) {
    val status = if (device.online) s.deviceOnline else s.deviceOffline
    val subtitle = device.appVersion?.let { "v$it · $status" } ?: status
    RadioButton(
        selected = selected,
        onSelect = {
            if (device.online) actions.selectLocalDevice(device) else actions.showToast(s.deviceOffline)
        },
        modifier = Modifier.fillMaxWidth(),
        icon = { Icon(Icons.Rounded.Computer, contentDescription = null) },
        label = { Text(device.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        secondaryLabel = { Text(subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis) }
    )
}
