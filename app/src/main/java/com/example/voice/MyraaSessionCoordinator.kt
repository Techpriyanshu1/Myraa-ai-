package com.example.voice

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.provider.Settings
import android.util.Log
import com.example.agents.AgentFleetManager
import com.example.agents.InitializationPreflightReport
import com.example.agents.InitializationVerifier
import com.example.assistant.AssistantPersona
import com.example.assistant.ConversationTurn
import com.example.assistant.SharedTaskContext
import com.example.assistant.TtsDiagnosticState
import com.example.assistant.VoiceRouteMatch
import com.example.automation.ActionSecurityPolicy
import com.example.automation.DeviceActionExecutor
import com.example.automation.ExecutionResult
import com.example.automation.LaunchableAppInfo
import com.example.data.api.ElevenLabsClient
import com.example.data.api.GeminiClient
import com.example.data.api.ParsedCommand
import com.example.data.db.AppDatabase
import com.example.data.pref.SecurePreferences
import com.example.memory.MemoryCoreManager
import com.example.service.ContinuousVoiceService
import com.example.service.DigitalMouseService
import com.example.service.MyraaAccessibilityService
import com.example.service.MyraaOverlayService
import com.example.service.RealScreenCaptureService
import com.example.ui.components.PendingConfirmationAction
import com.example.vision.BodyMotionAnalyzer
import com.example.vision.CameraVisionEngine
import com.example.vision.VisionReactionEvent
import com.example.vision.VisionSnapshotState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.UUID

/**
 * Persistent application-level orchestrator for the unified MYRAA AI + JARVIS Dual Assistant System.
 *
 * Architecture guarantees:
 * 1. ONE SHARED AI BRAIN: Both MYRAA and JARVIS share identical conversation history,
 *    shared ongoing task state, Memory Core, permissions, and Gemini reasoning engine.
 * 2. Official Gemini Streaming TTS (`gemini-3.8-flash-lite-tts` / `gemini-3.8-flash-tts`)
 *    with lip-sync `speechAmplitude`, live diagnostics, and zero fake/native TTS fallback.
 * 3. On-device standby wake-word `"Hey Myraa"` & bilingual voice assistant switching
 *    with strict TTS echo suppression so assistants never trigger on their own speech.
 */
class MyraaSessionCoordinator private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val coordinatorScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val prefs = SecurePreferences(appContext)
    val geminiClient = GeminiClient()
    val elevenLabsClient = ElevenLabsClient(appContext)
    val actionExecutor = DeviceActionExecutor(appContext)
    val fleetManager = AgentFleetManager.getInstance(appContext, prefs)
    val initVerifier = InitializationVerifier(appContext, prefs, geminiClient, fleetManager)
    val memoryManager = MemoryCoreManager(AppDatabase.getInstance(appContext))

    val voiceManager: VoiceRecognitionManager = VoiceRecognitionManager(
        context = appContext,
        onAudioCaptured = { wavBytes ->
            fleetManager.clearAgentError("voice_recognition")
            processVoiceAudio(wavBytes)
        }
    )

    val wakeWordManager: WakeWordManager = WakeWordManager(
        context = appContext,
        onWakeRouteDetected = { route, transcript ->
            handleStandbyWakeRoute(route, transcript)
        }
    )

    val visionEngine: CameraVisionEngine = CameraVisionEngine(appContext)
    val visionState: StateFlow<VisionSnapshotState> = visionEngine.visionState

    val companionState: StateFlow<CompanionState> = voiceManager.companionState
    val rmsLevel: StateFlow<Float> = voiceManager.rmsLevel
    val liveVoiceStatus: StateFlow<String> = voiceManager.lastRecognizedText
    val voiceError: StateFlow<String?> = voiceManager.errorMessage
    val speechAmplitude: StateFlow<Float> = elevenLabsClient.speechAmplitude
    val ttsDiagnostics: StateFlow<TtsDiagnosticState> = elevenLabsClient.diagnosticState
    val isListeningForWakeWord: StateFlow<Boolean> = wakeWordManager.isListeningStandby
    val wakeWordStatus: StateFlow<String> = wakeWordManager.standbyStatus
    val isWakeRecognizerAvailable: StateFlow<Boolean> = wakeWordManager.isAvailableOnDevice

    private val _activeAssistant = MutableStateFlow(prefs.getActiveAssistant())
    val activeAssistant: StateFlow<AssistantPersona> = _activeAssistant.asStateFlow()

    private val _assistantSwitchBanner = MutableStateFlow<String?>(null)
    val assistantSwitchBanner: StateFlow<String?> = _assistantSwitchBanner.asStateFlow()

    private val _conversationHistory = MutableStateFlow<List<ConversationTurn>>(emptyList())
    val conversationHistory: StateFlow<List<ConversationTurn>> = _conversationHistory.asStateFlow()

    private val _sharedTaskContext = MutableStateFlow(SharedTaskContext())
    val sharedTaskContext: StateFlow<SharedTaskContext> = _sharedTaskContext.asStateFlow()

    private val _isTtsMuted = MutableStateFlow(prefs.isTtsMuted())
    val isTtsMuted: StateFlow<Boolean> = _isTtsMuted.asStateFlow()

    private val _isWakeWordEnabled = MutableStateFlow(false) // Strict user-controlled: NEVER auto-runs on launch
    val isWakeWordEnabled: StateFlow<Boolean> = _isWakeWordEnabled.asStateFlow()

    private val _isVisionEnabled = MutableStateFlow(false)
    val isVisionEnabled: StateFlow<Boolean> = _isVisionEnabled.asStateFlow()

    private val _isVisionAutoReactionEnabled = MutableStateFlow(prefs.isVisionAutoReactionEnabled())
    val isVisionAutoReactionEnabled: StateFlow<Boolean> = _isVisionAutoReactionEnabled.asStateFlow()

    private val _visionReactionBanner = MutableStateFlow<String?>(null)
    val visionReactionBanner: StateFlow<String?> = _visionReactionBanner.asStateFlow()

    private val _isSessionActive = MutableStateFlow(false)
    val isSessionActive: StateFlow<Boolean> = _isSessionActive.asStateFlow()

    private val _isListeningPaused = MutableStateFlow(false)
    val isListeningPaused: StateFlow<Boolean> = _isListeningPaused.asStateFlow()

    private val _isStartingSession = MutableStateFlow(false)
    val isStartingSession: StateFlow<Boolean> = _isStartingSession.asStateFlow()

    private val _currentSpeechTranscript = MutableStateFlow("")
    val currentSpeechTranscript: StateFlow<String> = _currentSpeechTranscript.asStateFlow()

    private val _currentAiReply = MutableStateFlow(
        "Namaste! Main MYRAA AI hoon. Mic dabayein ya 'Hey Myraa' / 'Switch to Jarvis' bolein."
    )
    val currentAiReply: StateFlow<String> = _currentAiReply.asStateFlow()

    private val _lastExecutedAction = MutableStateFlow<String?>(null)
    val lastExecutedAction: StateFlow<String?> = _lastExecutedAction.asStateFlow()

    private val _lastActionSuccess = MutableStateFlow(true)
    val lastActionSuccess: StateFlow<Boolean> = _lastActionSuccess.asStateFlow()

    private val _showAppsDialog = MutableStateFlow(false)
    val showAppsDialog: StateFlow<Boolean> = _showAppsDialog.asStateFlow()

    private val _launchableApps = MutableStateFlow<List<LaunchableAppInfo>>(emptyList())
    val launchableApps: StateFlow<List<LaunchableAppInfo>> = _launchableApps.asStateFlow()

    private val _pendingConfirmation = MutableStateFlow<PendingConfirmationAction?>(null)
    val pendingConfirmation: StateFlow<PendingConfirmationAction?> = _pendingConfirmation.asStateFlow()

    private val _preflightReportDialog = MutableStateFlow<InitializationPreflightReport?>(null)
    val preflightReportDialog: StateFlow<InitializationPreflightReport?> = _preflightReportDialog.asStateFlow()

    private val _navigateToLogsEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val navigateToLogsEvent: SharedFlow<Unit> = _navigateToLogsEvent.asSharedFlow()

    private val _navigateToWebBuilderEvent = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val navigateToWebBuilderEvent: SharedFlow<String> = _navigateToWebBuilderEvent.asSharedFlow()

    private val _speakerVerificationState = MutableStateFlow<SpeakerVerificationResult?>(null)
    val speakerVerificationState: StateFlow<SpeakerVerificationResult?> = _speakerVerificationState.asStateFlow()

    private val _isBossVoiceEnrolled = MutableStateFlow(prefs.hasBossVoiceprint())
    val isBossVoiceEnrolled: StateFlow<Boolean> = _isBossVoiceEnrolled.asStateFlow()

    private val _isBossVoiceGuardEnabled = MutableStateFlow(prefs.isBossVoiceGuardEnabled())
    val isBossVoiceGuardEnabled: StateFlow<Boolean> = _isBossVoiceGuardEnabled.asStateFlow()

    private val _isEnrollingBossVoice = MutableStateFlow(false)
    val isEnrollingBossVoice: StateFlow<Boolean> = _isEnrollingBossVoice.asStateFlow()

    private val _bossEnrollmentStatus = MutableStateFlow<String?>(null)
    val bossEnrollmentStatus: StateFlow<String?> = _bossEnrollmentStatus.asStateFlow()

    private val _voiceProviderMode = MutableStateFlow(prefs.getVoiceProviderMode())
    val voiceProviderMode: StateFlow<String> = _voiceProviderMode.asStateFlow()

    private val _effectiveVoiceProvider = MutableStateFlow(prefs.getEffectiveVoiceProvider())
    val effectiveVoiceProvider: StateFlow<String> = _effectiveVoiceProvider.asStateFlow()

    private val _firstConfiguredVoiceProvider = MutableStateFlow(prefs.getFirstConfiguredVoiceProvider())
    val firstConfiguredVoiceProvider: StateFlow<String> = _firstConfiguredVoiceProvider.asStateFlow()

    private val _voiceOutputError = MutableStateFlow<String?>(null)
    val voiceOutputError: StateFlow<String?> = _voiceOutputError.asStateFlow()

    private var activeSpeakJob: Job? = null
    private var bannerClearJob: Job? = null
    private var watchdogJob: Job? = null
    private var visionReactionCollectorJob: Job? = null
    private var lastAutoReactionAtMs: Long = 0L

    @Volatile
    private var isMicArmedByUser: Boolean = false

    @Volatile
    private var isProcessingCommand = false

    @Volatile
    private var lastProcessedCommandKey = ""

    @Volatile
    private var lastProcessedCommandAt = 0L

    @Volatile
    private var lastSpokenTextForRetry = ""

    @Volatile
    private var cachedMemoryContext: String = ""

    @Volatile
    private var cachedMemoryAtMs: Long = 0L

    companion object {
        const val GREETING_TEXT =
            "Namaste! Main MYRAA AI hoon, Gemini streaming voice ready hai."

        internal val RAPID_GESTURE_TARGETS = setOf(
            "scroll_down",
            "scroll_up",
            "swipe_up",
            "swipe_down",
            "next_short",
            "next_video",
            "previous_short",
            "previous_video",
            "home",
            "back"
        )

        @Volatile
        private var INSTANCE: MyraaSessionCoordinator? = null

        fun getInstance(context: Context): MyraaSessionCoordinator {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: MyraaSessionCoordinator(context.applicationContext).also { INSTANCE = it }
            }
        }
    }

    fun initializeOnScreenAppear() {
        coordinatorScope.launch {
            memoryManager.ensurePermanentMemorySeeded()
            cachedMemoryContext = memoryManager.buildPromptMemoryContext()
            cachedMemoryAtMs = System.currentTimeMillis()
        }
        refreshVoiceProviderState()
        refreshVoiceGuardState()
        fleetManager.refreshFleetStatus(clearErrors = true)
        startVisionReactionCollectorIfNeeded()
        // Never auto-start the mic on cold launch — only honor standby if user explicitly armed it
        if (isMicArmedByUser) {
            startBackgroundWatchdogIfNeeded()
            syncWakeWordStandbyState()
        } else {
            wakeWordManager.stopStandby()
        }
    }

    private fun startVisionReactionCollectorIfNeeded() {
        if (visionReactionCollectorJob?.isActive == true) return
        visionReactionCollectorJob = coordinatorScope.launch {
            visionEngine.reactionEvents.collect { event ->
                handleVisionReactionEvent(event)
            }
        }
    }

    private fun handleVisionReactionEvent(event: VisionReactionEvent) {
        if (!_isVisionEnabled.value || !_isVisionAutoReactionEnabled.value) return
        if (isProcessingCommand || _isEnrollingBossVoice.value) return
        val now = System.currentTimeMillis()
        if (now - lastAutoReactionAtMs < 8_000L) return
        if (companionState.value == CompanionState.TALKING || companionState.value == CompanionState.THINKING) return

        lastAutoReactionAtMs = now
        val persona = _activeAssistant.value
        val badgeText = "${event.gesture.badgeEmoji} ${event.gesture.displayLabel} (${event.framing.displayLabel})"
        showModeBanner(badgeText)
        _visionReactionBanner.value = badgeText

        coordinatorScope.launch {
            val apiKey = prefs.getGeminiApiKey()
            val reactionText = if (apiKey.isNotBlank()) {
                geminiClient.generateVisionReaction(
                    apiKey = apiKey,
                    preferredModel = prefs.getSelectedGeminiModel(),
                    snapshotBase64 = event.snapshotBase64,
                    visionSummary = visionEngine.visionState.value.toPromptSummary(),
                    gestureLabel = event.gesture.displayLabel,
                    activeAssistant = persona
                )
            } else {
                null
            } ?: BodyMotionAnalyzer.buildQuickReactionLine(event.gesture, event.framing)

            _visionReactionBanner.value = reactionText
            _currentAiReply.value = reactionText
            appendTurn(
                isUser = false,
                text = reactionText,
                assistant = persona,
                actionType = "VISION_REACTION"
            )
            speakAssistantResponse(reactionText)
        }
    }

    fun setVisionEnabled(enabled: Boolean) {
        startVisionReactionCollectorIfNeeded()
        if (enabled) {
            if (!visionEngine.hasCameraPermission()) {
                _isVisionEnabled.value = false
                _currentAiReply.value = "Live Vision ke liye Camera permission allow karein."
                return
            }
            _isVisionEnabled.value = true
            visionEngine.start(frontCamera = visionEngine.visionState.value.isFrontCamera)
            _currentAiReply.value = "Live Vision ON! Main aapka face aur body motion dekh sakti hoon."
        } else {
            _isVisionEnabled.value = false
            _visionReactionBanner.value = null
            visionEngine.stop()
        }
    }

    fun toggleVisionCameraFacing() {
        visionEngine.flipCamera()
    }

    fun setVisionAutoReactionEnabled(enabled: Boolean) {
        prefs.setVisionAutoReactionEnabled(enabled)
        _isVisionAutoReactionEnabled.value = enabled
    }

    /**
     * Self-healing background watchdog: guarantees that once the user arms MYRAA/JARVIS,
     * completing a background task, experiencing silence, or hitting a transient OS error
     * will NEVER leave the assistant dead until the app is reopened.
     */
    private fun startBackgroundWatchdogIfNeeded() {
        if (watchdogJob?.isActive == true) return
        watchdogJob = coordinatorScope.launch {
            while (isMicArmedByUser || _isSessionActive.value || _isWakeWordEnabled.value) {
                delay(3_500L)
                if (!isMicArmedByUser && !_isSessionActive.value && !_isWakeWordEnabled.value) break
                if (isProcessingCommand || _isEnrollingBossVoice.value || _isListeningPaused.value) continue
                val state = companionState.value
                if (state == CompanionState.THINKING || state == CompanionState.TALKING) continue

                if (_isSessionActive.value) {
                    if (!voiceManager.isCaptureAlive() && !voiceManager.isSingleCaptureActive()) {
                        Log.i("MyraaCoordinator", "Watchdog recovering continuous mic listener")
                        voiceManager.resumeListening()
                    }
                } else if (_isWakeWordEnabled.value && isMicArmedByUser) {
                    if (!voiceManager.isSingleCaptureActive() &&
                        (!wakeWordManager.isStandbyArmed() || (!wakeWordManager.isListeningStandby.value && state != CompanionState.LISTENING))
                    ) {
                        Log.i("MyraaCoordinator", "Watchdog recovering wake-word standby")
                        wakeWordManager.setSuppressedForOutputOrCapture(false, _activeAssistant.value)
                        wakeWordManager.startStandby(_activeAssistant.value)
                    }
                }
            }
        }
    }

    fun ensureBackgroundServiceAlive() {
        if (_isSessionActive.value && !_isListeningPaused.value) {
            isMicArmedByUser = true
            startBackgroundWatchdogIfNeeded()
            if (!voiceManager.isCaptureAlive()) {
                voiceManager.resumeListening()
            }
        } else if (isMicArmedByUser && _isWakeWordEnabled.value) {
            startBackgroundWatchdogIfNeeded()
            wakeWordManager.setSuppressedForOutputOrCapture(false, _activeAssistant.value)
            wakeWordManager.startStandby(_activeAssistant.value)
        }
    }

    private fun ensureMicContinuityAfterTask() {
        if (_isSessionActive.value && !_isListeningPaused.value) {
            voiceManager.resumeListeningAfterSpeech()
            startBackgroundWatchdogIfNeeded()
        } else if (isMicArmedByUser && _isWakeWordEnabled.value) {
            voiceManager.setCompanionState(CompanionState.IDLE)
            wakeWordManager.setSuppressedForOutputOrCapture(false, _activeAssistant.value)
            wakeWordManager.startStandby(_activeAssistant.value)
            startBackgroundWatchdogIfNeeded()
        } else {
            voiceManager.setCompanionState(CompanionState.IDLE)
        }
    }

    private suspend fun getPromptMemoryContextFast(): String {
        val now = System.currentTimeMillis()
        val cached = cachedMemoryContext
        if (cached.isNotBlank() && (now - cachedMemoryAtMs) < 5_000L) {
            return cached
        }
        return withContext(Dispatchers.IO) {
            memoryManager.buildPromptMemoryContext().also {
                cachedMemoryContext = it
                cachedMemoryAtMs = System.currentTimeMillis()
            }
        }
    }

    // --- SHARED BRAIN: CONVERSATION HISTORY + TASK CONTEXT ---

    private fun appendTurn(
        isUser: Boolean,
        text: String,
        assistant: AssistantPersona = _activeAssistant.value,
        actionType: String = "CHAT"
    ) {
        val clean = text.trim()
        if (clean.isBlank()) return
        val label = if (isUser) "You" else assistant.displayName
        val turn = ConversationTurn(
            id = UUID.randomUUID().toString(),
            isUser = isUser,
            speakerLabel = label,
            text = clean,
            assistant = assistant,
            actionType = actionType
        )
        _conversationHistory.value = (_conversationHistory.value + turn).takeLast(30)
    }

    private fun buildConversationContextForBrain(): String {
        val recent = _conversationHistory.value.takeLast(6)
        if (recent.isEmpty()) return ""
        return recent.joinToString("\n") { turn ->
            "${turn.speakerLabel}: ${turn.text}"
        }
    }

    private fun buildSharedTaskSummaryForBrain(): String {
        val task = _sharedTaskContext.value
        if (task.activeTaskTitle.isBlank() && task.activeTaskPrompt.isBlank()) return ""
        return buildString {
            append("TaskType=${task.activeTaskType.ifBlank { "GENERAL" }}; ")
            append("Title=\"${task.activeTaskTitle}\"; ")
            if (task.activeTaskPrompt.isNotBlank()) append("Prompt=\"${task.activeTaskPrompt}\"; ")
            if (task.progressSummary.isNotBlank()) append("Progress=\"${task.progressSummary}\"; ")
            append("InProgress=${task.isInProgress}")
        }
    }

    fun syncExternalTaskProgress(
        taskType: String,
        title: String,
        prompt: String,
        progressSummary: String,
        isInProgress: Boolean = true
    ) {
        _sharedTaskContext.value = SharedTaskContext(
            activeTaskType = taskType,
            activeTaskTitle = title,
            activeTaskPrompt = prompt,
            progressSummary = progressSummary,
            isInProgress = isInProgress,
            updatedAtMs = System.currentTimeMillis()
        )
    }

    fun clearSharedConversation() {
        _conversationHistory.value = emptyList()
        _sharedTaskContext.value = SharedTaskContext()
    }

    // --- ASSISTANT SWITCHING & HEY MYRAA WAKE WORD ---

    fun switchAssistant(
        target: AssistantPersona,
        trailingCommand: String = "",
        speakConfirmation: Boolean = true
    ) {
        val previous = _activeAssistant.value
        _activeAssistant.value = target
        prefs.setActiveAssistant(target)
        wakeWordManager.updateActivePersona(target)

        // Show activation indicator banner ("JARVIS MODE ACTIVATED" / "MYRAA MODE ACTIVATED")
        showModeBanner(target.activationBanner)
        playReadyChime()

        val task = _sharedTaskContext.value
        val confirmationText = when (target) {
            AssistantPersona.JARVIS -> {
                if (task.activeTaskTitle.isNotBlank() && task.isInProgress) {
                    "Jarvis online. I have the ${task.activeTaskTitle} task. Let's continue."
                } else {
                    "Jarvis online. How can I help you?"
                }
            }
            AssistantPersona.MYRAA -> {
                if (task.activeTaskTitle.isNotBlank() && task.isInProgress) {
                    "Myraa online! I have the ${task.activeTaskTitle} task. Let's continue."
                } else if (previous == AssistantPersona.JARVIS) {
                    "Myraa online. Yes, I'm listening!"
                } else {
                    "Yes, I'm listening!"
                }
            }
        }

        _currentAiReply.value = confirmationText
        appendTurn(isUser = false, text = confirmationText, assistant = target, actionType = "SWITCH_ASSISTANT")

        if (trailingCommand.isNotBlank()) {
            if (speakConfirmation) {
                speakAssistantResponse(confirmationText, onComplete = {
                    processTextCommand(trailingCommand)
                })
            } else {
                processTextCommand(trailingCommand)
            }
        } else if (speakConfirmation) {
            speakAssistantResponse(confirmationText)
        }
    }

    private fun showModeBanner(bannerText: String) {
        bannerClearJob?.cancel()
        _assistantSwitchBanner.value = bannerText
        bannerClearJob = coordinatorScope.launch {
            delay(3200L)
            _assistantSwitchBanner.value = null
        }
    }

    private fun handleStandbyWakeRoute(route: VoiceRouteMatch, rawTranscript: String) {
        _currentSpeechTranscript.value = rawTranscript
        when (route) {
            is VoiceRouteMatch.SwitchToJarvis -> {
                appendTurn(isUser = true, text = rawTranscript, assistant = _activeAssistant.value, actionType = "SWITCH_ASSISTANT")
                switchAssistant(AssistantPersona.JARVIS, trailingCommand = route.trailingCommand)
            }
            is VoiceRouteMatch.SwitchToMyraa -> {
                appendTurn(isUser = true, text = rawTranscript, assistant = _activeAssistant.value, actionType = "SWITCH_ASSISTANT")
                switchAssistant(AssistantPersona.MYRAA, trailingCommand = route.trailingCommand)
            }
            is VoiceRouteMatch.WakeWordHeyMyraa -> {
                appendTurn(isUser = true, text = rawTranscript, assistant = AssistantPersona.MYRAA, actionType = "WAKE_MYRAA")
                handleHeyMyraaWake(route.trailingCommand)
            }
            VoiceRouteMatch.None -> Unit
        }
    }

    fun handleHeyMyraaWake(trailingCommand: String = "") {
        // Ensure Myraa avatar is active while preserving all shared conversation & tasks
        if (_activeAssistant.value != AssistantPersona.MYRAA) {
            _activeAssistant.value = AssistantPersona.MYRAA
            prefs.setActiveAssistant(AssistantPersona.MYRAA)
        }
        wakeWordManager.updateActivePersona(AssistantPersona.MYRAA)
        showModeBanner(AssistantPersona.MYRAA.activationBanner)

        if (trailingCommand.isNotBlank()) {
            processTextCommand(trailingCommand)
            return
        }

        val wakeAck = "Yes, I'm listening!"
        _currentAiReply.value = wakeAck
        appendTurn(isUser = false, text = wakeAck, assistant = AssistantPersona.MYRAA, actionType = "WAKE_MYRAA")
        playReadyChime()

        // Activate listening animation, speak confirmation, then open direct command capture
        // (and after command completes, ensureMicContinuityAfterTask re-arms wake standby!)
        voiceManager.setCompanionState(CompanionState.LISTENING)
        speakAssistantResponse(wakeAck, onComplete = {
            if (_isSessionActive.value && _isListeningPaused.value) {
                resumeListening()
            } else if (!_isSessionActive.value) {
                startPushToTalk("Myraa listening — speak your command...")
            } else {
                voiceManager.resumeListeningAfterSpeech()
            }
        })
    }

    // --- WAKE WORD & MUTE CONTROLS ---

    fun setWakeWordEnabled(enabled: Boolean) {
        prefs.setWakeWordEnabled(enabled)
        _isWakeWordEnabled.value = enabled
        if (enabled) {
            isMicArmedByUser = true
            startBackgroundWatchdogIfNeeded()
        } else if (!_isSessionActive.value) {
            isMicArmedByUser = false
        }
        syncWakeWordStandbyState()
    }

    fun syncWakeWordStandbyState() {
        val state = voiceManager.companionState.value
        val shouldStandby = isMicArmedByUser &&
            _isWakeWordEnabled.value &&
            !_isSessionActive.value &&
            (state == CompanionState.IDLE || state == CompanionState.ERROR)
        if (shouldStandby) {
            wakeWordManager.setSuppressedForOutputOrCapture(false, _activeAssistant.value)
            wakeWordManager.startStandby(_activeAssistant.value)
            startBackgroundWatchdogIfNeeded()
        } else if (!_isWakeWordEnabled.value || !isMicArmedByUser) {
            wakeWordManager.stopStandby()
        }
    }

    fun toggleTtsMute() {
        val newMuted = !_isTtsMuted.value
        _isTtsMuted.value = newMuted
        prefs.setTtsMuted(newMuted)
        if (newMuted) {
            activeSpeakJob?.cancel()
            elevenLabsClient.stopSpeaking()
            if (_isSessionActive.value && !_isListeningPaused.value) {
                voiceManager.resumeListeningAfterSpeech()
            } else {
                voiceManager.setCompanionState(CompanionState.IDLE)
                coordinatorScope.launch {
                    delay(220L)
                    syncWakeWordStandbyState()
                }
            }
        }
    }

    // --- VOICE PROVIDER & BIOMETRICS ---

    fun setVoiceProviderMode(mode: String) {
        prefs.setVoiceProviderMode(mode)
        refreshVoiceProviderState()
    }

    fun refreshVoiceProviderState() {
        _voiceProviderMode.value = prefs.getVoiceProviderMode()
        _effectiveVoiceProvider.value = prefs.getEffectiveVoiceProvider()
        _firstConfiguredVoiceProvider.value = prefs.getFirstConfiguredVoiceProvider()
    }

    fun refreshVoiceGuardState() {
        _isBossVoiceEnrolled.value = prefs.hasBossVoiceprint()
        _isBossVoiceGuardEnabled.value = prefs.isBossVoiceGuardEnabled()
    }

    fun setBossVoiceGuardEnabled(enabled: Boolean) {
        prefs.setBossVoiceGuardEnabled(enabled)
        _isBossVoiceGuardEnabled.value = enabled
        if (!enabled) {
            _speakerVerificationState.value = null
        }
    }

    fun clearBossVoiceprint() {
        prefs.clearBossVoiceprint()
        _isBossVoiceEnrolled.value = false
        _speakerVerificationState.value = null
        _bossEnrollmentStatus.value = "Boss Voice ID cleared."
    }

    fun enrollBossVoiceSample(bossName: String = prefs.getBossDisplayName()) {
        if (_isEnrollingBossVoice.value) return
        prefs.setBossDisplayName(bossName)
        _isEnrollingBossVoice.value = true
        _bossEnrollmentStatus.value = "Listening 2.6s — boliye: 'Hey MYRAA, yeh meri awaaz hai'..."

        coordinatorScope.launch {
            wakeWordManager.setSuppressedForOutputOrCapture(true, _activeAssistant.value)
            val wasSessionActive = _isSessionActive.value
            val wasPaused = _isListeningPaused.value
            if (wasSessionActive && !wasPaused) {
                voiceManager.pauseListening()
            }
            try {
                val result = VoiceBiometricManager.captureEnrollmentSample(
                    context = appContext,
                    bossName = bossName,
                    durationMs = 2600L
                )
                result.onSuccess { freshProfile ->
                    val existing = VoiceprintProfile.fromJsonString(prefs.getBossVoiceprintJson())
                    val finalProfile = if (existing != null) {
                        VoiceBiometricManager.mergeProfiles(listOf(existing, freshProfile), bossName) ?: freshProfile
                    } else {
                        freshProfile
                    }
                    prefs.saveBossVoiceprintJson(finalProfile.toJsonString())
                    refreshVoiceGuardState()
                    _speakerVerificationState.value = SpeakerVerificationResult(
                        isEnrolled = true,
                        isBossMatch = true,
                        similarityPercent = 100,
                        measuredPitchHz = finalProfile.meanPitchHz,
                        enrolledPitchHz = finalProfile.meanPitchHz,
                        statusLabel = "${finalProfile.bossName} Enrolled (${finalProfile.sampleCount}x • ${finalProfile.meanPitchHz.toInt()} Hz)"
                    )
                    _bossEnrollmentStatus.value =
                        "Boss Voice ID saved (${finalProfile.sampleCount} sample(s), pitch ${finalProfile.meanPitchHz.toInt()} Hz)."
                    playReadyChime()
                }.onFailure { err ->
                    _bossEnrollmentStatus.value = err.localizedMessage ?: "Voice sample capture failed."
                }
            } finally {
                _isEnrollingBossVoice.value = false
                if (wasSessionActive && !wasPaused) {
                    voiceManager.resumeListening()
                } else {
                    wakeWordManager.setSuppressedForOutputOrCapture(false, _activeAssistant.value)
                    syncWakeWordStandbyState()
                }
            }
        }
    }

    fun prewarmVoiceGreeting() {
        // Skipped at cold launch to preserve API quota; streaming starts fast on demand.
    }

    private fun playReadyChime() {
        coordinatorScope.launch(Dispatchers.IO) {
            try {
                val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 65)
                tone.startTone(ToneGenerator.TONE_PROP_ACK, 90)
                delay(130L)
                tone.release()
            } catch (_: Exception) {}
        }
    }

    fun setErrorMessage(msg: String) {
        _currentAiReply.value = msg
    }

    fun refreshFleetOnResume() {
        refreshVoiceProviderState()
        refreshVoiceGuardState()
        fleetManager.refreshFleetStatus(clearErrors = true)
        syncWakeWordStandbyState()
    }

    fun finishUtteranceNow() {
        voiceManager.finishUtteranceNow()
    }

    fun startPushToTalk(statusPrompt: String = "Listening (Push-to-Talk)...") {
        // Smoothly interrupt ongoing TTS immediately when user initiates speaking
        activeSpeakJob?.cancel()
        elevenLabsClient.stopSpeaking()
        wakeWordManager.setSuppressedForOutputOrCapture(true, _activeAssistant.value)
        _voiceOutputError.value = null
        voiceManager.startPushToTalkCapture(statusPrompt)
    }

    fun releasePushToTalk() {
        voiceManager.releasePushToTalk()
    }

    fun replayCurrentReply() {
        speakAssistantResponse(_currentAiReply.value, forceEvenIfMuted = true)
    }

    fun retryLastSpeech() {
        val text = lastSpokenTextForRetry.ifBlank { _currentAiReply.value }
        _voiceOutputError.value = null
        speakAssistantResponse(text, forceEvenIfMuted = true)
    }

    fun speakMahiResponse(text: String) {
        speakAssistantResponse(text)
    }

    fun speakAssistantResponse(
        text: String,
        forceEvenIfMuted: Boolean = false,
        onComplete: (() -> Unit)? = null
    ) {
        val persona = _activeAssistant.value
        lastSpokenTextForRetry = text

        if (_isTtsMuted.value && !forceEvenIfMuted) {
            ensureMicContinuityAfterTask()
            onComplete?.invoke()
            return
        }

        activeSpeakJob?.cancel()
        activeSpeakJob = coordinatorScope.launch {
            _voiceOutputError.value = null
            // Suspend wake-word listener immediately so assistant NEVER hears its own TTS output
            wakeWordManager.setSuppressedForOutputOrCapture(true, persona)
            voiceManager.suspendListeningForProcessing(CompanionState.TALKING)

            val selectedVoiceName = prefs.getVoiceNameForPersona(persona)
            val selectedTtsModel = prefs.getSelectedTtsModel()

            elevenLabsClient.speakText(
                text = text,
                apiKey = prefs.getVoiceApiKey(),
                voiceId = prefs.getSelectedVoiceId(),
                modelId = prefs.getSelectedVoiceModel(),
                speechSpeed = prefs.getSpeechSpeed(),
                voiceNameOverride = selectedVoiceName,
                ttsModelOverride = selectedTtsModel,
                onPlaybackStarted = {
                    _voiceOutputError.value = null
                    fleetManager.clearAgentError("mahi_voice_output")
                    wakeWordManager.setSuppressedForOutputOrCapture(true, persona)
                    voiceManager.suspendListeningForProcessing(CompanionState.TALKING)
                },
                onPlaybackCompleted = {
                    if (onComplete != null) {
                        if (_isSessionActive.value && !_isListeningPaused.value) {
                            voiceManager.resumeListeningAfterSpeech()
                        } else {
                            voiceManager.setCompanionState(CompanionState.IDLE)
                        }
                        coordinatorScope.launch {
                            delay(60L)
                            onComplete.invoke()
                            // Ensure mic stays armed even after custom callback finishes
                            if (!_isSessionActive.value && isMicArmedByUser && _isWakeWordEnabled.value && !voiceManager.isSingleCaptureActive()) {
                                wakeWordManager.setSuppressedForOutputOrCapture(false, _activeAssistant.value)
                                wakeWordManager.startStandby(_activeAssistant.value)
                            }
                        }
                    } else {
                        coordinatorScope.launch {
                            delay(60L)
                            ensureMicContinuityAfterTask()
                        }
                    }
                },
                onError = { err ->
                    // Show real diagnostic error + Retry CTA for EVERY Gemini TTS failure (never fake audio)
                    _voiceOutputError.value = err
                    fleetManager.recordAgentError("mahi_voice_output", err)
                    coordinatorScope.launch {
                        delay(60L)
                        ensureMicContinuityAfterTask()
                    }
                }
            )
        }
    }

    fun startSession() {
        if (_isStartingSession.value || _isSessionActive.value) return
        activeSpeakJob?.cancel()
        elevenLabsClient.stopSpeaking()
        wakeWordManager.setSuppressedForOutputOrCapture(true, _activeAssistant.value)
        isMicArmedByUser = true
        _isStartingSession.value = true

        coordinatorScope.launch {
            try {
                // Fast-path: if mic permission is already granted & key is stored, activate immediately (0ms delay!)
                val hasMic = appContext.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                if (hasMic && prefs.hasStoredGeminiKey()) {
                    activateSessionAfterVerification()
                    return@launch
                }

                val report = initVerifier.verifyAll(checkLiveConnectivity = false)
                if (!report.canStartVoiceSession) {
                    isMicArmedByUser = false
                    voiceManager.setCompanionState(CompanionState.ERROR)
                    _currentAiReply.value = report.buildSummaryMessage()
                    _preflightReportDialog.value = report
                    syncWakeWordStandbyState()
                    return@launch
                }
                if (report.warningMessages.isNotEmpty()) {
                    _currentAiReply.value = report.warningMessages.joinToString("\n")
                }
                activateSessionAfterVerification()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                isMicArmedByUser = false
                voiceManager.setCompanionState(CompanionState.ERROR)
                _currentAiReply.value = "Initialization check failed: ${e.localizedMessage}"
            } finally {
                _isStartingSession.value = false
            }
        }
    }

    fun activateSessionAfterVerification() {
        isMicArmedByUser = true
        _isSessionActive.value = true
        _isListeningPaused.value = false
        wakeWordManager.setSuppressedForOutputOrCapture(true, _activeAssistant.value)
        startBackgroundWatchdogIfNeeded()

        coordinatorScope.launch {
            try {
                val summary = withContext(Dispatchers.IO) {
                    fleetManager.initializeAndStartEligibleAgents()
                }
                voiceManager.startContinuousListening()
                playReadyChime()
                try {
                    ContinuousVoiceService.start(appContext)
                } catch (e: Exception) {
                    Log.w("MyraaCoordinator", "Could not start ContinuousVoiceService", e)
                }
                try {
                    if (prefs.isOverlayEnabled() && Settings.canDrawOverlays(appContext)) {
                        MyraaOverlayService.start(appContext)
                    }
                } catch (e: Exception) {
                    Log.w("MyraaCoordinator", "Could not start MyraaOverlayService", e)
                }
                try {
                    if (Settings.canDrawOverlays(appContext)) {
                        DigitalMouseService.start(appContext)
                    }
                } catch (e: Exception) {
                    Log.w("MyraaCoordinator", "Could not start DigitalMouseService", e)
                }

                val mandatoryUnavailable = summary.unavailableAgents.filter { !it.isOptional }
                _currentAiReply.value = if (mandatoryUnavailable.isEmpty()) {
                    if (_activeAssistant.value == AssistantPersona.JARVIS) {
                        "Jarvis listening. Awaiting your command."
                    } else {
                        "Main sun rahi hoon! Boliye kya kaam hai?"
                    }
                } else {
                    val coreReasons = mandatoryUnavailable.joinToString("; ") {
                        "${it.name}: ${it.errorReason ?: it.detailMessage}"
                    }
                    "Main sun rahi hoon!\n($coreReasons)"
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.e("MyraaCoordinator", "Unable to start listening", e)
                _isSessionActive.value = false
                voiceManager.setCompanionState(CompanionState.ERROR)
                _currentAiReply.value = "Unable to start listening: ${e.localizedMessage ?: "Service failure"}"
            }
        }
    }

    fun stopSession(notifyService: Boolean = true) {
        isMicArmedByUser = false
        _isSessionActive.value = false
        _isListeningPaused.value = false
        _isWakeWordEnabled.value = false
        watchdogJob?.cancel()
        watchdogJob = null
        activeSpeakJob?.cancel()
        activeSpeakJob = null
        wakeWordManager.stopStandby()
        voiceManager.stopContinuousListening()
        elevenLabsClient.stopSpeaking()
        if (notifyService) {
            try { ContinuousVoiceService.stop(appContext) } catch (_: Exception) {}
        }
        try { MyraaOverlayService.stop(appContext) } catch (_: Exception) {}
        try { DigitalMouseService.stop(appContext) } catch (_: Exception) {}
        coordinatorScope.launch {
            fleetManager.stopAllAgents()
        }
    }

    fun pauseListening(notifyService: Boolean = true) {
        if (!_isSessionActive.value) return
        _isListeningPaused.value = true
        voiceManager.pauseListening()
        if (notifyService) {
            try { ContinuousVoiceService.pause(appContext) } catch (_: Exception) {}
        }
    }

    fun resumeListening(notifyService: Boolean = true) {
        if (!_isSessionActive.value) {
            startSession()
            return
        }
        activeSpeakJob?.cancel()
        elevenLabsClient.stopSpeaking()
        wakeWordManager.setSuppressedForOutputOrCapture(true, _activeAssistant.value)
        _isListeningPaused.value = false
        voiceManager.resumeListening()
        if (notifyService) {
            try { ContinuousVoiceService.resume(appContext) } catch (_: Exception) {}
        }
    }

    fun pauseListeningFromService() {
        pauseListening(notifyService = false)
    }

    fun resumeListeningFromService() {
        if (_isSessionActive.value) {
            resumeListening(notifyService = false)
        }
    }

    fun stopSessionFromService() {
        stopSession(notifyService = false)
    }

    fun dismissPreflightDialog() {
        _preflightReportDialog.value = null
    }

    fun continueAnywayAfterPreflight() {
        _preflightReportDialog.value = null
        activateSessionAfterVerification()
    }

    fun dismissAppsDialog() {
        _showAppsDialog.value = false
    }

    fun launchInstalledApp(app: LaunchableAppInfo) {
        _showAppsDialog.value = false
        coordinatorScope.launch {
            val result = actionExecutor.launchSpecificPackage(app.packageName, app.label)
            _lastExecutedAction.value = result.actionType
            _lastActionSuccess.value = result.success
            val feedback = result.spokenFeedback ?: result.details
            _currentAiReply.value = feedback
            appendTurn(isUser = false, text = feedback, assistant = _activeAssistant.value, actionType = result.actionType)
            speakAssistantResponse(feedback)
        }
    }

    fun toggleSelectedApp(packageName: String) {
        prefs.toggleSelectedApp(packageName)
        _launchableApps.value = actionExecutor.getInstalledLaunchableApps()
    }

    fun confirmPendingAction() {
        val pending = _pendingConfirmation.value ?: return
        _pendingConfirmation.value = null
        executeValidatedAndRespond(pending.command, "USER_CONFIRMED")
    }

    fun cancelPendingAction() {
        val pending = _pendingConfirmation.value ?: return
        _pendingConfirmation.value = null
        coordinatorScope.launch {
            actionExecutor.logPipelineOutcome(
                rawPrompt = pending.command.rawPrompt,
                recognizedIntent = pending.command.intent,
                actionType = pending.command.actionType,
                target = pending.command.target,
                agentInvolved = "Permission Manager Agent",
                confirmationStatus = "USER_CANCELLED",
                status = "CANCELLED",
                spokenResponse = "Action cancelled by user.",
                details = "User declined confirmation for ${pending.command.actionType}"
            )
        }
        val cancelMsg = "Theek hai, yeh action cancel kar diya hai."
        _currentAiReply.value = cancelMsg
        appendTurn(isUser = false, text = cancelMsg, assistant = _activeAssistant.value, actionType = "CANCELLED")
        speakAssistantResponse(cancelMsg)
    }

    fun processTextCommand(commandText: String) {
        val trimmed = commandText.trim()
        if (trimmed.isBlank()) return

        val now = System.currentTimeMillis()
        val dedupeKey = trimmed.lowercase()
        if (isProcessingCommand) return
        if (dedupeKey == lastProcessedCommandKey && (now - lastProcessedCommandAt) < 1200L) return

        isProcessingCommand = true
        lastProcessedCommandKey = dedupeKey
        lastProcessedCommandAt = now
        _currentSpeechTranscript.value = trimmed
        val currentPersona = _activeAssistant.value
        appendTurn(isUser = true, text = trimmed, assistant = currentPersona, actionType = "PROMPT")

        coordinatorScope.launch {
            try {
                _voiceOutputError.value = null
                activeSpeakJob?.cancel()
                elevenLabsClient.stopSpeaking()
                wakeWordManager.setSuppressedForOutputOrCapture(true, currentPersona)
                voiceManager.suspendListeningForProcessing(CompanionState.THINKING)

                val apiKey = prefs.getGeminiApiKey()
                val model = prefs.getSelectedGeminiModel()
                val screenSnapshot = if (RealScreenCaptureService.isSharingActive.value) {
                    RealScreenCaptureService.latestScreenFrameBase64.value
                } else {
                    null
                }
                val screenUiSummary = try {
                    MyraaAccessibilityService.instance?.getCompactScreenContextSummary().orEmpty()
                } catch (_: Exception) {
                    ""
                }
                val memoryContext = getPromptMemoryContextFast()
                val conversationCtx = buildConversationContextForBrain()
                val sharedTaskCtx = buildSharedTaskSummaryForBrain()
                val visionFrame = if (_isVisionEnabled.value) visionEngine.latestJpegBase64.value else null
                val visionSummary = if (_isVisionEnabled.value) visionEngine.visionState.value.toPromptSummary() else ""

                val parsed = withTimeout(16_000L) {
                    geminiClient.interpretCommand(
                        prompt = trimmed,
                        apiKey = apiKey,
                        preferredModel = model,
                        screenImageBase64 = screenSnapshot,
                        memoryContext = memoryContext,
                        screenContextSummary = screenUiSummary,
                        activeAssistant = currentPersona,
                        conversationContext = conversationCtx,
                        sharedTaskSummary = sharedTaskCtx,
                        visionImageBase64 = visionFrame,
                        visionContextSummary = visionSummary,
                        onModelAutoUpdated = { workingModel ->
                            if (workingModel != model) {
                                prefs.setSelectedGeminiModel(workingModel)
                            }
                        }
                    )
                }
                if (apiKey.isNotBlank() && !parsed.spokenResponse.contains("connect nahi ho paaya", ignoreCase = true)) {
                    fleetManager.clearAgentError("gemini_intelligence")
                }

                handleParsedPipelineResult(parsed, trimmed)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.e("MyraaCoordinator", "Error in command pipeline", e)
                fleetManager.recordAgentError("gemini_intelligence", e.localizedMessage ?: "Pipeline error")
                _lastExecutedAction.value = "ERROR"
                _lastActionSuccess.value = false
                voiceManager.setCompanionState(CompanionState.ERROR)
                _currentAiReply.value = "Command process karne me error aaya: ${e.localizedMessage}"
                if (_isSessionActive.value && !_isListeningPaused.value) {
                    voiceManager.resumeListeningAfterSpeech()
                    startBackgroundWatchdogIfNeeded()
                } else {
                    wakeWordManager.setSuppressedForOutputOrCapture(false, _activeAssistant.value)
                    syncWakeWordStandbyState()
                }
            } finally {
                isProcessingCommand = false
            }
        }
    }

    fun processVoiceAudio(audioWavBytes: ByteArray) {
        if (isProcessingCommand || audioWavBytes.size < 100) {
            if (_isSessionActive.value && !_isListeningPaused.value) {
                voiceManager.resumeListeningAfterSpeech()
            } else {
                wakeWordManager.setSuppressedForOutputOrCapture(false, _activeAssistant.value)
                syncWakeWordStandbyState()
            }
            return
        }

        isProcessingCommand = true
        _currentSpeechTranscript.value = "Voice message captured..."
        val currentPersona = _activeAssistant.value

        coordinatorScope.launch {
            try {
                _voiceOutputError.value = null
                activeSpeakJob?.cancel()
                elevenLabsClient.stopSpeaking()
                wakeWordManager.setSuppressedForOutputOrCapture(true, currentPersona)
                voiceManager.suspendListeningForProcessing(CompanionState.THINKING)

                val apiKey = prefs.getGeminiApiKey()
                val model = prefs.getSelectedGeminiModel()
                val screenSnapshot = if (RealScreenCaptureService.isSharingActive.value) {
                    RealScreenCaptureService.latestScreenFrameBase64.value
                } else {
                    null
                }
                val screenUiSummary = try {
                    MyraaAccessibilityService.instance?.getCompactScreenContextSummary().orEmpty()
                } catch (_: Exception) {
                    ""
                }

                val bossGuardDirective = withContext(Dispatchers.Default) {
                    if (prefs.isBossVoiceGuardEnabled() && prefs.hasBossVoiceprint()) {
                        val enrolled = VoiceprintProfile.fromJsonString(prefs.getBossVoiceprintJson())
                        val verification = VoiceBiometricManager.verifySpeaker(enrolled, audioWavBytes)
                        _speakerVerificationState.value = verification
                        if (!verification.isBossMatch) {
                            launch(Dispatchers.IO) { elevenLabsClient.playSecurityAlertCue() }
                            "[SECURITY ALERT — DIFFERENT / UNKNOWN VOICE DETECTED! Match=${verification.similarityPercent}%, speaker pitch=${verification.measuredPitchHz.toInt()} Hz vs Boss=${verification.enrolledPitchHz.toInt()} Hz. Yeh ${prefs.getBossDisplayName()} ki awaaz NAHI hai! Apne spokenResponse me sabse pehle is anjaan speaker ko clearly warn karo ki aap Boss/Jaan ki awaaz nahi ho aur sensitive actions allow nahi hain.]\n"
                        } else {
                            ""
                        }
                    } else {
                        _speakerVerificationState.value = null
                        ""
                    }
                }

                val memoryContext = bossGuardDirective + getPromptMemoryContextFast()
                val conversationCtx = buildConversationContextForBrain()
                val sharedTaskCtx = buildSharedTaskSummaryForBrain()
                val visionFrame = if (_isVisionEnabled.value) visionEngine.latestJpegBase64.value else null
                val visionSummary = if (_isVisionEnabled.value) visionEngine.visionState.value.toPromptSummary() else ""

                val parsed = withTimeout(16_000L) {
                    geminiClient.interpretAudioCommand(
                        audioWavBytes = audioWavBytes,
                        apiKey = apiKey,
                        preferredModel = model,
                        screenImageBase64 = screenSnapshot,
                        memoryContext = memoryContext,
                        screenContextSummary = screenUiSummary,
                        activeAssistant = currentPersona,
                        conversationContext = conversationCtx,
                        sharedTaskSummary = sharedTaskCtx,
                        visionImageBase64 = visionFrame,
                        visionContextSummary = visionSummary,
                        onModelAutoUpdated = { workingModel ->
                            if (workingModel != model) {
                                prefs.setSelectedGeminiModel(workingModel)
                            }
                        }
                    )
                }
                val heard = parsed.heardSummary.ifBlank { "Voice command" }
                _currentSpeechTranscript.value = heard
                appendTurn(isUser = true, text = heard, assistant = currentPersona, actionType = parsed.actionType)

                if (apiKey.isNotBlank() && !parsed.spokenResponse.contains("connect nahi ho paaya", ignoreCase = true)) {
                    fleetManager.clearAgentError("gemini_intelligence")
                }

                handleParsedPipelineResult(parsed, heard)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.e("MyraaCoordinator", "Direct voice audio pipeline error", e)
                fleetManager.recordAgentError("gemini_intelligence", e.localizedMessage ?: "Audio pipeline error")
                _lastExecutedAction.value = "ERROR"
                _lastActionSuccess.value = false
                voiceManager.setCompanionState(CompanionState.ERROR)
                _currentAiReply.value = "Voice samajhne me error aaya: ${e.localizedMessage}"
                if (_isSessionActive.value && !_isListeningPaused.value) {
                    voiceManager.resumeListeningAfterSpeech()
                    startBackgroundWatchdogIfNeeded()
                } else {
                    wakeWordManager.setSuppressedForOutputOrCapture(false, _activeAssistant.value)
                    syncWakeWordStandbyState()
                }
            } finally {
                isProcessingCommand = false
            }
        }
    }

    private fun handleParsedPipelineResult(parsed: ParsedCommand, rawLabel: String) {
        val validation = ActionSecurityPolicy.validate(parsed)
        if (!validation.allowed) {
            val rejectMsg = validation.rejectionReason ?: "Security policy blocked this action."
            coordinatorScope.launch {
                actionExecutor.logPipelineOutcome(
                    rawPrompt = rawLabel,
                    recognizedIntent = parsed.intent,
                    actionType = "BLOCKED",
                    target = parsed.target,
                    agentInvolved = "Permission Manager Agent",
                    permissionStatus = "BLOCKED_BY_POLICY",
                    confirmationStatus = "REJECTED",
                    status = "BLOCKED",
                    spokenResponse = rejectMsg,
                    details = rejectMsg,
                    errorInfo = rejectMsg
                )
            }
            _lastExecutedAction.value = "BLOCKED"
            _lastActionSuccess.value = false
            _currentAiReply.value = rejectMsg
            appendTurn(isUser = false, text = rejectMsg, assistant = _activeAssistant.value, actionType = "BLOCKED")
            voiceManager.setCompanionState(CompanionState.ERROR)
            speakAssistantResponse("Suraksha kaaran se yeh action block kiya gaya hai.")
            return
        }

        if (validation.requiresConfirmation) {
            _pendingConfirmation.value = PendingConfirmationAction(parsed, validation)
            voiceManager.setCompanionState(CompanionState.IDLE)
            return
        }

        executeValidatedAndRespond(parsed, "AUTO_APPROVED")
    }

    private fun executeValidatedAndRespond(
        parsed: ParsedCommand,
        confirmationStatus: String = "AUTO_APPROVED"
    ) {
        coordinatorScope.launch {
            try {
                when (parsed.actionType.uppercase()) {
                    "SWITCH_ASSISTANT" -> {
                        val targetPersona = AssistantPersona.fromId(parsed.target)
                        _lastExecutedAction.value = "SWITCH_ASSISTANT (${targetPersona.displayName})"
                        _lastActionSuccess.value = true
                        actionExecutor.logPipelineOutcome(
                            rawPrompt = parsed.rawPrompt,
                            recognizedIntent = parsed.intent,
                            actionType = "SWITCH_ASSISTANT",
                            target = targetPersona.displayName,
                            agentInvolved = "Dual Assistant Orchestrator",
                            confirmationStatus = confirmationStatus,
                            status = "SUCCESS",
                            spokenResponse = targetPersona.activationBanner,
                            details = "Switched assistant while preserving shared brain & task"
                        )
                        isProcessingCommand = false
                        switchAssistant(target = targetPersona, trailingCommand = parsed.extraData)
                        return@launch
                    }
                    "WAKE_MYRAA" -> {
                        _lastExecutedAction.value = "WAKE_MYRAA"
                        _lastActionSuccess.value = true
                        isProcessingCommand = false
                        handleHeyMyraaWake(parsed.extraData)
                        return@launch
                    }
                    "PAUSE_LISTENING" -> {
                        val res = actionExecutor.executeCommand(parsed, confirmationStatus)
                        _lastExecutedAction.value = res.actionType
                        _lastActionSuccess.value = res.success
                        _currentAiReply.value = parsed.spokenResponse
                        appendTurn(isUser = false, text = parsed.spokenResponse, assistant = _activeAssistant.value, actionType = "PAUSE_LISTENING")
                        pauseListening()
                        speakAssistantResponse(parsed.spokenResponse)
                        return@launch
                    }
                    "RESUME_LISTENING" -> {
                        val res = actionExecutor.executeCommand(parsed, confirmationStatus)
                        _lastExecutedAction.value = res.actionType
                        _lastActionSuccess.value = res.success
                        _currentAiReply.value = parsed.spokenResponse
                        appendTurn(isUser = false, text = parsed.spokenResponse, assistant = _activeAssistant.value, actionType = "RESUME_LISTENING")
                        resumeListening()
                        speakAssistantResponse(parsed.spokenResponse)
                        return@launch
                    }
                    "STOP_AI" -> {
                        actionExecutor.executeCommand(parsed, confirmationStatus)
                        _lastExecutedAction.value = "STOP_AI"
                        _lastActionSuccess.value = true
                        _currentAiReply.value = parsed.spokenResponse
                        appendTurn(isUser = false, text = parsed.spokenResponse, assistant = _activeAssistant.value, actionType = "STOP_AI")
                        speakAssistantResponse(parsed.spokenResponse, onComplete = { stopSession() })
                        return@launch
                    }
                    "LIST_APPS" -> {
                        val res = actionExecutor.executeCommand(parsed, confirmationStatus)
                        _launchableApps.value = actionExecutor.getInstalledLaunchableApps()
                        _showAppsDialog.value = true
                        _lastExecutedAction.value = res.actionType
                        _lastActionSuccess.value = res.success
                        _currentAiReply.value = parsed.spokenResponse
                        appendTurn(isUser = false, text = parsed.spokenResponse, assistant = _activeAssistant.value, actionType = "LIST_APPS")
                        speakAssistantResponse(parsed.spokenResponse)
                        return@launch
                    }
                    "SHOW_HISTORY" -> {
                        actionExecutor.executeCommand(parsed, confirmationStatus)
                        _lastExecutedAction.value = "SHOW_HISTORY"
                        _lastActionSuccess.value = true
                        _navigateToLogsEvent.tryEmit(Unit)
                        ensureMicContinuityAfterTask()
                        return@launch
                    }
                    "BUILD_WEBSITE" -> {
                        val res = actionExecutor.executeCommand(parsed, confirmationStatus)
                        val webPrompt = parsed.target.ifBlank { parsed.rawPrompt }
                        syncExternalTaskProgress(
                            taskType = "BUILD_WEBSITE",
                            title = com.example.webbuilder.WebsiteBuilderManager.deriveTitleFromPrompt(webPrompt),
                            prompt = webPrompt,
                            progressSummary = "Web Studio open; generating responsive website HTML",
                            isInProgress = true
                        )
                        _lastExecutedAction.value = res.actionType
                        _lastActionSuccess.value = res.success
                        _currentAiReply.value = parsed.spokenResponse
                        appendTurn(isUser = false, text = parsed.spokenResponse, assistant = _activeAssistant.value, actionType = "BUILD_WEBSITE")
                        _navigateToWebBuilderEvent.tryEmit(webPrompt)
                        speakAssistantResponse(parsed.spokenResponse)
                        return@launch
                    }
                }

                val result: ExecutionResult = actionExecutor.executeCommand(parsed, confirmationStatus)
                _lastExecutedAction.value = result.actionType
                _lastActionSuccess.value = result.success

                val finalSpeech = when {
                    !result.success -> result.spokenFeedback ?: result.details
                    !result.spokenFeedback.isNullOrBlank() && parsed.actionType != "CHAT" -> result.spokenFeedback
                    else -> parsed.spokenResponse
                }
                val isRapidNavigationGesture = result.success && (
                    parsed.actionType.equals("VOLUME", ignoreCase = true) ||
                        (parsed.actionType.equals("ACCESSIBILITY", ignoreCase = true) &&
                            parsed.target.trim().lowercase() in RAPID_GESTURE_TARGETS)
                    )

                _currentAiReply.value = finalSpeech
                appendTurn(isUser = false, text = finalSpeech, assistant = _activeAssistant.value, actionType = parsed.actionType)

                if (!result.success) {
                    voiceManager.setCompanionState(CompanionState.ERROR)
                }

                if (isRapidNavigationGesture) {
                    coordinatorScope.launch { elevenLabsClient.playQuickAckCue() }
                    ensureMicContinuityAfterTask()
                } else {
                    speakAssistantResponse(finalSpeech)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.e("MyraaCoordinator", "Execution pipeline failed", e)
                fleetManager.recordAgentError("device_action", e.localizedMessage ?: "Execution error")
                _lastExecutedAction.value = parsed.actionType
                _lastActionSuccess.value = false
                _currentAiReply.value = "Action execute karte waqt error aaya: ${e.localizedMessage}"
                voiceManager.setCompanionState(CompanionState.ERROR)
                speakAssistantResponse("Maaf kijiye, action execute nahi ho paaya.")
            }
        }
    }
}
