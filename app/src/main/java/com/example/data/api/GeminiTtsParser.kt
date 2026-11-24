package com.example.data.api

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.sqrt

data class DecodedAudioChunk(
    val pcmBytes: ByteArray,
    val sampleRate: Int,
    val isWavContainer: Boolean,
    val rawBytesForCache: ByteArray
)

data class TtsHttpErrorInfo(
    val code: Int,
    val userMessage: String,
    val isRetryable: Boolean,
    val isPermanentConfigOrNotFound: Boolean
)

/**
 * Pure Kotlin/Android parser and validator for Google Gemini Official TTS requests & streaming responses.
 * Handles SSE chunks, JSON arrays/objects, RIFF WAV header unwrapping, raw L16 PCM extraction,
 * amplitude calculation for avatar lip-sync, and honest HTTP 400/401/403/404/429 error diagnostics.
 */
object GeminiTtsParser {

    const val MODEL_FAST_LITE = "gemini-3.8-flash-lite-tts"
    const val MODEL_EXPRESSIVE = "gemini-3.8-flash-tts"
    const val MODEL_PREVIEW_FALLBACK = "gemini-2.5-flash-preview-tts"

    val OFFICIAL_TTS_MODELS = listOf(
        MODEL_FAST_LITE,
        MODEL_EXPRESSIVE,
        MODEL_PREVIEW_FALLBACK
    )

    val MYRAA_VOICES = listOf("Aoede", "Kore", "Zephyr", "Leda")
    val JARVIS_VOICES = listOf("Orus", "Fenrir", "Puck", "Charon")

    private val MODEL_ID_REGEX = Regex("^[a-zA-Z0-9._-]{4,80}$")

    /**
     * Validates inputs before firing a Gemini TTS request. Returns null if valid, or a readable diagnostic error.
     */
    fun validateTtsRequest(apiKey: String, modelId: String, text: String): String? {
        if (apiKey.trim().isBlank()) {
            return "Gemini API key is missing. Add your key in Settings to use Gemini Neural TTS."
        }
        val cleanModel = modelId.trim().removePrefix("models/")
        if (!MODEL_ID_REGEX.matches(cleanModel)) {
            return "Invalid Gemini TTS model ID '$modelId'."
        }
        if (text.trim().isBlank()) {
            return "Cannot synthesize empty text."
        }
        return null
    }

    /**
     * Builds the official Gemini `streamGenerateContent` / `generateContent` JSON request body
     * targeting Google's Generative Language API v1beta endpoint.
     */
    fun buildOfficialTtsRequestJson(text: String, voiceName: String): JSONObject {
        val safeVoice = voiceName.trim().ifBlank { "Aoede" }
        return JSONObject().apply {
            put("contents", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().apply {
                        put(JSONObject().put("text", text.trim()))
                    })
                })
            })
            put("generationConfig", JSONObject().apply {
                put("responseModalities", JSONArray().put("AUDIO"))
                put("speechConfig", JSONObject().apply {
                    put("voiceConfig", JSONObject().apply {
                        put("prebuiltVoiceConfig", JSONObject().apply {
                            put("voiceName", safeVoice)
                        })
                    })
                })
            })
        }
    }

    fun buildStreamEndpointUrl(modelId: String): String {
        val cleanModel = modelId.trim().removePrefix("models/")
        return "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:streamGenerateContent?alt=sse"
    }

    fun buildGenerateEndpointUrl(modelId: String): String {
        val cleanModel = modelId.trim().removePrefix("models/")
        return "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:generateContent"
    }

    /**
     * Extracts all inline audio chunks from a single Gemini SSE/JSON response object.
     * Supports both raw PCM (`audio/L16;codec=pcm;rate=24000`) and WAV (`audio/wav` / RIFF header).
     */
    fun extractAudioChunksFromJson(rawJson: String): List<DecodedAudioChunk> {
        if (rawJson.isBlank()) return emptyList()
        val trimmed = rawJson.trim()
        val results = mutableListOf<DecodedAudioChunk>()
        try {
            if (trimmed.startsWith("[")) {
                val arr = JSONArray(trimmed)
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { extractFromCandidateObject(it, results) }
                }
            } else {
                extractFromCandidateObject(JSONObject(trimmed), results)
            }
        } catch (_: Exception) {
            return emptyList()
        }
        return results
    }

    private fun extractFromCandidateObject(root: JSONObject, out: MutableList<DecodedAudioChunk>) {
        val candidates = root.optJSONArray("candidates") ?: return
        for (c in 0 until candidates.length()) {
            val parts = candidates.optJSONObject(c)
                ?.optJSONObject("content")
                ?.optJSONArray("parts") ?: continue
            for (p in 0 until parts.length()) {
                val inlineData = parts.optJSONObject(p)?.optJSONObject("inlineData") ?: continue
                val b64 = inlineData.optString("data", "")
                if (b64.isBlank()) continue
                val rawBytes = try {
                    Base64.decode(b64, Base64.DEFAULT)
                } catch (_: Exception) {
                    ByteArray(0)
                }
                if (rawBytes.size < 32) continue

                val mimeType = inlineData.optString("mimeType", "audio/L16;codec=pcm;rate=24000")
                val isRiffWav = isRiffWavHeader(rawBytes)
                if (isRiffWav) {
                    val (pcmBytes, rate) = unwrapWavToPcm(rawBytes)
                    if (pcmBytes.isNotEmpty()) {
                        out += DecodedAudioChunk(
                            pcmBytes = pcmBytes,
                            sampleRate = rate,
                            isWavContainer = true,
                            rawBytesForCache = pcmBytes
                        )
                    }
                } else {
                    val rate = parseSampleRateFromMimeType(mimeType)
                    val evenLen = rawBytes.size and -2
                    if (evenLen > 0) {
                        val alignedPcm = if (evenLen == rawBytes.size) rawBytes else rawBytes.copyOf(evenLen)
                        out += DecodedAudioChunk(
                            pcmBytes = alignedPcm,
                            sampleRate = rate,
                            isWavContainer = false,
                            rawBytesForCache = alignedPcm
                        )
                    }
                }
            }
        }
    }

    fun isRiffWavHeader(bytes: ByteArray): Boolean {
        return bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'A'.code.toByte() &&
            bytes[10] == 'V'.code.toByte() &&
            bytes[11] == 'E'.code.toByte()
    }

    /**
     * Parses RIFF/WAVE subchunks cleanly so WAV metadata/headers are never played as loud audio clicks
     * and returns `(rawPcm16Bytes, sampleRateHz)`.
     */
    fun unwrapWavToPcm(wavBytes: ByteArray): Pair<ByteArray, Int> {
        if (!isRiffWavHeader(wavBytes) || wavBytes.size < 44) {
            return wavBytes to 24000
        }
        var sampleRate = 24000
        var offset = 12
        while (offset + 8 <= wavBytes.size) {
            val chunkId = String(wavBytes, offset, 4, Charsets.US_ASCII)
            val chunkSize = readIntLE(wavBytes, offset + 4).coerceAtLeast(0)
            val payloadStart = offset + 8
            if (chunkId == "fmt " && payloadStart + 8 <= wavBytes.size) {
                val parsedRate = readIntLE(wavBytes, payloadStart + 4)
                if (parsedRate in 8000..96000) {
                    sampleRate = parsedRate
                }
            } else if (chunkId == "data" && payloadStart <= wavBytes.size) {
                val available = (wavBytes.size - payloadStart).coerceAtMost(chunkSize)
                val evenLen = available and -2
                return if (evenLen > 0) {
                    wavBytes.copyOfRange(payloadStart, payloadStart + evenLen) to sampleRate
                } else {
                    ByteArray(0) to sampleRate
                }
            }
            val paddedSize = if (chunkSize % 2 == 1) chunkSize + 1 else chunkSize
            val next = payloadStart + paddedSize
            if (next <= offset) break
            offset = next
        }
        val fallbackStart = 44.coerceAtMost(wavBytes.size)
        val len = (wavBytes.size - fallbackStart) and -2
        return if (len > 0) {
            wavBytes.copyOfRange(fallbackStart, fallbackStart + len) to sampleRate
        } else {
            ByteArray(0) to sampleRate
        }
    }

    private fun readIntLE(b: ByteArray, idx: Int): Int {
        return (b[idx].toInt() and 0xFF) or
            ((b[idx + 1].toInt() and 0xFF) shl 8) or
            ((b[idx + 2].toInt() and 0xFF) shl 16) or
            ((b[idx + 3].toInt() and 0xFF) shl 24)
    }

    fun parseSampleRateFromMimeType(mimeType: String): Int {
        return Regex("rate=(\\d+)").find(mimeType)?.groupValues?.get(1)?.toIntOrNull()
            ?.takeIf { it in 8000..96000 } ?: 24000
    }

    fun computeNormalizedAmplitude(pcm16Le: ByteArray, offset: Int = 0, length: Int = pcm16Le.size): Float {
        val end = minOf(pcm16Le.size, offset + length)
        val pairs = (end - offset) / 2
        if (pairs <= 0) return 0f
        var sumSq = 0.0
        var i = offset
        while (i + 1 < end) {
            val lo = pcm16Le[i].toInt() and 0xFF
            val hi = pcm16Le[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toDouble()
            sumSq += sample * sample
            i += 2
        }
        val rms = sqrt(sumSq / pairs) / 32768.0
        return (rms * 3.8).toFloat().coerceIn(0f, 1f)
    }

    fun parseServerErrorMessage(rawBody: String): String {
        if (rawBody.isBlank()) return "Empty error response"
        return try {
            val root = JSONObject(rawBody)
            root.optJSONObject("error")?.optString("message")?.ifBlank { null }
                ?: root.optString("message").ifBlank { null }
                ?: rawBody.take(140)
        } catch (_: Exception) {
            rawBody.take(140)
        }
    }

    fun classifyHttpError(code: Int, modelId: String, rawBody: String): TtsHttpErrorInfo {
        val serverMsg = parseServerErrorMessage(rawBody)
        return when (code) {
            400 -> TtsHttpErrorInfo(
                code = 400,
                userMessage = "Invalid TTS request (HTTP 400) for $modelId: $serverMsg",
                isRetryable = false,
                isPermanentConfigOrNotFound = true
            )
            401, 403 -> TtsHttpErrorInfo(
                code = code,
                userMessage = "API key unauthorized (HTTP $code): Check your Gemini API key in Settings. $serverMsg",
                isRetryable = false,
                isPermanentConfigOrNotFound = true
            )
            404 -> TtsHttpErrorInfo(
                code = 404,
                userMessage = "TTS model or endpoint not found (HTTP 404) for '$modelId'. Verify model ID or switch TTS model in Settings.",
                isRetryable = false,
                isPermanentConfigOrNotFound = true
            )
            429 -> TtsHttpErrorInfo(
                code = 429,
                userMessage = "Google Gemini TTS rate limit / quota reached (HTTP 429) for $modelId. Wait a moment or tap Retry.",
                isRetryable = true,
                isPermanentConfigOrNotFound = false
            )
            in 500..599 -> TtsHttpErrorInfo(
                code = code,
                userMessage = "Gemini TTS service temporarily unavailable (HTTP $code). Tap Retry.",
                isRetryable = true,
                isPermanentConfigOrNotFound = false
            )
            else -> TtsHttpErrorInfo(
                code = code,
                userMessage = "Gemini TTS failed (HTTP $code): $serverMsg",
                isRetryable = false,
                isPermanentConfigOrNotFound = false
            )
        }
    }
}
