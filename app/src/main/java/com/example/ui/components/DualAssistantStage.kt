package com.example.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.assistant.AssistantPersona
import com.example.voice.CompanionState
import kotlin.math.abs
import kotlin.math.sin

/**
 * Animated dual-assistant visual stage transitioning smoothly between MYRAA
 * (official uploaded MYRAA emblem over reactive Aurora halo or Video Avatar)
 * and JARVIS (completely separate Futuristic Holographic HUD Avatar).
 */
@Composable
fun DualAssistantStage(
    activeAssistant: AssistantPersona,
    companionState: CompanionState,
    isAvatarMode: Boolean,
    isScreenShareActive: Boolean,
    rmsLevel: Float,
    speechAmplitude: Float,
    switchBanner: String?,
    isListeningForWakeWord: Boolean,
    onAvatarTapFinishSpeech: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        AnimatedVisibility(
            visible = !switchBanner.isNullOrBlank(),
            enter = fadeIn(tween(220)) + slideInVertically { -it / 2 },
            exit = fadeOut(tween(260)) + slideOutVertically { -it / 2 }
        ) {
            val isJarvisBanner = activeAssistant == AssistantPersona.JARVIS
            Surface(
                color = if (isJarvisBanner) Color(0xFF0A2438) else colors.primaryContainer,
                shape = RoundedCornerShape(50),
                modifier = Modifier
                    .padding(bottom = 8.dp)
                    .testTag("assistant_switch_banner")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (isJarvisBanner) {
                        Icon(
                            imageVector = Icons.Default.Bolt,
                            contentDescription = null,
                            tint = Color(0xFF00E5FF),
                            modifier = Modifier.size(15.dp)
                        )
                    } else {
                        MyraaBrandIcon(
                            size = 18.dp,
                            showThemeFrame = false
                        )
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = switchBanner.orEmpty(),
                        color = if (isJarvisBanner) Color(0xFF00E5FF) else colors.onPrimaryContainer,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 0.8.sp
                    )
                }
            }
        }

        AnimatedContent(
            targetState = activeAssistant,
            transitionSpec = {
                (fadeIn(tween(340)) + scaleIn(initialScale = 0.92f, animationSpec = tween(340)))
                    .togetherWith(fadeOut(tween(220)) + scaleOut(targetScale = 0.94f, animationSpec = tween(220)))
            },
            label = "assistant_avatar_transition"
        ) { persona ->
            when (persona) {
                AssistantPersona.JARVIS -> {
                    JarvisHolographicAvatar(
                        companionState = companionState,
                        rmsLevel = rmsLevel,
                        speechAmplitude = speechAmplitude,
                        isScreenShareActive = isScreenShareActive,
                        size = 250.dp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(265.dp)
                            .clickable(enabled = companionState == CompanionState.LISTENING || companionState == CompanionState.TALKING) {
                                onAvatarTapFinishSpeech()
                            }
                    )
                }
                AssistantPersona.MYRAA -> {
                    if (isAvatarMode) {
                        VideoAvatarPlayer(
                            companionState = companionState,
                            isScreenShareActive = isScreenShareActive,
                            speechAmplitude = speechAmplitude,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = companionState == CompanionState.LISTENING || companionState == CompanionState.TALKING) {
                                    onAvatarTapFinishSpeech()
                                }
                                .testTag("video_avatar_player")
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(240.dp)
                                .clickable(enabled = companionState == CompanionState.LISTENING || companionState == CompanionState.TALKING) {
                                    onAvatarTapFinishSpeech()
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            AnimatedAiOrb(
                                companionState = companionState,
                                rmsLevel = rmsLevel,
                                speechAmplitude = speechAmplitude,
                                size = 230.dp
                            )
                            MyraaBrandIcon(
                                size = 128.dp,
                                contentDescription = "MYRAA AI Official Avatar",
                                testTag = "myraa_official_avatar_icon"
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Live Audio Waveform + Mic Standby Status Strip
        Surface(
            color = colors.surfaceContainerHigh,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("live_waveform_strip")
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val dotColor = when (companionState) {
                        CompanionState.LISTENING -> Color(0xFF10B981)
                        CompanionState.TALKING -> if (activeAssistant == AssistantPersona.JARVIS) Color(0xFF00E5FF) else colors.tertiary
                        CompanionState.THINKING -> colors.primary
                        CompanionState.ERROR -> colors.error
                        CompanionState.IDLE -> if (isListeningForWakeWord) Color(0xFF10B981) else colors.outline
                    }
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Spacer(modifier = Modifier.width(7.dp))
                    Text(
                        text = when {
                            companionState == CompanionState.LISTENING -> "${activeAssistant.displayName} Listening"
                            companionState == CompanionState.TALKING -> "${activeAssistant.displayName} Speaking"
                            companionState == CompanionState.THINKING -> "${activeAssistant.displayName} Thinking"
                            isListeningForWakeWord -> "Standby: \"Hey Myraa\""
                            else -> "${activeAssistant.displayName} Ready"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = colors.onSurface
                    )
                }

                VoiceWaveformBars(
                    companionState = companionState,
                    rmsLevel = rmsLevel,
                    speechAmplitude = speechAmplitude,
                    accentColor = if (activeAssistant == AssistantPersona.JARVIS) Color(0xFF00E5FF) else colors.primary,
                    modifier = Modifier
                        .width(120.dp)
                        .height(22.dp)
                )
            }
        }
    }
}

@Composable
private fun VoiceWaveformBars(
    companionState: CompanionState,
    rmsLevel: Float,
    speechAmplitude: Float,
    accentColor: Color,
    modifier: Modifier = Modifier
) {
    val infinite = rememberInfiniteTransition(label = "waveform_anim")
    val wavePhase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = (Math.PI * 2.0).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "waveform_phase"
    )

    val activeLevel = when (companionState) {
        CompanionState.TALKING -> speechAmplitude.coerceIn(0.14f, 1f)
        CompanionState.LISTENING -> rmsLevel.coerceIn(0.12f, 1f)
        CompanionState.THINKING -> 0.42f
        else -> 0.08f
    }

    Canvas(modifier = modifier) {
        val count = 16
        val spacing = 3.dp.toPx()
        val barW = ((size.width - spacing * (count - 1)) / count).coerceAtLeast(2f)
        val midY = size.height / 2f

        for (i in 0 until count) {
            val centerBias = 1f - abs(i - count / 2f) / (count / 2f) * 0.45f
            val wave = if (companionState == CompanionState.TALKING || companionState == CompanionState.LISTENING || companionState == CompanionState.THINKING) {
                0.42f + 0.58f * abs(sin(wavePhase.toDouble() + i * 0.65)).toFloat()
            } else {
                0.35f + 0.15f * abs(sin(wavePhase.toDouble() + i * 0.4)).toFloat()
            }
            val barH = maxOf(3.dp.toPx(), size.height * activeLevel * centerBias * wave)
            val x = i * (barW + spacing)
            drawRoundRect(
                color = accentColor.copy(alpha = if (companionState == CompanionState.IDLE) 0.45f else 0.95f),
                topLeft = Offset(x, midY - barH / 2f),
                size = Size(barW, barH),
                cornerRadius = CornerRadius(barW / 2f)
            )
        }
    }
}
