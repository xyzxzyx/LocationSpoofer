package com.vincenthzr.locationspoofer.ui.screen.tabs.route

import com.vincenthzr.locationspoofer.ui.components.Dialog
import android.widget.Toast
import androidx.compose.foundation.background
import com.vincenthzr.locationspoofer.ui.theme.isAppInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.vincenthzr.locationspoofer.ui.R
import com.vincenthzr.locationspoofer.data.model.RoutePoint
import kotlinx.coroutines.launch
import com.vincenthzr.locationspoofer.ui.theme.AccentBlue
import com.vincenthzr.locationspoofer.ui.theme.AppColors
import com.vincenthzr.locationspoofer.ui.theme.noRippleClickable
import com.vincenthzr.locationspoofer.viewmodel.MainViewModel
import com.vincenthzr.locationspoofer.viewmodel.SaveRouteResult
import com.vincenthzr.locationspoofer.viewmodel.saveRoute
import top.yukonga.miuix.kmp.basic.Card as MiuixCard

@Composable
fun SaveRouteDialog(
    routePoints: List<RoutePoint>,
    viewModel: MainViewModel,
    isDark: Boolean = isAppInDarkTheme(),
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    // 带动态参数的格式串：hoist 模板后在回调里 .format(...)（lint: LocalContextGetResourceValueCall）
    val saveSuccessText = stringResource(R.string.save_success)
    val duplicateNameText = stringResource(R.string.route_name_duplicate)
    val saveFailedText = stringResource(R.string.route_save_failed)
    var routeName by remember { mutableStateOf("") }
    var showDuplicateHint by remember { mutableStateOf(false) }
    // 保存请求进行中：按钮/回车防重入，直到拿到保存结果
    var isSaving by remember { mutableStateOf(false) }
    // 点击保存瞬间用的最新已收集列表（VM 的 savedRoutes 由 Room Flow 驱动，见 MainViewModelSettings），
    // 只作入口级拦截；插入前的最终重名复查在 saveRoute 协程内查 DB 快照，兜住这里的竞态窗口
    val appState by viewModel.uiState.collectAsState()
    val focusRequester = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val textSecondary = AppColors.textSecondary(isDark)

    fun hasDuplicateName(name: String): Boolean =
        appState.savedRoutes.any { it.name == name.trim() }

    fun confirmSave() {
        val trimmed = routeName.trim()
        if (trimmed.isEmpty() || isSaving) return
        if (hasDuplicateName(trimmed)) {
            showDuplicateHint = true
            Toast.makeText(context, duplicateNameText, Toast.LENGTH_SHORT).show()
            return
        }
        showDuplicateHint = false
        isSaving = true
        scope.launch {
            when (viewModel.saveRoute(trimmed, routePoints)) {
                SaveRouteResult.Success -> {
                    Toast.makeText(context, saveSuccessText, Toast.LENGTH_SHORT).show()
                    onDismiss()
                }
                // 入口快照没拦住、DB 里已有同名（并发保存/导入产生）：提示换名，不关弹窗
                SaveRouteResult.DuplicateName -> {
                    isSaving = false
                    showDuplicateHint = true
                    Toast.makeText(context, duplicateNameText, Toast.LENGTH_SHORT).show()
                }
                SaveRouteResult.Failed -> {
                    isSaving = false
                    Toast.makeText(context, saveFailedText, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        MiuixCard(
            modifier = Modifier
                .fillMaxWidth(0.90f)
                .padding(vertical = 20.dp)
                .imePadding(),
            cornerRadius = 24.dp,
            insideMargin = PaddingValues(20.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // 顶部标题
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(AccentBlue.copy(alpha = 0.12f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Rounded.BookmarkAdd,
                            contentDescription = null,
                            tint = AccentBlue,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.bookmark_current_route),
                            fontSize = 17.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            stringResource(R.string.selected_waypoints_count, routePoints.size),
                            fontSize = 12.sp,
                            color = textSecondary
                        )
                    }
                }

                // MIUIX 胶囊输入框
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(
                            if (isDark) Color.White.copy(alpha = 0.06f) else Color.Black.copy(alpha = 0.04f)
                        )
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        BasicTextField(
                            value = routeName,
                            onValueChange = {
                                routeName = it
                                showDuplicateHint = false
                            },
                            textStyle = TextStyle(
                                fontSize = 15.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                                fontWeight = FontWeight.Medium
                            ),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(
                                imeAction = ImeAction.Done
                            ),
                            keyboardActions = KeyboardActions(
                                onDone = {
                                    if (routeName.isNotBlank() && !isSaving) {
                                        confirmSave()
                                    }
                                }
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .focusRequester(focusRequester),
                            decorationBox = { innerTextField ->
                                Box(modifier = Modifier.fillMaxWidth()) {
                                    if (routeName.isEmpty()) {
                                        Text(
                                            text = stringResource(R.string.route_name),
                                            fontSize = 15.sp,
                                            color = textSecondary.copy(alpha = 0.6f)
                                        )
                                    }
                                    innerTextField()
                                }
                            }
                        )

                        if (routeName.isNotEmpty()) {
                            IconButton(
                                onClick = { routeName = "" },
                                modifier = Modifier.size(24.dp)
                            ) {
                                Icon(
                                    Icons.Rounded.Close,
                                    contentDescription = null,
                                    tint = textSecondary.copy(alpha = 0.6f),
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }

                if (showDuplicateHint) {
                    Text(
                        text = duplicateNameText,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                // 底部操作按钮
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                if (isDark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.05f)
                            )
                            .noRippleClickable(onClick = onDismiss),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.cancel),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                        )
                    }

                    Button(
                        onClick = {
                            if (routeName.isNotBlank()) {
                                confirmSave()
                            }
                        },
                        enabled = routeName.isNotBlank() && !isSaving,
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AccentBlue,
                            disabledContainerColor = if (isDark) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.08f),
                            disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f)
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.save),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}
