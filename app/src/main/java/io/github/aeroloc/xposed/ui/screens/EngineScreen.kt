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
                text = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · 远程配置 ${if (status.hasRemoteCap) "就绪" else "未知"}",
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
            colors = pageColors
        ) {
            if (status.runningTargets.isEmpty()) {
                CouiItem(
                    title = { Text("暂无活跃的框架进程", color = pageColors.summary) },
                    summary = {
                        Text(
                            "激活模块并重启系统后，此处将显示 system 与 com.android.phone。",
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

        // 4. Active Scope Only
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
