package com.example.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ListAlt
import androidx.compose.material.icons.automirrored.filled.ScreenShare
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.StopScreenShare
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Hearing
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Mouse
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.assistant.AssistantPersona
import com.example.data.api.GeminiTtsParser
import com.example.service.RealScreenCaptureService
import com.example.ui.components.ActionConfirmationDialog
import com.example.ui.components.AuroraWaveGlow
import com.example.ui.components.DualAssistantStage
import com.example.ui.components.InitializationDiagnosticsDialog
import com.example.ui.components.InstalledAppsDialog
import com.example.ui.components.MyraaBrandIcon
import com.example.ui.components.TtsDiagnosticPanel
import com.example.ui.components.VisionHudCard
import com.example.voice.CompanionState
import com.example.voice.MyraaSessionCoordinator
import kotlinx.coroutines.launch
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MainAssistantScreen(
    onNavigateToLogs: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onNavigateToMemory: () -> Unit = {},
    onNavigateToAgentFleet: () -> Unit = {},
    onNavigateToWebBuilder: (String?) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()

    val coordinator = remember(context) { MyraaSessionCoordinator.getInstance(context) }
    val prefs = coordinator.prefs

    val projectionManager = remember {
        context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    val isRealScreenSharing by RealScreenCaptureService.isSharingActive.collectAsState()
    val screenShareError by RealScreenCaptureService.lastError.collectAsState()

    val screenShareLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            RealScreenCaptureService.start(context, result.resultCode, result.data!!)
        }
    }

    var textInput by remember { mutableStateOf("") }
    var isAvatarMode by remember { mutableStateOf(prefs.isAvatarModeEnabled()) }
    var showBossVoiceDialog by remember { mutableStateOf(false) }
    var showTtsControlsPanel by remember { mutableStateOf(false) }
    var selectedTtsModel by remember { mutableStateOf(prefs.getSelectedTtsModel()) }
    var speechSpeed by remember { mutableFloatStateOf(prefs.getSpeechSpeed()) }

    val activeAssistant by coordinator.activeAssistant.collectAsState()
    val assistantSwitchBanner by coordinator.assistantSwitchBanner.collectAsState()
    val conversationHistory by coordinator.conversationHistory.collectAsState()
    val sharedTaskContext by coordinator.sharedTaskContext.collectAsState()
    val isTtsMuted by coordinator.isTtsMuted.collectAsState()
    val isWakeWordEnabled by coordinator.isWakeWordEnabled.collectAsState()
    val isListeningForWakeWord by coordinator.isListeningForWakeWord.collectAsState()
    val wakeWordStatus by coordinator.wakeWordStatus.collectAsState()
    val isVisionEnabled by coordinator.isVisionEnabled.collectAsState()
    val isVisionAutoReactionEnabled by coordinator.isVisionAutoReactionEnabled.collectAsState()
    val visionState by coordinator.visionState.collectAsState()
    val ttsDiagnostics by coordinator.ttsDiagnostics.collectAsState()
    val speechAmplitude by coordinator.speechAmplitude.collectAsState()

    val isSessionActive by coordinator.isSessionActive.collectAsState()
    val isListeningPaused by coordinator.isListeningPaused.collectAsState()
    val companionState by coordinator.companionState.collectAsState()
    val rmsLevel by coordinator.rmsLevel.collectAsState()
    val liveVoiceStatus by coordinator.liveVoiceStatus.collectAsState()
    val voiceError by coordinator.voiceError.collectAsState()
    val voiceOutputError by coordinator.voiceOutputError.collectAsState()
    val currentSpeechTranscript by coordinator.currentSpeechTranscript.collectAsState()
    val currentAiReply by coordinator.currentAiReply.collectAsState()
    val lastExecutedAction by coordinator.lastExecutedAction.collectAsState()
    val lastActionSuccess by coordinator.lastActionSuccess.collectAsState()
    val showAppsDialog by coordinator.showAppsDialog.collectAsState()
    val launchableApps by coordinator.launchableApps.collectAsState()
    val pendingConfirmation by coordinator.pendingConfirmation.collectAsState()
    val preflightReportDialog by coordinator.preflightReportDialog.collectAsState()

    val speakerVerification by coordinator.speakerVerificationState.collectAsState()
    val isBossVoiceEnrolled by coordinator.isBossVoiceEnrolled.collectAsState()
    val isBossVoiceGuardEnabled by coordinator.isBossVoiceGuardEnabled.collectAsState()
    val isEnrollingBossVoice by coordinator.isEnrollingBossVoice.collectAsState()
    val bossEnrollmentStatus by coordinator.bossEnrollmentStatus.collectAsState()

    var pendingActionAfterMicGrant by remember { mutableStateOf("session") }
    val micLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            coordinator.fleetManager.clearAgentError("voice_recognition")
            when (pendingActionAfterMicGrant) {
                "ptt" -> coordinator.startPushToTalk()
                "wake" -> coordinator.setWakeWordEnabled(true)
                else -> coordinator.startSession()
            }
        } else {
            coordinator.fleetManager.refreshFleetStatus()
            coordinator.setErrorMessage(
                "Microphone permission zaroori hai. Settings -> Permission Center me enable karein."
            )
        }
    }

    val enrollMicLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            coordinator.enrollBossVoiceSample()
        }
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            coordinator.setVisionEnabled(true)
        } else {
            coordinator.setErrorMessage(
                "Camera permission zaroori hai taaki MYRAA aapka face aur body motion dekh sake."
            )
        }
    }

    LaunchedEffect(coordinator) {
        coordinator.initializeOnScreenAppear()
        launch {
            coordinator.navigateToLogsEvent.collect { onNavigateToLogs() }
        }
        launch {
            coordinator.navigateToWebBuilderEvent.collect { webPrompt ->
                onNavigateToWebBuilder(webPrompt)
            }
        }
    }

    LaunchedEffect(screenShareError) {
        if (!screenShareError.isNullOrBlank()) {
            coordinator.setErrorMessage(screenShareError!!)
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                selectedTtsModel = prefs.getSelectedTtsModel()
                speechSpeed = prefs.getSpeechSpeed()
                coordinator.refreshFleetOnResume()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    pendingConfirmation?.let { pending ->
        ActionConfirmationDialog(
            pending = pending,
            onConfirm = { coordinator.confirmPendingAction() },
            onCancel = { coordinator.cancelPendingAction() }
        )
    }

    preflightReportDialog?.let { report ->
        InitializationDiagnosticsDialog(
            report = report,
            onContinueAnyway = if (report.canStartVoiceSession) {
                { coordinator.continueAnywayAfterPreflight() }
            } else null,
            onDismiss = { coordinator.dismissPreflightDialog() }
        )
    }

    if (showAppsDialog) {
        InstalledAppsDialog(
            apps = launchableApps,
            onLaunchApp = { app -> coordinator.launchInstalledApp(app) },
            onToggleSelectApp = { app -> coordinator.toggleSelectedApp(app.packageName) },
            onDismiss = { coordinator.dismissAppsDialog() }
        )
    }

    if (showBossVoiceDialog) {
        BossVoiceGuardDialog(
            isEnrolled = isBossVoiceEnrolled,
            isGuardEnabled = isBossVoiceGuardEnabled,
            isCapturing = isEnrollingBossVoice,
            statusMessage = bossEnrollmentStatus,
            onCaptureSample = {
                val hasMic = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                if (hasMic) {
                    coordinator.enrollBossVoiceSample()
                } else {
                    enrollMicLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            },
            onToggleGuard = { coordinator.setBossVoiceGuardEnabled(it) },
            onClearVoiceprint = { coordinator.clearBossVoiceprint() },
            onDismiss = { showBossVoiceDialog = false }
        )
    }

    val colors = MaterialTheme.colorScheme
    val isJarvis = activeAssistant == AssistantPersona.JARVIS

    Scaffold(
        containerColor = colors.background,
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (isJarvis) {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFF0A2A42)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Bolt,
                                    contentDescription = "JARVIS AI Icon",
                                    tint = Color(0xFF00E5FF),
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        } else {
                            MyraaBrandIcon(
                                size = 32.dp,
                                contentDescription = "MYRAA AI Official Icon",
                                testTag = "myraa_topbar_icon"
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        isSessionActive && !isListeningPaused -> if (isJarvis) Color(0xFF00E5FF) else colors.primary
                                        isListeningForWakeWord -> Color(0xFF10B981)
                                        isSessionActive && isListeningPaused -> colors.tertiary
                                        else -> colors.secondary
                                    }
                                )
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Column {
                            Text(
                                text = if (isJarvis) "JARVIS AI" else "MYRAA AI",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.ExtraBold,
                                color = colors.onSurface,
                                modifier = Modifier.testTag("active_assistant_title")
                            )
                            Text(
                                text = when {
                                    isTtsMuted -> "Shared Brain • Voice Muted"
                                    isSessionActive && isListeningPaused -> "Voice Paused"
                                    isSessionActive -> "Direct Voice Active"
                                    isListeningForWakeWord -> "Wake Active: \"Hey Myraa\""
                                    else -> "Dual Brain • Streaming TTS"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                },
                actions = {
                    IconButton(
                        onClick = { coordinator.toggleTtsMute() },
                        modifier = Modifier.testTag("mute_unmute_tts_button")
                    ) {
                        Icon(
                            imageVector = if (isTtsMuted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                            contentDescription = if (isTtsMuted) "Unmute AI Voice" else "Mute AI Voice",
                            tint = if (isTtsMuted) colors.error else colors.primary
                        )
                    }
                    IconButton(
                        onClick = { onNavigateToWebBuilder(null) },
                        modifier = Modifier.testTag("nav_to_web_builder_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Language,
                            contentDescription = "Web Studio",
                            tint = colors.primary
                        )
                    }
                    IconButton(
                        onClick = onNavigateToMemory,
                        modifier = Modifier.testTag("nav_to_memory_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Psychology,
                            contentDescription = "Memory Core",
                            tint = colors.secondary
                        )
                    }
                    IconButton(
                        onClick = {
                            if (isRealScreenSharing) {
                                RealScreenCaptureService.stop(context)
                                coordinator.setErrorMessage("Screen share band kar diya gaya hai.")
                            } else {
                                try {
                                    screenShareLauncher.launch(projectionManager.createScreenCaptureIntent())
                                } catch (e: Exception) {
                                    coordinator.setErrorMessage(
                                        "Screen share launch nahi ho paaya: ${e.localizedMessage ?: "Unsupported"}"
                                    )
                                }
                            }
                        },
                        modifier = Modifier.testTag("screen_share_toggle_button")
                    ) {
                        Icon(
                            imageVector = if (isRealScreenSharing) {
                                Icons.AutoMirrored.Filled.StopScreenShare
                            } else {
                                Icons.AutoMirrored.Filled.ScreenShare
                            },
                            contentDescription = "Screen Share",
                            tint = if (isRealScreenSharing) colors.tertiary else colors.onSurfaceVariant
                        )
                    }
                    IconButton(
                        onClick = onNavigateToLogs,
                        modifier = Modifier.testTag("nav_to_logs_button")
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.ListAlt,
                            contentDescription = "Activity History",
                            tint = colors.onSurfaceVariant
                        )
                    }
                    IconButton(
                        onClick = onNavigateToSettings,
                        modifier = Modifier.testTag("nav_to_settings_button")
                    ) {
                        Icon(
                            Icons.Default.Settings,
                            contentDescription = "Settings",
                            tint = colors.onSurfaceVariant
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = colors.background)
            )
        },
        bottomBar = {
            AuroraWaveGlow(
                isActive = isSessionActive && !isListeningPaused,
                rmsLevel = rmsLevel,
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
            )
        },
        modifier = modifier.fillMaxSize()
    ) { paddingValues ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .imePadding()
        ) {
            val isExpandedWide = maxWidth >= 720.dp

            @Composable
            fun AssistantAvatarAndVoiceControls(modifier: Modifier = Modifier) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = modifier
                ) {
                    // Banners section: API Key / Boss Voice / Screen Share / TTS Errors
                    if (!prefs.hasStoredGeminiKey()) {
                        Surface(
                            color = colors.secondaryContainer,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 8.dp)
                                .clickable { onNavigateToSettings() }
                                .testTag("missing_gemini_key_banner")
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                            ) {
                                Icon(Icons.Default.Key, contentDescription = null, tint = colors.onSecondaryContainer, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "Gemini API Key missing • Tap to configure",
                                    color = colors.onSecondaryContainer,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }

                    val activeVerification = speakerVerification
                    if (activeVerification != null && activeVerification.isEnrolled && !activeVerification.isBossMatch) {
                        Surface(
                            color = colors.errorContainer,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 8.dp)
                                .testTag("unknown_voice_warning_banner")
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                            ) {
                                Icon(Icons.Default.Warning, contentDescription = "Different voice alert", tint = colors.onErrorContainer, modifier = Modifier.size(20.dp))
                                Spacer(modifier = Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Warning: Different Voice Detected (${activeVerification.similarityPercent}%)",
                                        color = colors.onErrorContainer,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.ExtraBold
                                    )
                                    Text(
                                        text = "Yeh Boss/Jaan ki awaaz nahi hai (${activeVerification.measuredPitchHz.toInt()} Hz vs ${activeVerification.enrolledPitchHz.toInt()} Hz).",
                                        color = colors.onErrorContainer,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                        }
                    }

                    if (isRealScreenSharing) {
                        Surface(
                            color = colors.tertiaryContainer,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 8.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                Icon(Icons.Default.Mouse, contentDescription = null, tint = colors.onTertiaryContainer, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "SCREEN SHARE ACTIVE • LIVE CURSOR READY",
                                    color = colors.onTertiaryContainer,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }

                    // Dual Assistant Switcher + Mode Chips Row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // MYRAA <-> JARVIS Persona Switcher Pill
                        Surface(
                            color = colors.surfaceContainerHigh,
                            shape = RoundedCornerShape(50),
                            modifier = Modifier.padding(end = 6.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(4.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(if (!isJarvis) colors.primaryContainer else Color.Transparent)
                                        .clickable {
                                            if (isJarvis) coordinator.switchAssistant(AssistantPersona.MYRAA)
                                        }
                                        .padding(horizontal = 12.dp, vertical = 8.dp)
                                        .testTag("switch_assistant_myraa_button"),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    MyraaBrandIcon(
                                        size = 20.dp,
                                        showThemeFrame = false,
                                        contentDescription = "Switch to MYRAA"
                                    )
                                    Spacer(modifier = Modifier.width(5.dp))
                                    Text(
                                        text = "MYRAA",
                                        color = if (!isJarvis) colors.onPrimaryContainer else colors.onSurfaceVariant,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.ExtraBold
                                    )
                                }

                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(if (isJarvis) Color(0xFF0A2A42) else Color.Transparent)
                                        .clickable {
                                            if (!isJarvis) coordinator.switchAssistant(AssistantPersona.JARVIS)
                                        }
                                        .padding(horizontal = 12.dp, vertical = 8.dp)
                                        .testTag("switch_assistant_jarvis_button"),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Bolt,
                                        contentDescription = "Switch to JARVIS",
                                        tint = if (isJarvis) Color(0xFF00E5FF) else colors.onSurfaceVariant,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Spacer(modifier = Modifier.width(5.dp))
                                    Text(
                                        text = "JARVIS",
                                        color = if (isJarvis) Color(0xFF00E5FF) else colors.onSurfaceVariant,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.ExtraBold
                                    )
                                }
                            }
                        }

                        // Orb <-> Video Avatar toggle (for MYRAA)
                        if (!isJarvis) {
                            Surface(
                                color = colors.surfaceContainerHigh,
                                shape = RoundedCornerShape(50),
                                modifier = Modifier
                                    .padding(end = 6.dp)
                                    .clip(RoundedCornerShape(50))
                                    .clickable {
                                        isAvatarMode = !isAvatarMode
                                        prefs.setAvatarModeEnabled(isAvatarMode)
                                    }
                                    .testTag(if (isAvatarMode) "switch_to_orb_button" else "switch_to_avatar_button")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = if (isAvatarMode) Icons.Default.AutoAwesome else Icons.Default.Face,
                                        contentDescription = "Toggle Orb or Video Avatar",
                                        tint = colors.primary,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = if (isAvatarMode) "Orb" else "Avatar",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }

                        // Boss/Jaan Voice ID Chip
                        val bossChipColor = when {
                            activeVerification != null && activeVerification.isEnrolled && !activeVerification.isBossMatch -> colors.errorContainer
                            isBossVoiceEnrolled && isBossVoiceGuardEnabled -> colors.primaryContainer
                            else -> colors.surfaceContainerHigh
                        }
                        val bossChipContent = when {
                            activeVerification != null && activeVerification.isEnrolled && !activeVerification.isBossMatch -> colors.onErrorContainer
                            isBossVoiceEnrolled && isBossVoiceGuardEnabled -> colors.onPrimaryContainer
                            else -> colors.onSurfaceVariant
                        }
                        Surface(
                            color = bossChipColor,
                            shape = RoundedCornerShape(50),
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .clickable { showBossVoiceDialog = true }
                                .testTag("boss_voice_guard_chip")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = if (isBossVoiceEnrolled) Icons.Default.VerifiedUser else Icons.Default.Security,
                                    contentDescription = "Boss Voice ID",
                                    tint = bossChipContent,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = if (isBossVoiceEnrolled && isBossVoiceGuardEnabled) "Boss ID" else "Voice ID",
                                    color = bossChipContent,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    // Real-Time Front/Rear Camera Face + Half/Full-Body Vision HUD
                    AnimatedVisibility(visible = isVisionEnabled) {
                        VisionHudCard(
                            visionState = visionState,
                            visionEngine = coordinator.visionEngine,
                            onFlipCamera = { coordinator.toggleVisionCameraFacing() },
                            onCloseVision = { coordinator.setVisionEnabled(false) },
                            modifier = Modifier.padding(bottom = 10.dp)
                        )
                    }

                    // Large Animated Dual Assistant Stage (MYRAA <-> JARVIS)
                    DualAssistantStage(
                        activeAssistant = activeAssistant,
                        companionState = companionState,
                        isAvatarMode = isAvatarMode,
                        isScreenShareActive = isRealScreenSharing,
                        rmsLevel = rmsLevel,
                        speechAmplitude = speechAmplitude,
                        switchBanner = assistantSwitchBanner,
                        isListeningForWakeWord = isListeningForWakeWord,
                        onAvatarTapFinishSpeech = {
                            if (companionState == CompanionState.TALKING) {
                                coordinator.startPushToTalk("Barge-in listening...")
                            } else {
                                coordinator.finishUtteranceNow()
                            }
                        }
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    // Voice Capture & Wake Word Controls
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        val pulseTransition = rememberInfiniteTransition(label = "pulse_button")
                        val pulseScale by pulseTransition.animateFloat(
                            initialValue = 1f,
                            targetValue = if (isSessionActive && !isListeningPaused) 1.07f else 1f,
                            animationSpec = infiniteRepeatable(
                                animation = tween(1100, easing = FastOutSlowInEasing),
                                repeatMode = RepeatMode.Reverse
                            ),
                            label = "pulse_scale"
                        )

                        Box(
                            modifier = Modifier
                                .scale(pulseScale)
                                .size(68.dp)
                                .clip(CircleShape)
                                .background(
                                    Brush.linearGradient(
                                        colors = if (isSessionActive) {
                                            listOf(colors.error, colors.tertiary)
                                        } else if (isJarvis) {
                                            listOf(Color(0xFF00B0FF), Color(0xFF00E5FF))
                                        } else {
                                            listOf(colors.primary, colors.secondary)
                                        }
                                    )
                                )
                                .clickable {
                                    if (isSessionActive) {
                                        coordinator.stopSession()
                                    } else {
                                        val hasMic = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                                            PackageManager.PERMISSION_GRANTED
                                        if (hasMic) {
                                            coordinator.startSession()
                                        } else {
                                            pendingActionAfterMicGrant = "session"
                                            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                        }
                                    }
                                }
                                .testTag("main_start_stop_button"),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (isSessionActive) Icons.Default.PowerSettingsNew else Icons.Default.Mic,
                                contentDescription = if (isSessionActive) "Stop Voice AI" else "Start Continuous Voice",
                                tint = if (isSessionActive) colors.onError else colors.onPrimary,
                                modifier = Modifier.size(30.dp)
                            )
                        }

                        if (!isSessionActive) {
                            FilledTonalButton(
                                onClick = {
                                    val hasMic = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                                        PackageManager.PERMISSION_GRANTED
                                    if (hasMic) {
                                        coordinator.startPushToTalk()
                                    } else {
                                        pendingActionAfterMicGrant = "ptt"
                                        micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                    }
                                },
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("push_to_talk_button")
                            ) {
                                Icon(Icons.Default.RecordVoiceOver, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Push to Talk", fontWeight = FontWeight.Bold)
                            }
                        } else if (companionState == CompanionState.LISTENING) {
                            FilledTonalButton(
                                onClick = { coordinator.finishUtteranceNow() },
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("send_voice_now_button")
                            ) {
                                Icon(Icons.Default.GraphicEq, contentDescription = "Send Voice Now", modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("SEND", fontWeight = FontWeight.Bold)
                            }
                        }

                        if (isSessionActive) {
                            OutlinedButton(
                                onClick = {
                                    if (isListeningPaused) coordinator.resumeListening() else coordinator.pauseListening()
                                },
                                border = BorderStroke(1.dp, colors.outline),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("pause_resume_listening_button")
                            ) {
                                Icon(
                                    imageVector = if (isListeningPaused) Icons.Default.PlayArrow else Icons.Default.Pause,
                                    contentDescription = if (isListeningPaused) "Resume Listening" else "Pause Listening",
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(if (isListeningPaused) "RESUME" else "PAUSE", fontWeight = FontWeight.Bold)
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    // Wake-Word "Hey Myraa" + Live Vision (Face & Body Motion) Toggle Chips
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        FilterChip(
                            selected = isWakeWordEnabled,
                            onClick = {
                                if (!isWakeWordEnabled) {
                                    val hasMic = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                                        PackageManager.PERMISSION_GRANTED
                                    if (hasMic) {
                                        coordinator.setWakeWordEnabled(true)
                                    } else {
                                        pendingActionAfterMicGrant = "wake"
                                        micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                    }
                                } else {
                                    coordinator.setWakeWordEnabled(false)
                                }
                            },
                            leadingIcon = {
                                Icon(Icons.Default.Hearing, contentDescription = null, modifier = Modifier.size(16.dp))
                            },
                            label = {
                                Text(
                                    text = if (isWakeWordEnabled) "Wake ON: $wakeWordStatus" else "Wake: OFF",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            modifier = Modifier.testTag("wake_word_toggle_chip")
                        )

                        FilterChip(
                            selected = isVisionEnabled,
                            onClick = {
                                if (!isVisionEnabled) {
                                    val hasCam = context.checkSelfPermission(Manifest.permission.CAMERA) ==
                                        PackageManager.PERMISSION_GRANTED
                                    if (hasCam) {
                                        coordinator.setVisionEnabled(true)
                                    } else {
                                        cameraLauncher.launch(Manifest.permission.CAMERA)
                                    }
                                } else {
                                    coordinator.setVisionEnabled(false)
                                }
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = if (isVisionEnabled) Icons.Default.Videocam else Icons.Default.VideocamOff,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            label = {
                                Text(
                                    text = if (isVisionEnabled) "Vision: ON" else "Vision: OFF",
                                    maxLines = 1,
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            modifier = Modifier.testTag("vision_toggle_chip")
                        )

                        if (isVisionEnabled) {
                            FilterChip(
                                selected = isVisionAutoReactionEnabled,
                                onClick = {
                                    coordinator.setVisionAutoReactionEnabled(!isVisionAutoReactionEnabled)
                                },
                                leadingIcon = {
                                    Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(15.dp))
                                },
                                label = {
                                    Text(
                                        text = if (isVisionAutoReactionEnabled) "Auto-React: ON" else "Auto-React: OFF",
                                        maxLines = 1,
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                },
                                modifier = Modifier.testTag("vision_auto_react_chip")
                            )
                        }
                    }
                }
            }

            @Composable
            fun SharedBrainConversationAndDiagnostics(modifier: Modifier = Modifier) {
                val chatListState = rememberLazyListState()
                LaunchedEffect(conversationHistory.size) {
                    if (conversationHistory.isNotEmpty()) {
                        chatListState.animateScrollToItem(conversationHistory.size - 1)
                    }
                }

                Column(
                    modifier = modifier,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    // Honest TTS / Voice Error Banner with Retry CTA (Zero Fake Audio)
                    val bannerError = voiceError?.takeIf { it.isNotBlank() } ?: voiceOutputError?.takeIf { it.isNotBlank() }
                    if (!bannerError.isNullOrBlank()) {
                        Surface(
                            color = colors.errorContainer,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("voice_error_retry_card")
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.Warning, contentDescription = "Voice error", tint = colors.onErrorContainer, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = bannerError,
                                        color = colors.onErrorContainer,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                Spacer(modifier = Modifier.height(8.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = { coordinator.retryLastSpeech() },
                                        colors = ButtonDefaults.buttonColors(containerColor = colors.error),
                                        modifier = Modifier
                                            .height(48.dp)
                                            .testTag("retry_tts_button")
                                    ) {
                                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Retry Voice")
                                    }
                                    OutlinedButton(
                                        onClick = { showTtsControlsPanel = true },
                                        modifier = Modifier.height(48.dp)
                                    ) {
                                        Text("Diagnostics")
                                    }
                                }
                            }
                        }
                    }

                    // Shared Active Task Card (preserved seamlessly between MYRAA <-> JARVIS)
                    if (sharedTaskContext.activeTaskTitle.isNotBlank()) {
                        Surface(
                            color = colors.tertiaryContainer,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("shared_task_card")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "SHARED ACTIVE TASK • ${sharedTaskContext.activeTaskTitle}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = colors.onTertiaryContainer
                                    )
                                    Text(
                                        text = sharedTaskContext.progressSummary.ifBlank { sharedTaskContext.activeTaskPrompt },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onTertiaryContainer,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (sharedTaskContext.activeTaskType == "BUILD_WEBSITE") {
                                    TextButton(onClick = { onNavigateToWebBuilder(sharedTaskContext.activeTaskPrompt) }) {
                                        Text("Open", fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }
                    }

                    // Unified Shared Conversation Panel (MYRAA & JARVIS share one live thread)
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerLow),
                        shape = MaterialTheme.shapes.large,
                        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "${activeAssistant.displayName} • Shared Brain Thread",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (isJarvis) Color(0xFF0284C7) else colors.primary,
                                    fontWeight = FontWeight.Bold
                                )
                                IconButton(
                                    onClick = { coordinator.replayCurrentReply() },
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("replay_voice_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                                        contentDescription = "Replay Latest AI Voice",
                                        tint = colors.primary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }

                            if (conversationHistory.isEmpty()) {
                                val displayPrompt = when {
                                    liveVoiceStatus.isNotBlank() && companionState == CompanionState.LISTENING -> liveVoiceStatus
                                    currentSpeechTranscript.isNotBlank() -> currentSpeechTranscript
                                    else -> null
                                }
                                if (displayPrompt != null) {
                                    Text(
                                        text = "You: $displayPrompt",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.primary,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(bottom = 4.dp)
                                    )
                                }
                                Text(
                                    text = currentAiReply,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.onSurface,
                                    fontWeight = FontWeight.Medium
                                )
                            } else {
                                LazyColumn(
                                    state = chatListState,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 96.dp, max = if (isExpandedWide) 280.dp else 190.dp)
                                        .testTag("shared_conversation_list"),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    items(conversationHistory, key = { it.id }) { turn ->
                                        val isJarvisTurn = !turn.isUser && turn.assistant == AssistantPersona.JARVIS
                                        Surface(
                                            color = when {
                                                turn.isUser -> colors.primaryContainer.copy(alpha = 0.65f)
                                                isJarvisTurn -> Color(0xFF0A2438).copy(alpha = 0.9f)
                                                else -> colors.surfaceContainerHigh
                                            },
                                            shape = RoundedCornerShape(14.dp),
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                                                Text(
                                                    text = turn.speakerLabel,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontWeight = FontWeight.ExtraBold,
                                                    color = when {
                                                        turn.isUser -> colors.onPrimaryContainer
                                                        isJarvisTurn -> Color(0xFF00E5FF)
                                                        else -> colors.tertiary
                                                    }
                                                )
                                                Spacer(modifier = Modifier.height(2.dp))
                                                Text(
                                                    text = turn.text,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = if (isJarvisTurn) Color.White else colors.onSurface
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            if (!lastExecutedAction.isNullOrBlank() && lastExecutedAction != "CHAT") {
                                Spacer(modifier = Modifier.height(8.dp))
                                Surface(
                                    color = if (lastActionSuccess) colors.primaryContainer else colors.errorContainer,
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text(
                                        text = if (lastActionSuccess) "Executed: $lastExecutedAction" else "Action Failed: $lastExecutedAction",
                                        color = if (lastActionSuccess) colors.onPrimaryContainer else colors.onErrorContainer,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }

                    // Expandable TTS Settings & Live Diagnostic Panel
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerLow),
                        shape = MaterialTheme.shapes.large
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.small)
                                    .clickable { showTtsControlsPanel = !showTtsControlsPanel }
                                    .padding(horizontal = 4.dp, vertical = 6.dp)
                                    .testTag("toggle_tts_diagnostics_panel"),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.Tune, contentDescription = null, tint = colors.primary, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "TTS Speed, Models & Diagnostics (${selectedTtsModel.removePrefix("gemini-")})",
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                Icon(
                                    imageVector = if (showTtsControlsPanel) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                    contentDescription = "Expand TTS Controls"
                                )
                            }

                            AnimatedVisibility(visible = showTtsControlsPanel) {
                                Column(
                                    modifier = Modifier.padding(top = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    // TTS Model Chips
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        listOf(
                                            GeminiTtsParser.MODEL_FAST_LITE to "3.8 Lite (Fast)",
                                            GeminiTtsParser.MODEL_EXPRESSIVE to "3.8 Flash (HD)"
                                        ).forEach { (modelId, label) ->
                                            FilterChip(
                                                selected = selectedTtsModel == modelId,
                                                onClick = {
                                                    selectedTtsModel = modelId
                                                    prefs.setSelectedTtsModel(modelId)
                                                },
                                                label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .testTag("main_tts_model_$modelId")
                                            )
                                        }
                                    }

                                    // Speaking Speed Slider
                                    Column {
                                        Text(
                                            text = "Speaking Speed: ${String.format(Locale.US, "%.2fx", speechSpeed)}",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        Slider(
                                            value = speechSpeed,
                                            onValueChange = {
                                                speechSpeed = it
                                                prefs.setSpeechSpeed(it)
                                            },
                                            valueRange = 0.75f..1.5f,
                                            modifier = Modifier.testTag("main_speech_speed_slider")
                                        )
                                    }

                                    TtsDiagnosticPanel(
                                        diagnostics = ttsDiagnostics,
                                        onRetryClick = { coordinator.retryLastSpeech() },
                                        onTestClick = {
                                            scope.launch {
                                                coordinator.elevenLabsClient.testGeminiTtsDiagnostic(
                                                    apiKey = prefs.getGeminiApiKey(),
                                                    modelId = selectedTtsModel,
                                                    voiceName = prefs.getVoiceNameForPersona(activeAssistant)
                                                )
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }

                    // Command Keyboard Input
                    OutlinedTextField(
                        value = textInput,
                        onValueChange = { textInput = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("command_keyboard_input"),
                        placeholder = { Text("Ask ${activeAssistant.displayName} or say 'Jarvis pe switch karo'...") },
                        trailingIcon = {
                            IconButton(
                                onClick = {
                                    if (textInput.isNotBlank()) {
                                        val cmd = textInput
                                        textInput = ""
                                        focusManager.clearFocus()
                                        coordinator.processTextCommand(cmd)
                                    }
                                },
                                modifier = Modifier.testTag("send_command_button")
                            ) {
                                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send", tint = colors.primary)
                            }
                        },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(
                            onSend = {
                                if (textInput.isNotBlank()) {
                                    val cmd = textInput
                                    textInput = ""
                                    focusManager.clearFocus()
                                    coordinator.processTextCommand(cmd)
                                }
                            }
                        ),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = colors.primary,
                            unfocusedBorderColor = colors.outlineVariant,
                            focusedContainerColor = colors.surfaceContainerHigh,
                            unfocusedContainerColor = colors.surfaceContainerLow
                        ),
                        singleLine = true,
                        shape = RoundedCornerShape(28.dp)
                    )
                }
            }

            if (isExpandedWide) {
                // Tablet / Foldable / Desktop Side-by-Side Responsive Layout
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(20.dp)
                ) {
                    AssistantAvatarAndVoiceControls(
                        modifier = Modifier
                            .weight(0.46f)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState())
                    )
                    SharedBrainConversationAndDiagnostics(
                        modifier = Modifier
                            .weight(0.54f)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState())
                    )
                }
            } else {
                // Compact Mobile Single-Column Layout
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .widthIn(max = 600.dp)
                            .fillMaxWidth()
                    ) {
                        AssistantAvatarAndVoiceControls(modifier = Modifier.fillMaxWidth())
                        Spacer(modifier = Modifier.height(12.dp))
                        SharedBrainConversationAndDiagnostics(modifier = Modifier.fillMaxWidth())
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun BossVoiceGuardDialog(
    isEnrolled: Boolean,
    isGuardEnabled: Boolean,
    isCapturing: Boolean,
    statusMessage: String?,
    onCaptureSample: () -> Unit,
    onToggleGuard: (Boolean) -> Unit,
    onClearVoiceprint: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Default.RecordVoiceOver,
                contentDescription = null,
                tint = colors.primary
            )
        },
        title = {
            Text("Boss / Jaan Voice Recognition")
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Apni awaaz (Boss / Owner) record karke save karein. Jab bhi koi doosra insaan bolega, MYRAA turant alert cue bajayegi aur voice warning degi.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )

                Surface(
                    color = if (isEnrolled) colors.primaryContainer else colors.surfaceContainerHigh,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = if (isEnrolled) {
                            "Boss Voice ID: Enrolled & ${if (isGuardEnabled) "Active" else "Paused"}"
                        } else {
                            "Boss Voice ID: Not enrolled yet"
                        },
                        color = if (isEnrolled) colors.onPrimaryContainer else colors.onSurfaceVariant,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(12.dp)
                    )
                }

                if (!statusMessage.isNullOrBlank()) {
                    Text(
                        text = statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.primary
                    )
                }

                Button(
                    onClick = onCaptureSample,
                    enabled = !isCapturing,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("enroll_boss_voice_button")
                ) {
                    if (isCapturing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = colors.onPrimary
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Listening 2.6s... Speak Now")
                    } else {
                        Icon(Icons.Default.Mic, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (isEnrolled) "Add Another Voice Sample" else "Record Boss Voice (2.6s)")
                    }
                }

                if (isEnrolled) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { onToggleGuard(!isGuardEnabled) },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                        ) {
                            Text(if (isGuardEnabled) "Pause Guard" else "Enable Guard")
                        }
                        OutlinedButton(
                            onClick = onClearVoiceprint,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.error),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                        ) {
                            Text("Reset ID")
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Done")
            }
        }
    )
}
