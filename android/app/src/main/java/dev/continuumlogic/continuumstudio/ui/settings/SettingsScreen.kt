package dev.continuumlogic.continuumstudio.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import dev.continuumlogic.continuumstudio.audio.AudioFocusHelper
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.continuumlogic.continuumstudio.data.DecisionEngineConfig
import dev.continuumlogic.continuumstudio.viewmodel.SettingsViewModel
import dev.continuumlogic.continuumstudio.viewmodel.OtaUpdateViewModel
import dev.continuumlogic.continuumstudio.viewmodel.DialogViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel = viewModel(),
    otaViewModel: OtaUpdateViewModel = viewModel(),
    dialogViewModel: DialogViewModel = viewModel(),
    onNavigateToUpdates: () -> Unit = {},
    onNavigateToGeminiCapture: () -> Unit = {},
    onNavigateToAgentCamera: () -> Unit = {},
    onNavigateToLocalAgent: () -> Unit = {},
    onSwitchToCognix: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsState()
    val toastMessage by viewModel.toastMessage.collectAsState()
    
    // OTA Update state
    val otaUpdateState by otaViewModel.updateState.collectAsState()
    val availableOtaUpdate by otaViewModel.availableUpdate.collectAsState()
    
    // Dialog TTS state
    val dialogTtsEnabled by dialogViewModel.ttsEnabled.collectAsState()
    val dialogTtsAutoRead by dialogViewModel.ttsAutoRead.collectAsState()
    val dialogTtsSpeed by dialogViewModel.ttsSpeed.collectAsState()
    val dialogTtsState by dialogViewModel.ttsState.collectAsState()
    
    var showSamsungAudioSetup by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        viewModel.loadSettings()
    }
    
    // Toast handling
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(toastMessage) {
        toastMessage?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.dismissToast()
        }
    }
    
    if (showSamsungAudioSetup) {
        SamsungAudioSetupScreen(onBack = { showSamsungAudioSetup = false })
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        modifier = modifier
    ) { paddingValues ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Server Configuration Section
            item {
                SettingsSection(title = "Server Configuration", icon = Icons.Default.Cloud)
            }
            
            item {
                SettingsTextField(
                    label = "Dialog Server URL",
                    value = uiState.dialogServerUrl,
                    onValueChange = { viewModel.updateDialogServerUrl(it) },
                    placeholder = "http://100.102.101.72:8082"
                )
            }
            
            item {
                SettingsTextField(
                    label = "CLI Agents Server URL",
                    value = uiState.cliAgentsServerUrl,
                    onValueChange = { viewModel.updateCliAgentsServerUrl(it) },
                    placeholder = "http://100.102.101.72:4001"
                )
            }
            
            // Cloudflare Access Section
            item {
                Spacer(modifier = Modifier.height(16.dp))
                SettingsSection(title = "Cloudflare Access", icon = Icons.Default.Security)
            }
            
            item {
                SettingsTextField(
                    label = "CF Access Client ID",
                    value = uiState.cfAccessClientId,
                    onValueChange = { viewModel.updateCfAccessClientId(it) },
                    placeholder = "Optional"
                )
            }
            
            item {
                SettingsTextField(
                    label = "CF Access Client Secret",
                    value = uiState.cfAccessClientSecret,
                    onValueChange = { viewModel.updateCfAccessClientSecret(it) },
                    placeholder = "Optional",
                    isPassword = true
                )
            }
            
            // Notification Settings Section
            item {
                Spacer(modifier = Modifier.height(16.dp))
                SettingsSection(title = "Notifications", icon = Icons.Default.Notifications)
            }
            
            item {
                SettingsSwitch(
                    label = "Enable Notifications",
                    description = "Show notifications for new dialogs",
                    checked = uiState.notificationsEnabled,
                    onCheckedChange = { viewModel.updateNotificationsEnabled(it) }
                )
            }
            
            item {
                SettingsSwitch(
                    label = "Vibration",
                    description = "Vibrate on new notifications",
                    checked = uiState.vibrationEnabled,
                    onCheckedChange = { viewModel.updateVibrationEnabled(it) },
                    enabled = uiState.notificationsEnabled
                )
            }
            
            item {
                SettingsSwitch(
                    label = "High Priority Alerts",
                    description = "Stronger alerts for critical dialogs",
                    checked = uiState.highPriorityAlerts,
                    onCheckedChange = { viewModel.updateHighPriorityAlerts(it) },
                    enabled = uiState.notificationsEnabled
                )
            }
            
            item {
                SettingsSwitch(
                    label = "Auto-handled Notifications",
                    description = "Show when dialogs are auto-handled",
                    checked = uiState.showAutoHandledNotifications,
                    onCheckedChange = { viewModel.updateShowAutoHandledNotifications(it) },
                    enabled = uiState.notificationsEnabled
                )
            }
            
            // Connection Settings Section
            item {
                Spacer(modifier = Modifier.height(16.dp))
                SettingsSection(title = "Connection", icon = Icons.Default.Wifi)
            }
            
            item {
                SettingsSwitch(
                    label = "Auto Reconnect",
                    description = "Automatically reconnect when disconnected",
                    checked = uiState.autoReconnect,
                    onCheckedChange = { viewModel.updateAutoReconnect(it) }
                )
            }
            
            item {
                SettingsSwitch(
                    label = "Auto Sync",
                    description = "Sync queued operations when back online",
                    checked = uiState.autoSync,
                    onCheckedChange = { viewModel.updateAutoSync(it) }
                )
            }
            
            // Decision Engine Settings Section
            item {
                Spacer(modifier = Modifier.height(16.dp))
                SettingsSection(title = "Decision Engine", icon = Icons.Default.Settings)
            }
            
            item {
                SettingsSlider(
                    label = "Triage Timeout",
                    value = uiState.triageTimeoutSecs.toFloat(),
                    onValueChange = { viewModel.updateTriageTimeout(it.toLong()) },
                    valueRange = 10f..120f,
                    steps = 10,
                    valueLabel = "${uiState.triageTimeoutSecs}s"
                )
            }
            
            item {
                SettingsSlider(
                    label = "Undo Window",
                    value = uiState.undoWindowSecs.toFloat(),
                    onValueChange = { viewModel.updateUndoWindow(it.toLong()) },
                    valueRange = 5f..60f,
                    steps = 10,
                    valueLabel = "${uiState.undoWindowSecs}s"
                )
            }
            
            // Dialog TTS Section (reads dialog content aloud)
            item {
                Spacer(modifier = Modifier.height(16.dp))
                SettingsSection(title = "Dialog Reading", icon = Icons.AutoMirrored.Filled.VolumeUp)
            }
            
            item {
                SettingsSwitch(
                    label = "Read Dialogs Aloud",
                    description = "Use text-to-speech to read dialog content",
                    checked = dialogTtsEnabled,
                    onCheckedChange = { dialogViewModel.setTtsEnabled(it) }
                )
            }
            
            item {
                SettingsSwitch(
                    label = "Auto-Read New Dialogs",
                    description = "Automatically read when new dialogs appear",
                    checked = dialogTtsAutoRead,
                    onCheckedChange = { dialogViewModel.setTtsAutoRead(it) },
                    enabled = dialogTtsEnabled
                )
            }
            
            item {
                SettingsSlider(
                    label = "Dialog Speech Speed",
                    value = dialogTtsSpeed,
                    onValueChange = { dialogViewModel.setTtsSpeed(it) },
                    valueRange = 0.5f..2.0f,
                    steps = 6,
                    valueLabel = String.format("%.1fx", dialogTtsSpeed),
                    enabled = dialogTtsEnabled
                )
            }
            
            item {
                // Status indicator and manual speak button
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = if (dialogTtsState.isReady) 
                            MaterialTheme.colorScheme.secondaryContainer 
                        else MaterialTheme.colorScheme.errorContainer
                    )
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            if (dialogTtsState.isReady) Icons.Default.Check else Icons.Default.Warning,
                            contentDescription = null
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                if (dialogTtsState.isReady) "TTS Engine Ready" else "TTS Not Available",
                                fontWeight = androidx.compose.ui.text.font.FontWeight.Medium
                            )
                            if (dialogTtsState.isSpeaking) {
                                Text(
                                    "Speaking...",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                        if (dialogTtsEnabled && dialogTtsState.isReady) {
                            OutlinedButton(
                                onClick = { 
                                    if (dialogTtsState.isSpeaking) {
                                        dialogViewModel.stopSpeaking()
                                    } else {
                                        dialogViewModel.speakCurrentDialog()
                                    }
                                }
                            ) {
                                Text(if (dialogTtsState.isSpeaking) "Stop" else "Speak")
                            }
                        }
                    }
                }
            }
            
            // Activity Feed TTS Section

            item {
                Spacer(modifier = Modifier.height(16.dp))
                SettingsSection(title = "Activity Feed TTS", icon = Icons.AutoMirrored.Filled.VolumeUp)
            }
            
            item {
                SettingsSwitch(
                    label = "Enable TTS",
                    description = "Enable text-to-speech for activity events",
                    checked = uiState.ttsEnabled,
                    onCheckedChange = { viewModel.updateTtsEnabled(it) }
                )
            }
            
            item {
                SettingsSwitch(
                    label = "Activity Feed TTS",
                    description = "Speak activity feed events aloud",
                    checked = uiState.ttsActivityEnabled,
                    onCheckedChange = { viewModel.updateTtsActivityEnabled(it) },
                    enabled = uiState.ttsEnabled
                )
            }
            
            item {
                SettingsSwitch(
                    label = "Tool Call Events",
                    description = "Announce when tools are called",
                    checked = uiState.ttsToolCallEvents,
                    onCheckedChange = { viewModel.updateTtsToolCallEvents(it) },
                    enabled = uiState.ttsEnabled && uiState.ttsActivityEnabled
                )
            }
            
            item {
                SettingsSwitch(
                    label = "Command Events",
                    description = "Announce shell commands",
                    checked = uiState.ttsCommandEvents,
                    onCheckedChange = { viewModel.updateTtsCommandEvents(it) },
                    enabled = uiState.ttsEnabled && uiState.ttsActivityEnabled
                )
            }
            
            item {
                SettingsSwitch(
                    label = "Dialog Events",
                    description = "Announce dialog interactions",
                    checked = uiState.ttsDialogEvents,
                    onCheckedChange = { viewModel.updateTtsDialogEvents(it) },
                    enabled = uiState.ttsEnabled && uiState.ttsActivityEnabled
                )
            }
            
            item {
                SettingsSwitch(
                    label = "Progress Events",
                    description = "Announce progress updates",
                    checked = uiState.ttsProgressEvents,
                    onCheckedChange = { viewModel.updateTtsProgressEvents(it) },
                    enabled = uiState.ttsEnabled && uiState.ttsActivityEnabled
                )
            }
            
            item {
                SettingsSlider(
                    label = "Speech Speed",
                    value = uiState.ttsSpeed,
                    onValueChange = { viewModel.updateTtsSpeed(it) },
                    valueRange = 0.5f..2.0f,
                    steps = 6,
                    valueLabel = String.format("%.1fx", uiState.ttsSpeed),
                    enabled = uiState.ttsEnabled
                )
            }
            
            item {
                SettingsSwitch(
                    label = "Use Server TTS",
                    description = "Use server-side TTS (Obsidian) instead of device",
                    checked = uiState.ttsUseServer,
                    onCheckedChange = { viewModel.updateTtsUseServer(it) },
                    enabled = uiState.ttsEnabled
                )
            }
            
            // Samsung Audio Setup (for Galaxy devices)
            item {
                val context = LocalContext.current
                val isSamsung = AudioFocusHelper.isSamsungDevice()
                if (isSamsung) {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showSamsungAudioSetup = true },
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(Icons.Default.Settings, contentDescription = null)
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Samsung Audio Setup", fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                                Text("Configure Sound Assistant and audio routing", style = MaterialTheme.typography.bodySmall)
                            }
                            Icon(Icons.Default.Info, contentDescription = null)
                        }
                    }
                }
            }
            // App Updates Section (OTA)
            item {
                Spacer(modifier = Modifier.height(16.dp))
                OtaUpdateSection(
                    currentVersion = otaViewModel.currentVersion,
                    updateState = otaUpdateState,
                    availableUpdate = availableOtaUpdate,
                    onCheckForUpdate = { otaViewModel.checkForUpdate() },
                    onDownloadAndInstall = { otaViewModel.downloadAndInstall() },
                    onResetState = { otaViewModel.resetState() }
                )
            }
            
            // Agent Camera Section
            item {
                Spacer(modifier = Modifier.height(16.dp))
                SettingsSection(title = "Agent Camera", icon = Icons.Default.CameraAlt)
            }
            
            item {
                SettingsNavigationItem(
                    label = "Agent Camera",
                    description = "Capture images and send to agents",
                    onClick = onNavigateToAgentCamera
                )
            }
            
            // Local Model Fleet Section
            item {
                Spacer(modifier = Modifier.height(16.dp))
                SettingsSection(title = "Local Models", icon = Icons.Default.SmartToy)
            }

            item {
                SettingsNavigationItem(
                    label = "Local Agent",
                    description = "Pick which host and model answers, then ask it",
                    onClick = onNavigateToLocalAgent
                )
            }

            // Local Model Fleet Section
            item {
                Spacer(modifier = Modifier.height(16.dp))
                SettingsSection(title = "Local Models", icon = Icons.Default.SmartToy)
            }

            item {
                SettingsTextField(
                    label = "Local Agent Gateway",
                    value = uiState.localAgentGatewayUrl,
                    onValueChange = { viewModel.updateLocalAgentGatewayUrl(it) },
                    placeholder = "http://100.125.140.107:8090"
                )
            }

            item {
                SettingsInfo(
                    label = "Note",
                    value = "Must be reachable from this phone. Defaults to framework, which can " +
                        "route to every model host."
                )
            }

            item {
                SettingsNavigationItem(
                    label = "Local Agent",
                    description = "Pick which host and model answers, then ask it",
                    onClick = onNavigateToLocalAgent
                )
            }

            // Project Ouroboros Section
            item {
                Spacer(modifier = Modifier.height(16.dp))
                SettingsSection(title = "Project Ouroboros", icon = Icons.Default.SmartToy)
            }
            
            item {
                SettingsNavigationItem(
                    label = "Gemini Capture",
                    description = "Capture Gemini interactions for local AI training",
                    onClick = onNavigateToGeminiCapture
                )
            }
            
            // App Mode Section
            item {
                Spacer(modifier = Modifier.height(16.dp))
                SettingsSection(title = "App Mode", icon = Icons.Default.Psychology)
            }
            
            item {
                ListItem(
                    headlineContent = { Text("Switch to Cognix") },
                    supportingContent = { Text("ADHD support, nudges, patterns, ambient awareness") },
                    leadingContent = {
                        Icon(Icons.Default.SwapHoriz, contentDescription = null)
                    },
                    trailingContent = {
                        Icon(Icons.Default.KeyboardArrowRight, contentDescription = null)
                    },
                    modifier = Modifier.clickable(onClick = onSwitchToCognix)
                )
            }
            
            item {
                Spacer(modifier = Modifier.height(16.dp))
                SettingsSection(title = "About", icon = Icons.Default.Info)
            }
            
            item {
                SettingsInfo(
                    label = "Version",
                    value = otaViewModel.currentVersion
                )
            }
            
            item {
                SettingsInfo(
                    label = "Build",
                    value = "Debug"
                )
            }
            
            // Actions
            item {
                Spacer(modifier = Modifier.height(24.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { viewModel.resetToDefaults() },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Reset")
                    }
                    Button(
                        onClick = { viewModel.saveSettings() },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Save, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Save")
                    }
                }
            }
            
            item {
                Spacer(modifier = Modifier.height(32.dp))
            }
        }
    }
}

@Composable
private fun SettingsSection(
    title: String,
    icon: ImageVector
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary
        )
    }
    HorizontalDivider()
}

@Composable
private fun SettingsTextField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String = "",
    isPassword: Boolean = false
) {
    var passwordVisible by remember { mutableStateOf(false) }
    
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        placeholder = { Text(placeholder) },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        visualTransformation = if (isPassword && !passwordVisible) {
            PasswordVisualTransformation()
        } else {
            VisualTransformation.None
        },
        trailingIcon = if (isPassword) {
            {
                IconButton(onClick = { passwordVisible = !passwordVisible }) {
                    Icon(
                        imageVector = if (passwordVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        contentDescription = if (passwordVisible) "Hide" else "Show"
                    )
                }
            }
        } else null,
        keyboardOptions = KeyboardOptions(
            imeAction = ImeAction.Done
        )
    )
}

@Composable
private fun SettingsSwitch(
    label: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onCheckedChange(!checked) },
        color = MaterialTheme.colorScheme.surface
    ) {
        Row(
            modifier = Modifier
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (enabled) MaterialTheme.colorScheme.onSurface 
                           else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                        alpha = if (enabled) 1f else 0.5f
                    )
                )
            }
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                enabled = enabled
            )
        }
    }
}

@Composable
private fun SettingsSlider(
    label: String,
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
    valueLabel: String,
    enabled: Boolean = true
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge
            )
            Text(
                text = valueLabel,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            steps = steps,
            modifier = Modifier.fillMaxWidth(),
            enabled = enabled
        )
    }
}

@Composable
private fun SettingsInfo(
    label: String,
    value: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun SettingsNavigationItem(
    label: String,
    description: String,
    onClick: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyLarge
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Icon(
                Icons.Default.KeyboardArrowRight,
                contentDescription = "Navigate",
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
