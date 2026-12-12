package com.bandprobe.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private val vm: ProbeViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        openTab.value = intent?.getStringExtra(EXTRA_TAB)
        setContent {
            val dark = isSystemInDarkTheme()
            val ctx = LocalContext.current
            val colors = when {
                Build.VERSION.SDK_INT >= 31 && dark -> dynamicDarkColorScheme(ctx)
                Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(ctx)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colorScheme = colors) {
                Surface {
                    var granted by remember { mutableStateOf(hasPermissions()) }
                    var notifyOk by remember { mutableStateOf(hasNotificationPermission()) }
                    val notifyLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
                        notifyOk = hasNotificationPermission()
                    }
                    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
                        granted = hasPermissions()
                        // Ask for notifications right after Bluetooth, once.
                        if (!notifyOk && Build.VERSION.SDK_INT >= 33) notifyLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                    LaunchedEffect(Unit) { if (!granted) launcher.launch(requiredPermissions()) }
                    // Reconnect to the band used last time as soon as Bluetooth is allowed.
                    LaunchedEffect(granted) { if (granted) vm.onAppVisible() }
                    HealthApp(
                        vm = vm,
                        permissionsOk = granted,
                        requestPermissions = { launcher.launch(requiredPermissions()) },
                        notificationsOk = notifyOk,
                        requestNotifications = {
                            if (Build.VERSION.SDK_INT >= 33) notifyLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        },
                    )
                }
            }
        }
    }

    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            // Android 8–11 needs location permission for BLE scan results.
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    override fun onStart() {
        super.onStart()
        // Back in the app: reconnect if needed and make sure the background service runs.
        // (Android only lets an app start a foreground service while it is visible.)
        if (hasPermissions()) vm.onAppVisible()
    }

    private fun hasNotificationPermission() = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun hasPermissions() = requiredPermissions().all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_TAB)?.let { openTab.value = it }
    }

    companion object {
        /** Tab to show, from a widget tap (Tab name, e.g. "SLEEP"). */
        const val EXTRA_TAB = "tab"
        val openTab = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    }
}
