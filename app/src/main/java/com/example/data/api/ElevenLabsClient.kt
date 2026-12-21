package com.example.data.api

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.assistant.TtsDiagnosticState
import com.example.core.SharedHttpClient
import com.example.data.pref.SecurePreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

sealed class VoiceTestResult {
    data class Success(val message: String, val audioBytes: Int) : VoiceTestResult()
    data class Failure(val errorMessage: String, val isConfigError: Boolean = false) : VoiceTestResult()
}

/**
 * Official Google Gemini Streaming TTS Client (+ optional user-provided ElevenLabs BYOK).
 *
 * - Zero Android native TextToSpeech / zero fake fallback audio on error.
 * - Uses official Google Gemini v1beta `:streamGenerateContent?alt=sse` with immediate chunked
 *   L16 PCM / WAV decoding into a low-latency `AudioTrack(MODE_STREAM)`.
 * - Emits live `speechAmplitude` (0..1f) synced with active audio output for avatar mouth/lip animation.
 * - Exposes live `diagnosticState` (`TtsDiagnosticState`) for transparent connection, latency,
 *   playback status, and HTTP 400/401/403/404/429 error diagnostics + retry support.
 */
class ElevenLabsClient(private val context: Context) {

    private val client = SharedHttpClient.instance.newBuilder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .callTimeout(24, TimeUnit.SECONDS)
        .build()

    private val securePrefs by lazy { SecurePreferences(context.applicationContext) }
    private val audioManager by lazy {
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }
    private val ttsDiskCacheDir: File by lazy {
        File(context.applicationContext.cacheDir, "myraa_tts_cache").apply { mkdirs() }
    }
    private val clientScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var activeMediaPlayer: MediaPlayer? = null
    @Volatile
    private var isMediaPlayerPrepared: Boolean = false
    @Volatile
    private var activeNetworkCall: Call? = null
    private val ttsSynthesisMutex = Mutex()
    private var activeAudioTrack: AudioTrack? = null
    private var activeSpeechJob: Job? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var activeMediaTimeoutRunnable: Runnable? = null

    private val speechGenerationId = AtomicLong(0L)

    private val _speechAmplitude = MutableStateFlow(0f)
    val speechAmplitude: StateFlow<Float> = _speechAmplitude.asStateFlow()

    private val _diagnosticState = MutableStateFlow(TtsDiagnosticState())
    val diagnosticState: StateFlow<TtsDiagnosticState> = _diagnosticState.asStateFlow()

    private data class CachedPcmAudio(val pcmBytes: ByteArray, val sampleRate: Int)

    private sealed class StreamResult {
        data class Success(
            val totalPcmBytes: ByteArray,
            val sampleRate: Int,
            val chunksStreamed: Int,
            val modelUsed: String,
            val generationTimeMs: Long
        ) : StreamResult()

        data class Failure(
            val httpCode: Int?,
            val reason: String,
            val isPermanent: Boolean
        ) : StreamResult()
    }

    companion object {
        const val DEFAULT_MAHI_VOICE_ID = "21m00Tcm4TlvDq8ikWAM"
        const val MODEL_ELEVEN_MULTILINGUAL_V2 = "eleven_multilingual_v2"
        const val MODEL_ELEVEN_FLASH_V2_5 = "eleven_flash_v2_5"

        private const val MAX_DISK_CACHE_FILES = 150
        private const val MAX_CACHE_PHRASE_CHARS = 280
        private const val STREAM_AMPLITUDE_SLICE_BYTES = 1920 // ~40ms at 24kHz 16-bit mono

        private val phrasePcmCache = ConcurrentHashMap<String, CachedPcmAudio>()

        @Volatile
        private var elevenLabsCooldownUntilMs = 0L

        /**
         * Strips markdown markers, links, and unpronounceable symbols so Gemini TTS
         * produces natural Hindi/Hinglish/English speech and maximizes cache hits.
         */
        fun sanitizeTextForSpeech(raw: String): String {
            return raw
                .replace(Regex("https?://\\S+"), "link")
                .replace(Regex("[*_`#~|]+"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        /**
         * Returns true for credential/config/404 errors that require user inspection or settings action,
         * while distinguishing transient 409/429/5xx states.
         */
        fun isHardVoiceConfigError(error: String?): Boolean {
            if (error.isNullOrBlank()) return false
            val lower = error.lowercase()
            if (lower.contains("409") || lower.contains("429") || lower.contains("busy") ||
                lower.contains("rate limit") || lower.contains("timeout") || lower.contains("500") ||
                lower.contains("502") || lower.contains("503") || lower.contains("504")
            ) {
                return false
            }
            return lower.contains("401") ||
                lower.contains("403") ||
                lower.contains("404") ||
                lower.contains("unauthorized") ||
                lower.contains("missing") ||
                lower.contains("api key")
        }
    }

    /**
     * Plays a crisp dual-tone synthesized warning cue via AudioTrack when an unknown/different
     * voice is detected instead of Boss/Jaan.
     */
    suspend fun playSecurityAlertCue() = withContext(Dispatchers.IO) {
        var track: AudioTrack? = null
        try {
            val sampleRate = 24000
            val totalSamples = (sampleRate * 220) / 1000
            val pcm = ByteArray(totalSamples * 2)
            for (i in 0 until totalSamples) {
                val t = i.toDouble() / totalSamples
                val inFirstPulse = t < 0.42
                val inSecondPulse = t > 0.56
                val amp = if (inFirstPulse || inSecondPulse) 0.34 else 0.0
                val freq = if (inFirstPulse) 980.0 else 740.0
                val sample = (kotlin.math.sin(2.0 * Math.PI * freq * i / sampleRate) * 32767.0 * amp).toInt()
                    .coerceIn(-32768, 32767)
                pcm[i * 2] = (sample and 0xFF).toByte()
                pcm[i * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
            }
            val minBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) return@withContext
            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf, pcm.size))
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            if (track.state == AudioTrack.STATE_INITIALIZED) {
                track.write(pcm, 0, pcm.size)
                track.play()
                delay(235L)
            }
        } catch (_: Exception) {
        } finally {
            try {
                track?.stop()
                track?.release()
            } catch (_: Exception) {}
        }
    }

    /**
     * Plays a crisp 45ms synthesized acoustic ack cue for rapid UI gestures (scroll/tap/volume)
     * to avoid unnecessary cloud TTS requests on mechanical gestures.
     */
    suspend fun playQuickAckCue() = withContext(Dispatchers.IO) {
        var track: AudioTrack? = null
        try {
            val sampleRate = 24000
            val numSamples = (sampleRate * 45) / 1000
            val pcm = ByteArray(numSamples * 2)
            for (i in 0 until numSamples) {
                val env = (1.0 - i.toDouble() / numSamples) * 0.22
                val freq = 720.0 + (i.toDouble() / numSamples) * 240.0
                val sample = (kotlin.math.sin(2.0 * Math.PI * freq * i / sampleRate) * 32767.0 * env).toInt()
                    .coerceIn(-32768, 32767)
                pcm[i * 2] = (sample and 0xFF).toByte()
                pcm[i * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
            }
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return@withContext
            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf, pcm.size))
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            if (track.state == AudioTrack.STATE_INITIALIZED) {
                track.write(pcm, 0, pcm.size)
                track.play()
                delay(55L)
            }
        } catch (_: Exception) {
        } finally {
            try {
                track?.stop()
                track?.release()
            } catch (_: Exception) {}
        }
    }

    /**
     * Optionally warms a short phrase on disk cache if not yet cached.
     */
    fun prewarmPhrase(
        phrase: String,
        geminiApiKey: String,
        voiceName: String = "Aoede",
        modelId: String = GeminiTtsParser.MODEL_FAST_LITE
    ) {
        val clean = phrase.trim()
        val key = geminiApiKey.trim()
        if (clean.isBlank() || key.isBlank()) return
        if (loadCachedGeminiPcm(clean, modelId, voiceName) != null) return

        clientScope.launch {
            // Never stall live user speech behind a background prewarm request
            if (ttsSynthesisMutex.isLocked) return@launch
            val result = streamGeminiTtsForChunk(
                chunkText = clean,
                geminiApiKey = key,
                modelId = modelId,
                voiceName = voiceName,
                speechSpeed = 1.0f,
                genId = speechGenerationId.get(),
                playAudioLive = false,
                onPlaybackStart = {}
            )
            if (result is StreamResult.Success && result.totalPcmBytes.size > 64) {
                saveCachedGeminiPcm(clean, modelId, voiceName, result.totalPcmBytes, result.sampleRate)
            }
        }
    }

    suspend fun testGeminiTtsDiagnostic(
        apiKey: String,
        modelId: String = securePrefs.getSelectedTtsModel(),
        voiceName: String = securePrefs.getVoiceNameForPersona(securePrefs.getActiveAssistant()),
        sampleText: String = "Namaste! Gemini streaming TTS verified for Myraa and Jarvis."
    ): VoiceTestResult = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        val cleanModel = modelId.trim().ifBlank { GeminiTtsParser.MODEL_FAST_LITE }
        val cleanVoice = voiceName.trim().ifBlank { "Aoede" }

        val validationError = GeminiTtsParser.validateTtsRequest(cleanKey, cleanModel, sampleText)
        if (validationError != null) {
            _diagnosticState.value = TtsDiagnosticState(
                selectedModel = cleanModel,
                selectedVoice = cleanVoice,
                connectionStatus = "Configuration Missing",
                requestStatus = "Validation Failed",
                playbackStatus = "Idle",
                errorDetails = validationError,
                lastSpokenText = sampleText,
                canRetry = false
            )
            return@withContext VoiceTestResult.Failure(validationError, isConfigError = true)
        }

        stopSpeaking()
        val myGenId = speechGenerationId.incrementAndGet()
        requestSpeechAudioFocus()
        return@withContext try {
            val res = streamGeminiTtsForChunk(
                chunkText = sampleText,
                geminiApiKey = cleanKey,
                modelId = cleanModel,
                voiceName = cleanVoice,
                speechSpeed = securePrefs.getSpeechSpeed(),
                genId = myGenId,
                playAudioLive = true,
                onPlaybackStart = {}
            )
            when (res) {
                is StreamResult.Success -> {
                    _diagnosticState.value = _diagnosticState.value.copy(
                        connectionStatus = "Connected",
                        requestStatus = "Success (HTTP 200)",
                        playbackStatus = "Completed",
                        errorDetails = null,
                        canRetry = false
                    )
                    VoiceTestResult.Success(
                        message = "Gemini TTS verified ($cleanModel • $cleanVoice • ${res.generationTimeMs}ms • ${res.chunksStreamed} chunks)",
                        audioBytes = res.totalPcmBytes.size
                    )
                }
                is StreamResult.Failure -> {
                    VoiceTestResult.Failure(res.reason, isConfigError = res.isPermanent)
                }
            }
        } finally {
            _speechAmplitude.value = 0f
            abandonSpeechAudioFocus()
        }
    }

    suspend fun testVoiceConnection(
        apiKey: String,
        voiceId: String,
        modelId: String = MODEL_ELEVEN_MULTILINGUAL_V2
    ): VoiceTestResult = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        val cleanVoiceId = voiceId.trim()

        if (cleanVoiceId.isBlank()) {
            return@withContext VoiceTestResult.Failure(
                "Voice ID is empty. Please enter or confirm the Mahi Voice ID.",
                true
            )
        }

        val geminiKey = try {
            securePrefs.getGeminiApiKey().trim()
        } catch (_: Exception) {
            ""
        }

        if (cleanKey.isBlank() && geminiKey.isBlank()) {
            val msg = "Gemini API key missing. Add your Gemini API key in Settings."
            _diagnosticState.value = _diagnosticState.value.copy(
                connectionStatus = "Missing API Key",
                requestStatus = "Blocked",
                playbackStatus = "Idle",
                errorDetails = msg,
                canRetry = false
            )
            return@withContext VoiceTestResult.Failure(msg, true)
        }

        val preferredEngine = try {
            securePrefs.getEffectiveVoiceProvider()
        } catch (_: Exception) {
            if (cleanKey.isNotBlank()) SecurePreferences.VOICE_PROVIDER_ELEVENLABS
            else SecurePreferences.VOICE_PROVIDER_GEMINI
        }

        val useGeminiFirst = (preferredEngine == SecurePreferences.VOICE_PROVIDER_GEMINI && geminiKey.isNotBlank()) ||
            cleanKey.isBlank()

        if (useGeminiFirst) {
            val activePersona = try { securePrefs.getActiveAssistant() } catch (_: Exception) { com.example.assistant.AssistantPersona.MYRAA }
            val ttsModel = try { securePrefs.getSelectedTtsModel() } catch (_: Exception) { GeminiTtsParser.MODEL_FAST_LITE }
            val ttsVoice = try { securePrefs.getVoiceNameForPersona(activePersona) } catch (_: Exception) { "Aoede" }
            return@withContext testGeminiTtsDiagnostic(
                apiKey = geminiKey,
                modelId = ttsModel,
                voiceName = ttsVoice,
                sampleText = "Namaste! Main Myraa hoon, Gemini streaming TTS ready hai."
            )
        }

        try {
            val url = "https://api.elevenlabs.io/v1/text-to-speech/$cleanVoiceId"
            val jsonPayload = JSONObject().apply {
                put("text", "Namaste! This is Myraa testing Mahi voice.")
                put("model_id", if (modelId.isNotBlank()) modelId else MODEL_ELEVEN_FLASH_V2_5)
                put("voice_settings", JSONObject().apply {
                    put("stability", 0.5)
                    put("similarity_boost", 0.75)
                })
            }

            val requestBody = jsonPayload.toString().toRequestBody("application/json".toMediaType())
            val request = Request.Builder()
                .url(url)
                .addHeader("xi-api-key", cleanKey)
                .addHeader("Content-Type", "application/json")
                .addHeader("Accept", "audio/mpeg")
                .post(requestBody)
                .build()

            client.newCall(request).execute().use { response ->
                if (response.isSuccessful && response.body != null) {
                    val bytes = response.body!!.bytes()
                    if (bytes.size > 200) {
                        requestSpeechAudioFocus()
                        try {
                            val cacheFile = File(context.cacheDir, "test_voice_${System.currentTimeMillis()}.mp3")
                            cacheFile.writeBytes(bytes)
                            playAudioFileSuspend(cacheFile, speechGenerationId.incrementAndGet(), 1.0f, {}, {})
                        } finally {
                            abandonSpeechAudioFocus()
                        }
                        return@withContext VoiceTestResult.Success(
                            message = "ElevenLabs voice verified ($cleanVoiceId)!",
                            audioBytes = bytes.size
                        )
                    } else {
                        return@withContext VoiceTestResult.Failure("Received empty audio stream from ElevenLabs.")
                    }
                } else {
                    val code = response.code
                    val err = response.body?.string() ?: ""
                    val msg = when (code) {
                        401, 403 -> "ElevenLabs API key is unauthorized (HTTP $code)."
                        404 -> "Voice ID '$cleanVoiceId' not found on ElevenLabs (HTTP 404)."
                        429 -> "ElevenLabs quota or rate limit exceeded (HTTP 429)."
                        else -> "ElevenLabs returned HTTP $code: ${err.take(120)}"
                    }
                    return@withContext VoiceTestResult.Failure(msg, isConfigError = code == 401 || code == 403 || code == 404)
                }
            }
        } catch (e: Exception) {
            Log.e("ElevenLabsClient", "Voice test error", e)
            return@withContext VoiceTestResult.Failure("Network error: ${e.localizedMessage ?: "Failed to connect to ElevenLabs"}")
        }
    }

    suspend fun speakText(
        text: String,
        apiKey: String,
        voiceId: String,
        modelId: String = MODEL_ELEVEN_MULTILINGUAL_V2,
        speechSpeed: Float = 1.0f,
        onPlaybackStarted: () -> Unit = {},
        onPlaybackCompleted: () -> Unit = {},
        onError: ((String) -> Unit)? = null,
        voiceNameOverride: String? = null,
        ttsModelOverride: String? = null
    ) = withContext(Dispatchers.IO) {
        val cleanText = sanitizeTextForSpeech(text).ifBlank { text.trim() }
        if (cleanText.isBlank()) {
            withContext(Dispatchers.Main) { onPlaybackCompleted() }
            return@withContext
        }

        stopSpeaking()
        val myGenId = speechGenerationId.incrementAndGet()

        val selectedTtsModel = (ttsModelOverride ?: try {
            securePrefs.getSelectedTtsModel()
        } catch (_: Exception) {
            GeminiTtsParser.MODEL_FAST_LITE
        }).ifBlank { GeminiTtsParser.MODEL_FAST_LITE }

        val resolvedVoiceName = (voiceNameOverride ?: try {
            securePrefs.getVoiceNameForPersona(securePrefs.getActiveAssistant())
        } catch (_: Exception) {
            "Aoede"
        }).ifBlank { "Aoede" }

        val cleanElevenKey = apiKey.trim()
        val targetVoiceId = if (voiceId.isNotBlank()) voiceId.trim() else DEFAULT_MAHI_VOICE_ID
        val geminiKey = try {
            securePrefs.getGeminiApiKey().trim()
        } catch (_: Exception) {
            ""
        }

        if (cleanElevenKey.isBlank() && geminiKey.isBlank()) {
            val missingMsg = "Gemini API key is missing. Add your API key in Settings to use Gemini Neural TTS."
            _diagnosticState.value = TtsDiagnosticState(
                selectedModel = selectedTtsModel,
                selectedVoice = resolvedVoiceName,
                connectionStatus = "Missing API Key",
                requestStatus = "Blocked",
                playbackStatus = "Idle",
                errorDetails = missingMsg,
                lastSpokenText = cleanText,
                canRetry = false
            )
            withContext(Dispatchers.Main) {
                if (onError != null) {
                    onError.invoke(missingMsg)
                } else {
                    onPlaybackCompleted()
                }
            }
            return@withContext
        }

        val startNotified = AtomicBoolean(false)
        fun notifyStartOnce() {
            if (startNotified.compareAndSet(false, true)) {
                mainHandler.post {
                    if (myGenId == speechGenerationId.get()) onPlaybackStarted()
                }
            }
        }

        val preferredEngine = try {
            securePrefs.getEffectiveVoiceProvider()
        } catch (_: Exception) {
            if (cleanElevenKey.isNotBlank() && geminiKey.isBlank()) SecurePreferences.VOICE_PROVIDER_ELEVENLABS
            else SecurePreferences.VOICE_PROVIDER_GEMINI
        }

        requestSpeechAudioFocus()
        var didInvokeError = false

        try {
            val now = System.currentTimeMillis()
            val elevenReady = cleanElevenKey.isNotBlank() && now >= elevenLabsCooldownUntilMs

            val tryOrder: List<String> = when {
                cleanElevenKey.isBlank() -> listOfNotNull(
                    SecurePreferences.VOICE_PROVIDER_GEMINI.takeIf { geminiKey.isNotBlank() }
                )
                preferredEngine == SecurePreferences.VOICE_PROVIDER_ELEVENLABS -> listOfNotNull(
                    SecurePreferences.VOICE_PROVIDER_ELEVENLABS.takeIf { elevenReady || geminiKey.isBlank() },
                    SecurePreferences.VOICE_PROVIDER_GEMINI.takeIf { geminiKey.isNotBlank() }
                )
                else -> listOfNotNull(
                    SecurePreferences.VOICE_PROVIDER_GEMINI.takeIf { geminiKey.isNotBlank() },
                    SecurePreferences.VOICE_PROVIDER_ELEVENLABS
                )
            }

            var lastFailure: String? = null
            var spokeSuccessfully = false

            for (engine in tryOrder) {
                if (myGenId != speechGenerationId.get()) break
                val err = when (engine) {
                    SecurePreferences.VOICE_PROVIDER_GEMINI -> speakWithGeminiStreamingTts(
                        cleanText = cleanText,
                        geminiKey = geminiKey,
                        modelId = selectedTtsModel,
                        voiceName = resolvedVoiceName,
                        genId = myGenId,
                        speechSpeed = speechSpeed,
                        onStarted = { notifyStartOnce() }
                    )
                    SecurePreferences.VOICE_PROVIDER_ELEVENLABS -> speakWithElevenLabs(
                        cleanText = cleanText,
                        cleanKey = cleanElevenKey,
                        targetVoiceId = targetVoiceId,
                        modelId = modelId,
                        genId = myGenId,
                        speechSpeed = speechSpeed,
                        onStarted = { notifyStartOnce() }
                    )
                    else -> "Unsupported voice engine"
                }

                if (err == null) {
                    spokeSuccessfully = true
                    break
                } else {
                    lastFailure = err
                    Log.w("ElevenLabsClient", "Voice engine $engine failed: $err")
                }
            }

            // NEVER return fake audio or robotic local TTS when cloud TTS fails.
            if (!spokeSuccessfully && myGenId == speechGenerationId.get() && lastFailure != null) {
                didInvokeError = true
                withContext(Dispatchers.Main) {
                    onError?.invoke(lastFailure)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.w("ElevenLabsClient", "Voice playback pipeline failed", e)
            if (myGenId == speechGenerationId.get()) {
                didInvokeError = true
                val errMsg = "Gemini TTS error: ${e.localizedMessage ?: "Playback failed"}"
                _diagnosticState.value = _diagnosticState.value.copy(
                    connectionStatus = "Error",
                    requestStatus = "Exception",
                    playbackStatus = "Failed",
                    errorDetails = errMsg,
                    lastSpokenText = cleanText,
                    canRetry = true
                )
                withContext(Dispatchers.Main) {
                    onError?.invoke(errMsg)
                }
            }
        } finally {
            _speechAmplitude.value = 0f
            abandonSpeechAudioFocus()
            if (!didInvokeError) {
                withContext(Dispatchers.Main) {
                    if (myGenId == speechGenerationId.get()) {
                        onPlaybackCompleted()
                    }
                }
            }
        }
    }

    /**
     * Sentence-level Gemini Streaming TTS pipeline using official `streamGenerateContent?alt=sse`.
     * Starts playing PCM audio immediately as chunks arrive without waiting for the entire response.
     */
    private suspend fun speakWithGeminiStreamingTts(
        cleanText: String,
        geminiKey: String,
        modelId: String,
        voiceName: String,
        genId: Long,
        speechSpeed: Float,
        onStarted: () -> Unit
    ): String? {
        val validationErr = GeminiTtsParser.validateTtsRequest(geminiKey, modelId, cleanText)
        if (validationErr != null) {
            _diagnosticState.value = TtsDiagnosticState(
                selectedModel = modelId,
                selectedVoice = voiceName,
                connectionStatus = "Invalid Configuration",
                requestStatus = "Validation Error",
                playbackStatus = "Idle",
                errorDetails = validationErr,
                lastSpokenText = cleanText,
                canRetry = false
            )
            return validationErr
        }

        val chunks = splitIntoFastSpeechChunks(cleanText, maxChunkChars = 160)
        var playedAnyChunk = false
        var lastErrorReason: String? = null

        for (i in chunks.indices) {
            if (genId != speechGenerationId.get()) break
            val sentence = chunks[i]

            // Fast memory/disk PCM cache hit for repeated phrases & common prompts
            val cached = loadCachedGeminiPcm(sentence, modelId, voiceName)
            if (cached != null) {
                _diagnosticState.value = TtsDiagnosticState(
                    selectedModel = modelId,
                    selectedVoice = voiceName,
                    connectionStatus = "Connected (Cached)",
                    requestStatus = "Cache Hit (0ms)",
                    generationTimeMs = 0L,
                    playbackStatus = "Playing",
                    errorDetails = null,
                    lastSpokenText = cleanText,
                    httpStatusCode = 200,
                    chunksStreamed = 1,
                    canRetry = false
                )
                playedAnyChunk = true
                playPcmWithAmplitudeSuspend(
                    pcmData = cached.pcmBytes,
                    sampleRate = cached.sampleRate,
                    genId = genId,
                    speechSpeed = speechSpeed,
                    onStart = onStarted
                )
                continue
            }

            when (
                val outcome = streamGeminiTtsForChunk(
                    chunkText = sentence,
                    geminiApiKey = geminiKey,
                    modelId = modelId,
                    voiceName = voiceName,
                    speechSpeed = speechSpeed,
                    genId = genId,
                    playAudioLive = true,
                    onPlaybackStart = onStarted
                )
            ) {
                is StreamResult.Success -> {
                    playedAnyChunk = true
                    if (sentence.length <= MAX_CACHE_PHRASE_CHARS && outcome.totalPcmBytes.size > 64) {
                        saveCachedGeminiPcm(sentence, modelId, voiceName, outcome.totalPcmBytes, outcome.sampleRate)
                    }
                }
                is StreamResult.Failure -> {
                    lastErrorReason = outcome.reason
                    if (outcome.isPermanent) {
                        // Never retry permanent 400 / 401 / 403 / 404 failures endlessly
                        break
                    }
                    break
                }
            }
        }

        return if (genId != speechGenerationId.get()) {
            _diagnosticState.value = _diagnosticState.value.copy(
                playbackStatus = "Interrupted",
                requestStatus = "Cancelled"
            )
            null
        } else if (playedAnyChunk) {
            _diagnosticState.value = _diagnosticState.value.copy(
                playbackStatus = "Completed",
                errorDetails = null,
                canRetry = false
            )
            null
        } else {
            lastErrorReason ?: "Gemini TTS failed to produce audio."
        }
    }

    /**
     * Streams one text segment from `v1beta/models/{modelId}:streamGenerateContent?alt=sse`,
     * decodes each PCM/WAV chunk as it arrives, writes it immediately to an `AudioTrack`,
     * and computes real-time speech amplitude for avatar lip synchronization.
     */
    private suspend fun streamGeminiTtsForChunk(
        chunkText: String,
        geminiApiKey: String,
        modelId: String,
        voiceName: String,
        speechSpeed: Float,
        genId: Long,
        playAudioLive: Boolean,
        onPlaybackStart: () -> Unit
    ): StreamResult = ttsSynthesisMutex.withLock {
        val cleanKey = geminiApiKey.trim()
        val cleanModel = modelId.trim().removePrefix("models/")
        val safeSpeed = speechSpeed.coerceIn(0.65f, 1.8f)

        val requestStartedMs = System.currentTimeMillis()
        _diagnosticState.value = TtsDiagnosticState(
            selectedModel = cleanModel,
            selectedVoice = voiceName,
            connectionStatus = "Connecting...",
            requestStatus = "Requesting SSE Stream",
            generationTimeMs = 0L,
            playbackStatus = if (playAudioLive) "Buffering" else "Prewarming",
            errorDetails = null,
            lastSpokenText = chunkText,
            canRetry = false
        )

        val payload = GeminiTtsParser.buildOfficialTtsRequestJson(chunkText, voiceName)
        val url = GeminiTtsParser.buildStreamEndpointUrl(cleanModel)

        val maxAttempts = 3 // Initial + up to 2 exponential-backoff retries ONLY for 429 / 5xx / transient IO
        var backoffMs = 250L
        var lastCode: Int? = null
        var lastErrorMsg = "Unknown TTS error"
        var lastIsPermanent = false

        for (attempt in 1..maxAttempts) {
            if (genId != speechGenerationId.get()) {
                return@withLock StreamResult.Failure(null, "Speech interrupted by user.", isPermanent = false)
            }

            val req = Request.Builder()
                .url(url)
                .addHeader("x-goog-api-key", cleanKey)
                .addHeader("Content-Type", "application/json")
                .addHeader("Accept", "text/event-stream, application/json")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()

            val call = client.newCall(req)
            activeNetworkCall = call

            var streamTrack: AudioTrack? = null
            var trackSampleRate = 24000
            var chunkCounter = 0
            var totalBytesWritten = 0L
            var playbackStartMs = 0L
            var firstChunkTimeMs = 0L
            var notifiedStart = false
            val aggregatedPcm = ByteArrayOutputStream()

            fun ensureStreamTrack(rate: Int): AudioTrack? {
                if (!playAudioLive) return null
                streamTrack?.let { existing ->
                    if (trackSampleRate == rate) return existing
                    try {
                        existing.stop()
                        existing.release()
                    } catch (_: Exception) {}
                    if (activeAudioTrack == existing) activeAudioTrack = null
                    streamTrack = null
                }

                val minBuf = AudioTrack.getMinBufferSize(
                    rate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBuf <= 0) return null
                val streamBufSize = maxOf(minBuf, 4096)
                val built = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(streamBufSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                if (built.state != AudioTrack.STATE_INITIALIZED) {
                    try { built.release() } catch (_: Exception) {}
                    return null
                }

                trackSampleRate = rate
                activeAudioTrack = built
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && safeSpeed != 1.0f) {
                    try {
                        built.playbackParams = PlaybackParams().setSpeed(safeSpeed)
                    } catch (_: Exception) {}
                }
                built.setVolume(1.0f)
                built.play()
                playbackStartMs = System.currentTimeMillis()
                streamTrack = built
                return built
            }

            fun pushDecodedChunk(decoded: DecodedAudioChunk) {
                if (genId != speechGenerationId.get() || decoded.pcmBytes.isEmpty()) return
                chunkCounter++
                if (firstChunkTimeMs == 0L) {
                    firstChunkTimeMs = System.currentTimeMillis() - requestStartedMs
                }
                aggregatedPcm.write(decoded.pcmBytes)

                if (playAudioLive) {
                    val track = ensureStreamTrack(decoded.sampleRate)
                    if (track != null) {
                        if (!notifiedStart) {
                            notifiedStart = true
                            onPlaybackStart()
                        }
                        _diagnosticState.value = _diagnosticState.value.copy(
                            connectionStatus = "Connected (Streaming)",
                            requestStatus = "Streaming (HTTP 200)",
                            generationTimeMs = firstChunkTimeMs,
                            playbackStatus = "Playing",
                            chunksStreamed = chunkCounter,
                            httpStatusCode = 200
                        )
                        var offset = 0
                        val pcm = decoded.pcmBytes
                        while (offset < pcm.size && genId == speechGenerationId.get()) {
                            val sliceLen = minOf(STREAM_AMPLITUDE_SLICE_BYTES, pcm.size - offset)
                            val amp = GeminiTtsParser.computeNormalizedAmplitude(pcm, offset, sliceLen)
                            _speechAmplitude.value = amp
                            val written = track.write(pcm, offset, sliceLen)
                            if (written <= 0) break
                            offset += written
                            totalBytesWritten += written
                        }
                    }
                }
            }

            try {
                val (httpCode, errBody) = call.execute().use { resp ->
                    val code = resp.code
                    if (code in 200..299 && resp.body != null) {
                        val source = resp.body!!.source()
                        val nonSseAccumulator = StringBuilder()
                        var sawSseEvent = false
                        val eventDataBuffer = StringBuilder()

                        while (!source.exhausted() && genId == speechGenerationId.get()) {
                            val line = source.readUtf8Line() ?: break
                            val trimmedLine = line.trimEnd()
                            if (trimmedLine.startsWith("data:")) {
                                sawSseEvent = true
                                val dataPart = trimmedLine.removePrefix("data:").trim()
                                if (dataPart == "[DONE]") break
                                if (dataPart.isNotEmpty()) {
                                    eventDataBuffer.append(dataPart)
                                    val candidateJson = eventDataBuffer.toString().trimEnd()
                                    if (candidateJson.endsWith("}") || candidateJson.endsWith("]")) {
                                        val extracted = GeminiTtsParser.extractAudioChunksFromJson(candidateJson)
                                        if (extracted.isNotEmpty()) {
                                            extracted.forEach { pushDecodedChunk(it) }
                                            eventDataBuffer.clear()
                                        } else {
                                            val isCompleteJson = try {
                                                if (candidateJson.startsWith("[")) {
                                                    org.json.JSONArray(candidateJson)
                                                } else {
                                                    org.json.JSONObject(candidateJson)
                                                }
                                                true
                                            } catch (_: Exception) {
                                                false
                                            }
                                            if (isCompleteJson) eventDataBuffer.clear()
                                        }
                                    }
                                }
                            } else if (sawSseEvent && trimmedLine.isBlank()) {
                                if (eventDataBuffer.isNotEmpty()) {
                                    GeminiTtsParser.extractAudioChunksFromJson(eventDataBuffer.toString())
                                        .forEach { pushDecodedChunk(it) }
                                    eventDataBuffer.clear()
                                }
                            } else if (!sawSseEvent && trimmedLine.isNotEmpty()) {
                                nonSseAccumulator.append(trimmedLine).append('\n')
                            }
                        }

                        if (eventDataBuffer.isNotEmpty() && genId == speechGenerationId.get()) {
                            GeminiTtsParser.extractAudioChunksFromJson(eventDataBuffer.toString())
                                .forEach { pushDecodedChunk(it) }
                        }
                        if (!sawSseEvent && nonSseAccumulator.isNotEmpty() && genId == speechGenerationId.get()) {
                            GeminiTtsParser.extractAudioChunksFromJson(nonSseAccumulator.toString())
                                .forEach { pushDecodedChunk(it) }
                        }
                        code to ""
                    } else {
                        code to (resp.body?.string() ?: "")
                    }
                }

                if (httpCode in 200..299) {
                    if (chunkCounter > 0 && aggregatedPcm.size() > 0) {
                        // Drain remaining AudioTrack playback duration crisply without dead tail air
                        if (playAudioLive && streamTrack != null && genId == speechGenerationId.get()) {
                            val totalAudioMs = ((totalBytesWritten * 1000L) / (trackSampleRate * 2L) / safeSpeed).toLong()
                            val elapsed = System.currentTimeMillis() - playbackStartMs
                            val remaining = (totalAudioMs - elapsed).coerceAtLeast(0L)
                            var waited = 0L
                            while (waited < remaining + 20L && genId == speechGenerationId.get()) {
                                val step = minOf(16L, (remaining + 20L) - waited)
                                delay(step)
                                waited += step
                            }
                        }
                        val genMs = if (firstChunkTimeMs > 0L) firstChunkTimeMs else (System.currentTimeMillis() - requestStartedMs)
                        return@withLock StreamResult.Success(
                            totalPcmBytes = aggregatedPcm.toByteArray(),
                            sampleRate = trackSampleRate,
                            chunksStreamed = chunkCounter,
                            modelUsed = cleanModel,
                            generationTimeMs = genMs
                        )
                    } else {
                        lastCode = httpCode
                        lastErrorMsg = "Gemini TTS ($cleanModel) returned HTTP 200 with no audio data."
                        lastIsPermanent = true
                        break
                    }
                } else {
                    val info = GeminiTtsParser.classifyHttpError(httpCode, cleanModel, errBody)
                    lastCode = httpCode
                    lastErrorMsg = info.userMessage
                    lastIsPermanent = info.isPermanentConfigOrNotFound

                    _diagnosticState.value = TtsDiagnosticState(
                        selectedModel = cleanModel,
                        selectedVoice = voiceName,
                        connectionStatus = "Error (HTTP $httpCode)",
                        requestStatus = "Failed (HTTP $httpCode)",
                        generationTimeMs = System.currentTimeMillis() - requestStartedMs,
                        playbackStatus = "Failed",
                        errorDetails = info.userMessage,
                        lastSpokenText = chunkText,
                        httpStatusCode = httpCode,
                        chunksStreamed = 0,
                        canRetry = true
                    )

                    val isZeroQuota = errBody.lowercase().let { it.contains("limit: 0") || it.contains("limit:0") }
                    // NEVER retry 400, 401, 403, 404 or zero-quota errors
                    if (!info.isRetryable || isZeroQuota || attempt == maxAttempts) {
                        break
                    }

                    _diagnosticState.value = _diagnosticState.value.copy(
                        requestStatus = "Retrying ($attempt/${maxAttempts - 1}) after HTTP $httpCode..."
                    )
                    delay(backoffMs)
                    backoffMs *= 2
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (genId != speechGenerationId.get()) {
                    return@withLock StreamResult.Failure(null, "Speech interrupted by user.", isPermanent = false)
                }
                lastErrorMsg = "Network error during Gemini TTS stream: ${e.localizedMessage ?: "Check connection"}"
                _diagnosticState.value = TtsDiagnosticState(
                    selectedModel = cleanModel,
                    selectedVoice = voiceName,
                    connectionStatus = "Network Error",
                    requestStatus = "Failed",
                    generationTimeMs = System.currentTimeMillis() - requestStartedMs,
                    playbackStatus = "Failed",
                    errorDetails = lastErrorMsg,
                    lastSpokenText = chunkText,
                    canRetry = true
                )
                if (attempt == maxAttempts) break
                delay(backoffMs)
                backoffMs *= 2
            } finally {
                if (activeNetworkCall === call) activeNetworkCall = null
                _speechAmplitude.value = 0f
                try {
                    streamTrack?.let {
                        if (it.playState == AudioTrack.PLAYSTATE_PLAYING) {
                            it.stop()
                        }
                        it.release()
                    }
                } catch (_: Exception) {}
                if (activeAudioTrack == streamTrack) activeAudioTrack = null
            }
        }

        return@withLock StreamResult.Failure(
            httpCode = lastCode,
            reason = lastErrorMsg,
            isPermanent = lastIsPermanent
        )
    }

    /**
     * Plays cached PCM bytes directly while updating `speechAmplitude` in sync with each audio slice.
     */
    private suspend fun playPcmWithAmplitudeSuspend(
        pcmData: ByteArray,
        sampleRate: Int,
        genId: Long,
        speechSpeed: Float,
        onStart: () -> Unit
    ) = withContext(Dispatchers.IO) {
        val validLength = pcmData.size and -2
        if (validLength <= 0 || genId != speechGenerationId.get()) return@withContext

        var track: AudioTrack? = null
        val safeSpeed = speechSpeed.coerceIn(0.65f, 1.8f)

        try {
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return@withContext

            val streamBufSize = maxOf(minBuf, 4096)
            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(streamBufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            if (track.state != AudioTrack.STATE_INITIALIZED || genId != speechGenerationId.get()) return@withContext

            activeAudioTrack = track
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && safeSpeed != 1.0f) {
                try {
                    track.playbackParams = PlaybackParams().setSpeed(safeSpeed)
                } catch (_: Exception) {}
            }

            val startedAt = System.currentTimeMillis()
            onStart()
            track.setVolume(1.0f)
            track.play()

            var offset = 0
            while (offset < validLength && isActive && genId == speechGenerationId.get()) {
                val sliceLen = minOf(STREAM_AMPLITUDE_SLICE_BYTES, validLength - offset)
                _speechAmplitude.value = GeminiTtsParser.computeNormalizedAmplitude(pcmData, offset, sliceLen)
                val written = track.write(pcmData, offset, sliceLen)
                if (written <= 0) break
                offset += written
            }

            if (genId == speechGenerationId.get() && isActive) {
                val totalAudioMs = ((validLength * 1000L) / (sampleRate * 2L) / safeSpeed).toLong()
                val elapsed = System.currentTimeMillis() - startedAt
                val remaining = (totalAudioMs - elapsed).coerceAtLeast(0L)
                var waited = 0L
                while (waited < remaining + 20L && genId == speechGenerationId.get()) {
                    val step = minOf(16L, (remaining + 20L) - waited)
                    delay(step)
                    waited += step
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.e("ElevenLabsClient", "Cached AudioTrack playback error", e)
        } finally {
            _speechAmplitude.value = 0f
            try {
                track?.let {
                    if (it.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        it.stop()
                    }
                    it.release()
                }
            } catch (_: Exception) {}
            if (activeAudioTrack == track) activeAudioTrack = null
        }
    }

    /**
     * Optional ElevenLabs BYOK playback when user explicitly configures an ElevenLabs key.
     */
    private suspend fun speakWithElevenLabs(
        cleanText: String,
        cleanKey: String,
        targetVoiceId: String,
        modelId: String,
        genId: Long,
        speechSpeed: Float,
        onStarted: () -> Unit
    ): String? {
        if (cleanKey.isBlank()) return "ElevenLabs API key missing."

        val cacheKey = cacheHash("eleven|$targetVoiceId|${cleanText.lowercase()}")
        val cachedMp3 = File(ttsDiskCacheDir, "$cacheKey.mp3")
        if (cachedMp3.exists() && cachedMp3.length() > 200L) {
            val copyForPlay = File(context.cacheDir, "myraa_play_${System.currentTimeMillis()}.mp3")
            cachedMp3.copyTo(copyForPlay, overwrite = true)
            playAudioFileSuspend(copyForPlay, genId, speechSpeed, onStarted, {})
            return null
        }

        if (System.currentTimeMillis() < elevenLabsCooldownUntilMs) {
            return "ElevenLabs rate limit (429) cooldown active — retrying shortly."
        }

        return try {
            val url = "https://api.elevenlabs.io/v1/text-to-speech/$targetVoiceId?optimize_streaming_latency=4"
            val jsonPayload = JSONObject().apply {
                put("text", cleanText)
                put("model_id", if (modelId.isNotBlank()) modelId.trim() else MODEL_ELEVEN_FLASH_V2_5)
                put("voice_settings", JSONObject().apply {
                    put("stability", 0.5)
                    put("similarity_boost", 0.75)
                })
            }

            val requestBody = jsonPayload.toString().toRequestBody("application/json".toMediaType())
            val request = Request.Builder()
                .url(url)
                .addHeader("xi-api-key", cleanKey)
                .addHeader("Content-Type", "application/json")
                .addHeader("Accept", "audio/mpeg")
                .post(requestBody)
                .build()

            var httpError: String? = null
            var hitRateLimit = false
            val audioBytes = ttsSynthesisMutex.withLock {
                var resultBytes: ByteArray? = null
                for (attempt in 1..2) {
                    val call = client.newCall(request)
                    activeNetworkCall = call
                    try {
                        val (code, bytes) = call.execute().use { response ->
                            if (response.isSuccessful && response.body != null) {
                                response.code to response.body!!.bytes()
                            } else {
                                response.code to null
                            }
                        }
                        if (bytes != null) {
                            resultBytes = bytes
                            break
                        }
                        if (code == 429 || code == 409) {
                            hitRateLimit = true
                            elevenLabsCooldownUntilMs = System.currentTimeMillis() + 12_000L
                            httpError = "ElevenLabs temporarily busy (HTTP $code)."
                            if (attempt == 1) {
                                delay(650L)
                                continue
                            }
                            break
                        } else if (code >= 500) {
                            httpError = "ElevenLabs temporary server error (HTTP $code)"
                            if (attempt == 1) {
                                delay(650L)
                                continue
                            }
                            break
                        } else {
                            httpError = "ElevenLabs error (HTTP $code)"
                            break
                        }
                    } finally {
                        if (activeNetworkCall === call) activeNetworkCall = null
                    }
                }
                resultBytes
            }

            if (audioBytes != null && audioBytes.size > 200 && genId == speechGenerationId.get()) {
                if (cleanText.length <= 160) {
                    saveBytesToDiskCache(cachedMp3, audioBytes)
                }
                val playFile = File(context.cacheDir, "myraa_speech_${System.currentTimeMillis()}.mp3")
                FileOutputStream(playFile).use { it.write(audioBytes) }
                playAudioFileSuspend(playFile, genId, speechSpeed, onStarted, {})
                null
            } else {
                if (hitRateLimit) httpError else (httpError ?: "ElevenLabs returned empty audio.")
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            "ElevenLabs unavailable: ${e.localizedMessage ?: "Network error"}"
        }
    }

    /**
     * Splits multi-sentence text into natural sentence segments for fast streaming pipelining.
     */
    internal fun splitIntoFastSpeechChunks(text: String, maxChunkChars: Int = 160): List<String> {
        val clean = text.trim()
        if (clean.length <= maxChunkChars) return listOf(clean)

        val rawSentences = clean.split(Regex("(?<=[.!?।])\\s+"))
            .map { it.trim() }
            .filter { it.isNotBlank() }

        if (rawSentences.size <= 1) return listOf(clean)

        val chunks = mutableListOf<String>()
        val current = StringBuilder()
        for (sentence in rawSentences) {
            if (current.isEmpty()) {
                current.append(sentence)
            } else if (current.length + 1 + sentence.length <= maxChunkChars) {
                current.append(' ').append(sentence)
            } else {
                chunks.add(current.toString())
                current.clear()
                current.append(sentence)
            }
        }
        if (current.isNotEmpty()) chunks.add(current.toString())
        return chunks.ifEmpty { listOf(clean) }
    }

    private fun loadCachedGeminiPcm(text: String, modelId: String, voiceName: String): CachedPcmAudio? {
        val memKey = "${modelId}|${voiceName}:${text.lowercase()}"
        phrasePcmCache[memKey]?.let { return it }

        val hash = cacheHash("gemini|$modelId|$voiceName|${text.lowercase()}")
        val diskFile = ttsDiskCacheDir.listFiles { _, name -> name.startsWith("${hash}_") && name.endsWith(".pcm") }
            ?.firstOrNull() ?: return null
        return try {
            val rateStr = diskFile.name.substringAfterLast('_').substringBefore(".pcm")
            val rate = rateStr.toIntOrNull() ?: 24000
            val bytes = diskFile.readBytes()
            if (bytes.size > 64) {
                diskFile.setLastModified(System.currentTimeMillis())
                CachedPcmAudio(bytes, rate).also {
                    if (phrasePcmCache.size > 64) phrasePcmCache.clear()
                    phrasePcmCache[memKey] = it
                }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun saveCachedGeminiPcm(
        text: String,
        modelId: String,
        voiceName: String,
        pcmBytes: ByteArray,
        sampleRate: Int
    ) {
        if (pcmBytes.size < 64) return
        val memKey = "${modelId}|${voiceName}:${text.lowercase()}"
        if (phrasePcmCache.size > 64) phrasePcmCache.clear()
        phrasePcmCache[memKey] = CachedPcmAudio(pcmBytes, sampleRate)

        val hash = cacheHash("gemini|$modelId|$voiceName|${text.lowercase()}")
        val outFile = File(ttsDiskCacheDir, "${hash}_${sampleRate}.pcm")
        clientScope.launch {
            saveBytesToDiskCache(outFile, pcmBytes)
        }
    }

    private fun saveBytesToDiskCache(target: File, data: ByteArray) {
        try {
            FileOutputStream(target).use { it.write(data) }
            val all = ttsDiskCacheDir.listFiles() ?: return
            if (all.size > MAX_DISK_CACHE_FILES) {
                all.sortedBy { it.lastModified() }
                    .take(all.size - MAX_DISK_CACHE_FILES)
                    .forEach { it.delete() }
            }
        } catch (_: Exception) {}
    }

    private fun cacheHash(key: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }

    private fun requestSpeechAudioFocus() {
        try {
            val am = audioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(false)
                    .build()
                audioFocusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            }
        } catch (_: Exception) {}
    }

    private fun abandonSpeechAudioFocus() {
        try {
            val am = audioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
                audioFocusRequest = null
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
        } catch (_: Exception) {}
    }

    private suspend fun playAudioFileSuspend(
        file: File,
        genId: Long,
        speechSpeed: Float,
        onStart: () -> Unit,
        onEnd: () -> Unit
    ) = suspendCancellableCoroutine<Unit> { cont ->
        cont.invokeOnCancellation {
            mainHandler.post {
                releaseMediaPlayerOnly()
                try { file.delete() } catch (_: Exception) {}
            }
        }
        mainHandler.post {
            if (genId != speechGenerationId.get()) {
                try { file.delete() } catch (_: Exception) {}
                onEnd()
                if (cont.isActive) cont.resume(Unit)
                return@post
            }

            var completedCalled = false
            fun safeFinish() {
                if (!completedCalled) {
                    completedCalled = true
                    try { file.delete() } catch (_: Exception) {}
                    onEnd()
                    if (cont.isActive) cont.resume(Unit)
                }
            }

            try {
                releaseMediaPlayerOnly()
                isMediaPlayerPrepared = false
                val mp = MediaPlayer()
                activeMediaPlayer = mp

                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .build()
                )
                mp.setVolume(1.0f, 1.0f)

                FileInputStream(file).use { fis ->
                    mp.setDataSource(fis.fd)
                }

                mp.setOnPreparedListener { preparedMp ->
                    if (genId != speechGenerationId.get() || activeMediaPlayer !== preparedMp) {
                        isMediaPlayerPrepared = false
                        try {
                            preparedMp.setOnPreparedListener(null)
                            preparedMp.setOnCompletionListener(null)
                            preparedMp.setOnErrorListener(null)
                            preparedMp.release()
                        } catch (_: Exception) {}
                        if (activeMediaPlayer == preparedMp) activeMediaPlayer = null
                        safeFinish()
                        return@setOnPreparedListener
                    }
                    isMediaPlayerPrepared = true
                    onStart()
                    preparedMp.start()

                    val safeSpeed = speechSpeed.coerceIn(0.65f, 1.8f)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && safeSpeed != 1.0f) {
                        try {
                            preparedMp.playbackParams = preparedMp.playbackParams.setSpeed(safeSpeed)
                        } catch (_: Exception) {}
                    }

                    val duration = try { preparedMp.duration } catch (_: Exception) { 0 }
                    val timeout = if (duration > 0) (duration / safeSpeed).toLong() + 1500L else 12000L
                    activeMediaTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                    val timeoutTask = Runnable { safeFinish() }
                    activeMediaTimeoutRunnable = timeoutTask
                    mainHandler.postDelayed(timeoutTask, timeout)
                }
                mp.setOnCompletionListener { completedMp ->
                    isMediaPlayerPrepared = false
                    try {
                        completedMp.setOnPreparedListener(null)
                        completedMp.setOnCompletionListener(null)
                        completedMp.setOnErrorListener(null)
                        completedMp.release()
                    } catch (_: Exception) {}
                    if (activeMediaPlayer == completedMp) activeMediaPlayer = null
                    safeFinish()
                }
                mp.setOnErrorListener { errorMp, what, extra ->
                    isMediaPlayerPrepared = false
                    Log.e("ElevenLabsClient", "MediaPlayer error: what=$what, extra=$extra")
                    try {
                        errorMp.setOnPreparedListener(null)
                        errorMp.setOnCompletionListener(null)
                        errorMp.setOnErrorListener(null)
                        errorMp.release()
                    } catch (_: Exception) {}
                    if (activeAudioTrack == null && activeMediaPlayer == errorMp) activeMediaPlayer = null
                    safeFinish()
                    true
                }
                mp.prepareAsync()
            } catch (e: Exception) {
                isMediaPlayerPrepared = false
                Log.e("ElevenLabsClient", "Failed to play audio file", e)
                safeFinish()
            }
        }
    }

    private fun releaseMediaPlayerOnly() {
        val wasPrepared = isMediaPlayerPrepared
        isMediaPlayerPrepared = false
        try {
            activeMediaPlayer?.let { mp ->
                mp.setOnPreparedListener(null)
                mp.setOnCompletionListener(null)
                mp.setOnErrorListener(null)
                if (wasPrepared) {
                    try {
                        if (mp.isPlaying) mp.stop()
                    } catch (_: Exception) {}
                }
                mp.release()
            }
        } catch (_: Exception) {}
        activeMediaPlayer = null
    }

    fun stopSpeaking() {
        speechGenerationId.incrementAndGet()
        activeSpeechJob?.cancel()
        activeSpeechJob = null
        try {
            activeNetworkCall?.cancel()
        } catch (_: Exception) {}
        activeNetworkCall = null
        _speechAmplitude.value = 0f
        activeMediaTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        activeMediaTimeoutRunnable = null
        releaseMediaPlayerOnly()
        try {
            activeAudioTrack?.let {
                if (it.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    it.pause()
                    it.flush()
                    it.stop()
                }
                it.release()
            }
        } catch (e: Exception) {
            Log.e("ElevenLabsClient", "Error stopping AudioTrack", e)
        }
        activeAudioTrack = null
        if (_diagnosticState.value.playbackStatus == "Playing" || _diagnosticState.value.playbackStatus == "Buffering") {
            _diagnosticState.value = _diagnosticState.value.copy(
                requestStatus = "Interrupted",
                playbackStatus = "Stopped"
            )
        }
        abandonSpeechAudioFocus()
    }

    fun shutdown() {
        stopSpeaking()
        clientScope.cancel()
    }
}
