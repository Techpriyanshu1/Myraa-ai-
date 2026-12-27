package com.example.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import com.example.assistant.AssistantPersona
import com.example.assistant.VoiceCommandRouter
import com.example.assistant.VoiceRouteMatch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Local On-Device Wake-Word & Switch-Phrase Standby Listener ("Hey Myraa", "Hey Jarvis",
 * "Jarvis pe switch karo", "Myraa pe switch karo").
 *
 * Uses Android's SpeechRecognizer with EXTRA_PREFER_OFFLINE=true ONLY in standby so:
 * - Zero audio is uploaded unnecessarily to Gemini servers while waiting for the wake word.
 * - Immediately yields the microphone to Direct 16kHz PCM capture when activated.
 * - Automatically suspends during TTS playback to guarantee the assistant never hears itself.
 */
class WakeWordManager(
    private val context: Context,
    private val onWakeRouteDetected: (VoiceRouteMatch, rawTranscript: String) -> Unit
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private var speechRecognizer: SpeechRecognizer? = null
    @Volatile
    private var isStandbyRequested = false
    @Volatile
    private var isSuppressedForTtsOrDirectMic = false
    @Volatile
    private var activePersonaForRouting = AssistantPersona.MYRAA

    private val _isAvailableOnDevice = MutableStateFlow(checkAvailability())
    val isAvailableOnDevice: StateFlow<Boolean> = _isAvailableOnDevice.asStateFlow()

    private val _isListeningStandby = MutableStateFlow(false)
    val isListeningStandby: StateFlow<Boolean> = _isListeningStandby.asStateFlow()

    private val _standbyStatus = MutableStateFlow("Wake word idle")
    val standbyStatus: StateFlow<String> = _standbyStatus.asStateFlow()

    private fun checkAvailability(): Boolean {
        return try {
            SpeechRecognizer.isRecognitionAvailable(appContext)
        } catch (_: Exception) {
            false
        }
    }

    fun isOnDeviceOfflineEngineSupported(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext) ||
                    SpeechRecognizer.isRecognitionAvailable(appContext)
            } else {
                SpeechRecognizer.isRecognitionAvailable(appContext)
            }
        } catch (_: Exception) {
            false
        }
    }

    fun startStandby(activePersona: AssistantPersona) {
        activePersonaForRouting = activePersona
        if (!hasMicPermission()) {
            _standbyStatus.value = "Mic permission needed for wake word"
            return
        }
        val available = checkAvailability()
        _isAvailableOnDevice.value = available
        if (!available) {
            _standbyStatus.value = "On-device wake recognizer unavailable (use Push-to-Talk)"
            return
        }
        isStandbyRequested = true
        if (!isSuppressedForTtsOrDirectMic) {
            scheduleStartListening(60L)
        }
    }

    fun isStandbyArmed(): Boolean = isStandbyRequested

    fun stopStandby() {
        isStandbyRequested = false
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.post {
            destroyRecognizerInternal()
            _isListeningStandby.value = false
            _standbyStatus.value = "Wake word paused"
        }
    }

    fun setSuppressedForOutputOrCapture(suppressed: Boolean, activePersona: AssistantPersona) {
        activePersonaForRouting = activePersona
        isSuppressedForTtsOrDirectMic = suppressed
        if (suppressed) {
            mainHandler.removeCallbacksAndMessages(null)
            mainHandler.post {
                destroyRecognizerInternal()
                _isListeningStandby.value = false
            }
        } else if (isStandbyRequested) {
            scheduleStartListening(80L)
        }
    }

    fun updateActivePersona(persona: AssistantPersona) {
        activePersonaForRouting = persona
    }

    private fun hasMicPermission(): Boolean {
        return try {
            appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        } catch (_: Exception) {
            false
        }
    }

    private fun scheduleStartListening(delayMs: Long) {
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.postDelayed({
            if (!isStandbyRequested || isSuppressedForTtsOrDirectMic || !hasMicPermission()) return@postDelayed
            beginRecognitionCycle()
        }, delayMs)
    }

    private fun beginRecognitionCycle() {
        try {
            if (speechRecognizer == null) {
                speechRecognizer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)
                ) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(appContext)
                }
                speechRecognizer?.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        _isListeningStandby.value = true
                        _standbyStatus.value = "Say \"Hey Myraa\" or \"Hey Jarvis\"..."
                    }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {
                        _isListeningStandby.value = false
                    }
                    override fun onError(error: Int) {
                        _isListeningStandby.value = false
                        val backoff = when (error) {
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                                isStandbyRequested = false
                                _standbyStatus.value = "Mic permission required"
                                return
                            }
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                                destroyRecognizerInternal()
                                420L
                            }
                            SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_AUDIO -> {
                                destroyRecognizerInternal()
                                320L
                            }
                            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 120L
                            else -> 260L
                        }
                        if (isStandbyRequested && !isSuppressedForTtsOrDirectMic) {
                            _standbyStatus.value = "Armed — waiting for \"Hey Myraa\""
                            scheduleStartListening(backoff)
                        }
                    }
                    override fun onResults(results: Bundle?) {
                        handleTranscriptBundle(results, restartIfNoMatch = true)
                    }
                    override fun onPartialResults(partialResults: Bundle?) {
                        handleTranscriptBundle(partialResults, restartIfNoMatch = false)
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
            }
            speechRecognizer?.startListening(intent)
        } catch (e: Exception) {
            Log.w("WakeWordManager", "Unable to start local wake-word listener", e)
            _isListeningStandby.value = false
            _standbyStatus.value = "Use Push-to-Talk mic button"
        }
    }

    private fun handleTranscriptBundle(bundle: Bundle?, restartIfNoMatch: Boolean) {
        if (isSuppressedForTtsOrDirectMic) return
        val candidates = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
        for (phrase in candidates) {
            val matched = VoiceCommandRouter.match(phrase, activePersonaForRouting)
            if (matched != VoiceRouteMatch.None) {
                _isListeningStandby.value = false
                destroyRecognizerInternal()
                _standbyStatus.value = "Wake detected: \"$phrase\""
                onWakeRouteDetected(matched, phrase)
                return
            }
        }
        if (restartIfNoMatch && isStandbyRequested && !isSuppressedForTtsOrDirectMic) {
            scheduleStartListening(90L)
        }
    }

    private fun destroyRecognizerInternal() {
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {}
        speechRecognizer = null
    }

    fun destroy() {
        stopStandby()
    }
}
