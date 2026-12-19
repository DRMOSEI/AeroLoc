package io.github.aeroloc.xposed.ui.components

import android.os.Build
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Route
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Route
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar as M3NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.itos.coui.effect.CouiFloatingRenderer
import com.itos.coui.navigation.CouiNavigationItem
import com.itos.coui.navigation.NavigationBar as CouiNavigationBar
import com.itos.coui.theme.CouiTheme

enum class AeroLocTab(
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
) {
    LOCATION("定位", Icons.Filled.LocationOn, Icons.Outlined.LocationOn),
    ROUTE("轨迹", Icons.Filled.Route, Icons.Outlined.Route),
    APPS("应用", Icons.Filled.Apps, Icons.Outlined.Apps),
    ENGINE("引擎", Icons.Filled.Memory, Icons.Outlined.Memory)
}

/**
 * COUI-Kit NavigationBar (API 34+) with automatic fallback to M3 NavigationBar on API 31-33
 * or when CouiFloatingRenderer initialization fails.
 */
@Composable
fun AeroLocBottomBar(
    selectedTab: AeroLocTab,
    onSelectTab: (AeroLocTab) -> Unit
) {
    val selectedIndex = selectedTab.ordinal
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        val renderer = remember { runCatching { CouiFloatingRenderer() }.getOrNull() }
        if (renderer != null) {
            val couiItems = remember {
                AeroLocTab.entries.map { tab ->
                    CouiNavigationItem(
                        title = tab.label,
                        icon = tab.unselectedIcon,
                        selectedIcon = tab.selectedIcon
                    )
                }
            }
            CouiNavigationBar(
                modifier = Modifier
                    .padding(bottom = 6.dp)
                    .scale(1.12f),
                items = couiItems,
                selectedIndex = selectedIndex,
                onSelection = { idx ->
                    AeroLocTab.entries.getOrNull(idx)?.let(onSelectTab)
                },
                renderer = renderer
            )
            return
        }
    }

    // Fallback for API 31-33 or unsupported graphics backends
    val isDark = CouiTheme.isDark
    val cs = MaterialTheme.colorScheme
    M3NavigationBar(
        containerColor = if (isDark) cs.surfaceContainer else cs.surfaceContainerLowest
    ) {
        AeroLocTab.entries.forEach { tab ->
            val selected = tab == selectedTab
            NavigationBarItem(
                selected = selected,
                onClick = { onSelectTab(tab) },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = cs.onPrimaryContainer,
                    selectedTextColor = cs.primary,
                    indicatorColor = cs.primaryContainer,
                    unselectedIconColor = cs.onSurfaceVariant,
                    unselectedTextColor = cs.onSurfaceVariant
                ),
                icon = {
                    Icon(
                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                        contentDescription = tab.label
                    )
                },
                label = { Text(tab.label) }
            )
        }
    }
}
