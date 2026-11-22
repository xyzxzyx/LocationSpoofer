package com.vincenthzr.locationspoofer.ui.screen

import com.vincenthzr.locationspoofer.ui.components.Dialog
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vincenthzr.locationspoofer.data.model.AppState
import com.vincenthzr.locationspoofer.ui.R
import com.vincenthzr.locationspoofer.ui.theme.AccentBlue
import com.vincenthzr.locationspoofer.ui.theme.AccentGreen
import com.vincenthzr.locationspoofer.ui.theme.AccentOrange
import com.vincenthzr.locationspoofer.ui.theme.AppColors

/**
 * "开始模拟"弹窗点确认时一次性提交的模拟选项（五个开关 + 海拔/变化范围 + 卫星数）。
 * 弹窗内编辑的是本地副本，只有确认才经 [com.vincenthzr.locationspoofer.viewmodel.commitSpoofingDialogOptions]
 * 落库；取消直接丢弃副本，全局状态与 settingsRepository 都不留痕。
 */
data class StartSpoofingOptions(
    val mockWifi: Boolean,
    val mockCell: Boolean,
    val mockBluetooth: Boolean,
    val enableJitter: Boolean,
    val restartAppsOnSpoof: Boolean,
    val altitudeInput: String,
    val altitudeVariationM: Int,
    val satelliteCountInput: String
)

@Composable
fun StartSpoofingDialog(
    uiState: AppState,
    isDark: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    onConfirmOptions: (StartSpoofingOptions) -> Unit
) {
    // 弹窗本地副本：进入弹窗时对五个开关与海拔/卫星数输入做快照，此后编辑只改副本。
    // 有本地数据(canMock*)的 mock 项默认置开——原"打开弹窗时默认开启"的语义，现在只作用于
    // 副本初始值，不再即时写全局状态/落盘。点"开始模拟"经 onConfirmOptions 一次性提交；
    // 取消（按钮或点外部 onDismissRequest）丢弃副本，不落任何痕迹。
    var mockWifi by remember { mutableStateOf(uiState.mockWifi || uiState.canMockWifi) }
    var mockCell by remember { mutableStateOf(uiState.mockCell || uiState.canMockCell) }
    var mockBluetooth by remember { mutableStateOf(uiState.mockBluetooth || uiState.canMockBluetooth) }
    var enableJitter by remember { mutableStateOf(uiState.enableJitter) }
    var restartAppsOnSpoof by remember { mutableStateOf(uiState.restartAppsOnSpoof) }
    var altitudeInput by remember { mutableStateOf(uiState.altitudeInput) }
    var altitudeVariationM by remember { mutableStateOf(uiState.altitudeVariationM) }
    var satelliteCountInput by remember { mutableStateOf(uiState.satelliteCountInput) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = AppColors.cardBackground(isDark),
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .imePadding()
        ) {
            Column(
                modifier = Modifier
                    .padding(20.dp)
                    .fillMaxWidth()
                    .heightIn(max = 620.dp)
            ) {
                Text(
                    text = stringResource(R.string.spoofing_options_title),
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Spacer(Modifier.height(8.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = stringResource(if (uiState.isMockMode) R.string.spoofing_options_desc_mock else R.string.spoofing_options_desc),
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.7f)
                    )
                    Spacer(Modifier.height(16.dp))

                    // 两种方案都根据当前点位的数据能力显示选项；在线数据源可在开始模拟时补齐数据。
                    val showWifiToggle = !uiState.isMockMode && (uiState.canMockWifi || uiState.wigleToken.isNotBlank())
                    val showCellToggle = !uiState.isMockMode && (uiState.canMockCell || uiState.opencellidToken.isNotBlank())
                    val showBluetoothToggle = !uiState.isMockMode && uiState.canMockBluetooth

                    if (showWifiToggle) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Outlined.Wifi,
                                null,
                                tint = AccentBlue,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(
                                stringResource(R.string.mock_wifi_data),
                                modifier = Modifier.weight(1f),
                                fontSize = 15.sp,
                                color = MaterialTheme.colorScheme.onBackground
                            )
                            Switch(checked = mockWifi, onCheckedChange = { mockWifi = it })
                        }
                    }

                    if (showCellToggle) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Outlined.CellTower,
                                null,
                                tint = AccentOrange,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(
                                stringResource(R.string.mock_cell_data),
                                modifier = Modifier.weight(1f),
                                fontSize = 15.sp,
                                color = MaterialTheme.colorScheme.onBackground
                            )
                            Switch(checked = mockCell, onCheckedChange = { mockCell = it })
                        }
                    }

                    if (showBluetoothToggle) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Outlined.Bluetooth,
                                null,
                                tint = AccentGreen,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(
                                stringResource(R.string.mock_bluetooth_data),
                                modifier = Modifier.weight(1f),
                                fontSize = 15.sp,
                                color = MaterialTheme.colorScheme.onBackground
                            )
                            Switch(
                                checked = mockBluetooth,
                                onCheckedChange = { mockBluetooth = it })
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Outlined.GraphicEq,
                            null,
                            tint = AccentBlue,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            stringResource(R.string.enable_slight_jitter),
                            modifier = Modifier.weight(1f),
                            fontSize = 15.sp,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Switch(checked = enableJitter, onCheckedChange = { enableJitter = it })
                    }

                    if (!uiState.isMockMode) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Outlined.RestartAlt,
                                null,
                                tint = AccentBlue,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(
                                stringResource(R.string.restart_apps_on_spoof),
                                modifier = Modifier.weight(1f),
                                fontSize = 15.sp,
                                color = MaterialTheme.colorScheme.onBackground
                            )
                            Switch(
                                checked = restartAppsOnSpoof,
                                onCheckedChange = { restartAppsOnSpoof = it })
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    AltitudeSettingsCard(
                        altitudeInput = altitudeInput,
                        variationM = altitudeVariationM,
                        onAltitudeChange = { altitudeInput = it },
                        onVariationChange = { altitudeVariationM = it }
                    )
                    if (!uiState.isMockMode) {
                        Spacer(Modifier.height(8.dp))
                        androidx.compose.material3.OutlinedTextField(
                            value = satelliteCountInput,
                            onValueChange = { satelliteCountInput = it },
                            label = { Text(stringResource(R.string.satellite_count), fontSize = 12.sp) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                keyboardType = androidx.compose.ui.text.input.KeyboardType.Number
                            ),
                            colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = AccentBlue,
                                focusedLabelColor = AccentBlue
                            )
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(R.string.cancel))
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = {
                            // 确认才把副本一次性提交（接线处落库并同步运行中配置），再启动模拟
                            onConfirmOptions(
                                StartSpoofingOptions(
                                    mockWifi = mockWifi,
                                    mockCell = mockCell,
                                    mockBluetooth = mockBluetooth,
                                    enableJitter = enableJitter,
                                    restartAppsOnSpoof = restartAppsOnSpoof,
                                    altitudeInput = altitudeInput,
                                    altitudeVariationM = altitudeVariationM,
                                    satelliteCountInput = satelliteCountInput
                                )
                            )
                            onConfirm()
                        },
                        shape = RoundedCornerShape(8.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = AccentBlue)
                    ) {
                        Text(stringResource(R.string.start_simulation))
                    }
                }
            }
        }
    }
}
