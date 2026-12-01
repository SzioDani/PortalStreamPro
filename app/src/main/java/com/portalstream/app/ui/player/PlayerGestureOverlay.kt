package com.portalstream.app.ui.player

import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

private enum class GestureType { NONE, BRIGHTNESS, VOLUME }

@Composable
fun PlayerGestureOverlay(
    activity: Activity,
    enabled: Boolean,
    onSingleTap: () -> Unit,
    modifier: Modifier = Modifier
) {
    val audioManager = remember(activity) {
        activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var activeGesture by remember { mutableStateOf(GestureType.NONE) }
    var gesturePercent by remember { mutableIntStateOf(0) }

    var brightnessFloat by remember { mutableFloatStateOf(-1f) }
    var volumeFloat by remember { mutableFloatStateOf(-1f) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { containerSize = it }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures(
                    onTap = { onSingleTap() }
                )
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectVerticalDragGestures(
                    onDragStart = { offset ->
                        val width = containerSize.width.coerceAtLeast(1)
                        val isLeftSide = offset.x < (width / 2f)

                        if (isLeftSide) {
                            activeGesture = GestureType.BRIGHTNESS
                            val currentAttr = activity.window.attributes.screenBrightness
                            brightnessFloat = if (currentAttr in 0.01f..1.0f) {
                                currentAttr
                            } else {
                                val sys = try {
                                    Settings.System.getInt(
                                        activity.contentResolver,
                                        Settings.System.SCREEN_BRIGHTNESS
                                    ) / 255f
                                } catch (_: Exception) {
                                    0.5f
                                }
                                sys.coerceIn(0.05f, 1.0f)
                            }
                            gesturePercent = (brightnessFloat * 100f).roundToInt().coerceIn(0, 100)
                        } else {
                            activeGesture = GestureType.VOLUME
                            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                            val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                            volumeFloat = curVol.toFloat() / maxVol.toFloat()
                            gesturePercent = (volumeFloat * 100f).roundToInt().coerceIn(0, 100)
                        }
                    },
                    onVerticalDrag = { change, dragAmount ->
                        change.consume()
                        val height = containerSize.height.coerceAtLeast(1).toFloat()
                        val delta = (-dragAmount / (height * 0.75f))

                        when (activeGesture) {
                            GestureType.BRIGHTNESS -> {
                                brightnessFloat = (brightnessFloat + delta).coerceIn(0.01f, 1.0f)
                                val lp = activity.window.attributes
                                lp.screenBrightness = brightnessFloat
                                activity.window.attributes = lp
                                gesturePercent = (brightnessFloat * 100f).roundToInt().coerceIn(1, 100)
                            }
                            GestureType.VOLUME -> {
                                volumeFloat = (volumeFloat + delta).coerceIn(0f, 1f)
                                val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                                val targetVol = (volumeFloat * maxVol).roundToInt().coerceIn(0, maxVol)
                                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                                gesturePercent = (volumeFloat * 100f).roundToInt().coerceIn(0, 100)
                            }
                            GestureType.NONE -> {}
                        }
                    },
                    onDragEnd = {
                        activeGesture = GestureType.NONE
                    },
                    onDragCancel = {
                        activeGesture = GestureType.NONE
                    }
                )
            }
    ) {
        val isBrightness = activeGesture == GestureType.BRIGHTNESS
        val accentColor = if (isBrightness) Color(0xFF0FF0FC) else Color(0xFF00FF66)
        val alignment = if (isBrightness) {
            Alignment.CenterStart
        } else {
            Alignment.CenterEnd
        }
        val horizontalPadding = if (isBrightness) {
            Modifier.padding(start = 28.dp)
        } else {
            Modifier.padding(end = 28.dp)
        }

        AnimatedVisibility(
            visible = activeGesture != GestureType.NONE,
            enter = fadeIn(animationSpec = tween(140)),
            exit = fadeOut(animationSpec = tween(180)),
            modifier = Modifier
                .align(alignment)
                .then(horizontalPadding)
        ) {
            val icon = when (activeGesture) {
                GestureType.BRIGHTNESS -> when {
                    gesturePercent < 35 -> Icons.Default.BrightnessLow
                    gesturePercent < 75 -> Icons.Default.BrightnessMedium
                    else -> Icons.Default.BrightnessHigh
                }
                GestureType.VOLUME -> when {
                    gesturePercent == 0 -> Icons.Default.VolumeOff
                    gesturePercent < 50 -> Icons.Default.VolumeDown
                    else -> Icons.Default.VolumeUp
                }
                GestureType.NONE -> Icons.Default.VolumeUp
            }

            val animatedFraction by animateFloatAsState(
                targetValue = (gesturePercent / 100f).coerceIn(0f, 1f),
                animationSpec = tween(durationMillis = 80),
                label = "vertical_bar_fraction"
            )

            Column(
                modifier = Modifier
                    .width(64.dp)
                    .clip(RoundedCornerShape(32.dp))
                    .background(Color(0xE60B0F19))
                    .border(1.5.dp, accentColor.copy(alpha = 0.75f), RoundedCornerShape(32.dp))
                    .padding(vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = if (isBrightness) "Luminosità" else "Volume",
                    tint = accentColor,
                    modifier = Modifier.size(26.dp)
                )

                Spacer(modifier = Modifier.height(10.dp))

                // Bilanciere verticale riempito dal basso verso l'alto
                Box(
                    modifier = Modifier
                        .width(14.dp)
                        .height(150.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(Color.White.copy(alpha = 0.10f))
                        .border(1.dp, accentColor.copy(alpha = 0.35f), RoundedCornerShape(7.dp)),
                    contentAlignment = Alignment.BottomCenter
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .fillMaxHeight(animatedFraction)
                            .clip(RoundedCornerShape(7.dp))
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(
                                        accentColor.copy(alpha = 0.65f),
                                        accentColor
                                    )
                                )
                            )
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                Text(
                    text = "$gesturePercent%",
                    color = Color.White,
                    style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp),
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}
