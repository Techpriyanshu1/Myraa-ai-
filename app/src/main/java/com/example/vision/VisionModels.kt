package com.example.vision

import kotlin.math.abs

enum class BodyFraming(val displayLabel: String) {
    NO_PERSON("Scanning..."),
    FACE_CLOSE_UP("Face Close-Up"),
    HALF_BODY("Half Body"),
    FULL_BODY("Full Body")
}

enum class MotionGesture(val displayLabel: String, val badgeEmoji: String) {
    NONE("Still", "•"),
    WAVE_HAND("Wave Detected", "👋"),
    LEAN_IN("Leaning In", "👀"),
    HEAD_NOD("Head Nod", "🙂"),
    BIG_BODY_MOVE("Body Motion", "🕺"),
    PERSON_RETURNED("Welcome Back", "✨")
}

data class NormalizedFaceRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val eyeDistanceNorm: Float
)

data class ZoneMotionMetrics(
    val overall: Float = 0f,
    val headCenter: Float = 0f,
    val leftUpperArm: Float = 0f,
    val rightUpperArm: Float = 0f,
    val torso: Float = 0f,
    val lowerBody: Float = 0f
)

data class VisionSnapshotState(
    val isActive: Boolean = false,
    val isFrontCamera: Boolean = true,
    val faceDetected: Boolean = false,
    val faceCount: Int = 0,
    val faceRect: NormalizedFaceRect? = null,
    val framing: BodyFraming = BodyFraming.NO_PERSON,
    val motionEnergy: Float = 0f,
    val lastGesture: MotionGesture = MotionGesture.NONE,
    val lastReactionText: String? = null,
    val statusMessage: String = "Vision OFF",
    val errorMessage: String? = null,
    val updatedAtMs: Long = 0L
) {
    fun toPromptSummary(): String {
        if (!isActive) return ""
        val parts = mutableListOf<String>()
        parts += "Camera=${if (isFrontCamera) "front" else "rear"}"
        parts += if (faceDetected) "Faces=$faceCount (${framing.displayLabel})" else "No clear face in frame (${framing.displayLabel})"
        parts += "Motion=${(motionEnergy * 100).toInt()}%"
        if (lastGesture != MotionGesture.NONE) {
            parts += "RecentGesture=${lastGesture.displayLabel}"
        }
        return parts.joinToString(", ")
    }
}

data class VisionReactionEvent(
    val gesture: MotionGesture,
    val framing: BodyFraming,
    val motionEnergy: Float,
    val faceDetected: Boolean,
    val snapshotBase64: String?,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Pure-Kotlin real-time zone motion and body-framing analyzer.
 * Analyzes downscaled Y-plane luminance frames + optional face eye-distance ratio
 * to classify face close-up, half-body, full-body framing, hand waves, lean-ins,
 * head nods, full-body moves, and user return events — zero ML model download needed.
 */
class BodyMotionAnalyzer(
    private val gridWidth: Int = 64,
    private val gridHeight: Int = 48
) {
    private var prevLuma: ByteArray? = null
    private var prevEyeDistanceNorm: Float = 0f
    private var lastPersonSeenMs: Long = 0L
    private var personWasAway: Boolean = true
    private var lastGestureEmittedMs: Long = 0L

    private var smoothedOverall: Float = 0f

    fun reset() {
        prevLuma = null
        prevEyeDistanceNorm = 0f
        lastPersonSeenMs = 0L
        personWasAway = true
        lastGestureEmittedMs = 0L
        smoothedOverall = 0f
    }

    data class AnalysisOutput(
        val metrics: ZoneMotionMetrics,
        val framing: BodyFraming,
        val gesture: MotionGesture,
        val shouldEmitReaction: Boolean
    )

    fun analyzeFrame(
        lumaGrid: ByteArray,
        faceDetected: Boolean,
        eyeDistanceNorm: Float,
        nowMs: Long = System.currentTimeMillis()
    ): AnalysisOutput {
        val expectedSize = gridWidth * gridHeight
        if (lumaGrid.size < expectedSize) {
            return AnalysisOutput(
                metrics = ZoneMotionMetrics(),
                framing = if (faceDetected) classifyFraming(true, eyeDistanceNorm, ZoneMotionMetrics()) else BodyFraming.NO_PERSON,
                gesture = MotionGesture.NONE,
                shouldEmitReaction = false
            )
        }

        val previous = prevLuma
        val metrics = if (previous != null && previous.size == expectedSize) {
            computeZoneMotion(previous, lumaGrid)
        } else {
            ZoneMotionMetrics()
        }
        prevLuma = lumaGrid.copyOf(expectedSize)

        smoothedOverall = smoothedOverall * 0.55f + metrics.overall * 0.45f
        val framing = classifyFraming(faceDetected, eyeDistanceNorm, metrics)

        val personPresentNow = faceDetected || metrics.overall >= 0.08f
        var detectedGesture = MotionGesture.NONE
        var emitReaction = false

        if (personPresentNow) {
            val awayDuration = if (lastPersonSeenMs == 0L) Long.MAX_VALUE else nowMs - lastPersonSeenMs
            if (personWasAway && faceDetected && awayDuration >= 4_500L) {
                detectedGesture = MotionGesture.PERSON_RETURNED
            }
            personWasAway = false
            lastPersonSeenMs = nowMs
        } else if (lastPersonSeenMs > 0L && nowMs - lastPersonSeenMs >= 4_500L) {
            personWasAway = true
        }

        if (detectedGesture == MotionGesture.NONE && previous != null) {
            val eyeGrowth = if (faceDetected && prevEyeDistanceNorm > 0.02f) {
                (eyeDistanceNorm - prevEyeDistanceNorm) / prevEyeDistanceNorm
            } else 0f

            val armPeak = maxOf(metrics.leftUpperArm, metrics.rightUpperArm)
            val isArmWave = armPeak >= 0.16f && armPeak >= metrics.torso * 1.35f && metrics.lowerBody < 0.22f
            val isBigBodyMove = (metrics.torso >= 0.16f && metrics.lowerBody >= 0.11f) || metrics.overall >= 0.24f
            val isLeanIn = faceDetected && eyeGrowth >= 0.24f
            val isHeadNod = faceDetected && metrics.headCenter >= 0.14f && metrics.lowerBody < 0.08f && armPeak < 0.12f

            detectedGesture = when {
                isLeanIn -> MotionGesture.LEAN_IN
                isArmWave -> MotionGesture.WAVE_HAND
                isBigBodyMove -> MotionGesture.BIG_BODY_MOVE
                isHeadNod -> MotionGesture.HEAD_NOD
                else -> MotionGesture.NONE
            }
        }

        if (faceDetected && eyeDistanceNorm > 0.02f) {
            prevEyeDistanceNorm = if (prevEyeDistanceNorm <= 0.02f) {
                eyeDistanceNorm
            } else {
                prevEyeDistanceNorm * 0.65f + eyeDistanceNorm * 0.35f
            }
        }

        val reactionCooldownMs = when (detectedGesture) {
            MotionGesture.PERSON_RETURNED -> 8_000L
            MotionGesture.WAVE_HAND -> 6_500L
            MotionGesture.LEAN_IN -> 9_000L
            MotionGesture.BIG_BODY_MOVE -> 9_500L
            MotionGesture.HEAD_NOD -> 11_000L
            MotionGesture.NONE -> Long.MAX_VALUE
        }

        if (detectedGesture != MotionGesture.NONE && (nowMs - lastGestureEmittedMs) >= reactionCooldownMs) {
            lastGestureEmittedMs = nowMs
            emitReaction = true
        }

        return AnalysisOutput(
            metrics = metrics.copy(overall = smoothedOverall.coerceIn(0f, 1f)),
            framing = framing,
            gesture = detectedGesture,
            shouldEmitReaction = emitReaction
        )
    }

    private fun computeZoneMotion(prev: ByteArray, curr: ByteArray): ZoneMotionMetrics {
        var totalSum = 0.0
        var headSum = 0.0; var headCount = 0
        var leftSum = 0.0; var leftCount = 0
        var rightSum = 0.0; var rightCount = 0
        var torsoSum = 0.0; var torsoCount = 0
        var lowerSum = 0.0; var lowerCount = 0

        for (y in 0 until gridHeight) {
            val yn = y.toFloat() / gridHeight
            val rowOffset = y * gridWidth
            for (x in 0 until gridWidth) {
                val xn = x.toFloat() / gridWidth
                val idx = rowOffset + x
                val diff = abs((curr[idx].toInt() and 0xFF) - (prev[idx].toInt() and 0xFF))
                // Ignore tiny sensor ISO grain (< 10 luma levels)
                val normalizedDiff = if (diff < 10) 0.0 else (diff / 90.0).coerceAtMost(1.0)
                totalSum += normalizedDiff

                when {
                    yn < 0.42f && xn in 0.28f..0.72f -> {
                        headSum += normalizedDiff; headCount++
                    }
                    yn < 0.62f && xn < 0.30f -> {
                        leftSum += normalizedDiff; leftCount++
                    }
                    yn < 0.62f && xn > 0.70f -> {
                        rightSum += normalizedDiff; rightCount++
                    }
                }
                if (yn in 0.38f..0.72f && xn in 0.24f..0.76f) {
                    torsoSum += normalizedDiff; torsoCount++
                }
                if (yn >= 0.68f) {
                    lowerSum += normalizedDiff; lowerCount++
                }
            }
        }

        val totalCount = (gridWidth * gridHeight).coerceAtLeast(1)
        return ZoneMotionMetrics(
            overall = (totalSum / totalCount).toFloat().coerceIn(0f, 1f),
            headCenter = if (headCount > 0) (headSum / headCount).toFloat().coerceIn(0f, 1f) else 0f,
            leftUpperArm = if (leftCount > 0) (leftSum / leftCount).toFloat().coerceIn(0f, 1f) else 0f,
            rightUpperArm = if (rightCount > 0) (rightSum / rightCount).toFloat().coerceIn(0f, 1f) else 0f,
            torso = if (torsoCount > 0) (torsoSum / torsoCount).toFloat().coerceIn(0f, 1f) else 0f,
            lowerBody = if (lowerCount > 0) (lowerSum / lowerCount).toFloat().coerceIn(0f, 1f) else 0f
        )
    }

    private fun classifyFraming(
        faceDetected: Boolean,
        eyeDistanceNorm: Float,
        metrics: ZoneMotionMetrics
    ): BodyFraming {
        if (!faceDetected) {
            return when {
                metrics.lowerBody >= 0.08f && metrics.torso >= 0.06f -> BodyFraming.FULL_BODY
                metrics.torso >= 0.07f || metrics.overall >= 0.08f -> BodyFraming.HALF_BODY
                else -> BodyFraming.NO_PERSON
            }
        }
        return when {
            eyeDistanceNorm >= 0.20f -> BodyFraming.FACE_CLOSE_UP
            eyeDistanceNorm >= 0.09f -> BodyFraming.HALF_BODY
            else -> BodyFraming.FULL_BODY
        }
    }

    companion object {
        fun buildQuickReactionLine(gesture: MotionGesture, framing: BodyFraming): String {
            return when (gesture) {
                MotionGesture.WAVE_HAND -> "Hii! Maine aapka wave dekha, bataiye kya chal raha hai?"
                MotionGesture.PERSON_RETURNED -> "Welcome back! Wapas dekh kar achha laga, boliye kya help karoon?"
                MotionGesture.LEAN_IN -> "Oh, paas aa gaye! Boliye, main dhyan se sun rahi hoon."
                MotionGesture.BIG_BODY_MOVE -> when (framing) {
                    BodyFraming.FULL_BODY -> "Full energy lag rahi hai! Kahin ja rahe ho ya exercise chal rahi hai?"
                    else -> "Full vibe aa rahi hai! Bolo, aaj kya plan hai?"
                }
                MotionGesture.HEAD_NOD -> "Samajh gayi! Aage bataiye."
                MotionGesture.NONE -> "Main dekh rahi hoon, boliye!"
            }
        }
    }
}
