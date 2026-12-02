package com.portalstream.app.ui.player

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.media.AudioManager
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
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
    modifier: Modifier = Modifier,
    brightnessZoneRatio: Float = 0.50f,
    edgeZoneWidth: Dp? = null,
    dragSensitivityHeightFactor: Float = 0.75f
) {
    val audioManager = remember(activity) {
        activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    // Un po' più verso il centro senza coprire il video (maggiori in orizzontale, equilibrati in verticale)
    val sideMargin = if (isLandscape) 44.dp else 24.dp
    val sliderBarHeight = if (isLandscape) 160.dp else 132.dp
    val sliderGlowRadius = if (isLandscape) 20.dp else 16.dp

    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var activeGesture by remember { mutableStateOf(GestureType.NONE) }
    var displayedGesture by remember { mutableStateOf(GestureType.BRIGHTNESS) }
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
            .pointerInput(enabled, brightnessZoneRatio, edgeZoneWidth, dragSensitivityHeightFactor) {
                if (!enabled) return@pointerInput
                var lockedGesture = GestureType.NONE

                detectVerticalDragGestures(
                    onDragStart = { offset ->
                        val width = containerSize.width.coerceAtLeast(1).toFloat()
                        val edgePx = edgeZoneWidth?.let { with(density) { it.toPx() } }

                        val selectedGesture = if (edgePx != null) {
                            when {
                                offset.x <= edgePx -> GestureType.BRIGHTNESS
                                offset.x >= (width - edgePx) -> GestureType.VOLUME
                                else -> GestureType.NONE
                            }
                        } else {
                            val clampedRatio = brightnessZoneRatio.coerceIn(0.15f, 0.85f)
                            if (offset.x < (width * clampedRatio)) {
                                GestureType.BRIGHTNESS
                            } else {
                                GestureType.VOLUME
                            }
                        }

                        lockedGesture = selectedGesture
                        activeGesture = selectedGesture
                        if (selectedGesture == GestureType.NONE) return@detectVerticalDragGestures

                        displayedGesture = selectedGesture

                        if (selectedGesture == GestureType.BRIGHTNESS) {
                            val currentAttr = activity.window.attributes.screenBrightness
                            val startBrightness = if (currentAttr in 0.01f..1.0f) {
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
                            brightnessFloat = startBrightness
                            gesturePercent = (brightnessFloat * 100f).roundToInt().coerceIn(1, 100)
                        } else {
                            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                            val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                            volumeFloat = (curVol.toFloat() / maxVol.toFloat()).coerceIn(0f, 1f)
                            gesturePercent = (volumeFloat * 100f).roundToInt().coerceIn(0, 100)
                        }
                    },
                    onVerticalDrag = { change, dragAmount ->
                        change.consume()
                        if (lockedGesture == GestureType.NONE) return@detectVerticalDragGestures

                        val height = containerSize.height.coerceAtLeast(1).toFloat()
                        val safeFactor = dragSensitivityHeightFactor.coerceIn(0.25f, 2.0f)
                        val delta = (-dragAmount / (height * safeFactor))

                        when (lockedGesture) {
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
                        lockedGesture = GestureType.NONE
                        activeGesture = GestureType.NONE
                    },
                    onDragCancel = {
                        lockedGesture = GestureType.NONE
                        activeGesture = GestureType.NONE
                    }
                )
            }
    ) {
        val isBrightness = displayedGesture == GestureType.BRIGHTNESS
        val isBrightness = displayedGesture == GestureType.BRIGHTNESS
        val accentColor = if (isBrightness) Color(0xFFFF2DAA) else Color(0xFF0FF0FC)

        // In verticale: resta dov'è di lato, ma scende un po'
        // In orizzontale: resta all'altezza attuale, ma si sposta un po' più verso il centro
        val alignment = if (isLandscape) {
            if (isBrightness) Alignment.CenterStart else Alignment.CenterEnd
        } else {
            if (isBrightness) Alignment.BottomStart else Alignment.BottomEnd
        }

        val horizontalPadding = if (isLandscape) {
            if (isBrightness) Modifier.padding(start = 56.dp) else Modifier.padding(end = 56.dp)
        } else {
            if (isBrightness) Modifier.padding(start = sideMargin, bottom = 72.dp)
            else Modifier.padding(end = sideMargin, bottom = 72.dp)
        }

        AnimatedVisibility(
            visible = activeGesture != GestureType.NONE,
            enter = fadeIn(animationSpec = tween(140)),
            exit = fadeOut(animationSpec = tween(180)),
            modifier = Modifier
                .align(alignment)
                .then(horizontalPadding)
        ) {
            val icon = when (displayedGesture) {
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
                animationSpec = tween(durationMillis = 70),
                label = "vertical_bar_fraction"
            )

            VerticalNeonSlider(
                icon = icon,
                contentDescription = if (isBrightness) "Luminosità" else "Volume",
                percent = gesturePercent,
                fraction = animatedFraction,
                accentColor = accentColor,
                barHeight = sliderBarHeight,
                glowRadius = sliderGlowRadius
            )
        }
    }
}

@Composable
private fun VerticalNeonSlider(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    percent: Int,
    fraction: Float,
    accentColor: Color,
    barHeight: Dp,
    glowRadius: Dp
) {
    val cornerRadius = 32.dp

    // Padding esterno per dare spazio al bagliore senza essere tagliati dai bordi
    Box(
        modifier = Modifier.padding(all = glowRadius),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .width(62.dp)
                .neonGlow(
                    glowColor = accentColor,
                    cornerRadius = cornerRadius,
                    blurRadius = glowRadius,
                    spread = 4.dp,
                    alpha = 0.52f
                )
                .clip(RoundedCornerShape(cornerRadius))
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color(0xF2101626),
                            Color(0xF2070A12)
                            
                        )
                    )
                )
                .border(1.5.dp, accentColor.copy(alpha = 0.9f), RoundedCornerShape(cornerRadius))
                .padding(vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = accentColor,
                modifier = Modifier
                    .size(28.dp)
                    .neonGlow(
                        glowColor = accentColor,
                        cornerRadius = 14.dp,
                        blurRadius = 10.dp,
                        spread = 1.dp,
                        alpha = 0.65f
                    )
            )

            Spacer(modifier = Modifier.height(10.dp))

            Box(
                modifier = Modifier
                    .width(16.dp)
                    .height(barHeight)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.White.copy(alpha = 0.08f))
                    .border(1.dp, accentColor.copy(alpha = 0.45f), RoundedCornerShape(8.dp)),
                contentAlignment = Alignment.BottomCenter
            ) {
                // Riempimento dal basso verso l'alto con bagliore interno
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(fraction)
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    accentColor.copy(alpha = 0.55f),
                                    accentColor,
                                    Color.White.copy(alpha = 0.9f)
                                )
                            )
                        )
                )

                // Tacche graduali + cursore luminoso sul livello attuale
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val steps = 10
                    for (i in 1 until steps) {
                        val ratio = i / steps.toFloat()
                        val y = size.height * (1f - ratio)
                        val isMajorTick = i == 2 || i == 5 || i == 8
                        val tickWidth = if (isMajorTick) size.width * 0.70f else size.width * 0.45f
                        val startX = (size.width - tickWidth) / 2f
                        val endX = startX + tickWidth

                        drawLine(
                            color = if (isMajorTick) {
                                Color.White.copy(alpha = 0.65f)
                            } else {
                                Color.White.copy(alpha = 0.30f)
                            },
                            start = Offset(startX, y),
                            end = Offset(endX, y),
                            strokeWidth = if (isMajorTick) 1.6.dp.toPx() else 1.dp.toPx()
                        )
                    }

                    // Cursore orizzontale luminoso sulla punta del livello
                    val clampedFraction = fraction.coerceIn(0f, 1f)
                    val thumbY = size.height * (1f - clampedFraction)
                    val thumbHeight = 3.dp.toPx()
                    val thumbTop = (thumbY - thumbHeight / 2f).coerceIn(0f, (size.height - thumbHeight).coerceAtLeast(0f))

                    drawRoundRect(
                        color = Color.White,
                        topLeft = Offset(0f, thumbTop),
                        size = Size(size.width, thumbHeight),
                        cornerRadius = CornerRadius(thumbHeight / 2f, thumbHeight / 2f)
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Text(
                text = "$percent%",
                color = Color.White,
                style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp),
                fontWeight = FontWeight.Bold
            )
        }
    }
}

private fun Modifier.neonGlow(
    glowColor: Color,
    cornerRadius: Dp,
    blurRadius: Dp,
    spread: Dp = 2.dp,
    alpha: Float = 0.45f
): Modifier = this.drawBehind {
    val cornerPx = cornerRadius.toPx()
    val blurPx = blurRadius.toPx().coerceAtLeast(1f)
    val spreadPx = spread.toPx()

    drawIntoCanvas { canvas ->
        val paint = android.graphics.Paint().apply {
            isAntiAlias = true
            color = android.graphics.Color.argb(
                (glowColor.alpha * alpha * 255f).roundToInt().coerceIn(0, 255),
                (glowColor.red * 255f).roundToInt().coerceIn(0, 255),
                (glowColor.green * 255f).roundToInt().coerceIn(0, 255),
                (glowColor.blue * 255f).roundToInt().coerceIn(0, 255)
            )
            maskFilter = android.graphics.BlurMaskFilter(
                blurPx,
                android.graphics.BlurMaskFilter.Blur.NORMAL
            )
        }
        canvas.nativeCanvas.drawRoundRect(
            -spreadPx,
            -spreadPx,
            size.width + spreadPx,
            size.height + spreadPx,
            cornerPx,
            cornerPx,
            paint
        )
    }
}
