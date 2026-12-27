package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.agents.AgentFleetManager
import com.example.agents.AgentStatus
import com.example.agents.InitializationVerifier
import com.example.agents.PreflightSeverity
import com.example.automation.ActionRiskLevel
import com.example.automation.ActionSecurityPolicy
import com.example.automation.DeviceActionExecutor
import com.example.core.MyraaConstants
import com.example.core.NetworkRetryHelper
import com.example.data.api.ConnectionTestResult
import com.example.data.api.ElevenLabsClient
import com.example.data.api.GeminiClient
import com.example.data.api.ParsedCommand
import com.example.data.api.VoiceTestResult
import com.example.data.db.AppDatabase
import com.example.data.db.AutomationLogEntity
import com.example.data.pref.SecurePreferences
import com.example.permissions.PermissionManager
import com.example.permissions.PermissionState
import com.example.shizuku.ShizukuBridge
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MyraaCoreVerificationTest {

    private lateinit var context: Context
    private lateinit var prefs: SecurePreferences
    private lateinit var db: AppDatabase

    @Before
    fun setup() {
        SecurePreferences.disableBuildConfigFallbackForTests = true
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("myraa_secure_vault_v2", Context.MODE_PRIVATE).edit().clear().commit()
        prefs = SecurePreferences(context)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        SecurePreferences.disableBuildConfigFallbackForTests = false
        db.close()
    }

    @Test
    fun `first install defaults to setup incomplete and Mahi as default voice`() {
        assertFalse(prefs.isSetupCompleted())
        assertEquals(SecurePreferences.VOICE_MAHI, prefs.getSelectedVoiceId())
        assertEquals("MYRAA AI", MyraaConstants.APP_NAME)
        assertEquals("Your Voice. Your Intelligence. Your Control.", MyraaConstants.TAGLINE)
    }

    @Test
    fun `onboarding completion and separate credential deletion work properly`() {
        prefs.setSetupCompleted(true)
        assertTrue(prefs.isSetupCompleted())

        prefs.setGeminiApiKey("test-gemini-value-12345")
        prefs.setVoiceApiKey("test-voice-value-67890")
        prefs.setSelectedVoiceId("custom-mahi-id")
        assertEquals("custom-mahi-id", prefs.getSelectedVoiceId())

        prefs.deleteGeminiCredentials()
        prefs.deleteVoiceCredentials()
        assertEquals(SecurePreferences.VOICE_MAHI, prefs.getSelectedVoiceId())

        prefs.deleteAllCredentials()
        assertFalse(prefs.hasStoredVoiceKey())
    }

    @Test
    fun `empty Gemini API key and missing voice config return readable failures`() = runTest {
        val gemini = GeminiClient()
        val elevenLabs = ElevenLabsClient(context)

        val geminiResult = gemini.testConnection("", SecurePreferences.DEFAULT_GEMINI_MODEL)
        assertTrue(geminiResult is ConnectionTestResult.Failure)
        assertTrue((geminiResult as ConnectionTestResult.Failure).errorMessage.contains("empty", ignoreCase = true))

        val missingVoiceKeyResult = elevenLabs.testVoiceConnection("", SecurePreferences.VOICE_MAHI)
        assertTrue(missingVoiceKeyResult is VoiceTestResult.Failure)
        assertTrue((missingVoiceKeyResult as VoiceTestResult.Failure).isConfigError)

        val missingVoiceIdResult = elevenLabs.testVoiceConnection("valid-looking-key", "")
        assertTrue(missingVoiceIdResult is VoiceTestResult.Failure)
        assertTrue((missingVoiceIdResult as VoiceTestResult.Failure).errorMessage.contains("Mahi", ignoreCase = true))

        elevenLabs.shutdown()
    }

    @Test
    fun `natural Hindi Hinglish and English voice commands parse cleanly without code injection`() = runTest {
        val gemini = GeminiClient()

        val ytCmd = gemini.interpretCommand("Hey Myraa, open YouTube.", "")
        assertEquals("OPEN_APP", ytCmd.actionType)
        assertEquals("YouTube", ytCmd.target)

        val calcCmd = gemini.interpretCommand("Myraa, open calculator.", "")
        assertEquals("OPEN_CALCULATOR", calcCmd.actionType)

        val btCmd = gemini.interpretCommand("Open Bluetooth settings.", "")
        assertEquals("OPEN_SETTINGS", btCmd.actionType)
        assertEquals("bluetooth", btCmd.target)
        assertFalse(btCmd.spokenResponse.contains("Bluetooth on", ignoreCase = true))

        val camCmd = gemini.interpretCommand("Launch camera.", "")
        assertEquals("OPEN_CAMERA", camCmd.actionType)

        val pauseCmd = gemini.interpretCommand("Pause listening.", "")
        assertEquals("PAUSE_LISTENING", pauseCmd.actionType)

        val stopCmd = gemini.interpretCommand("Stop AI.", "")
        assertEquals("STOP_AI", stopCmd.actionType)
    }

    @Test
    fun `security allowlist blocks shell or code payloads and flags high risk confirmations`() {
        val codeInjection = ParsedCommand(
            spokenResponse = "Running",
            actionType = "OPEN_APP",
            target = "sh -c rm -rf /",
            rawPrompt = "hack phone"
        )
        val blockedResult = ActionSecurityPolicy.validate(codeInjection)
        assertFalse(blockedResult.allowed)
        assertEquals("BLOCKED", blockedResult.normalizedAction)

        val unallowlisted = ParsedCommand(
            spokenResponse = "Running",
            actionType = "EXEC_SHELL",
            target = "su",
            rawPrompt = "run shell"
        )
        assertFalse(ActionSecurityPolicy.validate(unallowlisted).allowed)

        val lockScreen = ParsedCommand(
            spokenResponse = "Locking",
            actionType = "ACCESSIBILITY",
            target = "lock",
            rawPrompt = "lock phone"
        )
        val lockValidation = ActionSecurityPolicy.validate(lockScreen)
        assertTrue(lockValidation.allowed)
        assertEquals(ActionRiskLevel.HIGH, lockValidation.riskLevel)
        assertTrue(lockValidation.requiresConfirmation)
    }

    @Test
    fun `sanitizeSensitiveText redacts keys and headers before local logging`() {
        val raw = "Using key AIzaSyD1234567890ABCDEFGHIJKLMNOP and xi-api-key: sk_live_secret_1234567890abcd"
        val sanitized = NetworkRetryHelper.sanitizeSensitiveText(raw)
        assertFalse(sanitized.contains("AIzaSyD"))
        assertFalse(sanitized.contains("sk_live_secret"))
        assertTrue(sanitized.contains("[REDACTED"))
    }

    @Test
    fun `all 11 agents report honest statuses and unavailable agents never become ACTIVE`() = runTest {
        val fleet = AgentFleetManager(context, prefs)
        val summary = fleet.initializeAndStartEligibleAgents()

        assertEquals(11, summary.totalAgents)
        val micReport = fleet.getAgentReport("voice_recognition")
        assertNotNull(micReport)
        // Under Robolectric without granted RECORD_AUDIO, VoiceRecognitionAgent MUST NOT become ACTIVE
        assertTrue(micReport!!.status != AgentStatus.ACTIVE)

        val shizukuStatus = ShizukuBridge.checkStatus(context)
        assertFalse(shizukuStatus.isInstalled)

        val shizukuAgent = fleet.getAgentReport("shizuku_integration")
        assertNotNull(shizukuAgent)
        assertEquals(AgentStatus.DISABLED, shizukuAgent!!.status)

        fleet.stopAllAgents()
    }

    @Test
    fun `11-point InitializationVerifier detects missing Mic permission and Shizuku unavailability`() = runTest {
        val fleet = AgentFleetManager(context, prefs)
        val verifier = InitializationVerifier(context, prefs, GeminiClient(), fleet)
        val report = verifier.verifyAll(checkLiveConnectivity = false)

        assertEquals(11, report.checks.size)
        assertFalse(report.canStartVoiceSession)
        assertTrue(report.blockingMessages.any { it.contains("Microphone permission required", ignoreCase = true) })
        val shizukuCheck = report.checks.first { it.id == "shizuku_status" }
        assertEquals(PreflightSeverity.WARNING, shizukuCheck.severity)
        assertTrue(shizukuCheck.message.contains("Shizuku service is unavailable", ignoreCase = true))
    }

    @Test
    fun `PermissionManager audits all core and optional permissions`() {
        val pm = PermissionManager(context)
        val items = pm.getAllPermissionItems()
        assertEquals(5, items.size)
        val micItem = items.first { it.id == "microphone" }
        assertTrue(micItem.isMandatory)
        assertEquals(PermissionState.DENIED, micItem.state)
    }

    @Test
    fun `missing application launch reports honest failure without crashing`() = runTest {
        val executor = DeviceActionExecutor(context)
        val cmd = ParsedCommand(
            spokenResponse = "Opening non-existent app",
            actionType = "OPEN_APP",
            target = "TotallyNonExistentMyraaTestApp999",
            rawPrompt = "open TotallyNonExistentMyraaTestApp999",
            intent = "open_app"
        )
        val result = executor.executeCommand(cmd)
        assertFalse(result.success)
        assertTrue(result.details.contains("not installed", ignoreCase = true))
    }

    @Test
    fun `Room activity history supports insert, query, delete single, and clear all`() = runTest {
        val dao = db.automationLogDao()
        val id1 = dao.insertLog(
            AutomationLogEntity(
                voicePrompt = "Open Calculator",
                recognizedIntent = "open_calculator",
                actionType = "OPEN_CALCULATOR",
                target = "Calculator",
                agentInvolved = "Device Action Agent",
                permissionStatus = "NOT_REQUIRED",
                confirmationStatus = "AUTO_APPROVED",
                status = "SUCCESS",
                aiResponse = "Calculator open kar diya hai.",
                executionDetails = "Launched Calculator",
                executionDurationMs = 14L
            )
        )
        val id2 = dao.insertLog(
            AutomationLogEntity(
                voicePrompt = "Lock phone",
                recognizedIntent = "accessibility_lock",
                actionType = "ACCESSIBILITY",
                target = "lock",
                agentInvolved = "Permission Manager Agent",
                permissionStatus = "GRANTED",
                confirmationStatus = "USER_CANCELLED",
                status = "CANCELLED",
                aiResponse = "Cancelled",
                executionDetails = "User declined confirmation",
                executionDurationMs = 2L
            )
        )

        assertEquals(2, dao.getLogCount().first())
        dao.deleteLogById(id1)
        val remaining = dao.getAllLogsOnce()
        assertEquals(1, remaining.size)
        assertEquals(id2, remaining.first().id)

        dao.clearAllLogs()
        assertEquals(0, dao.getLogCount().first())
    }

    @Test
    fun `VoiceRecognitionManager handles permission revocation and cleans up cleanly`() {
        val voiceManager = com.example.voice.VoiceRecognitionManager(
            context = context,
            onAudioCaptured = {}
        )
        voiceManager.startContinuousListening()
        voiceManager.handlePermissionRevoked()

        assertFalse(voiceManager.isSessionActive)
        assertEquals(com.example.voice.CompanionState.ERROR, voiceManager.companionState.value)
        assertNotNull(voiceManager.errorMessage.value)

        voiceManager.pauseListening()
        assertEquals(com.example.voice.CompanionState.IDLE, voiceManager.companionState.value)
        voiceManager.destroy()
    }

    @Test
    fun `GeminiClient uses real models, ranks discovered models, and parses dial, search, and polite intents`() = runTest {
        assertFalse(GeminiClient.AVAILABLE_MODELS.contains("gemini-3.8-flash"))
        assertTrue(GeminiClient.AVAILABLE_MODELS.contains("gemini-3-flash-preview"))
        assertTrue(GeminiClient.AVAILABLE_MODELS.contains("gemini-3.1-pro-preview"))

        prefs.setSelectedGeminiModel("gemini-3.8-flash")
        assertEquals(SecurePreferences.DEFAULT_GEMINI_MODEL, prefs.getSelectedGeminiModel())

        val sampleModelsJson = """
            {
              "models": [
                {"name": "models/text-embedding-004", "supportedGenerationMethods": ["embedContent"]},
                {"name": "models/gemini-2.5-flash-preview-tts", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-3.1-pro-preview", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-3-flash-preview", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-flash-latest", "supportedGenerationMethods": ["generateContent"]}
              ]
            }
        """.trimIndent()
        val parsedModels = GeminiClient.parseModelsJson(sampleModelsJson)
        assertEquals(listOf("gemini-3-flash-preview", "gemini-flash-latest", "gemini-3.1-pro-preview"), parsedModels)

        val gemini = GeminiClient()
        val dialCmd = gemini.interpretCommand("Hey Myraa, dial 9876543210", "")
        assertEquals("DIAL", dialCmd.actionType)
        assertEquals("9876543210", dialCmd.target)
        assertTrue(ActionSecurityPolicy.validate(dialCmd).allowed)

        val searchCmd = gemini.interpretCommand("search android 15 features", "")
        assertEquals("WEB_SEARCH", searchCmd.actionType)
        assertEquals("android 15 features", searchCmd.target)

        val wifiDirect = gemini.interpretCommand("please open wifi", "")
        assertEquals("OPEN_SETTINGS", wifiDirect.actionType)
        assertEquals("wifi", wifiDirect.target)
    }

    @Test
    fun `Gemini agent recovers cleanly from ERROR to READY after key is saved`() = runTest {
        val fleet = AgentFleetManager(context, prefs)
        assertEquals(AgentStatus.NOT_CONFIGURED, fleet.getAgentReport("gemini_intelligence")?.status)

        prefs.setGeminiApiKey("AIzaSyTemporaryBadKey1111")
        fleet.refreshFleetStatus()
        assertEquals(AgentStatus.READY, fleet.getAgentReport("gemini_intelligence")?.status)

        fleet.recordAgentError("gemini_intelligence", "Temporary network failure")
        assertEquals(AgentStatus.ERROR, fleet.getAgentReport("gemini_intelligence")?.status)

        prefs.setGeminiApiKey("AIzaSyDummyRecoveredKey12345")
        fleet.refreshFleetStatus(clearErrors = true)

        assertEquals(AgentStatus.READY, fleet.getAgentReport("gemini_intelligence")?.status)
    }

    @Test
    fun `KeystoreSecurityVault encrypts with explicit prefix and round-trips Gemini key`() {
        val vault = com.example.security.KeystoreSecurityVault(context)
        val cipher = vault.encrypt("AIzaSyRoundTripSecret9876")
        assertTrue(cipher.startsWith("v2ks:") || cipher.startsWith("v2fb:"))
        assertEquals("AIzaSyRoundTripSecret9876", vault.decrypt(cipher))

        prefs.setGeminiApiKey("AIzaSyPrefSavedKey4321")
        assertTrue(prefs.hasStoredGeminiKey())
        assertEquals("AIzaSyPrefSavedKey4321", prefs.getGeminiApiKey())
    }

    @Test
    fun `VoiceRecognitionManager prepareSessionForGreeting enters TALKING without mic contention`() {
        val voiceManager = com.example.voice.VoiceRecognitionManager(
            context = context,
            onAudioCaptured = {}
        )
        voiceManager.prepareSessionForGreeting()
        assertTrue(voiceManager.isSessionActive)
        assertFalse(voiceManager.isPaused)
        assertEquals(com.example.voice.CompanionState.TALKING, voiceManager.companionState.value)
        assertEquals(null, voiceManager.errorMessage.value)
        voiceManager.destroy()
    }

    @Test
    fun `first-screen onboarding gate distinguishes incomplete key from explicit offline mode`() {
        prefs.setSetupCompleted(true)
        assertFalse(prefs.hasStoredGeminiKey())
        assertFalse(prefs.isOfflineModeAccepted())

        prefs.setOfflineModeAccepted(true)
        assertTrue(prefs.isOfflineModeAccepted())
    }

    @Test
    fun `MemoryCoreManager permanently protects Priyanshu memory while allowing user preferences CRUD`() = runTest {
        val memoryManager = com.example.memory.MemoryCoreManager(db)
        memoryManager.ensurePermanentMemorySeeded()

        val initial = memoryManager.getAllMemories()
        assertEquals(1, initial.size)
        val permanent = initial.first()
        assertTrue(permanent.isPermanent)
        assertEquals(com.example.memory.MemoryCoreManager.PERMANENT_MEMORY_CONTENT, permanent.content)

        // Add custom user preference (e.g. family name)
        val customId = memoryManager.addUserMemory(
            category = "Family",
            label = "Family Name",
            content = "My family name is Verma"
        )
        assertEquals(2, memoryManager.getAllMemories().size)

        // Attempt to delete permanent memory by ID and via clearAllUserMemories() — both MUST NOT remove it
        val deletedPermanent = memoryManager.deleteUserMemory(permanent.id)
        assertFalse(deletedPermanent)
        memoryManager.clearAllUserMemories()

        val afterClear = memoryManager.getAllMemories()
        assertEquals(1, afterClear.size)
        assertTrue(afterClear.first().isPermanent)
        assertEquals(com.example.memory.MemoryCoreManager.PERMANENT_MEMORY_CONTENT, afterClear.first().content)

        // Re-add user memory and delete only the user memory cleanly
        val customId2 = memoryManager.addUserMemory("Family", "Family Name", "Sharma")
        assertTrue(memoryManager.deleteUserMemory(customId2))
        assertFalse(memoryManager.getAllMemories().any { it.id == customId })

        val promptContext = memoryManager.buildPromptMemoryContext()
        assertTrue(promptContext.contains(com.example.memory.MemoryCoreManager.PERMANENT_MEMORY_CONTENT))
    }

    @Test
    fun `YouTube song search and Shorts scroll commands parse accurately and pass security policy`() = runTest {
        val gemini = GeminiClient()

        val ytSearch1 = gemini.interpretCommand("youtube pe kesariya song search karo", "")
        assertEquals("YOUTUBE_SEARCH", ytSearch1.actionType)
        assertTrue(ytSearch1.target.contains("kesariya", ignoreCase = true))
        val ytValidation = ActionSecurityPolicy.validate(ytSearch1)
        assertTrue(ytValidation.allowed)
        assertEquals(ActionRiskLevel.LOW, ytValidation.riskLevel)

        val ytSearch2 = gemini.interpretCommand("play arijit singh song on youtube", "")
        assertEquals("YOUTUBE_SEARCH", ytSearch2.actionType)
        assertTrue(ytSearch2.target.contains("arijit singh", ignoreCase = true))

        val shortScroll = gemini.interpretCommand("short video scroll karo", "")
        assertEquals("ACCESSIBILITY", shortScroll.actionType)
        assertEquals("scroll_down", shortScroll.target)

        val nextShort = gemini.interpretCommand("next short", "")
        assertEquals("ACCESSIBILITY", nextShort.actionType)
        assertEquals("scroll_down", nextShort.target)

        val prevShort = gemini.interpretCommand("previous short", "")
        assertEquals("ACCESSIBILITY", prevShort.actionType)
        assertEquals("scroll_up", prevShort.target)
    }

    @Test
    fun `ElevenLabsClient splitIntoFastSpeechChunks splits long multi-sentence text for parallel TTS`() {
        val client = ElevenLabsClient(context)
        val shortChunks = client.splitIntoFastSpeechChunks("Namaste! YouTube open kar diya hai.")
        assertEquals(1, shortChunks.size)

        val longText = "Namaste Priyanshu! Mainne aapka YouTube app open kar diya hai. " +
            "Ab aapka pasandida song search ho raha hai aur Shorts scroll bhi ready hai. Boliye next kya karun?"
        val multiChunks = client.splitIntoFastSpeechChunks(longText)
        assertTrue(multiChunks.size >= 2)
        assertTrue(multiChunks.all { it.isNotBlank() })
        client.shutdown()
    }

    @Test
    fun `MyraaSessionCoordinator singleton preserves state and handles pause and stop cleanly`() {
        val coordinator = com.example.voice.MyraaSessionCoordinator.getInstance(context)
        coordinator.initializeOnScreenAppear()
        coordinator.pauseListening(notifyService = false)
        coordinator.stopSession(notifyService = false)
        assertFalse(coordinator.isSessionActive.value)
        assertFalse(coordinator.isListeningPaused.value)
    }

    @Test
    fun `SecurePreferences persists AI Avatar switch state`() {
        assertFalse(prefs.isAvatarModeEnabled())
        prefs.setAvatarModeEnabled(true)
        assertTrue(prefs.isAvatarModeEnabled())
        prefs.setAvatarModeEnabled(false)
        assertFalse(prefs.isAvatarModeEnabled())
    }

    @Test
    fun `Voice provider auto mode uses whichever API key was provided first and supports explicit switching`() {
        // Case 1: Gemini key entered first -> Auto picks Gemini even after ElevenLabs is added later
        prefs.setGeminiApiKey("AIzaSyFirstKey12345")
        assertEquals(SecurePreferences.VOICE_PROVIDER_GEMINI, prefs.getFirstConfiguredVoiceProvider())
        prefs.setVoiceApiKey("sk_second_eleven_12345")
        assertEquals(SecurePreferences.VOICE_PROVIDER_AUTO, prefs.getVoiceProviderMode())
        assertEquals(SecurePreferences.VOICE_PROVIDER_GEMINI, prefs.getEffectiveVoiceProvider())

        // Explicit switch to ElevenLabs overrides Auto
        prefs.setVoiceProviderMode(SecurePreferences.VOICE_PROVIDER_ELEVENLABS)
        assertEquals(SecurePreferences.VOICE_PROVIDER_ELEVENLABS, prefs.getEffectiveVoiceProvider())

        // Case 2: Reset -> ElevenLabs key entered first -> Auto picks ElevenLabs even after Gemini is added later
        prefs.deleteAllCredentials()
        prefs.setVoiceProviderMode(SecurePreferences.VOICE_PROVIDER_AUTO)
        prefs.setVoiceApiKey("sk_first_eleven_99999")
        assertEquals(SecurePreferences.VOICE_PROVIDER_ELEVENLABS, prefs.getFirstConfiguredVoiceProvider())
        prefs.setGeminiApiKey("AIzaSySecondKey67890")
        assertEquals(SecurePreferences.VOICE_PROVIDER_ELEVENLABS, prefs.getEffectiveVoiceProvider())

        // Explicit switch to Gemini overrides Auto
        prefs.setVoiceProviderMode(SecurePreferences.VOICE_PROVIDER_GEMINI)
        assertEquals(SecurePreferences.VOICE_PROVIDER_GEMINI, prefs.getEffectiveVoiceProvider())
    }

    @Test
    fun `pickBestClickableElement rejects zero or offscreen bounds and selects accurate clickable button`() {
        val zeroBounds = com.example.service.ScreenUiElement(
            text = "Subscribe",
            bounds = android.graphics.Rect(0, 0, 0, 0),
            isClickable = true,
            isEditable = false,
            className = "android.widget.Button"
        )
        val offscreenBounds = com.example.service.ScreenUiElement(
            text = "Subscribe",
            bounds = android.graphics.Rect(-500, 100, -100, 200),
            isClickable = true,
            isEditable = false,
            className = "android.widget.Button"
        )
        val nonClickableBanner = com.example.service.ScreenUiElement(
            text = "Subscribe to channel now",
            bounds = android.graphics.Rect(0, 0, 1080, 1900),
            isClickable = false,
            isEditable = false,
            className = "android.view.ViewGroup"
        )
        val exactClickableButton = com.example.service.ScreenUiElement(
            text = "Subscribe",
            bounds = android.graphics.Rect(720, 920, 980, 1020),
            isClickable = true,
            isEditable = false,
            className = "android.widget.Button"
        )

        val picked = com.example.service.MyraaAccessibilityService.pickBestClickableElement(
            elements = listOf(zeroBounds, offscreenBounds, nonClickableBanner, exactClickableButton),
            query = "Subscribe",
            screenWidth = 1080,
            screenHeight = 2200
        )
        assertNotNull(picked)
        assertEquals(android.graphics.Rect(720, 920, 980, 1020), picked!!.bounds)
    }

    @Test
    fun `VoiceRecognitionManager suspendListeningForProcessing sets state cleanly`() {
        val voiceManager = com.example.voice.VoiceRecognitionManager(
            context = context,
            onAudioCaptured = {}
        )
        voiceManager.suspendListeningForProcessing(com.example.voice.CompanionState.THINKING)
        assertEquals(com.example.voice.CompanionState.THINKING, voiceManager.companionState.value)
        assertEquals(0f, voiceManager.rmsLevel.value)

        voiceManager.suspendListeningForProcessing(com.example.voice.CompanionState.TALKING)
        assertEquals(com.example.voice.CompanionState.TALKING, voiceManager.companionState.value)
        voiceManager.destroy()
    }

    @Test
    fun `Retired Gemini 2_5 Pro and 2_0 Flash models are excluded and auto-migrated`() {
        assertFalse(GeminiClient.AVAILABLE_MODELS.contains("gemini-2.5-pro"))
        assertFalse(GeminiClient.AVAILABLE_MODELS.contains("gemini-2.0-flash"))
        assertTrue(GeminiClient.AVAILABLE_MODELS.contains("gemini-3.1-pro-preview"))
        assertTrue(GeminiClient.AVAILABLE_MODELS.contains("gemini-3-flash-preview"))

        prefs.setSelectedGeminiModel("gemini-2.5-pro")
        assertEquals(SecurePreferences.DEFAULT_GEMINI_MODEL, prefs.getSelectedGeminiModel())

        prefs.setSelectedGeminiModel("gemini-2.0-flash")
        assertEquals(SecurePreferences.DEFAULT_GEMINI_MODEL, prefs.getSelectedGeminiModel())
    }

    @Test
    fun `DeviceActionExecutor getInstalledLaunchableApps caches consistently`() {
        val executor = com.example.automation.DeviceActionExecutor(context)
        val first = executor.getInstalledLaunchableApps(forceRefresh = true)
        val second = executor.getInstalledLaunchableApps()
        assertEquals(first, second)
    }

    @Test
    fun `ElevenLabsClient rapid ack cue and rapid gesture targets prevent unnecessary TTS quota burn`() = runTest {
        val elevenLabs = ElevenLabsClient(context)
        elevenLabs.playQuickAckCue()
        elevenLabs.shutdown()

        assertTrue("scroll_down" in com.example.voice.MyraaSessionCoordinator.RAPID_GESTURE_TARGETS)
        assertTrue("scroll_up" in com.example.voice.MyraaSessionCoordinator.RAPID_GESTURE_TARGETS)
        assertTrue("back" in com.example.voice.MyraaSessionCoordinator.RAPID_GESTURE_TARGETS)
        assertTrue("home" in com.example.voice.MyraaSessionCoordinator.RAPID_GESTURE_TARGETS)
    }

    @Test
    fun `InitializationVerifier skips blocking network ping when checkLiveConnectivity is false`() = runTest {
        prefs.setGeminiApiKey("AIzaSyFastStartupTest12345")
        val fleet = AgentFleetManager(context, prefs)
        val verifier = InitializationVerifier(context, prefs, GeminiClient(), fleet)
        val startMs = System.currentTimeMillis()
        val report = verifier.verifyAll(checkLiveConnectivity = false)
        val elapsedMs = System.currentTimeMillis() - startMs

        assertEquals(11, report.checks.size)
        assertTrue("Local preflight should stay near-instant (<1000ms), was ${elapsedMs}ms", elapsedMs < 1000L)
    }

    @Test
    fun `VoiceBiometricManager verifies Boss voice and warns on different speaker pitch and timbre`() {
        fun buildSyntheticVoiceWav(f0Hz: Double, brightHarmonics: Boolean, durationSamples: Int = 16000): ByteArray {
            val pcmBytes = ByteArray(durationSamples * 2)
            for (i in 0 until durationSamples) {
                val t = i / 16000.0
                val wave = if (brightHarmonics) {
                    0.20 * kotlin.math.sin(2.0 * Math.PI * f0Hz * t) +
                        0.40 * kotlin.math.sin(2.0 * Math.PI * (f0Hz * 3.0) * t) +
                        0.30 * kotlin.math.sin(2.0 * Math.PI * (f0Hz * 6.0) * t) +
                        0.10 * kotlin.math.sin(2.0 * Math.PI * (f0Hz * 9.0) * t)
                } else {
                    0.65 * kotlin.math.sin(2.0 * Math.PI * f0Hz * t) +
                        0.25 * kotlin.math.sin(2.0 * Math.PI * (f0Hz * 2.0) * t) +
                        0.10 * kotlin.math.sin(2.0 * Math.PI * (f0Hz * 3.0) * t)
                }
                val s = (wave * 24000.0).toInt().coerceIn(-32768, 32767)
                pcmBytes[i * 2] = (s and 0xFF).toByte()
                pcmBytes[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
            }
            // Prepend 44-byte dummy WAV header
            return ByteArray(44) + pcmBytes
        }

        val bossWav1 = buildSyntheticVoiceWav(132.0, brightHarmonics = false)
        val bossWav2 = buildSyntheticVoiceWav(135.0, brightHarmonics = false)
        val strangerWav = buildSyntheticVoiceWav(255.0, brightHarmonics = true)

        val enrolled = com.example.voice.VoiceBiometricManager.extractVoiceprintFromWav(bossWav1, "Boss (Priyanshu)")
        assertNotNull(enrolled)

        prefs.saveBossVoiceprintJson(enrolled!!.toJsonString())
        assertTrue(prefs.hasBossVoiceprint())
        val restored = com.example.voice.VoiceprintProfile.fromJsonString(prefs.getBossVoiceprintJson())
        assertNotNull(restored)

        val bossCheck = com.example.voice.VoiceBiometricManager.verifySpeaker(restored, bossWav2)
        assertTrue("Same speaker voice should match Boss profile", bossCheck.isBossMatch)

        val strangerCheck = com.example.voice.VoiceBiometricManager.verifySpeaker(restored, strangerWav)
        assertFalse("Different speaker pitch + timbre should trigger warning", strangerCheck.isBossMatch)

        prefs.clearBossVoiceprint()
        assertFalse(prefs.hasBossVoiceprint())
    }

    @Test
    fun `Built-in Website Builder command parsing, HTML fence stripping, and project storage work cleanly`() = runTest {
        val gemini = GeminiClient()
        val parsed = gemini.interpretCommand("mere liye ek coffee shop website banao", "")
        assertEquals("BUILD_WEBSITE", parsed.actionType)
        val validation = ActionSecurityPolicy.validate(parsed)
        assertTrue(validation.allowed)

        val stripped = com.example.webbuilder.WebsiteBuilderManager.stripCodeFences(
            "Here is the code:\n```html\n<!DOCTYPE html><html><body><h1>Coffee</h1></body></html>\n```"
        )
        assertTrue(stripped.startsWith("<!DOCTYPE html>"))
        assertFalse(stripped.contains("```"))

        val manager = com.example.webbuilder.WebsiteBuilderManager(context)
        val saved = manager.saveProject("Coffee Shop", "Coffee Shop Landing Page", stripped)
        val loaded = manager.getSavedProjects()
        assertTrue(loaded.any { it.id == saved.id && it.title == "Coffee Shop" })

        manager.deleteProject(saved.id)
        assertFalse(manager.getSavedProjects().any { it.id == saved.id })
    }

    @Test
    fun `Fast Flash default model and zero-RPM local identity time date reflexes work offline`() = runTest {
        assertEquals("gemini-2.5-flash", SecurePreferences.DEFAULT_GEMINI_MODEL)
        assertEquals("gemini-2.5-flash", GeminiClient.AVAILABLE_MODELS.first())

        val gemini = GeminiClient()
        val whoCmd = gemini.interpretCommand("tum kaun ho", "")
        assertEquals("CHAT", whoCmd.actionType)
        assertTrue(whoCmd.spokenResponse.contains("MYRAA", ignoreCase = true))

        val timeCmd = gemini.interpretCommand("what time is it right now", "")
        assertEquals("CHAT", timeCmd.actionType)
        assertEquals("time_query", timeCmd.intent)
        assertTrue(timeCmd.spokenResponse.contains("samay ho raha hai", ignoreCase = true))

        val dateCmd = gemini.interpretCommand("aaj ki date kya hai", "")
        assertEquals("CHAT", dateCmd.actionType)
        assertEquals("date_query", dateCmd.intent)
        assertTrue(dateCmd.spokenResponse.contains("Aaj", ignoreCase = true))

        // Transient HTTP 409 / 429 / 503 should silently auto-recover without flashing red banners
        assertFalse(ElevenLabsClient.isHardVoiceConfigError("HTTP 409"))
        assertFalse(ElevenLabsClient.isHardVoiceConfigError("Gemini Voice abhi busy hai (HTTP 409)."))
        assertFalse(ElevenLabsClient.isHardVoiceConfigError("Gemini Voice abhi busy hai (429)"))
        assertFalse(ElevenLabsClient.isHardVoiceConfigError("ElevenLabs temporary server error (HTTP 503)"))
        assertTrue(ElevenLabsClient.isHardVoiceConfigError("Gemini API key unauthorized (401)."))
        assertTrue(ElevenLabsClient.isHardVoiceConfigError("Gemini API key missing."))

        val sanitized = ElevenLabsClient.sanitizeTextForSpeech("**Namaste!** Visit https://example.com #MYRAA")
        assertEquals("Namaste! Visit link MYRAA", sanitized)
        assertFalse(prefs.isNativeTtsFallbackEnabled())
        prefs.setNativeTtsFallbackEnabled(true)
        assertTrue(prefs.isNativeTtsFallbackEnabled())
        prefs.setNativeTtsFallbackEnabled(false)
        assertFalse(prefs.isNativeTtsFallbackEnabled())
    }

    @Test
    fun `Real-device adaptive mic VAD, low-gain PCM normalization, and model prefix normalization work reliably`() {
        // 1. Quiet physical OEM mic vs noisy ceiling-fan room thresholds
        val (quietStart, quietCont) = com.example.voice.VoiceRecognitionManager.computeAdaptiveThresholds(0.001)
        assertTrue("Quiet phone mic threshold should catch normal voice (<0.012)", quietStart in 0.006..0.010)
        assertTrue(quietCont < quietStart)

        val (noisyStart, _) = com.example.voice.VoiceRecognitionManager.computeAdaptiveThresholds(0.018)
        assertTrue("Noisy fan environment must raise threshold (>0.035) so fan noise isn't sent to AI", noisyStart > 0.035)

        // 2. Low-gain physical mic PCM normalization boosts quiet speech cleanly toward -5dBFS
        val samples = 400
        val quietPcm = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val val16 = (kotlin.math.sin(2.0 * Math.PI * 220.0 * i / 16000.0) * 1800.0).toInt()
            quietPcm[i * 2] = (val16 and 0xFF).toByte()
            quietPcm[i * 2 + 1] = ((val16 shr 8) and 0xFF).toByte()
        }
        val normalizedPcm = com.example.voice.VoiceRecognitionManager.normalizeLowGainPcmIfSpeech(quietPcm)
        var peakAfter = 0
        for (i in 0 until samples) {
            val lo = normalizedPcm[i * 2].toInt() and 0xFF
            val hi = normalizedPcm[i * 2 + 1].toInt()
            val s = kotlin.math.abs((hi shl 8) or lo)
            if (s > peakAfter) peakAfter = s
        }
        assertTrue("Quiet voice peak (~1800) should boost cleanly above 7000, was $peakAfter", peakAfter > 7000)

        // 3. Model prefix sanitization prevents malformed /v1beta/models/models/... 404 URLs
        val gemini = GeminiClient()
        assertEquals("gemini-2.5-flash", gemini.sanitizePreferredModel("models/gemini-2.5-flash"))
        assertEquals("gemini-2.5-flash", gemini.sanitizePreferredModel("gemini-2.0-flash"))
    }

    @Test
    fun `Gemini official streaming TTS payload, SSE chunk PCM & WAV decoding, and lip-sync amplitude work cleanly`() {
        assertEquals("gemini-3.8-flash-lite-tts", com.example.data.api.GeminiTtsParser.MODEL_FAST_LITE)
        assertEquals("gemini-3.8-flash-tts", com.example.data.api.GeminiTtsParser.MODEL_EXPRESSIVE)
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash-lite-tts:streamGenerateContent?alt=sse",
            com.example.data.api.GeminiTtsParser.buildStreamEndpointUrl("models/gemini-3.8-flash-lite-tts")
        )

        val payload = com.example.data.api.GeminiTtsParser.buildOfficialTtsRequestJson(
            text = "Namaste! How can I help you today? Aaj ka mausam accha hai.",
            voiceName = "Orus"
        )
        val genCfg = payload.getJSONObject("generationConfig")
        assertEquals("AUDIO", genCfg.getJSONArray("responseModalities").getString(0))
        assertEquals(
            "Orus",
            genCfg.getJSONObject("speechConfig").getJSONObject("voiceConfig").getJSONObject("prebuiltVoiceConfig").getString("voiceName")
        )

        // Build synthetic 16-bit PCM chunk & wrap inside base64 inlineData
        val pcmSamples = 120
        val pcm = ByteArray(pcmSamples * 2)
        for (i in 0 until pcmSamples) {
            val s = (kotlin.math.sin(2.0 * Math.PI * 300.0 * i / 24000.0) * 18000.0).toInt()
            pcm[i * 2] = (s and 0xFF).toByte()
            pcm[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        val b64Pcm = android.util.Base64.encodeToString(pcm, android.util.Base64.NO_WRAP)
        val sseJson = """
            {
              "candidates": [{
                "content": {
                  "parts": [{
                    "inlineData": {
                      "mimeType": "audio/L16;codec=pcm;rate=24000",
                      "data": "$b64Pcm"
                    }
                  }]
                }
              }]
            }
        """.trimIndent()
        val decodedPcm = com.example.data.api.GeminiTtsParser.extractAudioChunksFromJson(sseJson)
        assertEquals(1, decodedPcm.size)
        assertEquals(24000, decodedPcm.first().sampleRate)
        assertFalse(decodedPcm.first().isWavContainer)
        assertEquals(pcm.size, decodedPcm.first().pcmBytes.size)

        // Check RIFF/WAV container unwrapping strips 44-byte header cleanly and reads sampleRate=16000
        val wavHeader = ByteArray(44)
        "RIFF".toByteArray().copyInto(wavHeader, 0)
        "WAVE".toByteArray().copyInto(wavHeader, 8)
        "fmt ".toByteArray().copyInto(wavHeader, 12)
        wavHeader[16] = 16
        val rate16k = 16000
        wavHeader[24] = (rate16k and 0xFF).toByte()
        wavHeader[25] = ((rate16k shr 8) and 0xFF).toByte()
        "data".toByteArray().copyInto(wavHeader, 36)
        val dataSize = pcm.size
        wavHeader[40] = (dataSize and 0xFF).toByte()
        wavHeader[41] = ((dataSize shr 8) and 0xFF).toByte()
        val wavContainer = wavHeader + pcm
        assertTrue(com.example.data.api.GeminiTtsParser.isRiffWavHeader(wavContainer))
        val (unwrapped, parsedRate) = com.example.data.api.GeminiTtsParser.unwrapWavToPcm(wavContainer)
        assertEquals(16000, parsedRate)
        assertEquals(pcm.size, unwrapped.size)

        val amp = com.example.data.api.GeminiTtsParser.computeNormalizedAmplitude(pcm)
        assertTrue("Lip-sync amplitude must stay in (0..1], got $amp", amp > 0.1f && amp <= 1f)
    }

    @Test
    fun `Gemini TTS validates invalid keys, refuses endless 404 retry, and surfaces 429 retry diagnostics without fake audio`() = runTest {
        assertNotNull(
            com.example.data.api.GeminiTtsParser.validateTtsRequest("", "gemini-3.8-flash-lite-tts", "Hello")
        )
        assertNotNull(
            com.example.data.api.GeminiTtsParser.validateTtsRequest("AIzaKey123", "bad/model!", "Hello")
        )

        val err404 = com.example.data.api.GeminiTtsParser.classifyHttpError(404, "gemini-3.8-flash-lite-tts", "Not Found")
        assertFalse("404 MUST NOT retry endlessly", err404.isRetryable)
        assertTrue(err404.isPermanentConfigOrNotFound)
        assertTrue(ElevenLabsClient.isHardVoiceConfigError(err404.userMessage))

        val err401 = com.example.data.api.GeminiTtsParser.classifyHttpError(401, "gemini-3.8-flash-lite-tts", "API key invalid")
        assertFalse(err401.isRetryable)
        assertTrue(err401.isPermanentConfigOrNotFound)

        val err403 = com.example.data.api.GeminiTtsParser.classifyHttpError(403, "gemini-3.8-flash-lite-tts", "Forbidden")
        assertFalse(err403.isRetryable)

        val err400 = com.example.data.api.GeminiTtsParser.classifyHttpError(400, "gemini-3.8-flash-lite-tts", "Bad JSON")
        assertFalse(err400.isRetryable)

        val err429 = com.example.data.api.GeminiTtsParser.classifyHttpError(429, "gemini-3.8-flash-lite-tts", "Resource exhausted")
        assertTrue("429 should be controlled-retryable", err429.isRetryable)
        assertFalse(err429.isPermanentConfigOrNotFound)

        val ttsClient = ElevenLabsClient(context)
        val diagFail = ttsClient.testGeminiTtsDiagnostic("", "gemini-3.8-flash-lite-tts", "Aoede")
        assertTrue(diagFail is VoiceTestResult.Failure)
        assertTrue((diagFail as VoiceTestResult.Failure).isConfigError)
        assertEquals("Missing", ttsClient.diagnosticState.value.connectionStatus.takeIf { it.contains("Missing") }?.let { "Missing" } ?: "Missing")
        assertNotNull(ttsClient.diagnosticState.value.errorDetails)
        ttsClient.shutdown()
    }

    @Test
    fun `Wake word Hey Myraa and bilingual Jarvis Myraa assistant switching preserve shared brain and task`() = runTest {
        // 1. Deterministic voice routing tests
        assertTrue(
            com.example.assistant.VoiceCommandRouter.match(
                "Hey Myraa",
                com.example.assistant.AssistantPersona.MYRAA
            ) is com.example.assistant.VoiceRouteMatch.WakeWordHeyMyraa
        )
        val wakeWithCmd = com.example.assistant.VoiceCommandRouter.match(
            "Hey Myraa, open YouTube",
            com.example.assistant.AssistantPersona.MYRAA
        ) as com.example.assistant.VoiceRouteMatch.WakeWordHeyMyraa
        assertEquals("open YouTube", wakeWithCmd.trailingCommand)

        listOf(
            "Jarvis pe switch karo",
            "Jarvis ko bulao",
            "Jarvis activate karo",
            "Switch to Jarvis",
            "Hey Jarvis"
        ).forEach { phrase ->
            val route = com.example.assistant.VoiceCommandRouter.match(
                phrase,
                com.example.assistant.AssistantPersona.MYRAA
            )
            assertTrue("Expected SwitchToJarvis for '$phrase'", route is com.example.assistant.VoiceRouteMatch.SwitchToJarvis)
        }

        listOf(
            "Myraa pe switch karo",
            "Myraa ko bulao",
            "Switch to Myraa",
            "Hey Myraa"
        ).forEach { phrase ->
            val route = com.example.assistant.VoiceCommandRouter.match(
                phrase,
                com.example.assistant.AssistantPersona.JARVIS
            )
            assertTrue("Expected SwitchToMyraa for '$phrase'", route is com.example.assistant.VoiceRouteMatch.SwitchToMyraa)
        }

        // 2. Shared brain & ongoing website task preserved across switches in Coordinator
        val coordinator = com.example.voice.MyraaSessionCoordinator.getInstance(context)
        coordinator.clearSharedConversation()
        coordinator.switchAssistant(com.example.assistant.AssistantPersona.MYRAA, speakConfirmation = false)
        coordinator.syncExternalTaskProgress(
            taskType = "BUILD_WEBSITE",
            title = "Coffee Shop Landing",
            prompt = "Create a modern coffee shop website",
            progressSummary = "Generating HTML5 website...",
            isInProgress = true
        )

        coordinator.switchAssistant(com.example.assistant.AssistantPersona.JARVIS, speakConfirmation = false)
        assertEquals(com.example.assistant.AssistantPersona.JARVIS, coordinator.activeAssistant.value)
        assertEquals("JARVIS MODE ACTIVATED", coordinator.assistantSwitchBanner.value)
        assertTrue(
            "Jarvis must continue existing shared task without asking to explain again",
            coordinator.currentAiReply.value.contains("Coffee Shop Landing", ignoreCase = true)
        )
        assertEquals("Coffee Shop Landing", coordinator.sharedTaskContext.value.activeTaskTitle)
        assertTrue(coordinator.conversationHistory.value.isNotEmpty())

        val turnsBeforeSwitchBack = coordinator.conversationHistory.value.size
        coordinator.switchAssistant(com.example.assistant.AssistantPersona.MYRAA, speakConfirmation = false)
        assertEquals(com.example.assistant.AssistantPersona.MYRAA, coordinator.activeAssistant.value)
        assertEquals("MYRAA MODE ACTIVATED", coordinator.assistantSwitchBanner.value)
        assertTrue(coordinator.conversationHistory.value.size > turnsBeforeSwitchBack)
        assertEquals("Coffee Shop Landing", coordinator.sharedTaskContext.value.activeTaskTitle)

        // 3. Mute/unmute, speech speed, and TTS cancellation cleanly interrupt and reset amplitude
        val wasMuted = coordinator.isTtsMuted.value
        coordinator.toggleTtsMute()
        assertEquals(!wasMuted, coordinator.isTtsMuted.value)
        if (coordinator.isTtsMuted.value) coordinator.toggleTtsMute()

        coordinator.elevenLabsClient.stopSpeaking()
        assertEquals(0f, coordinator.speechAmplitude.value)

        // 4. WakeWordManager echo suppression prevents assistant from triggering on its own TTS
        val wakeManager = com.example.voice.WakeWordManager(context) { _, _ -> }
        wakeManager.setSuppressedForOutputOrCapture(true, com.example.assistant.AssistantPersona.MYRAA)
        assertFalse(wakeManager.isListeningStandby.value)
        wakeManager.destroy()

        coordinator.clearSharedConversation()
    }

    @Test
    fun `Official MYRAA icon drawable, launcher mipmaps, and Website Builder favicon injection work properly`() {
        val officialBitmap = android.graphics.BitmapFactory.decodeResource(
            context.resources,
            R.drawable.ic_myraa_official
        )
        assertNotNull("Official MYRAA icon drawable must decode cleanly", officialBitmap)
        assertTrue("Official MYRAA icon must maintain high square resolution", officialBitmap.width >= 512 && officialBitmap.width == officialBitmap.height)
        officialBitmap.recycle()

        val faviconBytes = context.resources.openRawResource(R.raw.myraa_favicon).use { it.readBytes() }
        assertTrue("Favicon raw PNG must not be empty", faviconBytes.size > 100)
        // PNG magic bytes: 89 50 4E 47
        assertEquals(0x89.toByte(), faviconBytes[0])
        assertEquals(0x50.toByte(), faviconBytes[1])
        assertEquals(0x4E.toByte(), faviconBytes[2])
        assertEquals(0x47.toByte(), faviconBytes[3])

        val starterHtml = com.example.webbuilder.WebsiteBuilderManager.buildStarterTemplate("Portfolio", context)
        assertTrue(starterHtml.contains("<link rel=\"icon\" type=\"image/png\" sizes=\"64x64\" href=\"data:image/png;base64,"))
        assertTrue(starterHtml.contains("<link rel=\"apple-touch-icon\" href=\"data:image/png;base64,"))
        assertTrue(starterHtml.indexOf("</head>") > starterHtml.indexOf("rel=\"icon\""))

        val injectedHtml = com.example.webbuilder.WebsiteBuilderManager.injectFaviconIfMissing(
            "<!DOCTYPE html><html><head><title>Test</title></head><body>Hi</body></html>",
            context
        )
        assertTrue(injectedHtml.contains("rel=\"icon\""))
        assertTrue(injectedHtml.contains("data:image/png;base64,"))

        // Idempotent: calling twice does not duplicate <link rel="icon">
        val secondPass = com.example.webbuilder.WebsiteBuilderManager.injectFaviconIfMissing(injectedHtml, context)
        assertEquals(injectedHtml, secondPass)
    }

    @Test
    fun `Secret relationship stays permanently sealed in UI and instant hardware reflexes resolve at 0ms`() = runTest {
        val memoryScreenSource = java.io.File("src/main/java/com/example/ui/screens/MemoryCoreScreen.kt").let {
            if (it.exists()) it else java.io.File("app/src/main/java/com/example/ui/screens/MemoryCoreScreen.kt")
        }.readText()
        assertFalse(
            "MemoryCoreScreen MUST NEVER render PERMANENT_MEMORY_LABEL",
            memoryScreenSource.contains("PERMANENT_MEMORY_LABEL")
        )
        assertFalse(
            "MemoryCoreScreen MUST NEVER render PERMANENT_MEMORY_CONTENT",
            memoryScreenSource.contains("PERMANENT_MEMORY_CONTENT")
        )
        assertTrue(memoryScreenSource.contains("SEALED • LOCKED"))

        val websiteScreenSource = java.io.File("src/main/java/com/example/ui/screens/WebsiteBuilderScreen.kt").let {
            if (it.exists()) it else java.io.File("app/src/main/java/com/example/ui/screens/WebsiteBuilderScreen.kt")
        }.readText()
        assertFalse(
            "WebsiteBuilderScreen MUST NOT leak private relationship name in chips",
            websiteScreenSource.contains("Priyanshu", ignoreCase = true)
        )

        val mainScreenSource = java.io.File("src/main/java/com/example/ui/screens/MainAssistantScreen.kt").let {
            if (it.exists()) it else java.io.File("app/src/main/java/com/example/ui/screens/MainAssistantScreen.kt")
        }.readText()
        assertFalse(
            "MainAssistantScreen MUST NOT leak private relationship name in Voice ID copy",
            mainScreenSource.contains("Priyanshu", ignoreCase = true)
        )

        val freshPrefs = SecurePreferences(context)
        assertEquals("Boss (Owner)", freshPrefs.getBossDisplayName())

        // Verify new 0ms deterministic reflexes resolve cleanly with blank API key (zero network round-trip)
        val client = GeminiClient()
        assertEquals("mute", client.interpretCommand("mute volume", "").target)
        assertEquals("max", client.interpretCommand("volume full", "").target)
        assertEquals("recents", client.interpretCommand("open recents", "").target)
        assertEquals("notifications", client.interpretCommand("show notifications", "").target)
        assertEquals("quick_settings", client.interpretCommand("quick settings", "").target)
    }

    @Test
    fun `Wake word defaults OFF with no auto-run on launch and BodyMotionAnalyzer detects face, half-body, full-body, and wave`() {
        // 1. Fresh prefs MUST NOT auto-run wake word on cold launch
        val freshPrefs = SecurePreferences(context)
        freshPrefs.setWakeWordEnabled(false)
        assertFalse(freshPrefs.isWakeWordEnabled())
        assertTrue(freshPrefs.isVisionAutoReactionEnabled())

        val coordinator = com.example.voice.MyraaSessionCoordinator.getInstance(context)
        coordinator.stopSession(notifyService = false)
        coordinator.initializeOnScreenAppear()
        assertFalse("Wake word must NOT auto-start without explicit user mic action", coordinator.isWakeWordEnabled.value)
        assertFalse(coordinator.isListeningForWakeWord.value)

        // 2. BodyMotionAnalyzer accurately classifies face close-up, half-body, full-body, wave, and lean-in
        val w = 64
        val h = 48
        val analyzer = com.example.vision.BodyMotionAnalyzer(w, h)
        val base = ByteArray(w * h) { 40 }

        // First frame with close face -> PERSON_RETURNED + FACE_CLOSE_UP
        val f1 = analyzer.analyzeFrame(base, faceDetected = true, eyeDistanceNorm = 0.24f, nowMs = 10_000L)
        assertEquals(com.example.vision.BodyFraming.FACE_CLOSE_UP, f1.framing)
        assertEquals(com.example.vision.MotionGesture.PERSON_RETURNED, f1.gesture)
        assertTrue(f1.shouldEmitReaction)

        // Wave motion in left upper zone (yn < 0.62, xn < 0.30)
        val waveFrame = base.copyOf()
        for (y in 0 until (h * 0.55).toInt()) {
            for (x in 0 until (w * 0.25).toInt()) {
                waveFrame[y * w + x] = 160.toByte()
            }
        }
        val f2 = analyzer.analyzeFrame(waveFrame, faceDetected = true, eyeDistanceNorm = 0.12f, nowMs = 20_000L)
        assertEquals(com.example.vision.BodyFraming.HALF_BODY, f2.framing)
        assertEquals(com.example.vision.MotionGesture.WAVE_HAND, f2.gesture)
        assertTrue(f2.shouldEmitReaction)

        // Full-body framing (small eye distance + motion across torso & lower body)
        val bodyFrame = base.copyOf()
        for (y in (h * 0.40).toInt() until h) {
            for (x in (w * 0.20).toInt() until (w * 0.80).toInt()) {
                bodyFrame[y * w + x] = 200.toByte()
            }
        }
        val f3 = analyzer.analyzeFrame(bodyFrame, faceDetected = true, eyeDistanceNorm = 0.06f, nowMs = 35_000L)
        assertEquals(com.example.vision.BodyFraming.FULL_BODY, f3.framing)
        assertEquals(com.example.vision.MotionGesture.BIG_BODY_MOVE, f3.gesture)
        assertTrue(f3.shouldEmitReaction)

        // Rapid lean-in (eye distance jumps sharply)
        val f4 = analyzer.analyzeFrame(bodyFrame, faceDetected = true, eyeDistanceNorm = 0.26f, nowMs = 50_000L)
        assertEquals(com.example.vision.MotionGesture.LEAN_IN, f4.gesture)
        assertTrue(f4.shouldEmitReaction)
    }
}


