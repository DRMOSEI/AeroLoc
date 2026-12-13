package io.github.aeroloc.xposed

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import io.github.aeroloc.xposed.data.AeroLocRepository
import io.github.aeroloc.xposed.ui.AeroLocApp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        AeroLocRepository.init(this)
        setContent {
            AeroLocApp()
        }
    }

    override fun onResume() {
        super.onResume()
        AeroLocRepository.refreshEngineStatus()
    }
}
