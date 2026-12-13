package io.github.aeroloc.xposed.ui.screens

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.EditLocationAlt
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.itos.coui.button.Button as CouiButton
import com.itos.coui.button.CouiButtonStyle
import com.itos.coui.dialog.CouiDialogAction
import com.itos.coui.dialog.CouiDialogDefaults
import com.itos.coui.dialog.Dialog as CouiDialog
import com.itos.coui.layout.CouiPageDefaults
import com.itos.coui.layout.Divider as CouiDivider
import com.itos.coui.layout.Group as CouiGroup
import com.itos.coui.layout.Item as CouiItem
import com.itos.coui.menu.rememberCouiWindowBackdrop
import com.itos.coui.scroll.rememberCouiOverscrollEffect
import com.itos.coui.switch.Switch as CouiSwitch
import com.itos.coui.textfield.UnderlinedTextField
import com.itos.coui.theme.CouiTheme
import io.github.aeroloc.xposed.data.AeroLocRepository
import io.github.aeroloc.xposed.model.AppOverride
import io.github.aeroloc.xposed.model.CoordValidator
import io.github.aeroloc.xposed.model.InstalledAppInfo
import io.github.aeroloc.xposed.ui.theme.TabularCompactStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable
fun AppsScreen(
    contentPadding: PaddingValues,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val pageColors = CouiPageDefaults.themeColors()
    val config by AeroLocRepository.config.collectAsState()

    var installedApps by remember { mutableStateOf<List<InstalledAppInfo>>(emptyList()) }
    var reloadTrigger by remember { mutableIntStateOf(0) }
    var searchQuery by remember { mutableStateOf("") }
    var showSystemApps by rememberSaveable { mutableStateOf(false) }

    // Persistent per-app coordinate override Dialog state
    var overrideDialogVisible by rememberSaveable { mutableStateOf(false) }
    var editingPkg by rememberSaveable { mutableStateOf("") }
    var editingAppName by rememberSaveable { mutableStateOf("") }
    var latDraft by remember { mutableStateOf("") }
    var lngDraft by remember { mutableStateOf("") }
    var altDraft by remember { mutableStateOf("") }

    val windowBackdrop = rememberCouiWindowBackdrop()
    val dialogMaterial = if (CouiDialogDefaults.isMaterialSupported() && windowBackdrop != null) {
        CouiDialogDefaults.material(CouiTheme.isDark)
    } else null

    // Reload installed apps automatically whenever returning to the app
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                reloadTrigger++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(reloadTrigger) {
        installedApps = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val rawApps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
            rawApps
                .filter { it.packageName != context.packageName }
                .map { info ->
                    val isSys = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                    InstalledAppInfo(
                        packageName = info.packageName,
                        appName = pm.getApplicationLabel(info).toString(),
                        isSystem = isSys
                    )
                }
                .sortedWith(
                    compareByDescending<InstalledAppInfo> { config.targetPackages.contains(it.packageName) }
                        .thenBy { it.appName.lowercase(Locale.getDefault()) }
                )
        }
    }

    val filteredApps = remember(installedApps, searchQuery, showSystemApps, config.targetPackages) {
        val q = searchQuery.trim().lowercase(Locale.getDefault())
        installedApps
            .filter { app ->
                (showSystemApps || !app.isSystem || config.targetPackages.contains(app.packageName)) &&
                    (q.isEmpty() ||
                        app.appName.lowercase(Locale.getDefault()).contains(q) ||
                        app.packageName.lowercase(Locale.getDefault()).contains(q))
            }
            .sortedWith(
                compareByDescending<InstalledAppInfo> { config.targetPackages.contains(it.packageName) }
                    .thenBy { it.appName.lowercase(Locale.getDefault()) }
            )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            top = contentPadding.calculateTopPadding(),
            bottom = contentPadding.calculateBottomPadding() + 16.dp
        ),
        overscrollEffect = rememberCouiOverscrollEffect(),
        verticalArrangement = Arrangement.spacedBy(0.dp)
    ) {
        // 1. Search, Refresh & System App Toggle
        item(key = "app_filter") {
            CouiGroup(
                title = "目标应用分流 (${config.targetPackages.size} 已生效)",
                colors = pageColors
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    UnderlinedTextField(
                        modifier = Modifier.weight(1f),
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = "搜索应用名称或包名…",
                        minLines = 1,
                        maxLines = 1
                    )
                    CouiButton(
                        style = CouiButtonStyle.Transparent,
                        contentPadding = PaddingValues(0.dp),
                        onClick = {
                            reloadTrigger++
                            onShowMessage("已刷新已安装应用列表")
                        }
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "刷新应用列表",
                            modifier = Modifier.size(20.dp),
                            tint = pageColors.summary
                        )
                    }
                }
                CouiItem(
                    title = { Text("显示系统应用", color = pageColors.title) },
                    trailing = {
                        CouiSwitch(
                            checked = showSystemApps,
                            onCheckedChange = { showSystemApps = it }
                        )
                    }
                )
            }
            Spacer(Modifier.height(14.dp))
        }

        // 2. System-Level Anti-Correction Switches
        item(key = "anti_correction") {
            CouiGroup(
                title = "系统级反纠偏开关",
                footer = "仅在 system_server 与 com.android.phone 中按调用方包名过滤，完全不注入目标应用进程。",
                colors = pageColors
            ) {
                CouiItem(
                    title = { Text("基站定位反纠偏", color = pageColors.title) },
                    summary = {
                        Text(
                            "拦截 PhoneInterfaceManager.getAllCellInfo 与 TelephonyRegistry 基站广播",
                            color = pageColors.summary
                        )
                    },
                    trailing = {
                        CouiSwitch(
                            checked = config.blockCellInfo,
                            onCheckedChange = { checked ->
                                AeroLocRepository.updateConfig { it.copy(blockCellInfo = checked) }
                            }
                        )
                    }
                )
                CouiDivider()
                CouiItem(
                    title = { Text("Wi-Fi 扫描与连接过滤", color = pageColors.title) },
                    summary = {
                        Text(
                            "拦截 WifiServiceImpl.getScanResults 与 getConnectionInfo，防止通过周边或当前路由器 BSSID 反推真实位置",
                            color = pageColors.summary
                        )
                    },
                    trailing = {
                        CouiSwitch(
                            checked = config.blockWifiScan,
                            onCheckedChange = { checked ->
                                AeroLocRepository.updateConfig { it.copy(blockWifiScan = checked) }
                            }
                        )
                    }
                )
                CouiDivider()
                CouiItem(
                    title = { Text("GNSS / NMEA / 卫星状态过滤", color = pageColors.title) },
                    summary = {
                        Text(
                            "按调用方过滤 GnssNmea / GnssStatus / GnssMeasurements，防止原始坐标与真实星历泄露",
                            color = pageColors.summary
                        )
                    },
                    trailing = {
                        CouiSwitch(
                            checked = config.blockNmea,
                            onCheckedChange = { checked ->
                                AeroLocRepository.updateConfig { it.copy(blockNmea = checked) }
                            }
                        )
                    }
                )
                CouiDivider()
                CouiItem(
                    title = { Text("拟真 GNSS 微扰动", color = pageColors.title) },
                    summary = {
                        Text(
                            "叠加 ±1.5m 自然漂移（1.5 秒时间桶平滑缓存），避免坐标完全静止触发风控",
                            color = pageColors.summary
                        )
                    },
                    trailing = {
                        CouiSwitch(
                            checked = config.jitterEnabled,
                            onCheckedChange = { checked ->
                                AeroLocRepository.updateConfig { it.copy(jitterEnabled = checked) }
                            }
                        )
                    }
                )
                CouiDivider()
                CouiItem(
                    title = { Text("融合定位穿透 (GMS / 系统 NLP)", color = pageColors.title) },
                    summary = {
                        Text(
                            "不 Hook 目标应用时，同步伪装 GMS 与系统网络定位服务的定位、基站与 Wi-Fi 数据",
                            color = pageColors.summary
                        )
                    },
                    trailing = {
                        CouiSwitch(
                            checked = config.spoofSystemNlp,
                            onCheckedChange = { checked ->
                                AeroLocRepository.updateConfig { it.copy(spoofSystemNlp = checked) }
                            }
                        )
                    }
                )
            }
            Spacer(Modifier.height(14.dp))
        }

        // 3. Installed Apps List Header
        item(key = "apps_list_header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 28.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "已安装应用 (${filteredApps.size})",
                    style = MaterialTheme.typography.labelMedium,
                    color = pageColors.summary
                )
            }
        }

        if (filteredApps.isEmpty()) {
            item(key = "apps_empty") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .clip(RoundedCornerShape(22.dp))
                        .background(pageColors.card)
                ) {
                    CouiItem(
                        title = { Text("没有匹配的应用", color = pageColors.summary) }
                    )
                }
            }
        } else {
            itemsIndexed(
                items = filteredApps,
                key = { _, app -> app.packageName }
            ) { idx, app ->
                val isFirst = idx == 0
                val isLast = idx == filteredApps.lastIndex
                val rowShape = when {
                    isFirst && isLast -> RoundedCornerShape(22.dp)
                    isFirst -> RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)
                    isLast -> RoundedCornerShape(bottomStart = 22.dp, bottomEnd = 22.dp)
                    else -> RoundedCornerShape(0.dp)
                }
                val isTargeted = config.targetPackages.contains(app.packageName)
                val override = config.appOverrides[app.packageName]

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .clip(rowShape)
                        .background(pageColors.card)
                ) {
                    CouiItem(
                        title = {
                            Text(
                                text = app.appName,
                                color = pageColors.title,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        summary = {
                            Column {
                                Text(
                                    text = app.packageName,
                                    color = pageColors.summary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (override != null) {
                                    Text(
                                        text = String.format(
                                            Locale.US,
                                            "独立坐标 %.5f, %.5f",
                                            override.latitude,
                                            override.longitude
                                        ),
                                        style = TabularCompactStyle,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        },
                        trailing = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CouiButton(
                                    style = CouiButtonStyle.Transparent,
                                    contentPadding = PaddingValues(0.dp),
                                    onClick = {
                                        editingPkg = app.packageName
                                        editingAppName = app.appName
                                        latDraft = String.format(
                                            Locale.US,
                                            "%.6f",
                                            override?.latitude ?: config.latitude
                                        )
                                        lngDraft = String.format(
                                            Locale.US,
                                            "%.6f",
                                            override?.longitude ?: config.longitude
                                        )
                                        altDraft = String.format(
                                            Locale.US,
                                            "%.1f",
                                            override?.altitude ?: config.altitude
                                        )
                                        overrideDialogVisible = true
                                    }
                                ) {
                                    Icon(
                                        Icons.Filled.EditLocationAlt,
                                        contentDescription = "独立坐标覆盖",
                                        modifier = Modifier.size(20.dp),
                                        tint = if (override != null) MaterialTheme.colorScheme.primary else pageColors.summary
                                    )
                                }
                                CouiSwitch(
                                    checked = isTargeted,
                                    onCheckedChange = { checked ->
                                        AeroLocRepository.toggleTargetPackage(app.packageName, checked)
                                    }
                                )
                            }
                        }
                    )
                    if (!isLast) CouiDivider()
                }
            }
        }
    }

    // Persistent Per-App Coordinate Override Dialog
    CouiDialog(
        visible = overrideDialogVisible,
        onDismissRequest = { overrideDialogVisible = false },
        title = "独立坐标 · $editingAppName",
        message = "为 $editingPkg 设定专属 WGS-84 坐标（全部留空或清除则跟随全局坐标）。",
        content = {
            Column {
                UnderlinedTextField(
                    value = latDraft,
                    onValueChange = { latDraft = it },
                    title = "纬度 (WGS-84)",
                    minLines = 1,
                    maxLines = 1,
                    contentPadding = PaddingValues(vertical = 8.dp)
                )
                UnderlinedTextField(
                    value = lngDraft,
                    onValueChange = { lngDraft = it },
                    title = "经度 (WGS-84)",
                    minLines = 1,
                    maxLines = 1,
                    contentPadding = PaddingValues(vertical = 8.dp)
                )
                UnderlinedTextField(
                    value = altDraft,
                    onValueChange = { altDraft = it },
                    title = "海拔 (米)",
                    minLines = 1,
                    maxLines = 1,
                    contentPadding = PaddingValues(vertical = 8.dp)
                )
                Spacer(Modifier.height(14.dp))
            }
        },
        confirmAction = CouiDialogAction(
            text = "保存覆盖",
            onClick = {
                // All three blank clears override cleanly
                if (latDraft.isBlank() && lngDraft.isBlank() && altDraft.isBlank()) {
                    AeroLocRepository.removeAppOverride(editingPkg)
                    overrideDialogVisible = false
                    onShowMessage("已清除 $editingAppName 的独立坐标（跟随全局）")
                    return@CouiDialogAction
                }
                val lat = CoordValidator.parseFiniteDouble(latDraft)
                val lng = CoordValidator.parseFiniteDouble(lngDraft)
                val alt = CoordValidator.parseFiniteDouble(altDraft)
                if (lat == null || !CoordValidator.isValidLat(lat)) {
                    onShowMessage("请输入有效的纬度 (-90 ~ 90)")
                    return@CouiDialogAction
                }
                if (lng == null || !CoordValidator.isValidLng(lng)) {
                    onShowMessage("请输入有效的经度 (-180 ~ 180)")
                    return@CouiDialogAction
                }
                if (alt == null || !CoordValidator.isValidAlt(alt)) {
                    onShowMessage("请输入有效的海拔 (-500 ~ 100000 米)")
                    return@CouiDialogAction
                }
                AeroLocRepository.setAppOverride(AppOverride(editingPkg, lat, lng, alt))
                overrideDialogVisible = false
                onShowMessage("已保存 $editingAppName 的独立坐标")
            }
        ),
        dismissAction = CouiDialogAction(
            text = if (config.appOverrides.containsKey(editingPkg)) "清除覆盖" else "取消",
            onClick = {
                if (config.appOverrides.containsKey(editingPkg)) {
                    AeroLocRepository.removeAppOverride(editingPkg)
                    onShowMessage("已清除 $editingAppName 的独立坐标")
                }
                overrideDialogVisible = false
            }
        ),
        material = dialogMaterial,
        backdrop = windowBackdrop
    )
}
