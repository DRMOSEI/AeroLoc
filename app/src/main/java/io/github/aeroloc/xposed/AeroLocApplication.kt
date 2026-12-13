package io.github.aeroloc.xposed

import android.app.Application
import com.itos.coui.material3.CouiMaterial3Style
import com.itos.coui.theme.Coui
import io.github.aeroloc.xposed.data.AeroLocRepository

class AeroLocApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Mandatory COUI-Kit M3 initialization (must be called once before any Compose UI)
        // useHctColors = false preserves exact COUI Blue (#007AFF / #2B8EFF) without HCT hue shifting
        Coui.initialize(defaultStyle = CouiMaterial3Style(useHctColors = false))
        // Direct Boot aware repository initialization
        AeroLocRepository.init(this)
    }
}
