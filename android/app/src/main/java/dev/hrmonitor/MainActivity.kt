package dev.hrmonitor

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.ui.platform.LocalContext
import dev.hrmonitor.ui.App

class MainActivity : ComponentActivity() {
    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            HeartRateMonitor.start(this)
            if (HeartRateMonitor.hasPermissions(this)) SensorService.start(this)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        dev.hrmonitor.Settings.init(this)
        LiveBreathing.start()
        StrapBackup.start(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            val ctx = LocalContext.current
            val scheme = if (isSystemInDarkTheme()) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
            MaterialTheme(colorScheme = scheme) {
                App(onRequestPermissions = ::askPermissions, onOpenSettings = ::openAppSettings)
            }
        }
        if (savedInstanceState == null && !HeartRateMonitor.hasPermissions(this)) askPermissions()
    }

    private fun askPermissions() {
        permissionLauncher.launch(
            HeartRateMonitor.requiredPermissions + Manifest.permission.POST_NOTIFICATIONS
        )
    }

    private fun openAppSettings() {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        )
    }

    override fun onStart() {
        super.onStart()
        SensorService.appVisible = true
        HeartRateMonitor.start(this)
        if (HeartRateMonitor.hasPermissions(this)) SensorService.start(this)
    }

    override fun onStop() {
        super.onStop()
        SensorService.appVisible = false
        // Nothing else: SensorService keeps measuring (and recording) in the background,
        // with the screen off or another app open, until the app is closed.
    }
}
