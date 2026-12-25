package io.github.aeroloc.xposed.ui.screens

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.itos.coui.button.Button as CouiButton
import com.itos.coui.button.CouiButtonStyle
import com.itos.coui.layout.CouiPageDefaults
import com.itos.coui.layout.Divider as CouiDivider
import com.itos.coui.layout.Group as CouiGroup
import com.itos.coui.layout.Item as CouiItem
import com.itos.coui.scroll.couiVerticalScroll
import com.itos.coui.segmentbutton.SegmentedControl
import com.itos.coui.switch.Switch as CouiSwitch
import com.itos.coui.textfield.UnderlinedTextField
import com.itos.coui.theme.CouiTheme
import io.github.aeroloc.xposed.BuildConfig
import io.github.aeroloc.xposed.data.AeroLocRepository
import io.github.aeroloc.xposed.model.SearchProvider
import io.github.aeroloc.xposed.ui.components.GlassCard
import io.github.aeroloc.xposed.ui.components.SelectionDropdown
import io.github.aeroloc.xposed.ui.components.StatusPill
import io.github.aeroloc.xposed.ui.theme.AtmosphericTokens
import io.github.aeroloc.xposed.ui.theme.TabularCompactStyle

@Composable
fun EngineScreen(
    contentPadding: PaddingValues,
    onShowMessage: (String) -> Unit
) {
    val isDark = CouiTheme.isDark
    val pageColors = CouiPageDefaults.themeColors()
    val config by AeroLocRepository.config.collectAsState()
    val status by AeroLocRepository.engineStatus.collectAsState()
    val darkModeOverride by AeroLocRepository.darkModeOverride.collectAsState()
    val defaultSearchProvider by AeroLocRepository.defaultSearchProvider.collectAsState()
    val amapApiKey by AeroLocRepository.amapApiKey.collectAsState()
    val tencentApiKey by AeroLocRepository.tencentApiKey.collectAsState()
    val baiduApiKey by AeroLocRepository.baiduApiKey.collectAsState()

    var amapKeyDraft by remember { mutableStateOf(amapApiKey) }
    var tencentKeyDraft by remember { mutableStateOf(tencentApiKey) }
    var baiduKeyDraft by remember { mutableStateOf(baiduApiKey) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .couiVerticalScroll(rememberScrollState())
            .padding(contentPadding)
            .padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Live XposedService API 102 Engine Hero Card
        GlassCard(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            elevated = true,
            contentPadding = 18.dp
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                StatusPill(
                    text = if (status.connected) "XposedService API ${status.apiVersion}" else "模块未激活",
                    dotColor = when {
                        !status.connected -> AtmosphericTokens.statusError(isDark)
                        status.systemWarning != null || !status.syncHealthy -> AtmosphericTokens.statusWarning(isDark)
                        else -> AtmosphericTokens.statusSuccess(isDark)
                    }
                )
                Text(
                    text = "SELinux ${status.selinuxStatus}",
                    style = TabularCompactStyle,
                    color = if (status.selinuxStatus.startsWith("Enforcing")) {
                        AtmosphericTokens.statusSuccess(isDark)
                    } else {
                        AtmosphericTokens.statusWarning(isDark)
                    }
                )
            }

            Spacer(Modifier.height(14.dp))
            Text(
                text = if (status.connected) {
                    "${status.frameworkName} ${status.frameworkVersion} (${status.frameworkVersionCode})"
                } else {
                    "请在 LSPosed 管理器中启用 AeroLoc 并勾选系统框架 (system)"
                },
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · 远程配置 " +
                    if (status.connected && status.hasRemoteCap && status.syncHealthy) "就绪" else "未就绪",
                style = TabularCompactStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            status.systemWarning?.let { warning ->
                Spacer(Modifier.height(8.dp))
                Text(
                    text = warning,
                    style = MaterialTheme.typography.bodySmall,
                    color = AtmosphericTokens.statusWarning(isDark)
                )
            }
            status.lastHotReloadMessage?.let { msg ->
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "最近热重载: $msg",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            if (!status.syncHealthy || status.lastSyncError != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "配置同步异常: ${status.lastSyncError ?: "远程通道不可用"}",
                    style = MaterialTheme.typography.labelMedium,
                    color = AtmosphericTokens.statusError(isDark)
                )
            }

            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (!status.connected) {
                    CouiButton(
                        modifier = Modifier.weight(1f),
                        style = CouiButtonStyle.Primary,
                        onClick = {
                            AeroLocRepository.retryServiceRegistration()
                            onShowMessage("已重试连接 XposedService")
                        }
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("重试连接服务", maxLines = 1)
                    }
                } else {
                    CouiButton(
                        modifier = Modifier.weight(1f),
                        style = CouiButtonStyle.Primary,
                        enabled = status.runningTargets.isNotEmpty(),
                        onClick = {
                            AeroLocRepository.triggerHotReloadAll { msg ->
                                onShowMessage(msg)
                            }
                        }
                    ) {
                        Icon(Icons.Filled.Bolt, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("全部热重载", maxLines = 1)
                    }
                }

                CouiButton(
                    style = CouiButtonStyle.Secondary,
                    contentPadding = PaddingValues(0.dp),
                    onClick = {
                        if (!status.connected) {
                            AeroLocRepository.retryServiceRegistration()
                        } else {
                            AeroLocRepository.refreshEngineStatus()
                        }
                        onShowMessage("已刷新引擎与进程状态")
                    }
                ) {
                    Icon(Icons.Filled.Refresh, contentDescription = "刷新", modifier = Modifier.size(18.dp))
                }
            }
        }

        // 2. Live Hooked Targets (getRunningTargets)
        CouiGroup(
            title = "运行中的 Hook 目标进程 (${status.runningTargets.size})",
            colors = pageColors
        ) {
            if (status.runningTargets.isEmpty()) {
                CouiItem(
                    title = { Text("暂无活跃的框架进程", color = pageColors.summary) },
                    summary = {
                        Text(
                            "定位需要系统框架进程，电话服务 com.android.phone 仅用于基站功能。",
                            color = pageColors.summary
                        )
                    }
                )
            } else {
                status.runningTargets.forEachIndexed { idx, target ->
                    CouiItem(
                        title = {
                            Text(
                                text = target.processName,
                                color = pageColors.title,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        },
                        summary = {
                            Text(
                                text = "${target.stateName} · v${target.loadedVersionCode} · PID ${target.pid}",
                                color = pageColors.summary,
                                style = TabularCompactStyle
                            )
                        },
                        trailing = {
                            CouiButton(
                                style = CouiButtonStyle.Secondary,
                                onClick = {
                                    AeroLocRepository.triggerHotReload(target) { msg ->
                                        onShowMessage(msg)
                                    }
                                }
                            ) {
                                Text("热重载", maxLines = 1)
                            }
                        }
                    )
                    if (idx < status.runningTargets.lastIndex) CouiDivider()
                }
            }
        }

        // 3. System-Level Anti-Correction Switches
        CouiGroup(
            title = "系统级反纠偏开关",
            footer = "仅在系统层按调用方包名过滤，不注入目标应用。",
            colors = pageColors
        ) {
            CouiItem(
                title = { Text("基站定位反纠偏", color = pageColors.title) },
                summary = {
                    Text(
                        "拦截基站广播",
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
                        "防止通过周边或当前路由器 BSSID 反推真实位置",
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
                        "防止原始坐标与真实星历泄露",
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
                        "叠加 ±1.5m 自然漂移，避免坐标完全静止触发风控",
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
                        "同步伪装 GMS 与系统网络定位数据",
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

        // 4. Search Provider & Custom API Keys
        CouiGroup(
            title = "搜索与自定义 Key",
            footer = "Key 仅保存在本机，用于高德 / 腾讯 / 百度地点搜索；三个 Key 均未填写时自动使用免费的 OpenStreetMap 搜索。",
            colors = pageColors
        ) {
            SelectionDropdown(
                modifier = Modifier.fillMaxWidth(),
                title = "默认搜索源",
                options = SearchProvider.entries.toList(),
                selected = defaultSearchProvider,
                optionLabel = { it.label },
                onSelect = { AeroLocRepository.setDefaultSearchProvider(it) }
            )
            CouiDivider()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                UnderlinedTextField(
                    modifier = Modifier.fillMaxWidth(),
                    value = amapKeyDraft,
                    onValueChange = { value ->
                        amapKeyDraft = value
                        AeroLocRepository.setAmapApiKey(value)
                    },
                    title = "高德地图 Key",
                    placeholder = "高德 WebService Key",
                    minLines = 1,
                    maxLines = 1,
                    contentPadding = PaddingValues(top = 10.dp, bottom = 11.dp)
                )
            }
            CouiDivider()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                UnderlinedTextField(
                    modifier = Modifier.fillMaxWidth(),
                    value = tencentKeyDraft,
                    onValueChange = { value ->
                        tencentKeyDraft = value
                        AeroLocRepository.setTencentApiKey(value)
                    },
                    title = "腾讯地图 Key",
                    placeholder = "腾讯位置服务 WebService Key",
                    minLines = 1,
                    maxLines = 1,
                    contentPadding = PaddingValues(top = 10.dp, bottom = 11.dp)
                )
            }
            CouiDivider()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                UnderlinedTextField(
                    modifier = Modifier.fillMaxWidth(),
                    value = baiduKeyDraft,
                    onValueChange = { value ->
                        baiduKeyDraft = value
                        AeroLocRepository.setBaiduApiKey(value)
                    },
                    title = "百度地图 Key",
                    placeholder = "百度地图服务端 WebService AK",
                    minLines = 1,
                    maxLines = 1,
                    contentPadding = PaddingValues(top = 10.dp, bottom = 11.dp)
                )
            }
        }

        // 5. Appearance Theme Override
        CouiGroup(
            title = "界面外观",
            colors = pageColors
        ) {
            val selectedIdx = when (darkModeOverride) {
                0 -> 1
                1 -> 2
                else -> 0
            }
            SegmentedControl(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                labels = listOf("跟随系统", "浅色", "深色"),
                selectedIndex = selectedIdx,
                onSelected = { idx ->
                    val mode = when (idx) {
                        1 -> 0
                        2 -> 1
                        else -> -1
                    }
                    AeroLocRepository.setDarkModeOverride(mode)
                }
            )
        }

        // 6. Active Scope Only
        CouiGroup(
            title = "生效作用域",
            colors = pageColors
        ) {
            CouiItem(
                title = { Text("当前生效作用域", color = pageColors.title) },
                summary = {
                    Text(
                        text = if (status.scope.isEmpty()) "未获取到作用域" else status.scope.joinToString(", "),
                        style = TabularCompactStyle,
                        color = pageColors.summary
                    )
                }
            )
        }
    }
}
