package io.github.aeroloc.xposed.ui

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.itos.coui.layout.CouiPageDefaults
import com.itos.coui.layout.Scaffold as CouiScaffold
import com.itos.coui.layout.rememberCouiImeInsets
import com.itos.coui.menu.ProvideCouiMenuBackdrop
import com.itos.coui.topappbar.CouiTopAppBarDefaults
import com.itos.coui.topappbar.TopAppBar as CouiTopAppBar
import io.github.aeroloc.xposed.data.AeroLocRepository
import io.github.aeroloc.xposed.ui.components.AeroLocBottomBar
import io.github.aeroloc.xposed.ui.components.AeroLocTab
import io.github.aeroloc.xposed.ui.components.AtmosphericBackground
import io.github.aeroloc.xposed.ui.screens.AppsScreen
import io.github.aeroloc.xposed.ui.screens.EngineScreen
import io.github.aeroloc.xposed.ui.screens.LocationScreen
import io.github.aeroloc.xposed.ui.screens.RouteScreen
import io.github.aeroloc.xposed.ui.theme.AeroLocTheme

@Composable
fun AeroLocApp() {
    val context = LocalContext.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val darkModeOverride by AeroLocRepository.darkModeOverride.collectAsState()
    var selectedTab by rememberSaveable { mutableStateOf(AeroLocTab.LOCATION) }

    // Always guard Toast execution onto the Main Looper
    val showMessage: (String) -> Unit = remember(context) {
        { msg ->
            if (Looper.myLooper() == Looper.getMainLooper()) {
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            } else {
                mainHandler.post {
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    AeroLocTheme(darkModeOverride = darkModeOverride) {
        val pageBackground = CouiPageDefaults.themeColors().background

        // Opaque root container for ProvideCouiMenuBackdrop (only isolate to offscreen when a menu/dialog is active)
        ProvideCouiMenuBackdrop(isolateContent = false) { windowSource ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(pageBackground)
                    .then(windowSource)
                    .windowInsetsPadding(rememberCouiImeInsets())
            ) {
                CouiScaffold(
                    containerColor = pageBackground,
                    topBar = {
                        CouiTopAppBar(
                            title = {
                                Text(
                                    when (selectedTab) {
                                        AeroLocTab.LOCATION -> "AeroLoc"
                                        AeroLocTab.ROUTE -> "轨迹与摇杆"
                                        AeroLocTab.APPS -> "目标应用分流"
                                        AeroLocTab.ENGINE -> "API 102 引擎"
                                    }
                                )
                            },
                            colors = CouiTopAppBarDefaults.colors(backgroundColor = Color.Transparent)
                        )
                    },
                    bottomBar = {
                        AeroLocBottomBar(
                            selectedTab = selectedTab,
                            onSelectTab = { selectedTab = it }
                        )
                    }
                ) { contentPadding ->
                    AtmosphericBackground(modifier = Modifier.fillMaxSize()) {
                        when (selectedTab) {
                            AeroLocTab.LOCATION -> LocationScreen(
                                contentPadding = contentPadding,
                                onShowMessage = showMessage
                            )
                            AeroLocTab.ROUTE -> RouteScreen(
                                contentPadding = contentPadding,
                                onShowMessage = showMessage
                            )
                            AeroLocTab.APPS -> AppsScreen(
                                contentPadding = contentPadding,
                                onShowMessage = showMessage
                            )
                            AeroLocTab.ENGINE -> EngineScreen(
                                contentPadding = contentPadding,
                                onShowMessage = showMessage
                            )
                        }
                    }
                }
            }
        }
    }
}
