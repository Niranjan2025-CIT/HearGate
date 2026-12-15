package com.heargate.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Alarm
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChildCare
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.Doorbell
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.heargate.app.audio.AppUsageMonitor
import com.heargate.app.audio.VoiceTrainer
import com.heargate.app.model.GateServiceState
import com.heargate.app.model.HearGateRepository
import com.heargate.app.model.HearGateUiState
import com.heargate.app.service.HearGateForegroundService
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeScreen(
    state: HearGateUiState,
    onRequestPermissions: () -> Unit,
    onToggleService: (Boolean) -> Unit,
    onTestTrigger: () -> Unit,
    onGoToTrainTab: () -> Unit
) {
    val context = LocalContext.current
    var newWord by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "HearGate",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "Hear your name, doorbell, siren, or horn clearly without stopping your music.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (!state.hasMicPermission || !state.hasNotifPermission) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Allow Microphone & Alerts", fontWeight = FontWeight.Bold)
                    }
                    Text(
                        text = "HearGate needs microphone access to listen offline for your selected alerts.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Button(onClick = onRequestPermissions, modifier = Modifier.fillMaxWidth()) {
                        Text("Allow Now")
                    }
                }
            }
        }

        // Main ON/OFF Card
        Card(
            colors = CardDefaults.cardColors(
                containerColor = if (state.isEnabled) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.surfaceVariant
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (state.isEnabled) "HearGate is ON" else "HearGate is OFF",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = state.serviceState.label,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    Switch(
                        checked = state.isEnabled,
                        onCheckedChange = onToggleService
                    )
                }

                if (state.isEnabled) {
                    val helperNote = when (state.serviceState) {
                        GateServiceState.SLEEPING_NO_MEDIA ->
                            "Connect headphones & play sound, or turn ON 'Test Without Headphones' below."
                        GateServiceState.SLEEPING_APP_NOT_ACTIVE ->
                            "Open one of your selected apps (like Spotify) in the Apps tab to wake HearGate."
                        GateServiceState.LISTENING_IDLE ->
                            if (state.activeMediaAppName.isNotBlank()) "Active while using ${state.activeMediaAppName}"
                            else "Listening quietly in the background"
                        else -> ""
                    }
                    if (helperNote.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(text = helperNote, style = MaterialTheme.typography.bodySmall)
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                AssistChip(
                    onClick = {},
                    label = { Text(state.routingState.label) },
                    leadingIcon = { Icon(Icons.Default.Headphones, contentDescription = null) }
                )

                if (state.routingState.label.contains("Bluetooth") || state.routingState.label.contains("BLE")) {
                    Text(
                        text = "Tip for AirPods/Bluetooth: keep your phone nearby on a desk/hand so it hears far-away calls clearly without degrading your music.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Test Without Headphones", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text("Listen using phone mic anytime", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(
                        checked = state.demoAlwaysListen,
                        onCheckedChange = { enabled ->
                            HearGateRepository.update { it.copy(demoAlwaysListen = enabled) }
                            if (state.isEnabled) {
                                context.startService(
                                    Intent(context, HearGateForegroundService::class.java).apply {
                                        action = HearGateForegroundService.ACTION_REEVALUATE_GATE
                                    }
                                )
                            }
                        }
                    )
                }

                if (state.isEnabled && state.serviceState == GateServiceState.LISTENING_IDLE) {
                    Spacer(modifier = Modifier.height(8.dp))
                    val hearingText = if (state.lastYamnetTopLabel.isNotBlank()) {
                        "Mic Sound Level  •  ${state.lastYamnetTopLabel}"
                    } else {
                        "Mic Sound Level"
                    }
                    Text(hearingText, style = MaterialTheme.typography.labelSmall)
                    Spacer(modifier = Modifier.height(4.dp))
                    LinearProgressIndicator(
                        progress = { state.liveMicRms.coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                    )
                }
            }
        }

        // Last Trigger Banner
        if (state.lastTriggerType != null) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.NotificationsActive, contentDescription = null)
                    Spacer(modifier = Modifier.width(10.dp))
                    Column {
                        Text(
                            text = "Alert: ${state.lastTriggerDetail}",
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = if (state.mixWithoutPausing) "Played gently without pausing your sound"
                            else "Audio paused briefly to play alert",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        }

        // Common Sound Alerts
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Common Sound Alerts", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

                SoundToggleRow(Icons.Default.Doorbell, "Doorbell / Knock", state.doorbellEnabled) { v ->
                    HearGateRepository.update { it.copy(doorbellEnabled = v) }
                }
                SoundToggleRow(Icons.Default.NotificationsActive, "Siren / Emergency", state.sirenEnabled) { v ->
                    HearGateRepository.update { it.copy(sirenEnabled = v) }
                }
                SoundToggleRow(Icons.Default.DirectionsCar, "Vehicle Horn", state.hornEnabled) { v ->
                    HearGateRepository.update { it.copy(hornEnabled = v) }
                }
                SoundToggleRow(Icons.Default.Alarm, "Alarm / Smoke Beep", state.alarmEnabled) { v ->
                    HearGateRepository.update { it.copy(alarmEnabled = v) }
                }
                SoundToggleRow(Icons.Default.ChildCare, "Baby Cry / Dog Bark", state.babyBarkEnabled) { v ->
                    HearGateRepository.update { it.copy(babyBarkEnabled = v) }
                }
            }
        }

        // Your Name / Custom Words
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Your Name & Words", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    OutlinedButton(onClick = onGoToTrainTab) {
                        Text("Train Words & Slang")
                    }
                }

                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.customKeywords.forEach { kw ->
                        FilterChip(
                            selected = true,
                            onClick = {
                                HearGateRepository.update { s ->
                                    s.copy(customKeywords = s.customKeywords - kw)
                                }
                                if (state.isEnabled) {
                                    context.startService(
                                        Intent(context, HearGateForegroundService::class.java).apply {
                                            action = HearGateForegroundService.ACTION_RELOAD_KEYWORDS
                                        }
                                    )
                                }
                            },
                            label = { Text(kw) },
                            trailingIcon = { Icon(Icons.Default.Close, contentDescription = "Remove") }
                        )
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = newWord,
                        onValueChange = { newWord = it },
                        label = { Text("Add a name or word") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    IconButton(onClick = {
                        val trimmed = newWord.trim()
                        if (trimmed.isNotEmpty()) {
                            HearGateRepository.update { s ->
                                s.copy(customKeywords = (s.customKeywords + trimmed).distinct())
                            }
                            newWord = ""
                            if (state.isEnabled) {
                                context.startService(
                                    Intent(context, HearGateForegroundService::class.java).apply {
                                        action = HearGateForegroundService.ACTION_RELOAD_KEYWORDS
                                    }
                                )
                            }
                        }
                    }) {
                        Icon(Icons.Default.Add, contentDescription = "Add")
                    }
                }
            }
        }

        Button(
            onClick = onTestTrigger,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary)
        ) {
            Icon(Icons.Default.PlayArrow, contentDescription = null)
            Spacer(modifier = Modifier.width(8.dp))
            Text("Test Sound Alert")
        }

        Text(
            text = "100% Offline • No Internet • No Audio Saved on Phone",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp)
        )
    }
}

@Composable
private fun SoundToggleRow(
    icon: ImageVector,
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Spacer(modifier = Modifier.width(10.dp))
            Text(label, style = MaterialTheme.typography.bodyMedium)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TrainVoiceScreen(
    state: HearGateUiState,
    onRequestMicPermission: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var wordInput by remember { mutableStateOf(state.customKeywords.joinToString(", ").ifBlank { "Niran" }) }
    var phoneticInput by remember { mutableStateOf(state.phoneticAlias) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Train Words & Slang", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(
            text = "Trains HearGate on your name, common slang, and multiple voices so anyone calling you is detected (100% offline in RAM).",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        OutlinedTextField(
            value = wordInput,
            onValueChange = { wordInput = it },
            label = { Text("Word or Name to Detect (comma-separated)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            value = phoneticInput,
            onValueChange = { phoneticInput = it },
            label = { Text("Slang, Nicknames or Sounds Like (e.g. Ae Niran, Niran da, Nee-ran)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = state.trainingStatusMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )

                val aliasText = if (state.learnedPhoneticAliases.isEmpty()) "auto-matching Indian EN"
                else state.learnedPhoneticAliases.joinToString(", ")
                Text(
                    text = "Voice templates: ${state.acousticTemplateCount} • Aliases: $aliasText",
                    style = MaterialTheme.typography.labelMedium
                )
                LinearProgressIndicator(
                    progress = {
                        if (state.isTrainingRecording) state.trainingLiveLevel
                        else if (state.acousticTemplateCount > 0 || state.calibrationSamplesRecorded > 0) 1f
                        else 0f
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(10.dp)
                )

                Button(
                    enabled = !state.isTrainingRecording,
                    onClick = {
                        scope.launch {
                            VoiceTrainer.trainWordAndSlangAllVoices(context, wordInput, phoneticInput)
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        if (state.acousticTemplateCount > 0) Icons.Default.CheckCircle else Icons.Default.Mic,
                        contentDescription = null
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        if (state.isTrainingRecording) "Training Word & Slang..."
                        else "Train Word & Slang (All Voices)"
                    )
                }

                OutlinedButton(
                    enabled = !state.isTrainingRecording,
                    onClick = {
                        if (!state.hasMicPermission) {
                            onRequestMicPermission()
                        } else {
                            scope.launch {
                                VoiceTrainer.recordSampleAndTune(context, wordInput, phoneticInput)
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.Mic, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        if (state.isTrainingRecording) "Listening... Speak Now"
                        else "Optional: Test / Add Live Room Mic Sample (${state.calibrationSamplesRecorded}/3)"
                    )
                }

                if (state.calibrationSamplesRecorded > 0 || state.acousticTemplateCount > 0) {
                    OutlinedButton(
                        enabled = !state.isTrainingRecording,
                        onClick = {
                            com.heargate.app.ml.DetectionPipeline.sharedAcousticMatcher.clearTemplates()
                            com.heargate.app.ml.DetectionPipeline.sharedAcousticMatcher.saveToDisk(context)
                            HearGateRepository.update {
                                it.copy(
                                    calibrationSamplesRecorded = 0,
                                    acousticTemplateCount = 0,
                                    learnedPhoneticAliases = emptyList(),
                                    trainingStatusMessage = "Cleared templates. Enter words & slang and tap Train Word & Slang (All Voices)."
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Clear Trained Templates")
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Saved Words", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.customKeywords.forEach { kw ->
                        FilterChip(
                            selected = true,
                            onClick = {
                                HearGateRepository.update { s -> s.copy(customKeywords = s.customKeywords - kw) }
                                if (state.isEnabled) {
                                    context.startService(
                                        Intent(context, HearGateForegroundService::class.java).apply {
                                            action = HearGateForegroundService.ACTION_RELOAD_KEYWORDS
                                        }
                                    )
                                }
                            },
                            label = { Text(kw) },
                            trailingIcon = { Icon(Icons.Default.Close, contentDescription = "Remove") }
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun AppsScreen(state: HearGateUiState) {
    val context = LocalContext.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Apps & Privacy Control", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(
            text = "To protect your privacy, HearGate can turn on ONLY when you use selected apps (like Spotify) and automatically turn off when you close them.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Only Listen During Selected Apps", fontWeight = FontWeight.Bold)
                        Text(
                            text = if (state.onlyDuringSelectedApps) "Turns OFF automatically when those apps close"
                            else "Listening during any music, video, or game audio",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Switch(
                        checked = state.onlyDuringSelectedApps,
                        onCheckedChange = { enabled ->
                            HearGateRepository.update { it.copy(onlyDuringSelectedApps = enabled) }
                            if (state.isEnabled) {
                                context.startService(
                                    Intent(context, HearGateForegroundService::class.java).apply {
                                        action = HearGateForegroundService.ACTION_REEVALUATE_GATE
                                    }
                                )
                            }
                        }
                    )
                }

                if (state.onlyDuringSelectedApps && !state.hasUsageAccess) {
                    OutlinedButton(
                        onClick = { openUsageAccessSettings(context) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Apps, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Allow App Detection in Settings")
                    }
                } else if (state.hasUsageAccess) {
                    Text(
                        text = if (state.activeMediaAppName.isNotBlank())
                            "App Detection Active ✓  •  Detected: ${state.activeMediaAppName}"
                        else "App Detection Active ✓  •  Waiting for a selected app",
                        style = MaterialTheme.typography.labelMedium,
                        color = Color(0xFF1B5E20)
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Allowed Apps", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            OutlinedButton(onClick = { AppUsageMonitor.refreshInstalledApps(context) }) {
                Text("Refresh List")
            }
        }

        state.allowedApps.forEachIndexed { index, app ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(app.displayName, fontWeight = FontWeight.Medium)
                        Text(
                            text = if (app.isInstalled) "${app.category} • Installed on phone" else "${app.category} • Not installed",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = app.isEnabled,
                        onCheckedChange = { checked ->
                            HearGateRepository.update { s ->
                                val updated = s.allowedApps.toMutableList()
                                updated[index] = app.copy(isEnabled = checked)
                                s.copy(allowedApps = updated)
                            }
                            if (state.isEnabled) {
                                context.startService(
                                    Intent(context, HearGateForegroundService::class.java).apply {
                                        action = HearGateForegroundService.ACTION_REEVALUATE_GATE
                                    }
                                )
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
fun SettingsScreen(state: HearGateUiState) {
    val context = LocalContext.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Settings & Privacy", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

        // Headphone audio mixing preference
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Headphone Sound Behavior", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Play Alerts Without Pausing Music", fontWeight = FontWeight.Medium)
                        Text(
                            text = "Mixes spoken words gently over Spotify, YouTube, or games without stopping them.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = state.mixWithoutPausing,
                        onCheckedChange = { v ->
                            HearGateRepository.update { it.copy(mixWithoutPausing = v) }
                        }
                    )
                }
            }
        }

        // Background survival buttons
        Button(
            onClick = { openBatteryOptimizationSettings(context) },
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Default.BatteryChargingFull, contentDescription = null)
            Spacer(modifier = Modifier.width(8.dp))
            Text("Keep HearGate Running in Background")
        }

        OutlinedButton(
            onClick = { openAppDetailsSettings(context) },
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Default.Security, contentDescription = null)
            Spacer(modifier = Modifier.width(8.dp))
            Text("Open Phone App Permissions")
        }

        // Privacy Verification Card
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Lock, contentDescription = null, tint = Color(0xFF1B5E20))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("100% Offline Privacy Proof", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                }
                Text("• No Internet permission (cannot upload anything)")
                Text("• Zero saved audio recordings on storage")
                Text("• Everything runs locally on your phone")
            }
        }

        // Simple Status Summary
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("Device Info", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                MetricRow("Voice & Sound AI", if (state.vadReady && state.kwsReady && state.yamnetReady) "All Ready" else "Standby")
                MetricRow("Last Alert Speed", "${state.triggerToDuckLatencyMs} ms")
                MetricRow("Phone Battery & Temp", "${state.batteryLevelPct}% • ${"%.1f".format(state.batteryTempC)} °C")
                MetricRow("App Memory", "${"%.0f".format(state.currentRamMb)} MB")
            }
        }
    }
}

@Composable
private fun MetricRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
    }
}

private fun openBatteryOptimizationSettings(context: Context) {
    val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }
}

private fun openUsageAccessSettings(context: Context) {
    val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }
}

private fun openAppDetailsSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
        data = Uri.fromParts("package", context.packageName, null)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }
}
