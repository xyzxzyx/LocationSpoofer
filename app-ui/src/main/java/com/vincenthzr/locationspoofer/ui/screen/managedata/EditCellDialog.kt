package com.vincenthzr.locationspoofer.ui.screen.managedata

import com.vincenthzr.locationspoofer.ui.components.Dialog
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.vincenthzr.locationspoofer.ui.R
import com.vincenthzr.locationspoofer.ui.theme.AccentBlue
import com.vincenthzr.locationspoofer.ui.theme.AccentOrange
import com.vincenthzr.locationspoofer.ui.theme.noRippleClickable

@Composable
fun EditCellDialog(
    initialItem: EditableCellItem?,
    isDark: Boolean,
    onDismiss: () -> Unit,
    onSave: (
        cellKey: String,
        type: String,
        mcc: Int,
        mnc: Int,
        tac: Int,
        ci: Int,
        pci: Int,
        lac: Int,
        cid: Int,
        psc: Int,
        nci: Long,
        networkId: Int,
        systemId: Int,
        basestationId: Int,
        dbm: Int,
        isRegistered: Boolean,
        isDesignated: Boolean
    ) -> Unit
) {
    val isEdit = initialItem != null
    var type by remember { mutableStateOf(initialItem?.type?.uppercase() ?: "LTE") }
    var mccStr by remember { mutableStateOf(initialItem?.mcc?.toString() ?: "460") }
    var mncStr by remember { mutableStateOf(initialItem?.mnc?.toString() ?: "0") }

    var tacStr by remember { mutableStateOf(if (initialItem != null) (if (initialItem.tac != 0) initialItem.tac else initialItem.lac).toString() else "28854") }
    var ciStr by remember { mutableStateOf(if (initialItem != null) (if (initialItem.ci != 0) initialItem.ci else initialItem.cid).toString() else "1234567") }
    var pciStr by remember { mutableStateOf(if (initialItem != null) (if (initialItem.pci != 0) initialItem.pci else initialItem.psc).toString() else "123") }

    // NR 用 Long 承载 NCI（32 位 Int 装不下 NR 的 36 位 NCI）。
    // 预填规则：编辑且原 nci>0 时回填原值；原值为 0（HEAD 旧版把 NR 身份错写成 ci.toLong()=0
    // 的存量行）或新建时给一个合法示例。保存时空/不可解析保留 initialItem 原值，绝不回退 0、
    // 不再从 ci（Int，会截断/清零）推导。
    var nciStr by remember { mutableStateOf(if (initialItem != null && initialItem.nci > 0) initialItem.nci.toString() else "12345678901") }

    var dbm by remember { mutableIntStateOf(initialItem?.dbm ?: -85) }
    var isRegistered by remember { mutableStateOf(initialItem?.isRegistered ?: true) }
    var isDesignated by remember { mutableStateOf(initialItem?.isDesignated ?: true) }

    // 输入校验：限位数/范围，越界标红并禁用保存（不再静默落回默认值）。
    // 上限必须与保存解析一致：MCC/MNC/TAC/CI/PCI 保存时都经 toInt() 写入 Int 字段
    // （Entities.kt CellDevice），校验上限一律不得超 Int.MAX_VALUE，否则点保存即
    // NumberFormatException 崩溃；NR 的 36 位完整身份只允许进 Long 型 NCI 输入框。
    // 0 是采集/导入行未用身份字段的合法存量值（NR ci=0、CDMA 全 0），TAC/CI/PCI
    // 必须放行 0，保证「打开已有行不改任何值即可原样保存」；仍拦截的是非零越界值。
    val mccValid = remember(mccStr) { mccStr.isNotEmpty() && mccStr.toIntOrNull() in 100..999 }
    val mncValid = remember(mncStr) { mncStr.isNotEmpty() && mncStr.toIntOrNull() in 0..999 }
    val tacValid = remember(tacStr, type) {
        val v = tacStr.toLongOrNull()
        v != null && v >= 0 && v <= if (type == "NR") Int.MAX_VALUE.toLong() else 65_535L
    }
    val ciValid = remember(ciStr, type) {
        val v = ciStr.toLongOrNull()
        v != null && v >= 0 && v <= if (type == "NR") Int.MAX_VALUE.toLong() else 268_435_455L
    }
    val pciValid = remember(pciStr, type) {
        val v = pciStr.toIntOrNull()
        when (type) {
            "LTE", "NR" -> v != null && v in 0..503
            "WCDMA" -> v != null && v in 0..511
            else -> v != null && v in 0..63
        }
    }
    // NCI：Long 输入框独立承载 NR 身份（1..2^36-1）。编辑时空输入=保留 initialItem 原值
    // （保存为 toLongOrNull() ?: initialItem.nci，绝不回退 0），因此编辑时空不算错；
    // 新建必须填合法值。20 位以上超出 Long 解析范围同样标红拦截。
    val nciValid = remember(nciStr, type) {
        if (type != "NR") return@remember true
        if (nciStr.isEmpty()) return@remember initialItem != null
        val v = nciStr.toLongOrNull()
        v != null && v > 0 && v <= 68_719_476_735L
    }
    val formValid = mccValid && mncValid && tacValid && ciValid && pciValid && nciValid
    val invalidHint = stringResource(R.string.cell_input_invalid)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .fillMaxHeight(0.85f),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
        ) {
            Column(modifier = Modifier.fillMaxSize().padding(20.dp)) {
                // 顶部标题
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(RoundedCornerShape(11.dp))
                                .background(AccentOrange.copy(alpha = 0.12f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Rounded.CellTower,
                                contentDescription = null,
                                tint = AccentOrange,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = stringResource(if (isEdit) R.string.edit_cell_title else R.string.new_cell_title),
                            fontSize = 16.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(if (isDark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.05f))
                            .noRippleClickable(onClick = onDismiss),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.close),
                            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // 制式选择
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (isDark) Color.White.copy(alpha = 0.04f) else Color.Black.copy(alpha = 0.03f))
                            .border(0.8.dp, MaterialTheme.colorScheme.outline.copy(alpha = if (isDark) 0.12f else 0.06f), RoundedCornerShape(14.dp))
                            .padding(horizontal = 14.dp, vertical = 10.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.cell_type_label),
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                            fontWeight = FontWeight.Medium
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            // CDMA 保留类型选项：normalizeCellType 不再错标为 LTE，
                            // 编辑 CDMA 条目时能看到并保持原制式
                            listOf("LTE", "NR", "GSM", "WCDMA", "CDMA").forEach { t ->
                                val isChosen = type.equals(t, ignoreCase = true)
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(if (isChosen) AccentOrange else if (isDark) Color.White.copy(alpha = 0.06f) else Color.Black.copy(alpha = 0.04f))
                                        .noRippleClickable { type = t }
                                        .padding(vertical = 6.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = t,
                                        fontSize = 11.5.sp,
                                        fontWeight = if (isChosen) FontWeight.Bold else FontWeight.Normal,
                                        color = if (isChosen) Color.White else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
                                    )
                                }
                            }
                        }
                    }

                    // MCC & MNC
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (isDark) Color.White.copy(alpha = 0.04f) else Color.Black.copy(alpha = 0.03f))
                                .border(0.8.dp, MaterialTheme.colorScheme.outline.copy(alpha = if (isDark) 0.12f else 0.06f), RoundedCornerShape(14.dp))
                                .padding(horizontal = 14.dp, vertical = 10.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.cell_mcc_label),
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                                fontWeight = FontWeight.Medium
                            )
                            Spacer(Modifier.height(4.dp))
                            BasicTextField(
                                value = mccStr,
                                onValueChange = { mccStr = it.filter { c -> c.isDigit() } },
                                textStyle = TextStyle(
                                    fontSize = 14.sp,
                                    color = if (mccStr.isNotBlank() && !mccValid) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                                    fontWeight = FontWeight.SemiBold
                                ),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            if (mccStr.isNotBlank() && !mccValid) {
                                Spacer(Modifier.height(4.dp))
                                Text(text = invalidHint, fontSize = 10.sp, color = MaterialTheme.colorScheme.error)
                            }
                        }

                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (isDark) Color.White.copy(alpha = 0.04f) else Color.Black.copy(alpha = 0.03f))
                                .border(0.8.dp, MaterialTheme.colorScheme.outline.copy(alpha = if (isDark) 0.12f else 0.06f), RoundedCornerShape(14.dp))
                                .padding(horizontal = 14.dp, vertical = 10.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.cell_mnc_label),
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                                fontWeight = FontWeight.Medium
                            )
                            Spacer(Modifier.height(4.dp))
                            BasicTextField(
                                value = mncStr,
                                onValueChange = { mncStr = it.filter { c -> c.isDigit() } },
                                textStyle = TextStyle(
                                    fontSize = 14.sp,
                                    color = if (mncStr.isNotBlank() && !mncValid) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                                    fontWeight = FontWeight.SemiBold
                                ),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            if (mncStr.isNotBlank() && !mncValid) {
                                Spacer(Modifier.height(4.dp))
                                Text(text = invalidHint, fontSize = 10.sp, color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }

                    // TAC / LAC
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (isDark) Color.White.copy(alpha = 0.04f) else Color.Black.copy(alpha = 0.03f))
                            .border(0.8.dp, MaterialTheme.colorScheme.outline.copy(alpha = if (isDark) 0.12f else 0.06f), RoundedCornerShape(14.dp))
                            .padding(horizontal = 14.dp, vertical = 10.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.cell_tac_label),
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                            fontWeight = FontWeight.Medium
                        )
                        Spacer(Modifier.height(4.dp))
                        BasicTextField(
                            value = tacStr,
                            onValueChange = { tacStr = it.filter { c -> c.isDigit() } },
                            textStyle = TextStyle(
                                fontSize = 14.sp,
                                color = if (tacStr.isNotBlank() && !tacValid) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                                fontWeight = FontWeight.Medium
                            ),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (tacStr.isNotBlank() && !tacValid) {
                            Spacer(Modifier.height(4.dp))
                            Text(text = invalidHint, fontSize = 10.sp, color = MaterialTheme.colorScheme.error)
                        }
                    }

                    // NCI（仅 NR）：Long 承载的 36 位 NR 身份
                    if (type == "NR") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (isDark) Color.White.copy(alpha = 0.04f) else Color.Black.copy(alpha = 0.03f))
                                .border(0.8.dp, MaterialTheme.colorScheme.outline.copy(alpha = if (isDark) 0.12f else 0.06f), RoundedCornerShape(14.dp))
                                .padding(horizontal = 14.dp, vertical = 10.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.cell_nci_label),
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                                fontWeight = FontWeight.Medium
                            )
                            Spacer(Modifier.height(4.dp))
                            BasicTextField(
                                value = nciStr,
                                onValueChange = { nciStr = it.filter { c -> c.isDigit() } },
                                textStyle = TextStyle(
                                    fontSize = 14.sp,
                                    color = if (nciStr.isNotBlank() && !nciValid) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                                    fontWeight = FontWeight.Medium
                                ),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            if (nciStr.isNotBlank() && !nciValid) {
                                Spacer(Modifier.height(4.dp))
                                Text(text = invalidHint, fontSize = 10.sp, color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }

                    // CI / CID & PCI / PSC
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1.2f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (isDark) Color.White.copy(alpha = 0.04f) else Color.Black.copy(alpha = 0.03f))
                                .border(0.8.dp, MaterialTheme.colorScheme.outline.copy(alpha = if (isDark) 0.12f else 0.06f), RoundedCornerShape(14.dp))
                                .padding(horizontal = 14.dp, vertical = 10.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.cell_ci_label),
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                                fontWeight = FontWeight.Medium
                            )
                            Spacer(Modifier.height(4.dp))
                            BasicTextField(
                                value = ciStr,
                                onValueChange = { ciStr = it.filter { c -> c.isDigit() } },
                                textStyle = TextStyle(
                                    fontSize = 14.sp,
                                    color = if (ciStr.isNotBlank() && !ciValid) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                                    fontWeight = FontWeight.Medium
                                ),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            if (ciStr.isNotBlank() && !ciValid) {
                                Spacer(Modifier.height(4.dp))
                                Text(text = invalidHint, fontSize = 10.sp, color = MaterialTheme.colorScheme.error)
                            }
                        }

                        Column(
                            modifier = Modifier
                                .weight(0.8f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (isDark) Color.White.copy(alpha = 0.04f) else Color.Black.copy(alpha = 0.03f))
                                .border(0.8.dp, MaterialTheme.colorScheme.outline.copy(alpha = if (isDark) 0.12f else 0.06f), RoundedCornerShape(14.dp))
                                .padding(horizontal = 14.dp, vertical = 10.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.cell_pci_label),
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                                fontWeight = FontWeight.Medium
                            )
                            Spacer(Modifier.height(4.dp))
                            BasicTextField(
                                value = pciStr,
                                onValueChange = { pciStr = it.filter { c -> c.isDigit() } },
                                textStyle = TextStyle(
                                    fontSize = 14.sp,
                                    color = if (pciStr.isNotBlank() && !pciValid) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                                    fontWeight = FontWeight.Medium
                                ),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            if (pciStr.isNotBlank() && !pciValid) {
                                Spacer(Modifier.height(4.dp))
                                Text(text = invalidHint, fontSize = 10.sp, color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }

                    // 信号强度 RSSI
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (isDark) Color.White.copy(alpha = 0.04f) else Color.Black.copy(alpha = 0.03f))
                            .border(0.8.dp, MaterialTheme.colorScheme.outline.copy(alpha = if (isDark) 0.12f else 0.06f), RoundedCornerShape(14.dp))
                            .padding(horizontal = 14.dp, vertical = 10.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.cell_dbm_label, dbm),
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                            fontWeight = FontWeight.Medium
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            // RSSI 档位文案抽成字符串资源（B9-F5），跟随应用语言
                            listOf(
                                -65 to stringResource(R.string.signal_strength_very_strong, -65),
                                -80 to stringResource(R.string.signal_strength_good, -80),
                                -95 to stringResource(R.string.signal_strength_fair, -95),
                                -110 to stringResource(R.string.signal_strength_weak, -110)
                            ).forEach { (lvl, lbl) ->
                                val isChosen = dbm == lvl
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(if (isChosen) AccentOrange else if (isDark) Color.White.copy(alpha = 0.06f) else Color.Black.copy(alpha = 0.04f))
                                        .noRippleClickable { dbm = lvl }
                                        .padding(vertical = 6.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = lbl,
                                        fontSize = 10.5.sp,
                                        fontWeight = if (isChosen) FontWeight.Bold else FontWeight.Normal,
                                        color = if (isChosen) Color.White else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
                                    )
                                }
                            }
                        }
                    }

                    // 开关容器
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (isDark) Color.White.copy(alpha = 0.04f) else Color.Black.copy(alpha = 0.03f))
                            .border(0.8.dp, MaterialTheme.colorScheme.outline.copy(alpha = if (isDark) 0.12f else 0.06f), RoundedCornerShape(14.dp))
                            .padding(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = stringResource(R.string.cell_is_registered_label),
                                fontSize = 13.5.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Switch(
                                checked = isRegistered,
                                onCheckedChange = { isRegistered = it },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.White,
                                    checkedTrackColor = AccentOrange
                                )
                            )
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = if (isDark) 0.08f else 0.04f))

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = stringResource(R.string.designated_cell_badge),
                                fontSize = 13.5.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Switch(
                                checked = isDesignated,
                                onCheckedChange = { isDesignated = it },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.White,
                                    checkedTrackColor = AccentBlue
                                )
                            )
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(42.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (isDark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.05f))
                            .noRippleClickable(onClick = onDismiss),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(text = stringResource(R.string.cancel), fontSize = 13.5.sp)
                    }

                    Button(
                        onClick = {
                            // 校验失败阻止保存：不再静默落回默认值/把 NCI 错算成 ci.toLong()=0
                            if (!formValid) return@Button
                            // 校验上限与解析一致（≤Int.MAX_VALUE），此处 toInt() 不会抛
                            val mcc = mccStr.toInt()
                            val mnc = mncStr.toInt()
                            val tac = tacStr.toInt()
                            val ci = ciStr.toInt()
                            val pci = pciStr.toInt()
                            val cellKey = initialItem?.cellKey ?: "${type}_${mcc}_${mnc}_${tac}_${ci}"

                            val lac = if (type == "GSM" || type == "WCDMA") tac else 0
                            val cid = if (type == "GSM" || type == "WCDMA") ci else 0
                            val psc = if (type == "WCDMA") pci else 0
                            // NR：NCI 用 Long 输入框的值（不再从 ci 推导）。输入框为空时保留
                            // initialItem 原值——绝不回退 0，避免把存量身份清零；
                            // 校验保证非空时可解析（toLongOrNull 溢出/乱字符返回 null）
                            val nci = if (type == "NR") {
                                nciStr.toLongOrNull() ?: initialItem?.nci ?: 0L
                            } else 0L

                            // CDMA 保留 initialItem 的原值（编辑场景），不无条件传 0,0,0
                            val networkId = if (type == "CDMA") (initialItem?.networkId ?: 0) else 0
                            val systemId = if (type == "CDMA") (initialItem?.systemId ?: 0) else 0
                            val basestationId = if (type == "CDMA") (initialItem?.basestationId ?: 0) else 0

                            onSave(
                                cellKey,
                                type,
                                mcc,
                                mnc,
                                tac,
                                ci,
                                pci,
                                lac,
                                cid,
                                psc,
                                nci,
                                networkId,
                                systemId,
                                basestationId,
                                dbm,
                                isRegistered,
                                isDesignated
                            )
                        },
                        enabled = formValid,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AccentOrange,
                            disabledContainerColor = AccentOrange.copy(alpha = 0.35f)
                        ),
                        modifier = Modifier
                            .weight(1.3f)
                            .height(42.dp)
                    ) {
                        Text(text = stringResource(R.string.save_cell), fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}
