package com.vincenthzr.locationspoofer.ui.screen

import com.vincenthzr.locationspoofer.ui.components.AlertDialog
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.outlined.East
import androidx.compose.material.icons.outlined.North
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vincenthzr.locationspoofer.ui.theme.AccentBlue
import com.vincenthzr.locationspoofer.ui.theme.AppColors

@Composable
fun CustomCoordinateDialog(
    initialLat: String,
    initialLng: String,
    isDark: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String, String) -> Unit
) {
    // rememberSaveable：配置变更（如 API 33+ 语言切换）不再丢用户输入
    var lat by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(initialLat) }
    var lng by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(initialLng) }
    val textSecondary = AppColors.textSecondary(isDark)

    // 与 startSpoofing 同口径：可解析为有限 double 且 lat∈[-90,90] / lng∈[-180,180]
    fun coordValid(value: String, isLatitude: Boolean): Boolean {
        val v = value.toDoubleOrNull() ?: return false
        if (!v.isFinite()) return false
        return if (isLatitude) v in -90.0..90.0 else v in -180.0..180.0
    }
    fun allValid(): Boolean = coordValid(lat, isLatitude = true) && coordValid(lng, isLatitude = false)

    // 提交过一次非法输入后才显示错误，避免初始状态就标红
    var showValidationError by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    val invalidMessage = androidx.compose.ui.res.stringResource(com.vincenthzr.locationspoofer.ui.R.string.invalid_coordinates)

    val currentContext = androidx.compose.ui.platform.LocalContext.current
    val currentConfiguration = androidx.compose.ui.platform.LocalConfiguration.current

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.imePadding(),
        containerColor = androidx.compose.material3.MaterialTheme.colorScheme.surface,
        title = {
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalContext provides currentContext,
                androidx.compose.ui.platform.LocalConfiguration provides currentConfiguration
            ) {
                androidx.compose.material3.Text(
                    androidx.compose.ui.res.stringResource(com.vincenthzr.locationspoofer.ui.R.string.custom_coordinate_title),
                    color = androidx.compose.material3.MaterialTheme.colorScheme.onSurface,
                    fontSize = 18.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold
                )
            }
        },
        text = {
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalContext provides currentContext,
                androidx.compose.ui.platform.LocalConfiguration provides currentConfiguration
            ) {
                Column {
                    androidx.compose.material3.Text(
                        androidx.compose.ui.res.stringResource(com.vincenthzr.locationspoofer.ui.R.string.custom_coord_desc),
                        color = textSecondary,
                        fontSize = 14.sp
                    )
                    Spacer(Modifier.height(16.dp))
                    androidx.compose.material3.OutlinedTextField(
                        value = lng,
                        onValueChange = {
                            lng = it
                            if (showValidationError) showValidationError = !allValid()
                        },
                        label = {
                            androidx.compose.material3.Text(
                                androidx.compose.ui.res.stringResource(
                                    com.vincenthzr.locationspoofer.ui.R.string.longitude
                                )
                            )
                        },
                        placeholder = {
                            androidx.compose.material3.Text(
                                androidx.compose.ui.res.stringResource(
                                    com.vincenthzr.locationspoofer.ui.R.string.coordinate_hint
                                ), color = textSecondary
                            )
                        },
                        leadingIcon = {
                            androidx.compose.material3.Icon(
                                androidx.compose.material.icons.Icons.Outlined.East,
                                null,
                                tint = textSecondary,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal
                        ),
                        isError = showValidationError && !coordValid(lng, isLatitude = false),
                        supportingText = if (showValidationError && !coordValid(lng, isLatitude = false)) {
                            // supportingText 是 @Composable lambda：字符串在组合期取好，这里只渲染
                            val msg = invalidMessage
                            { androidx.compose.material3.Text(msg, color = androidx.compose.material3.MaterialTheme.colorScheme.error) }
                        } else null,
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        colors = coordinateFieldColors()
                    )
                    Spacer(Modifier.height(8.dp))
                    androidx.compose.material3.OutlinedTextField(
                        value = lat,
                        onValueChange = {
                            lat = it
                            if (showValidationError) showValidationError = !allValid()
                        },
                        label = {
                            androidx.compose.material3.Text(
                                androidx.compose.ui.res.stringResource(
                                    com.vincenthzr.locationspoofer.ui.R.string.latitude
                                )
                            )
                        },
                        placeholder = {
                            androidx.compose.material3.Text(
                                androidx.compose.ui.res.stringResource(
                                    com.vincenthzr.locationspoofer.ui.R.string.coordinate_hint
                                ), color = textSecondary
                            )
                        },
                        leadingIcon = {
                            androidx.compose.material3.Icon(
                                androidx.compose.material.icons.Icons.Outlined.North,
                                null,
                                tint = textSecondary,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal
                        ),
                        isError = showValidationError && !coordValid(lat, isLatitude = true),
                        supportingText = if (showValidationError && !coordValid(lat, isLatitude = true)) {
                            val msg = invalidMessage
                            { androidx.compose.material3.Text(msg, color = androidx.compose.material3.MaterialTheme.colorScheme.error) }
                        } else null,
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        colors = coordinateFieldColors()
                    )
                }
            }
        },
        confirmButton = {
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalContext provides currentContext,
                androidx.compose.ui.platform.LocalConfiguration provides currentConfiguration
            ) {
                androidx.compose.material3.TextButton(onClick = {
                    if (!allValid()) {
                        // 非法输入：就地提示并保持弹窗打开，不回调 onConfirm
                        showValidationError = true
                        return@TextButton
                    }
                    onConfirm(lat, lng)
                }) {
                    androidx.compose.material3.Text(
                        androidx.compose.ui.res.stringResource(com.vincenthzr.locationspoofer.ui.R.string.confirm),
                        color = AccentBlue
                    )
                }
            }
        },
        dismissButton = {
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalContext provides currentContext,
                androidx.compose.ui.platform.LocalConfiguration provides currentConfiguration
            ) {
                androidx.compose.material3.TextButton(onClick = onDismiss) {
                    androidx.compose.material3.Text(
                        androidx.compose.ui.res.stringResource(com.vincenthzr.locationspoofer.ui.R.string.cancel),
                        color = textSecondary
                    )
                }
            }
        }
    )
}

