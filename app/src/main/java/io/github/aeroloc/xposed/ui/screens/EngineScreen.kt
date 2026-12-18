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
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import com.itos.coui.theme.CouiTheme
import io.github.aeroloc.xposed.BuildConfig
import io.github.aeroloc.xposed.data.AeroLocRepository
import io.github.aeroloc.xposed.ui.components.GlassCard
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
    val status by AeroLocRepository.engineStatus.collectAsState()
    val darkModeOverride by AeroLocRepository.darkModeOverride.collectAsState()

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
                    dotColor = if (status.connected) {
                        AtmosphericTokens.statusSuccess(isDark)
                    } else {
                        AtmosphericTokens.statusError(isDark)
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
                text = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · 系统级 Hook ${if (status.hasSystemCap) "就绪" else "未知"} · 远程配置 ${if (status.hasRemoteCap) "就绪" else "未知"}",
                style = TabularCompactStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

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
            footer = "基于 libxposed API 102 getRunningTargets() 与 HookHandle.replaceHook() 实现免重启原子热重载。",
            colors = pageColors
        ) {
            if (status.runningTargets.isEmpty()) {
                CouiItem(
                    title = { Text("暂无活跃的框架进程", color = pageColors.summary) },
                    summary = {
                        Text(
                            "激活模块并重启系统后，此处将显示 system_server 与 com.android.phone 的实时加载状态。",
                            color = pageColors.summary
                        )
                    }
                )
            } else {
                status.runningTargets.forEachIndexed { idx, target ->
                    val stateColor = when (target.stateName) {
                        "UP_TO_DATE" -> AtmosphericTokens.statusSuccess(isDark)
                        "STALE", "RELOADING" -> AtmosphericTokens.statusWarning(isDark)
                        else -> AtmosphericTokens.statusError(isDark)
                    }
                    CouiItem(
                        title = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = target.processName,
                                    color = pageColors.title,
                                    fontWeight = FontWeight.SemiBold
                                )
                                StatusPill(text = target.stateName, dotColor = stateColor)
                            }
                        },
                        summary = {
                            Text(
                                text = "PID ${target.pid} · UID ${target.uid} · Loaded v${target.loadedVersionCode}",
                                style = TabularCompactStyle,
                                color = pageColors.summary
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

        // 3. Appearance Theme Override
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

        // 4. Scope & Architecture Guide
        CouiGroup(
            title = "作用域与 SELinux Enforcing 架构说明",
            colors = pageColors
        ) {
            CouiItem(
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            Icons.Filled.Shield,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Text("仅勾选系统框架与电话服务", color = pageColors.title)
                    }
                },
                summary = {
                    Text(
                        "推荐作用域: system (系统框架，必选) + com.android.phone (基站反纠偏)。严禁在 LSPosed 中勾选第三方目标应用，避免触发应用内反调试/Hook 检测。",
                        color = pageColors.summary
                    )
                }
            )
            CouiDivider()
            CouiItem(
                title = { Text("零文件权限妥协 · SELinux Enforcing 安全", color = pageColors.title) },
                summary = {
                    Text(
                        "所有坐标与分流规则均通过 libxposed RemotePreferences 内存通道实时同步至 system_server，不关闭 SELinux，不写入 /data/local/tmp，不修改全局文件权限。",
                        color = pageColors.summary
                    )
                }
            )
            CouiDivider()
            CouiItem(
                title = { Text("共享 UID 与 GMS 合并请求边界说明", color = pageColors.title) },
                summary = {
                    Text(
                        "在零应用注入架构下，若多个应用共享同一 sharedUserId 且未传递显式 callingPackage，或 GMS FusedLocationProvider 将多个客户端合并到单一 WorkSource 批处理请求中，system_server 侧无法在不注入客户端进程的前提下将它们完全隔离。",
                        color = pageColors.summary
                    )
                }
            )
            CouiDivider()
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
