package com.example.assistant

/**
 * Dual Assistant Persona definitions sharing one unified brain, memory,
 * conversation history, permissions, and ongoing task state.
 */
enum class AssistantPersona(
    val id: String,
    val displayName: String,
    val defaultVoiceName: String,
    val subtitle: String,
    val activationBanner: String
) {
    MYRAA(
        id = "myraa",
        displayName = "MYRAA",
        defaultVoiceName = "Aoede",
        subtitle = "Warm Companion • Hindi, Hinglish & English",
        activationBanner = "MYRAA MODE ACTIVATED"
    ),
    JARVIS(
        id = "jarvis",
        displayName = "JARVIS",
        defaultVoiceName = "Orus",
        subtitle = "Futuristic Tactical AI • Precision & Systems",
        activationBanner = "JARVIS MODE ACTIVATED"
    );

    companion object {
        fun fromId(raw: String?): AssistantPersona {
            return when (raw?.trim()?.lowercase()) {
                "jarvis" -> JARVIS
                else -> MYRAA
            }
        }
    }
}

/**
 * Single conversation message inside the shared cross-assistant history.
 */
data class ConversationTurn(
    val id: String,
    val isUser: Boolean,
    val speakerLabel: String,
    val text: String,
    val assistant: AssistantPersona,
    val actionType: String = "CHAT",
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Shared ongoing task state preserved seamlessly when switching between MYRAA and JARVIS.
 */
data class SharedTaskContext(
    val activeTaskType: String = "",
    val activeTaskTitle: String = "",
    val activeTaskPrompt: String = "",
    val progressSummary: String = "",
    val isInProgress: Boolean = false,
    val updatedAtMs: Long = System.currentTimeMillis()
)

/**
 * Live diagnostics snapshot for the Gemini TTS Diagnostic Panel.
 */
data class TtsDiagnosticState(
    val selectedModel: String = "gemini-3.8-flash-lite-tts",
    val selectedVoice: String = "Aoede",
    val connectionStatus: String = "Ready",
    val requestStatus: String = "Idle",
    val generationTimeMs: Long = 0L,
    val playbackStatus: String = "Idle",
    val errorDetails: String? = null,
    val lastSpokenText: String = "",
    val httpStatusCode: Int? = null,
    val chunksStreamed: Int = 0,
    val canRetry: Boolean = false
)

sealed class VoiceRouteMatch {
    data class SwitchToJarvis(val trailingCommand: String = "") : VoiceRouteMatch()
    data class SwitchToMyraa(val trailingCommand: String = "") : VoiceRouteMatch()
    data class WakeWordHeyMyraa(val trailingCommand: String = "") : VoiceRouteMatch()
    object None : VoiceRouteMatch()
}

/**
 * Deterministic router for wake phrases ("Hey Myraa") and bilingual assistant switching commands.
 */
object VoiceCommandRouter {

    private val switchToJarvisExact = listOf(
        "jarvis pe switch karo",
        "jarvis par switch karo",
        "jarvis me switch karo",
        "jarvis ko bulao",
        "jarvis bulao",
        "jarvis activate karo",
        "activate jarvis",
        "switch to jarvis",
        "call jarvis",
        "jarvis mode",
        "jarvis on",
        "hey jarvis",
        "ok jarvis",
        "hi jarvis",
        "jarvis"
    )

    private val switchToMyraaExact = listOf(
        "myraa pe switch karo",
        "myra pe switch karo",
        "myraa par switch karo",
        "myra par switch karo",
        "myraa me switch karo",
        "myra me switch karo",
        "myraa ko bulao",
        "myra ko bulao",
        "myraa activate karo",
        "myra activate karo",
        "activate myraa",
        "activate myra",
        "switch to myraa",
        "switch to myra",
        "call myraa",
        "call myra",
        "myraa mode",
        "myra mode"
    )

    private val heyMyraaWakePhrases = listOf(
        "hey myraa",
        "hey myra",
        "ok myraa",
        "ok myra",
        "hi myraa",
        "hi myra",
        "suno myraa",
        "suno myra"
    )

    private fun normalize(raw: String): String {
        return raw.lowercase()
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun match(rawInput: String, activeAssistant: AssistantPersona): VoiceRouteMatch {
        val norm = normalize(rawInput)
        if (norm.isBlank()) return VoiceRouteMatch.None

        // 1. Check Jarvis activation / switch
        for (phrase in switchToJarvisExact) {
            if (norm == phrase) {
                return VoiceRouteMatch.SwitchToJarvis()
            }
            if (phrase.length > 6 && norm.startsWith("$phrase ")) {
                val remainder = rawInput.trim().drop(phrase.length).trimStart(',', '.', '!', '?', ' ')
                return VoiceRouteMatch.SwitchToJarvis(remainder)
            }
        }
        if ((norm.contains("switch") || norm.contains("activate") || norm.contains("bulao")) && norm.contains("jarvis")) {
            return VoiceRouteMatch.SwitchToJarvis()
        }

        // 2. Check explicit switch back to Myraa
        for (phrase in switchToMyraaExact) {
            if (norm == phrase) {
                return VoiceRouteMatch.SwitchToMyraa()
            }
            if (norm.startsWith("$phrase ")) {
                val remainder = rawInput.trim().drop(phrase.length).trimStart(',', '.', '!', '?', ' ')
                return VoiceRouteMatch.SwitchToMyraa(remainder)
            }
        }
        if ((norm.contains("switch") || norm.contains("activate") || norm.contains("bulao")) &&
            (norm.contains("myraa") || norm.contains("myra"))
        ) {
            return VoiceRouteMatch.SwitchToMyraa()
        }

        // 3. Check "Hey Myraa" wake phrase:
        //    - If Jarvis was active -> switches back to MYRAA AND wakes up listening
        //    - If standalone "Hey Myraa" -> triggers wake greeting "Yes, I'm listening!"
        //    - If "Hey Myraa <command>" while Myraa is active -> returns WakeWordHeyMyraa with trailingCommand
        for (wake in heyMyraaWakePhrases) {
            if (norm == wake) {
                return if (activeAssistant == AssistantPersona.JARVIS) {
                    VoiceRouteMatch.SwitchToMyraa()
                } else {
                    VoiceRouteMatch.WakeWordHeyMyraa()
                }
            }
            if (norm.startsWith("$wake ")) {
                val trailing = extractTrailingAfterWake(rawInput, wake)
                return if (activeAssistant == AssistantPersona.JARVIS) {
                    VoiceRouteMatch.SwitchToMyraa(trailing)
                } else {
                    VoiceRouteMatch.WakeWordHeyMyraa(trailing)
                }
            }
        }

        return VoiceRouteMatch.None
    }

    private fun extractTrailingAfterWake(rawInput: String, wakeNormalized: String): String {
        val tokens = wakeNormalized.split(" ")
        val pattern = tokens.joinToString("\\s+") { Regex.escape(it) }
        return rawInput.trim()
            .replaceFirst(Regex("^\\s*$pattern[,!.?:\\s]*", RegexOption.IGNORE_CASE), "")
            .trim()
    }
}
