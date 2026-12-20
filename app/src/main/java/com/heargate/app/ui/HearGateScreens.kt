package com.heargate.app.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Alarm
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ChildCare
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.Doorbell
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Flight
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Train
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.heargate.app.audio.AppCoexistenceVerifier
import com.heargate.app.audio.CoexistenceTier
import com.heargate.app.audio.VoiceTrainer
import com.heargate.app.model.ContextModePreset
import com.heargate.app.model.ContextTriggerKind
import com.heargate.app.model.DefaultProtectedApps
import com.heargate.app.model.GateServiceState
import com.heargate.app.model.HearGateRepository
import com.heargate.app.model.HearGateUiState
import com.heargate.app.model.PowerState
import com.heargate.app.service.HearGateForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeScreen(
    state: HearGateUiState,
    onRequestPermissions: () -> Unit,
    onToggleService: (Boolean) -> Unit,
    onGoToTrainTab: () -> Unit,
    onShowSnackbar: (String) -> Unit = {}
) {
    val context = LocalContext.current
    var showAboutSheet by remember { mutableStateOf(false) }
    var isEditingUserName by remember { mutableStateOf(false) }
    var draftUserName by remember(state.userName) { mutableStateOf(state.userName) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Top Bar: HearGate title + On-Device Offline pill + About icon
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "HearGate",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold
                )
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(999.dp)
                ) {
                    Text(
                        text = "On-Device · Offline",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
            IconButton(onClick = { showAboutSheet = true }) {
                Icon(Icons.Default.Info, contentDescription = "About & Privacy")
            }
        }

        // 2. Hero Protection Card
        Card(
            colors = CardDefaults.cardColors(
                containerColor = if (state.isEnabled) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.surfaceVariant
            ),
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
                        Text(
                            text = if (state.isEnabled) "Protection Active" else "Protection Paused",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        val statusSubtitle = when {
                            state.isMicBusyOtherApp || (state.isEnabled && state.serviceState == GateServiceState.PAUSED_FOR_CALL) ->
                                "Mic busy in another app"
                            !state.isEnabled -> "Protection paused"
                            state.powerState == PowerState.HEADPHONE_STANDBY -> PowerState.HEADPHONE_STANDBY.pillText
                            state.powerState == PowerState.POCKET_HAZARDS_ONLY -> PowerState.POCKET_HAZARDS_ONLY.pillText
                            state.serviceState == GateServiceState.LISTENING_IDLE -> PowerState.ACTIVE.pillText
                            state.serviceState == GateServiceState.OFF -> PowerState.ACTIVE.pillText
                            else -> state.serviceState.label
                        }
                        Text(
                            text = statusSubtitle,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = state.isEnabled,
                        onCheckedChange = onToggleService
                    )
                }

                if (state.isEnabled && state.serviceState == GateServiceState.SLEEPING_NO_MEDIA) {
                    Text(
                        text = "Connect headphones & play audio, or turn on Listen Without Headphones below.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else if (state.isEnabled && state.serviceState == GateServiceState.SLEEPING_APP_NOT_ACTIVE) {
                    Text(
                        text = "Open one of your Protected Apps below to resume alerts.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AssistChip(
                        onClick = {},
                        label = { Text(state.routingState.label) },
                        leadingIcon = { Icon(Icons.Default.Headphones, contentDescription = null) }
                    )
                }

                if (state.routingState.label.contains("Bluetooth") || state.routingState.label.contains("BLE")) {
                    Text(
                        text = "Bluetooth tip: keep your phone nearby on a desk or in hand so it picks up distant calls without interrupting stereo music.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Listen Without Headphones", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text("Keep listening through phone mic anytime", style = MaterialTheme.typography.bodySmall)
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

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Clutch Mode (Gamers)", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text("Defer replay during games — tap notification later", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(
                        checked = state.clutchModeEnabled,
                        onCheckedChange = { enabled ->
                            HearGateRepository.update { it.copy(clutchModeEnabled = enabled) }
                        }
                    )
                }
            }
        }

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

        // 3. Live Alert Banner
        if (state.lastTriggerType != null && state.lastTriggerDetail.isNotBlank()) {
            val triggerContext = LocalContext.current
            val elapsedSec = if (state.lastTriggerTimeMs > 0L) {
                ((System.currentTimeMillis() - state.lastTriggerTimeMs) / 1000L).coerceAtLeast(0L)
            } else {
                0L
            }
            val relTime = when {
                elapsedSec < 5L -> "Just now"
                elapsedSec < 60L -> "${elapsedSec}s ago"
                else -> "${elapsedSec / 60L}m ago"
            }
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.NotificationsActive, contentDescription = null)
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "\"${state.lastTriggerDetail}\" detected · $relTime",
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = if (state.mixWithoutPausing) "Played gently without pausing your audio"
                                else "Audio ducked briefly to play alert",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (state.lastTriggerType == com.heargate.app.model.TriggerType.NAME) {
                            TextButton(
                                onClick = { HearGateRepository.reportFalseNameTrigger(triggerContext) }
                            ) {
                                Text("Not My Name")
                            }
                        }
                        TextButton(onClick = { HearGateRepository.dismissLastTrigger() }) {
                            Text("Dismiss")
                        }
                    }
                }
            }
        }

        // 4. Context Modes (3 Active + 2 Coming Soon; View / Customize sheet, zero recognizer reload)
        ContextModesSectionCard(
            state = state,
            onGoToTrainTab = onGoToTrainTab,
            onShowSnackbar = onShowSnackbar
        )

        // 5. Upgraded In-Place Protected Apps (ONLY ONE Apps section; zero extra permissions)
        ProtectedAppsSectionCard(
            state = state,
            onEnsureProtectionActive = {
                if (!state.isEnabled) {
                    onToggleService(true)
                }
            },
            onShowSnackbar = onShowSnackbar
        )

        // 6. Optional Personal "Your Name" Setting Card (replaces global word dump)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Your Name",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "Used when \"Include my name\" is enabled — triggers on your name directly (or \"Hey <Name>\")",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (isEditingUserName) {
                    OutlinedTextField(
                        value = draftUserName,
                        onValueChange = { draftUserName = it },
                        label = { Text("Enter your name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = {
                            draftUserName = state.userName
                            isEditingUserName = false
                        }) {
                            Text("Cancel")
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            enabled = draftUserName.trim().any { it.isLetterOrDigit() },
                            onClick = {
                                HearGateRepository.setUserName(context, draftUserName)
                                isEditingUserName = false
                            }
                        ) {
                            Text("Save")
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = state.userName.ifBlank { "Not set" },
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            color = if (state.userName.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant
                            else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(
                                onClick = {
                                    draftUserName = state.userName
                                    isEditingUserName = true
                                }
                            ) {
                                Text(if (state.userName.isBlank()) "Edit" else "Edit")
                            }
                            if (state.userName.isNotBlank()) {
                                TextButton(
                                    onClick = {
                                        HearGateRepository.clearUserName(context)
                                        draftUserName = ""
                                    }
                                ) {
                                    Text("Clear")
                                }
                            }
                        }
                    }
                }
            }
        }

        // 7. Sound Alerts Card (Working Production Environmental Sounds)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Sound Alerts", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

                SoundToggleRow(Icons.Default.ChildCare, "Baby Crying", state.babyBarkEnabled) { v ->
                    HearGateRepository.update { it.copy(babyBarkEnabled = v) }
                }
                SoundToggleRow(Icons.Default.NotificationsActive, "Sirens", state.sirenEnabled) { v ->
                    HearGateRepository.update { it.copy(sirenEnabled = v) }
                }
                SoundToggleRow(Icons.Default.Doorbell, "Doorbell / Knock", state.doorbellEnabled) { v ->
                    HearGateRepository.update { it.copy(doorbellEnabled = v) }
                }
                SoundToggleRow(Icons.Default.Alarm, "Fire Alarm", state.alarmEnabled) { v ->
                    HearGateRepository.update { it.copy(alarmEnabled = v) }
                }
            }
        }

        Text(
            text = "100% On-Device · Zero Internet Permission · Audio Never Leaves RAM",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp)
        )
    }

    if (showAboutSheet) {
        AlertDialog(
            onDismissRequest = { showAboutSheet = false },
            title = { Text("About HearGate", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "100% On-Device · Zero Internet Permission · Audio Never Leaves RAM",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "All speech recognition and sound classification stay strictly inside a temporary circular RAM buffer. Nothing is ever recorded to disk or sent over the network.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    HorizontalDivider()
                    Text(
                        text = "Engine: Parakeet-TDT-110M (INT8) + YAMNet · 100% Offline",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showAboutSheet = false }) {
                    Text("Done")
                }
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun ContextModesSectionCard(
    state: HearGateUiState,
    @Suppress("UNUSED_PARAMETER") compact: Boolean = false,
    onGoToTrainTab: () -> Unit = {},
    onShowSnackbar: ((String) -> Unit)? = null
) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val selectedActive = state.activeContextPreset?.takeIf { !it.isComingSoon }
    var customizingPreset by remember { mutableStateOf<ContextModePreset?>(null) }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Context Modes",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Tailor sounds & situational words for each environment",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (selectedActive != null) {
                    TextButton(onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        HearGateRepository.selectContextPreset(null)
                    }) {
                        Text("Reset")
                    }
                }
            }

            // 3 Active Context Cards (single-select + View / Customize › sheet, zero recognizer reload)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ContextModePreset.activePresets.forEach { preset ->
                    val isSelected = selectedActive == preset
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (isSelected) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surface,
                        border = BorderStroke(
                            width = if (isSelected) 1.5.dp else 1.dp,
                            color = if (isSelected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outlineVariant
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                HearGateRepository.selectContextPreset(preset)
                            }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = contextPresetIcon(preset),
                                contentDescription = null,
                                tint = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer
                                else MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = preset.label,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer
                                    else MaterialTheme.colorScheme.onSurface
                                )
                                val cfg = state.configFor(preset)
                                val dynamicSounds = preset.itemsForPreset()
                                    .filter { it.kind == ContextTriggerKind.SOUND && it.soundKey !in cfg.disabledSounds }
                                    .map { it.label }
                                val dynamicWords = cfg.words.filter { it.enabled && it.text.isNotBlank() }
                                    .map { "\"${it.text}\"" }
                                val subtitleParts = dynamicSounds + dynamicWords
                                val liveSummary = when {
                                    subtitleParts.isEmpty() -> "No active triggers (tap Customize)"
                                    dynamicWords.isEmpty() -> "${dynamicSounds.joinToString(", ")} (sound only)"
                                    else -> subtitleParts.joinToString(", ")
                                }
                                Text(
                                    text = liveSummary,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            TextButton(
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    customizingPreset = preset
                                }
                            ) {
                                Text("Customize", maxLines = 1, style = MaterialTheme.typography.labelMedium)
                                Icon(
                                    imageVector = Icons.Default.ChevronRight,
                                    contentDescription = "Customize ${preset.label}",
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Compact 1-line Active Summary
            Surface(
                color = if (selectedActive != null) MaterialTheme.colorScheme.secondaryContainer
                else MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = state.activeContextLine(),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = if (selectedActive != null) MaterialTheme.colorScheme.onSecondaryContainer
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                )
            }

            // Coming Soon Group (Muted 60% alpha chips with dashed border + small Soon pill; non-activating)
            val outlineColor = MaterialTheme.colorScheme.outline
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ContextModePreset.comingSoonPresets.forEach { preset ->
                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .graphicsLayer(alpha = 0.6f)
                            .drawBehind {
                                drawRoundRect(
                                    color = outlineColor,
                                    cornerRadius = CornerRadius(10.dp.toPx(), 10.dp.toPx()),
                                    style = Stroke(
                                        width = 1.dp.toPx(),
                                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f)
                                    )
                                )
                            }
                            .clickable {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                if (onShowSnackbar != null) {
                                    onShowSnackbar(preset.comingSoonMessage)
                                } else {
                                    Toast.makeText(context, preset.comingSoonMessage, Toast.LENGTH_SHORT).show()
                                }
                            }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = contextPresetIcon(preset),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(15.dp)
                            )
                            Text(
                                text = preset.label,
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                shape = RoundedCornerShape(999.dp)
                            ) {
                                Text(
                                    text = "Soon",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    customizingPreset?.let { sheetPreset ->
        ContextCustomizeBottomSheet(
            preset = sheetPreset,
            state = state,
            onDismiss = { customizingPreset = null },
            onCalibrateWord = { targetWord ->
                customizingPreset = null
                if (targetWord.isNotBlank()) {
                    VoiceTrainer.startCalibrationSession(targetWord)
                }
                onGoToTrainTab()
            },
            onShowFeedback = { msg ->
                if (onShowSnackbar != null) onShowSnackbar(msg)
                else Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ContextCustomizeBottomSheet(
    preset: ContextModePreset,
    state: HearGateUiState,
    onDismiss: () -> Unit,
    onCalibrateWord: (String) -> Unit,
    onShowFeedback: (String) -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val cfg = state.configFor(preset)
    val soundItems = remember(preset) {
        preset.itemsForPreset().filter { it.kind == ContextTriggerKind.SOUND }
    }
    val cleanUserName = state.userName.trim().replace(Regex("\\s+"), " ")
    val isPresetSelected = state.activeContextPreset == preset

    var editingWordId by remember(preset) { mutableStateOf<String?>(null) }
    var editDraft by remember(preset) { mutableStateOf("") }
    var isAddingWord by remember(preset) { mutableStateOf(false) }
    var addDraft by remember(preset) { mutableStateOf("") }

    val enabledSoundCount = soundItems.count { it.soundKey !in cfg.disabledSounds }
    val enabledWordCount = cfg.words.count { it.enabled && it.text.isNotBlank() } +
        (if (cfg.includeMyName && cleanUserName.isNotEmpty()) 1 else 0)
    val hasNoAlerts = enabledSoundCount == 0 && enabledWordCount == 0

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 640.dp)
                .padding(horizontal = 20.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${preset.label} Triggers",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Updates instantly in memory · No model reload",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(
                    onClick = {
                        HearGateRepository.resetContextDefaults(context, preset)
                        editingWordId = null
                        isAddingWord = false
                        addDraft = ""
                        onShowFeedback("Restored ${preset.label} defaults")
                    }
                ) {
                    Text("Reset Defaults")
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // Scrollable body
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (hasNoAlerts) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "No alerts active in this mode",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = {
                                    HearGateRepository.resetContextDefaults(context, preset)
                                    onShowFeedback("Restored ${preset.label} defaults")
                                }
                            ) {
                                Text("Reset Defaults")
                            }
                        }
                    }
                }

                // Activate / Active toggle row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isPresetSelected) "Currently active on Home" else "Inactive on Home",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FilterChip(
                        selected = isPresetSelected,
                        onClick = { HearGateRepository.selectContextPreset(preset) },
                        label = { Text(if (isPresetSelected) "Active" else "Activate") }
                    )
                }

                // Optional Include My Name toggle
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (cleanUserName.isNotEmpty()) "Include my name ($cleanUserName)"
                                else "Include my name",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium
                            )
                            if (cleanUserName.isEmpty()) {
                                Text(
                                    text = "Set your name first",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Switch(
                            checked = cleanUserName.isNotEmpty() && cfg.includeMyName,
                            enabled = cleanUserName.isNotEmpty(),
                            onCheckedChange = { checked ->
                                HearGateRepository.setIncludeMyNameInContext(context, preset, checked)
                            }
                        )
                    }
                }

                if (soundItems.isNotEmpty()) {
                    Text(
                        text = "Environmental Sounds",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    soundItems.forEach { item ->
                        val sk = item.soundKey ?: return@forEach
                        val enabled = sk !in cfg.disabledSounds
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = 48.dp)
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.weight(1f),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(item.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                    Surface(
                                        color = MaterialTheme.colorScheme.secondaryContainer,
                                        shape = RoundedCornerShape(999.dp)
                                    ) {
                                        Text(
                                            text = "Pretrained",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                                Switch(
                                    checked = enabled,
                                    onCheckedChange = { checked ->
                                        HearGateRepository.toggleSoundInContext(context, preset, sk, checked)
                                    }
                                )
                            }
                        }
                    }
                }

                Text(
                    text = "Context Words",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )

                if (cfg.words.isEmpty()) {
                    Text(
                        text = "No words configured for ${preset.label} (sound alerts only).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    cfg.words.forEach { wordItem ->
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            if (editingWordId == wordItem.id) {
                                val editError = if (editDraft.isEmpty()) "Enter a word or phrase"
                                else HearGateRepository.validateContextWord(
                                    preset = preset,
                                    rawText = editDraft,
                                    excludeWordId = wordItem.id
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    OutlinedTextField(
                                        value = editDraft,
                                        onValueChange = { editDraft = it },
                                        label = { Text("Edit word") },
                                        isError = editError != null,
                                        supportingText = editError?.let { err -> { Text(err) } },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Button(
                                        enabled = editError == null,
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                        modifier = Modifier.defaultMinSize(minHeight = 48.dp),
                                        onClick = {
                                            val err = HearGateRepository.editWordInContext(
                                                context = context,
                                                preset = preset,
                                                wordId = wordItem.id,
                                                rawText = editDraft
                                            )
                                            if (err == null) {
                                                editingWordId = null
                                            }
                                        }
                                    ) {
                                        Text("Save")
                                    }
                                    IconButton(
                                        modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp),
                                        onClick = { editingWordId = null }
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Close,
                                            contentDescription = "Cancel edit ${wordItem.text}"
                                        )
                                    }
                                }
                            } else {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .defaultMinSize(minHeight = 48.dp)
                                        .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Switch(
                                        checked = wordItem.enabled,
                                        onCheckedChange = { checked ->
                                            HearGateRepository.toggleWordInContext(context, preset, wordItem.id, checked)
                                        }
                                    )
                                    Text(
                                        text = wordItem.text,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    IconButton(
                                        modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp),
                                        onClick = {
                                            editingWordId = wordItem.id
                                            editDraft = wordItem.text
                                            isAddingWord = false
                                        }
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Edit,
                                            contentDescription = "Edit ${wordItem.text}"
                                        )
                                    }
                                    IconButton(
                                        modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp),
                                        onClick = {
                                            HearGateRepository.removeWordFromContext(context, preset, wordItem.id)
                                        }
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Close,
                                            contentDescription = "Remove ${wordItem.text}"
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
            HorizontalDivider()
            Spacer(modifier = Modifier.height(10.dp))

            // Sticky Footer: + Add Word (inline input + Save) + Calibrate Voice shortcut
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (isAddingWord) {
                    val addError = if (addDraft.isEmpty()) "Enter a word or phrase"
                    else HearGateRepository.validateContextWord(preset, addDraft)
                    OutlinedTextField(
                        value = addDraft,
                        onValueChange = { addDraft = it },
                        label = { Text("New word or phrase for ${preset.label}") },
                        isError = addDraft.isNotEmpty() && addError != null,
                        supportingText = if (addDraft.isNotEmpty() && addError != null) {
                            { Text(addError) }
                        } else null,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(
                            modifier = Modifier.defaultMinSize(minHeight = 48.dp),
                            onClick = {
                                isAddingWord = false
                                addDraft = ""
                            }
                        ) {
                            Text("Cancel")
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        Button(
                            enabled = addError == null,
                            modifier = Modifier.defaultMinSize(minHeight = 48.dp),
                            onClick = {
                                val clean = addDraft.trim().replace(Regex("\\s+"), " ")
                                val err = HearGateRepository.addWordToContext(context, preset, clean)
                                if (err == null) {
                                    addDraft = ""
                                    isAddingWord = false
                                    onShowFeedback("Added \"$clean\" to ${preset.label}")
                                }
                            }
                        ) {
                            Text("Save")
                        }
                    }
                } else {
                    val calibrationCandidate = cleanUserName.ifEmpty {
                        cfg.words.firstOrNull { it.enabled }?.text.orEmpty()
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = 48.dp),
                            onClick = {
                                editingWordId = null
                                addDraft = ""
                                isAddingWord = true
                            }
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Add Word", maxLines = 1)
                        }
                        OutlinedButton(
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = 48.dp),
                            onClick = { onCalibrateWord(calibrationCandidate) }
                        ) {
                            Icon(Icons.Default.Mic, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Calibrate Voice", maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

private data class LauncherAppInfo(
    val packageName: String,
    val label: String
)

private fun queryInstalledLauncherApps(context: Context): List<LauncherAppInfo> {
    val pm = context.packageManager
    val selfPkg = context.packageName
    val mainIntent = Intent(Intent.ACTION_MAIN).apply {
        addCategory(Intent.CATEGORY_LAUNCHER)
    }
    val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        pm.queryIntentActivities(mainIntent, PackageManager.ResolveInfoFlags.of(0L))
    } else {
        @Suppress("DEPRECATION")
        pm.queryIntentActivities(mainIntent, 0)
    }
    val seen = LinkedHashMap<String, String>()
    for (ri in resolved) {
        val pkg = ri.activityInfo?.packageName ?: continue
        if (pkg == selfPkg || seen.containsKey(pkg)) continue
        val label = runCatching { ri.loadLabel(pm).toString().trim() }.getOrDefault(pkg)
            .ifEmpty { pkg }
        seen[pkg] = label
    }
    return seen.entries
        .map { LauncherAppInfo(packageName = it.key, label = it.value) }
        .sortedBy { it.label.lowercase() }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProtectedAppsSectionCard(
    state: HearGateUiState,
    onEnsureProtectionActive: () -> Unit,
    onShowSnackbar: (String) -> Unit
) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var installedApps by remember { mutableStateOf<List<LauncherAppInfo>>(emptyList()) }
    var showAddSheet by remember { mutableStateOf(false) }
    var verifyingPackage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        installedApps = withContext(Dispatchers.IO) {
            queryInstalledLauncherApps(context)
        }
    }

    val installedByPkg = remember(installedApps) {
        installedApps.associateBy { it.packageName }
    }

    val displayItems = remember(state.protectedAppPackages, installedByPkg) {
        state.protectedAppPackages.map { pkg ->
            val installed = installedByPkg[pkg]
            val fallbackLabel = installed?.label ?: runCatching {
                val ai = context.packageManager.getApplicationInfo(pkg, 0)
                context.packageManager.getApplicationLabel(ai).toString()
            }.getOrNull() ?: DefaultProtectedApps.fallbackLabels[pkg] ?: pkg
            Triple(pkg, fallbackLabel, installed != null)
        }.sortedWith(compareByDescending<Triple<String, String, Boolean>> { it.third })
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "Protected Apps",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Audio coexistence & quick mix check across your everyday apps",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (state.isMicBusyOtherApp) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Text(
                            text = "Mic busy",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                displayItems.forEach { (pkg, label, isInstalled) ->
                    val coex = remember(pkg, label) { AppCoexistenceVerifier.classifyApp(pkg, label) }
                    val isMixVerified = pkg in state.mixVerifiedPackages
                    val isVerifying = verifyingPackage == pkg

                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (isInstalled) MaterialTheme.colorScheme.secondaryContainer
                        else MaterialTheme.colorScheme.surfaceVariant,
                        border = BorderStroke(
                            1.dp,
                            when {
                                !isInstalled -> MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
                                coex.tier == CoexistenceTier.MIC_EXCLUSIVE -> MaterialTheme.colorScheme.error.copy(alpha = 0.55f)
                                else -> MaterialTheme.colorScheme.outlineVariant
                            }
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .graphicsLayer(alpha = if (isInstalled) 1f else 0.72f)
                            .clickable {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onEnsureProtectionActive()
                                val launchIntent = context.packageManager.getLaunchIntentForPackage(pkg)
                                if (launchIntent != null) {
                                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    val launched = runCatching { context.startActivity(launchIntent) }.isSuccess
                                    if (!launched) onShowSnackbar("Could not open $label")
                                } else {
                                    onShowSnackbar("$label is not installed on this device")
                                }
                            }
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Surface(
                                    shape = CircleShape,
                                    color = if (isInstalled) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.outlineVariant,
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = label.firstOrNull()?.uppercaseChar()?.toString() ?: "A",
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.Bold,
                                            color = if (isInstalled) MaterialTheme.colorScheme.onPrimary
                                            else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }

                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val badgeBg = when {
                                        !isInstalled -> MaterialTheme.colorScheme.surface
                                        coex.tier == CoexistenceTier.MIC_EXCLUSIVE -> MaterialTheme.colorScheme.errorContainer
                                        isMixVerified -> MaterialTheme.colorScheme.primaryContainer
                                        else -> MaterialTheme.colorScheme.surface
                                    }
                                    val badgeFg = when {
                                        !isInstalled -> MaterialTheme.colorScheme.onSurfaceVariant
                                        coex.tier == CoexistenceTier.MIC_EXCLUSIVE -> MaterialTheme.colorScheme.onErrorContainer
                                        isMixVerified -> MaterialTheme.colorScheme.onPrimaryContainer
                                        else -> MaterialTheme.colorScheme.onSurface
                                    }
                                    val badgeText = when {
                                        !isInstalled -> "Not installed"
                                        isMixVerified -> "Mix Verified \u2713"
                                        else -> coex.badgeLabel
                                    }
                                    Surface(color = badgeBg, shape = RoundedCornerShape(999.dp)) {
                                        Text(
                                            text = badgeText,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Medium,
                                            color = badgeFg,
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                        )
                                    }
                                }

                                if (isInstalled) {
                                    OutlinedButton(
                                        enabled = !isVerifying,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        onClick = {
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            verifyingPackage = pkg
                                            scope.launch {
                                                AppCoexistenceVerifier.verifyAudioMix(
                                                    context = context,
                                                    packageName = pkg,
                                                    label = label,
                                                    onEnsureProtectionActive = onEnsureProtectionActive,
                                                    onStatus = { msg -> onShowSnackbar(msg) }
                                                )
                                                verifyingPackage = null
                                            }
                                        }
                                    ) {
                                        Text(
                                            text = if (isVerifying) "Testing..." else "Verify Mix",
                                            style = MaterialTheme.typography.labelMedium,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }

                                IconButton(
                                    modifier = Modifier.size(32.dp),
                                    onClick = {
                                        HearGateRepository.removeProtectedApp(context, pkg)
                                    }
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "Remove $label",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                            if (coex.detailNote != null) {
                                Text(
                                    text = coex.detailNote,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (coex.tier == CoexistenceTier.MIC_EXCLUSIVE) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(start = 44.dp)
                                )
                            }
                        }
                    }
                }
            }

            OutlinedButton(
                onClick = { showAddSheet = true },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Add App")
            }
        }
    }

    if (showAddSheet) {
        AddProtectedAppBottomSheet(
            installedApps = installedApps.filter { it.packageName !in state.protectedAppPackages },
            onDismiss = { showAddSheet = false },
            onSelectApp = { app ->
                HearGateRepository.addProtectedApp(context, app.packageName)
                showAddSheet = false
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddProtectedAppBottomSheet(
    installedApps: List<LauncherAppInfo>,
    onDismiss: () -> Unit,
    onSelectApp: (LauncherAppInfo) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var searchQuery by remember { mutableStateOf("") }
    val filtered = remember(installedApps, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) installedApps
        else installedApps.filter {
            it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Add Protected App", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                TextButton(onClick = onDismiss) {
                    Text("Close")
                }
            }
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                label = { Text("Search installed apps") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            if (filtered.isEmpty()) {
                Text(
                    text = if (installedApps.isEmpty()) "All launcher apps are already added."
                    else "No matching installed apps found.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp)
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(filtered, key = { it.packageName }) { app ->
                        val coex = remember(app.packageName, app.label) {
                            AppCoexistenceVerifier.classifyApp(app.packageName, app.label)
                        }
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelectApp(app) }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    modifier = Modifier.size(40.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = app.label.firstOrNull()?.uppercaseChar()?.toString() ?: "A",
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                    }
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = app.label,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = app.packageName,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Surface(
                                    color = if (coex.tier == CoexistenceTier.MIC_EXCLUSIVE) MaterialTheme.colorScheme.errorContainer
                                    else MaterialTheme.colorScheme.secondaryContainer,
                                    shape = RoundedCornerShape(999.dp)
                                ) {
                                    Text(
                                        text = coex.badgeLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (coex.tier == CoexistenceTier.MIC_EXCLUSIVE) MaterialTheme.colorScheme.onErrorContainer
                                        else MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun contextPresetIcon(preset: ContextModePreset): ImageVector = when (preset) {
    ContextModePreset.AIRPORT -> Icons.Default.Flight
    ContextModePreset.RAIL_METRO -> Icons.Default.Train
    ContextModePreset.ROAD_SAFETY -> Icons.Default.DirectionsCar
    ContextModePreset.HOME_CARE -> Icons.Default.Home
    ContextModePreset.IQOO_GAMER -> Icons.Default.SportsEsports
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
    var newWordInput by remember { mutableStateOf("") }
    var newSlangInput by remember { mutableStateOf("") }
    val cal = state.calibrationSession

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Word Pool & Voice Setup", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(
            text = "Add any name or word below, then tap Mic on its card to record 3–5 spoken takes for offline pronunciation matching.",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary
        )

        // 10-Second Offline Voice Calibration Sheet (opens when tapping Mic on any word card)
        if (cal.isActive) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Say \"${cal.targetWord}\"",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "${cal.takesRecorded}/3 required (max 5)",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    Text(
                        text = state.trainingStatusMessage,
                        style = MaterialTheme.typography.bodyMedium
                    )

                    LinearProgressIndicator(
                        progress = {
                            if (state.isTrainingRecording) state.trainingLiveLevel
                            else (cal.takesRecorded.toFloat() / 5f).coerceIn(0f, 1f)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(10.dp)
                    )

                    if (cal.rawTakeHearings.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            cal.rawTakeHearings.forEach { hearing ->
                                Text(
                                    text = "$hearing \u2713",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }

                    if (cal.candidateVariants.isNotEmpty()) {
                        Text(
                            text = "Saved Aliases (tap to toggle):",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            cal.candidateVariants.forEach { alias ->
                                FilterChip(
                                    selected = alias in cal.selectedVariants,
                                    onClick = { VoiceTrainer.toggleCandidateVariant(alias) },
                                    label = { Text(alias) }
                                )
                            }
                        }
                    }

                    if (cal.takesRecorded >= 3) {
                        Text(
                            text = "Ready \u2713 — tap Confirm to save ${cal.selectedVariants.size} voice alias(es) for \"${cal.targetWord}\".",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                enabled = !state.isTrainingRecording,
                                onClick = {
                                    scope.launch { VoiceTrainer.confirmCalibrationSession(context) }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.CheckCircle, contentDescription = null)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Confirm")
                            }

                            if (cal.takesRecorded < 5) {
                                OutlinedButton(
                                    enabled = !state.isTrainingRecording,
                                    onClick = {
                                        if (!state.hasMicPermission) {
                                            onRequestMicPermission()
                                        } else {
                                            scope.launch { VoiceTrainer.recordCalibrationTake(context, cal.targetWord) }
                                        }
                                    }
                                ) {
                                    Text(if (state.isTrainingRecording) "..." else "+ Take (${cal.takesRecorded}/5)")
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                enabled = !state.isTrainingRecording,
                                onClick = { VoiceTrainer.retryCalibrationSession() },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Retry")
                            }
                            OutlinedButton(
                                enabled = !state.isTrainingRecording,
                                onClick = { VoiceTrainer.cancelCalibrationSession() },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Cancel")
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                enabled = !state.isTrainingRecording,
                                onClick = {
                                    if (!state.hasMicPermission) {
                                        onRequestMicPermission()
                                    } else {
                                        scope.launch { VoiceTrainer.recordCalibrationTake(context, cal.targetWord) }
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Mic, contentDescription = null)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    if (state.isTrainingRecording) "Listening... Speak Now"
                                    else "Record Take ${cal.takesRecorded + 1}/3"
                                )
                            }
                            OutlinedButton(
                                enabled = !state.isTrainingRecording,
                                onClick = { VoiceTrainer.cancelCalibrationSession() }
                            ) {
                                Text("Cancel")
                            }
                        }
                    }
                }
            }
        }

        // Prominent Context Modes Card placed directly ABOVE Word Pool
        ContextModesSectionCard(state = state, compact = true)

        // Single Word Pool + Instant "+ Add / Train Word" Card
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = newWordInput,
                    onValueChange = { newWordInput = it },
                    label = { Text("Add any word or name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = newSlangInput,
                    onValueChange = { newSlangInput = it },
                    label = { Text("Optional slang or sounds like") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Button(
                    enabled = !state.isTrainingRecording && newWordInput.trim().isNotEmpty(),
                    onClick = {
                        val wordToTrain = newWordInput.trim()
                        val slangToTrain = newSlangInput.trim()
                        newWordInput = ""
                        newSlangInput = ""
                        scope.launch {
                            VoiceTrainer.trainSingleWordInstant(context, wordToTrain, slangToTrain)
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.Add, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        if (state.isTrainingRecording && !cal.isActive) "Training in RAM..."
                        else "+ Add / Train Word"
                    )
                }

                if (!cal.isActive) {
                    Text(
                        text = state.trainingStatusMessage,
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (state.isTrainingRecording) {
                        LinearProgressIndicator(
                            progress = { state.trainingLiveLevel },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                        )
                    }
                }
            }
        }

        // Fully dynamic Word Pool (no permanent default words)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Word Pool (${state.wordPool.count { it.isEnabled }} active)",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            if (state.wordPool.isNotEmpty()) {
                OutlinedButton(
                    enabled = !state.isTrainingRecording,
                    onClick = { HearGateRepository.clearAllWordsFromPool(context) }
                ) {
                    Text("Clear All")
                }
            }
        }

        if (state.wordPool.isEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "Your Word Pool is empty. Add any name or word above to start detecting it.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp)
                )
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                state.wordPool.forEach { entry ->
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = if (entry.isEnabled) MaterialTheme.colorScheme.secondaryContainer
                            else MaterialTheme.colorScheme.surfaceVariant
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = entry.word,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                val metaParts = buildList {
                                    add(if (entry.isEnabled) "Active" else "Off")
                                    if (entry.takesRecorded > 0) add("${entry.takesRecorded} mic takes")
                                }
                                Text(
                                    text = metaParts.joinToString(" • "),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (entry.takesRecorded > 0 || entry.phoneticVariants.isNotEmpty()) {
                                    val aliasPreview = entry.phoneticVariants.joinToString(", ")
                                    val calLabel = if (aliasPreview.isNotBlank()) {
                                        "Calibrated \u2713 (${entry.phoneticVariants.size} aliases: $aliasPreview)"
                                    } else {
                                        "Word calibrated \u2713"
                                    }
                                    Text(
                                        text = calLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }

                            IconButton(
                                enabled = !state.isTrainingRecording,
                                onClick = {
                                    if (!state.hasMicPermission) {
                                        onRequestMicPermission()
                                    } else {
                                        VoiceTrainer.startCalibrationSession(entry.word)
                                    }
                                }
                            ) {
                                Icon(
                                    Icons.Default.Mic,
                                    contentDescription = "Calibrate ${entry.word} with Mic",
                                    tint = if (entry.takesRecorded > 0) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            Switch(
                                checked = entry.isEnabled,
                                onCheckedChange = { checked ->
                                    HearGateRepository.toggleWordInPool(context, entry.word, checked)
                                }
                            )

                            IconButton(
                                onClick = {
                                    HearGateRepository.removeWordFromPool(context, entry.word)
                                }
                            ) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = "Delete ${entry.word}"
                                )
                            }
                        }
                    }
                }
            }
        }

        if (state.acousticTemplateCount > 0) {
            OutlinedButton(
                enabled = !state.isTrainingRecording,
                onClick = {
                    com.heargate.app.ml.DetectionPipeline.sharedAcousticMatcher.clearTemplates()
                    com.heargate.app.ml.DetectionPipeline.sharedAcousticMatcher.saveToDisk(context)
                    HearGateRepository.update { s ->
                        val resetPool = s.wordPool.map { it.copy(phoneticVariants = emptyList(), takesRecorded = 0) }
                        s.copy(
                            wordPool = resetPool,
                            learnedPhoneticAliases = emptyList(),
                            calibrationSamplesRecorded = 0,
                            acousticTemplateCount = 0,
                            calibrationSession = com.heargate.app.model.CalibrationSessionState(),
                            trainingStatusMessage = "Cleared saved voice templates (word pool preserved)."
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Clear Trained Voice Patterns (${state.acousticTemplateCount})")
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

        // Power & Sensors
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Power & Sensors", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Smart Pocket Mode", fontWeight = FontWeight.Medium)
                        Text(
                            text = "Pauses voice recognition in dark pockets while keeping sirens & alarms active.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = state.smartPocketModeEnabled,
                        onCheckedChange = { v ->
                            HearGateRepository.setSmartPocketModeEnabled(context, v)
                        }
                    )
                }
                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Headphone Auto-Sleep", fontWeight = FontWeight.Medium)
                        Text(
                            text = "Pauses listening when headphones disconnect; resumes automatically on reconnect.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = state.headphoneAutoSleepEnabled,
                        onCheckedChange = { v ->
                            HearGateRepository.setHeadphoneAutoSleepEnabled(context, v)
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

        // Production Status & Privacy Summary
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("Device & Protection", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                MetricRow("Offline Protection", if (state.isEnabled && (state.vadReady || state.yamnetReady)) "Active" else if (state.vadReady && state.yamnetReady) "Ready" else "Standby")
                MetricRow("Mode", if (state.clutchModeEnabled) "Clutch Mode" else "Standard")
                MetricRow("Battery", "${state.batteryLevelPct}%")
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                Text(
                    text = "Engine: Parakeet-TDT-110M (INT8) + YAMNet · 100% Offline",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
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

private fun openAppDetailsSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
        data = Uri.fromParts("package", context.packageName, null)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }
}
