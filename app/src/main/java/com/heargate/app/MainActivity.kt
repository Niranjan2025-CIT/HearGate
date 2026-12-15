package com.heargate.app

import android.Manifest
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Debug
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import com.heargate.app.audio.AppUsageMonitor
import com.heargate.app.audio.DuckingAndReplayEngine
import com.heargate.app.audio.PcmRingBuffer
import com.heargate.app.model.GateServiceState
import com.heargate.app.model.HearGateRepository
import com.heargate.app.model.TriggerType
import com.heargate.app.service.HearGateForegroundService
import com.heargate.app.ui.AppsScreen
import com.heargate.app.ui.HomeScreen
import com.heargate.app.ui.SettingsScreen
import com.heargate.app.ui.TrainVoiceScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private var pendingStartAfterPermission = false
    private var localTestEngine: DuckingAndReplayEngine? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        syncPermissionState()
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (pendingStartAfterPermission && hasMic) {
            pendingStartAfterPermission = false
            HearGateForegroundService.start(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HearGateRepository.init(applicationContext)
        syncPermissionState()
        AppUsageMonitor.refreshInstalledApps(this)

        setContent {
            MaterialTheme {
                val state by HearGateRepository.state.collectAsState()
                var selectedTab by remember { mutableIntStateOf(0) }

                LaunchedEffect(Unit) {
                    delay(250L)
                    requestRequiredPermissions()
                    while (true) {
                        updateTelemetry()
                        delay(2_000L)
                    }
                }

                Scaffold(
                    bottomBar = {
                        NavigationBar {
                            NavigationBarItem(
                                selected = selectedTab == 0,
                                onClick = { selectedTab = 0 },
                                icon = { Icon(Icons.Default.Home, contentDescription = "Home") },
                                label = { Text("Home") }
                            )
                            NavigationBarItem(
                                selected = selectedTab == 1,
                                onClick = { selectedTab = 1 },
                                icon = { Icon(Icons.Default.Mic, contentDescription = "Train Words") },
                                label = { Text("Train Words") }
                            )
                            NavigationBarItem(
                                selected = selectedTab == 2,
                                onClick = { selectedTab = 2 },
                                icon = { Icon(Icons.Default.Apps, contentDescription = "Apps") },
                                label = { Text("Apps") }
                            )
                            NavigationBarItem(
                                selected = selectedTab == 3,
                                onClick = { selectedTab = 3 },
                                icon = { Icon(Icons.Default.Settings, contentDescription = "Settings") },
                                label = { Text("Settings") }
                            )
                        }
                    }
                ) { innerPadding ->
                    Box(modifier = Modifier.padding(innerPadding)) {
                        when (selectedTab) {
                            0 -> HomeScreen(
                                state = state,
                                onRequestPermissions = { requestRequiredPermissions() },
                                onToggleService = { enable ->
                                    if (enable) {
                                        val hasMic = ContextCompat.checkSelfPermission(
                                            this@MainActivity,
                                            Manifest.permission.RECORD_AUDIO
                                        ) == PackageManager.PERMISSION_GRANTED
                                        if (hasMic) {
                                            HearGateForegroundService.start(this@MainActivity)
                                        } else {
                                            pendingStartAfterPermission = true
                                            requestRequiredPermissions()
                                        }
                                    } else {
                                        pendingStartAfterPermission = false
                                        HearGateForegroundService.stop(this@MainActivity)
                                    }
                                },
                                onTestTrigger = { triggerManualTest() },
                                onGoToTrainTab = { selectedTab = 1 }
                            )
                            1 -> TrainVoiceScreen(
                                state = state,
                                onRequestMicPermission = { requestRequiredPermissions() }
                            )
                            2 -> AppsScreen(state = state)
                            3 -> SettingsScreen(state = state)
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        syncPermissionState()
        AppUsageMonitor.refreshInstalledApps(this)
    }

    private fun triggerManualTest() {
        if (HearGateRepository.state.value.isEnabled) {
            startService(
                Intent(this, HearGateForegroundService::class.java).apply {
                    action = HearGateForegroundService.ACTION_TEST_TRIGGER
                }
            )
        } else {
            val engine = localTestEngine ?: DuckingAndReplayEngine(
                context = applicationContext,
                ringBuffer = PcmRingBuffer(),
                onReplayStateChanged = {},
                onStateChanged = { st ->
                    HearGateRepository.update {
                        it.copy(serviceState = if (it.isEnabled) st else GateServiceState.OFF)
                    }
                }
            ).also { localTestEngine = it }
            engine.trigger(TriggerType.MANUAL_TEST, "Test Alert", 1.0f, 0L)
        }
    }

    private fun syncPermissionState() {
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val hasNotif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val hasUsage = AppUsageMonitor.hasUsageStatsPermission(this)
        HearGateRepository.update {
            it.copy(
                hasMicPermission = hasMic,
                hasNotifPermission = hasNotif,
                hasUsageAccess = hasUsage
            )
        }
    }

    private fun requestRequiredPermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private suspend fun updateTelemetry() {
        val (ramMb, pct, tempC) = withContext(Dispatchers.IO) {
            val memInfo = Debug.MemoryInfo()
            Debug.getMemoryInfo(memInfo)
            val ram = memInfo.totalPss / 1024f

            val batteryStatus = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: 100
            val scale = batteryStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val batteryPct = if (scale > 0) (level * 100) / scale else 100
            val tempTenths = batteryStatus?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 300) ?: 300
            Triple(ram, batteryPct, tempTenths / 10f)
        }

        HearGateRepository.update {
            it.copy(
                currentRamMb = ramMb,
                batteryLevelPct = pct,
                batteryTempC = tempC
            )
        }
    }
}
