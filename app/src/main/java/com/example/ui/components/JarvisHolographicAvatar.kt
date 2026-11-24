package com.example.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.voice.CompanionState
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Upgraded Futuristic Holographic JARVIS AI Avatar.
 * Features:
 * - 3D perspective dual gyroscopic tilted orbital rings & glowing telemetry nodes
 * - Precision HUD crosshair blueprint grid + sweeping vertical hologram scanline
 * - Rotating internal arc-reactor turbine core + expressive dynamic ocular visors
 * - 13-bar real-time synchronized spectral vocalizer with floating peak caps
 */
@Composable
fun JarvisHolographicAvatar(
    companionState: CompanionState,
    rmsLevel: Float = 0f,
    speechAmplitude: Float = 0f,
    isScreenShareActive: Boolean = false,
    modifier: Modifier = Modifier,
    size: Dp = 250.dp
) {
    val infinite = rememberInfiniteTransition(label = "jarvis_holo_v2")

    val slowOrbit by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 10000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "jarvis_slow_orbit"
    )

    val fastOrbit by infinite.animateFloat(
        initialValue = 360f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = if (companionState == CompanionState.THINKING) 1700 else 4800,
                easing = LinearEasing
            ),
            repeatMode = RepeatMode.Restart
        ),
        label = "jarvis_fast_orbit"
    )

    val gyroTilt by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 7200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "jarvis_gyro_tilt"
    )

    val holoPulse by infinite.animateFloat(
        initialValue = 0.95f,
        targetValue = 1.05f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1400, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "jarvis_pulse"
    )

    val scanSweep by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "jarvis_scan"
    )

    val blinkPhase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 4200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "jarvis_blink"
    )

    val smoothAmp by animateFloatAsState(
        targetValue = when (companionState) {
            CompanionState.TALKING -> speechAmplitude.coerceIn(0.10f, 1f)
            CompanionState.LISTENING -> rmsLevel.coerceIn(0.06f, 1f)
            else -> 0f
        },
        animationSpec = tween(durationMillis = 65),
        label = "jarvis_smooth_amp"
    )

    val holoCyan = Color(0xFF00E5FF)
    val holoBlue = Color(0xFF2979FF)
    val holoGold = Color(0xFFFFC107)
    val holoEmerald = Color(0xFF10B981)
    val holoDanger = Color(0xFFEF4444)

    val stateAccent = when (companionState) {
        CompanionState.IDLE -> holoCyan
        CompanionState.LISTENING -> holoEmerald
        CompanionState.THINKING -> holoGold
        CompanionState.TALKING -> holoCyan
        CompanionState.ERROR -> holoDanger
    }

    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(24.dp))
            .background(
                Brush.radialGradient(
                    colors = listOf(Color(0xFF092036), Color(0xFF030A14))
                )
            )
            .border(
                width = 1.dp,
                color = stateAccent.copy(alpha = 0.28f),
                shape = RoundedCornerShape(24.dp)
            )
            .testTag("jarvis_holographic_avatar"),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val center = Offset(this.size.width / 2f, this.size.height / 2f)
            val baseR = this.size.minDimension * 0.34f * holoPulse

            // Precision HUD crosshair & faint blueprint circle grid
            val gridColor = holoCyan.copy(alpha = 0.09f)
            drawLine(
                color = gridColor,
                start = Offset(0f, center.y),
                end = Offset(this.size.width, center.y),
                strokeWidth = 1.dp.toPx()
            )
            drawLine(
                color = gridColor,
                start = Offset(center.x, 0f),
                end = Offset(center.x, this.size.height),
                strokeWidth = 1.dp.toPx()
            )
            drawCircle(
                color = gridColor,
                radius = baseR * 1.65f,
                center = center,
                style = Stroke(
                    width = 1.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 10f))
                )
            )

            // Volumetric holographic core aura
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        stateAccent.copy(alpha = 0.28f + smoothAmp * 0.22f),
                        holoBlue.copy(alpha = 0.14f),
                        Color.Transparent
                    ),
                    center = center,
                    radius = baseR * 2.05f
                ),
                radius = baseR * 2.05f,
                center = center
            )

            // Dual expanding acoustic sonar ripples in LISTENING or TALKING
            if (companionState == CompanionState.LISTENING || companionState == CompanionState.TALKING) {
                for (waveIdx in 0..1) {
                    val phase = (scanSweep + waveIdx * 0.5f) % 1f
                    val rippleR = baseR * (1.12f + phase * (0.72f + smoothAmp * 0.22f))
                    drawCircle(
                        color = stateAccent.copy(alpha = (1f - phase) * 0.48f),
                        radius = rippleR,
                        center = center,
                        style = Stroke(width = 2.dp.toPx())
                    )
                }
            }

            // 3D Perspective Gyroscopic Elliptical Orbit 1
            val tiltPhase1 = sin(Math.toRadians(gyroTilt.toDouble())).toFloat()
            rotate(degrees = slowOrbit * 0.5f + 24f, pivot = center) {
                val rx = baseR * 1.54f
                val ry = baseR * (0.48f + 0.26f * abs(tiltPhase1))
                drawOval(
                    color = stateAccent.copy(alpha = 0.34f),
                    topLeft = Offset(center.x - rx, center.y - ry),
                    size = Size(rx * 2f, ry * 2f),
                    style = Stroke(width = 1.6.dp.toPx())
                )
            }

            // 3D Perspective Gyroscopic Elliptical Orbit 2 (opposite tilt)
            rotate(degrees = -slowOrbit * 0.65f - 36f, pivot = center) {
                val rx = baseR * 1.48f
                val ry = baseR * (0.42f + 0.28f * abs(cos(Math.toRadians(gyroTilt.toDouble())).toFloat()))
                drawOval(
                    color = holoBlue.copy(alpha = 0.38f),
                    topLeft = Offset(center.x - rx, center.y - ry),
                    size = Size(rx * 2f, ry * 2f),
                    style = Stroke(
                        width = 1.4.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 8f))
                    )
                )
            }

            // Outer Segmented HUD Ring + Orbiting Telemetry Satellite Dots
            rotate(degrees = slowOrbit, pivot = center) {
                val outerR = baseR * 1.40f
                val arcRect = Size(outerR * 2f, outerR * 2f)
                val arcTopLeft = Offset(center.x - outerR, center.y - outerR)
                for (i in 0 until 4) {
                    val startA = i * 90f + 10f
                    drawArc(
                        color = stateAccent.copy(alpha = 0.72f),
                        startAngle = startA,
                        sweepAngle = 66f,
                        useCenter = false,
                        topLeft = arcTopLeft,
                        size = arcRect,
                        style = Stroke(width = 2.8.dp.toPx(), cap = StrokeCap.Round)
                    )
                    val dotRad = Math.toRadians((startA + 66f).toDouble())
                    val dotPos = Offset(
                        center.x + (cos(dotRad) * outerR).toFloat(),
                        center.y + (sin(dotRad) * outerR).toFloat()
                    )
                    drawCircle(color = Color.White, radius = 3.2.dp.toPx(), center = dotPos)
                    drawCircle(color = stateAccent.copy(alpha = 0.5f), radius = 6.dp.toPx(), center = dotPos)
                }
            }

            // Middle Precision Degree Reticle Ring
            rotate(degrees = fastOrbit, pivot = center) {
                val midR = baseR * 1.18f
                for (deg in 0 until 360 step 12) {
                    val rad = Math.toRadians(deg.toDouble())
                    val isMajor = deg % 36 == 0
                    val inner = midR - (if (isMajor) 9.dp.toPx() else 4.dp.toPx())
                    drawLine(
                        color = if (isMajor) stateAccent else holoBlue.copy(alpha = 0.52f),
                        start = Offset(
                            center.x + (cos(rad) * inner).toFloat(),
                            center.y + (sin(rad) * inner).toFloat()
                        ),
                        end = Offset(
                            center.x + (cos(rad) * midR).toFloat(),
                            center.y + (sin(rad) * midR).toFloat()
                        ),
                        strokeWidth = if (isMajor) 2.2.dp.toPx() else 1.2.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
            }

            // Hexagonal Core Housing + Inner Rotating Arc-Reactor Turbine
            val hexPath = Path()
            val hexR = baseR * 0.94f
            for (k in 0 until 6) {
                val angle = Math.toRadians((k * 60 - 30).toDouble())
                val x = center.x + (cos(angle) * hexR).toFloat()
                val y = center.y + (sin(angle) * hexR).toFloat()
                if (k == 0) hexPath.moveTo(x, y) else hexPath.lineTo(x, y)
            }
            hexPath.close()
            drawPath(
                path = hexPath,
                brush = Brush.radialGradient(
                    colors = listOf(
                        stateAccent.copy(alpha = 0.34f + smoothAmp * 0.14f),
                        Color(0xFF0A203A).copy(alpha = 0.90f)
                    ),
                    center = center,
                    radius = hexR
                )
            )
            drawPath(
                path = hexPath,
                color = stateAccent.copy(alpha = 0.92f),
                style = Stroke(width = 2.5.dp.toPx())
            )

            // Rotating turbine reactor ring inside hex
            rotate(degrees = fastOrbit * 1.4f, pivot = center) {
                val coreR = baseR * 0.72f
                val coreRect = Size(coreR * 2f, coreR * 2f)
                val coreTopLeft = Offset(center.x - coreR, center.y - coreR)
                for (seg in 0 until 6) {
                    drawArc(
                        color = stateAccent.copy(alpha = 0.40f),
                        startAngle = seg * 60f + 8f,
                        sweepAngle = 36f,
                        useCenter = false,
                        topLeft = coreTopLeft,
                        size = coreRect,
                        style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
                    )
                }
            }

            // Expressive Futuristic Ocular Visors (subtle natural blink + state narrowing)
            val isBlinking = blinkPhase > 0.96f
            val eyeY = center.y - baseR * 0.22f
            val eyeSpan = baseR * 0.25f
            val eyeHeight = when {
                isBlinking -> 1.8.dp.toPx()
                companionState == CompanionState.THINKING -> 2.8.dp.toPx()
                else -> 5.5.dp.toPx()
            }
            val leftEyeX = center.x - eyeSpan - 9.dp.toPx()
            val rightEyeX = center.x + 9.dp.toPx()
            drawRoundRect(
                color = stateAccent.copy(alpha = 0.45f),
                topLeft = Offset(leftEyeX - 2.dp.toPx(), eyeY - 2.dp.toPx()),
                size = Size(eyeSpan + 4.dp.toPx(), eyeHeight + 4.dp.toPx()),
                cornerRadius = CornerRadius(6.dp.toPx())
            )
            drawRoundRect(
                color = stateAccent.copy(alpha = 0.45f),
                topLeft = Offset(rightEyeX - 2.dp.toPx(), eyeY - 2.dp.toPx()),
                size = Size(eyeSpan + 4.dp.toPx(), eyeHeight + 4.dp.toPx()),
                cornerRadius = CornerRadius(6.dp.toPx())
            )
            drawRoundRect(
                color = Color.White.copy(alpha = 0.96f),
                topLeft = Offset(leftEyeX, eyeY),
                size = Size(eyeSpan, eyeHeight),
                cornerRadius = CornerRadius(4.dp.toPx())
            )
            drawRoundRect(
                color = Color.White.copy(alpha = 0.96f),
                topLeft = Offset(rightEyeX, eyeY),
                size = Size(eyeSpan, eyeHeight),
                cornerRadius = CornerRadius(4.dp.toPx())
            )

            // 13-Bar Symmetric Spectral Vocalizer + Peak Cap Dots
            val barCount = 13
            val barSpacing = 3.2.dp.toPx()
            val barWidth = 3.2.dp.toPx()
            val totalBarsWidth = barCount * barWidth + (barCount - 1) * barSpacing
            val startX = center.x - totalBarsWidth / 2f
            val mouthCenterY = center.y + baseR * 0.26f

            for (i in 0 until barCount) {
                val distFromCenter = abs(i - barCount / 2) / (barCount / 2f)
                val envelope = 1f - distFromCenter * 0.58f
                val activeHeight = when (companionState) {
                    CompanionState.TALKING -> {
                        val ripple = 0.58f + 0.42f * abs(sin(scanSweep * Math.PI * 4.0 + i * 0.72)).toFloat()
                        maxOf(4.5.dp.toPx(), baseR * 0.60f * smoothAmp * envelope * ripple)
                    }
                    CompanionState.LISTENING -> {
                        val ripple = 0.65f + 0.35f * abs(sin(scanSweep * Math.PI * 3.0 + i * 0.6)).toFloat()
                        maxOf(4.dp.toPx(), baseR * 0.44f * smoothAmp * envelope * ripple)
                    }
                    CompanionState.THINKING -> {
                        val wave = (sin(scanSweep * Math.PI * 2.0 + i * 0.55) * 0.5 + 0.5).toFloat()
                        4.dp.toPx() + 9.dp.toPx() * wave
                    }
                    else -> {
                        val idleBreathing = 0.5f + 0.5f * sin(scanSweep * Math.PI * 2.0 + i * 0.5).toFloat()
                        3.dp.toPx() + 2.5.dp.toPx() * idleBreathing * envelope
                    }
                }
                val x = startX + i * (barWidth + barSpacing)
                drawRoundRect(
                    color = if (companionState == CompanionState.TALKING) Color.White else stateAccent,
                    topLeft = Offset(x, mouthCenterY - activeHeight / 2f),
                    size = Size(barWidth, activeHeight),
                    cornerRadius = CornerRadius(barWidth / 2f)
                )
            }

            // Sweeping Vertical Hologram Scan Beam across core
            val beamY = center.y - baseR * 0.85f + scanSweep * (baseR * 1.70f)
            drawLine(
                brush = Brush.horizontalGradient(
                    colors = listOf(Color.Transparent, stateAccent.copy(alpha = 0.55f), Color.Transparent),
                    startX = center.x - baseR * 0.9f,
                    endX = center.x + baseR * 0.9f
                ),
                start = Offset(center.x - baseR * 0.85f, beamY),
                end = Offset(center.x + baseR * 0.85f, beamY),
                strokeWidth = 1.6.dp.toPx()
            )
        }

        // Top HUD Status Badge
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(12.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(Color(0xCC04111F))
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(stateAccent)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = when (companionState) {
                                CompanionState.LISTENING -> "JARVIS • LISTENING"
                                CompanionState.THINKING -> "JARVIS • COMPUTING"
                                CompanionState.TALKING -> "JARVIS • SPEAKING"
                                CompanionState.IDLE -> "JARVIS • ONLINE"
                                CompanionState.ERROR -> "JARVIS • ALERT"
                            },
                            color = Color.White,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = 0.6.sp
                        )
                    }
                }

                if (isScreenShareActive) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(20.dp))
                            .background(Color(0xDD00B0FF))
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = "HUD VISION",
                            color = Color.Black,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                    }
                }
            }
        }
    }
}
