package com.portalstream.app.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import java.util.Locale
import kotlin.math.roundToInt

// ==========================================
// 🚀 NUOVO COMPONENTE: MINIPLAYER TRASCINABILE
// ==========================================
@Composable
fun DraggableMiniPlayerContainer(
    isMinimized: Boolean,
    onExpand: () -> Unit,
    onClose: () -> Unit,
    isPlaying: Boolean,
    onTogglePlayPause: () -> Unit,
    videoContent: @Composable () -> Unit
) {
    // FIX "MINI PLAYER RICOMINCIA DA CAPO" (v5.1→v6): prima c'erano DUE rami
    // (schermo intero vs mini) con strutture compositive DIVERSE: al cambio di
    // isMinimized l'AndroidView/la VLC view veniva RICREATA (factory di nuovo)
    // e il DisposableEffect in PlayerActivity si riavviava: stop + attach su
    // una view NUOVA -> il video ripartiva da zero. Ora esiste UN SOLO ramo:
    // videoContent resta nello stesso slot della composizione (la view NON si
    // ricrea), cambiano solo i modifier di dimensione/posizione e i figli
    // extra della modalità mini (controlli sovrapposti).
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black) // sfondo nero pulito intorno al miniplayer
    ) {
        val maxWidthPx = constraints.maxWidth.toFloat()
        val maxHeightPx = constraints.maxHeight.toFloat()
        val density = androidx.compose.ui.platform.LocalDensity.current.density
        val playerWidthPx = 240f * density
        val playerHeightPx = 135f * density

        var offsetX by remember { mutableFloatStateOf(30f) }
        var offsetY by remember { mutableFloatStateOf(100f) }

        Box(
            modifier = Modifier
                .offset {
                    if (!isMinimized) {
                        IntOffset.Zero
                    } else {
                        // Blocchiamo il movimento affinché non esca mai dallo schermo
                        val clampedX = offsetX.coerceIn(0f, maxWidthPx - playerWidthPx)
                        val clampedY = offsetY.coerceIn(0f, maxHeightPx - playerHeightPx)
                        IntOffset(clampedX.roundToInt(), clampedY.roundToInt())
                    }
                }
                .then(if (isMinimized) Modifier.size(240.dp, 135.dp) else Modifier.fillMaxSize())
                .then(if (isMinimized) Modifier.clip(RoundedCornerShape(12.dp)) else Modifier)
                .background(Color.Black)
                .then(
                    if (isMinimized) {
                        Modifier.pointerInput(Unit) {
                            detectDragGestures { change, dragAmount ->
                                change.consume()
                                offsetX += dragAmount.x
                                offsetY += dragAmount.y
                            }
                        }
                    } else Modifier
                )
        ) {
            // Contenuto Video: STESSO slot compositivo in entrambe le modalità
            videoContent()

            // Barra dei controlli sovrapposta in alto, solo in modalità mini
            if (isMinimized) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopEnd)
                        .background(Color.Black.copy(alpha = 0.5f)),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onTogglePlayPause, modifier = Modifier.size(32.dp)) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = "Play/Pausa",
                            tint = Color.White
                        )
                    }
                    IconButton(onClick = onExpand, modifier = Modifier.size(32.dp)) {
                        Icon(
                            imageVector = Icons.Default.Fullscreen,
                            contentDescription = "Espandi a Schermo Intero",
                            tint = Color.White
                        )
                    }
                    IconButton(onClick = onClose, modifier = Modifier.size(32.dp)) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Chiudi",
                            tint = Color.White
                        )
                    }
                }
            }
        }
    }
}

// ==========================================
// 🎚️ BARRA DI SCORRIMENTO STILE PLAYEROVERLAYUI (v7)
// ==========================================
// Port fedele in Compose della barra collaudata dell'app di riferimento
// (PlayerOverlayUi.kt): pillola scura 50dp, traccia 6dp, thumb bianco 14dp,
// minutaggio "cur / tot" in alto, e soprattutto il COMPORTAMENTO:
//  - ALLA PRESSIONE la posizione si aggiorna SUBITO (niente touch-slop);
//  - DURANTE IL TRASCINAMENTO il seek viene eseguito IN TEMPO REALE a ogni
//    movimento (nel player locale: VLC/Exo cercano istantaneamente, la barra
//    non "torna indietro" come con il vecchio Slider che cercava solo al
//    rilascio e veniva sovrascritto dal polling);
//  - IN TRASMISSIONE (Cast/DLNA) il dito è reattivo e il seek remoto parte
//    al rilascio (i receiver non accettano raffiche di Seek come VLC);
//  - il minutaggio è sempre visibile: con durata sconosciuta (live) mostra
//    "--:--" come totale, MAI barra nascosta né tempo inchiodato a 0.
// Colori identici all'originale: bg 0x99000612, traccia attiva ciano
// 0x8000E5FF (0xFF00E5FF durante lo scrub), caption 0xFFB0BEC5.
@Composable
fun NeonScrubBar(
    positionMs: Long,
    durationMs: Long,
    onScrubStart: (targetMs: Long) -> Unit,
    onScrubMove: (targetMs: Long) -> Unit,
    onScrubEnd: (targetMs: Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val bgColor = Color(0x99000612)
    val captionIdleColor = Color(0xFFB0BEC5)
    val trackIdleColor = Color(0x8000E5FF)
    val trackActiveColor = Color(0xFF00E5FF)
    val bgTrackColor = Color(0x33FFFFFF)

    var scrubActive by remember { mutableStateOf(false) }
    var dragMs by remember { mutableStateOf(0L) }
    var trackWidthPx by remember { mutableFloatStateOf(0f) }

    // valori FRESCHI dentro il pointerInput (che ha chiave fissa)
    val currentDuration by rememberUpdatedState(durationMs)
    val currentOnStart by rememberUpdatedState(onScrubStart)
    val currentOnMove by rememberUpdatedState(onScrubMove)
    val currentOnEnd by rememberUpdatedState(onScrubEnd)

    val fraction = if (scrubActive) {
        if (currentDuration > 0) (dragMs.toFloat() / currentDuration.toFloat()).coerceIn(0f, 1f) else 0f
    } else {
        if (durationMs > 0) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
    }
    val shownCurrentMs = if (scrubActive) dragMs else positionMs
    val totalText = if (durationMs > 0) formatScrubTime(durationMs) else "--:--"

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(50.dp)
            .clip(RoundedCornerShape(25.dp))
            .background(bgColor)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    val padPx = 16.dp.toPx()
                    while (true) {
                        // 1) aspetta la PRESSIONE (aggiornamento immediato, no soglie)
                        val down = awaitPointerEvent().changes.firstOrNull { it.pressed } ?: continue
                        if (currentDuration <= 0) {
                            // live/durata sconosciuta: scrub disattivato (come il
                            // riferimento che esce da seekToTouchX con len <= 0)
                            continue
                        }
                        down.consume()
                        val usable = (size.width - 2 * padPx).coerceAtLeast(1f)
                        val relX = (down.position.x - padPx).coerceIn(0f, usable)
                        val target = (currentDuration * (relX / usable)).toLong()
                        scrubActive = true
                        dragMs = target
                        currentOnStart(target)
                        var lastAnnounced = target
                        // 2) segui il dito finché resta premuto
                        while (true) {
                            val ev = awaitPointerEvent()
                            val change = ev.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            val rx = (change.position.x - padPx).coerceIn(0f, usable)
                            val t = (currentDuration * (rx / usable)).toLong()
                            dragMs = t
                            if (t != lastAnnounced) {
                                lastAnnounced = t
                                currentOnMove(t)
                            }
                            change.consume()
                        }
                        // 3) dito alzato: il seek finale è già in mano al chiamante
                        currentOnEnd(dragMs)
                        scrubActive = false
                    }
                }
            }
    ) {
        // Minutaggio in alto al centro (11sp bold, come il riferimento)
        Text(
            text = "${formatScrubTime(shownCurrentMs)} / $totalText",
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            color = if (scrubActive) Color.White else captionIdleColor,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 6.dp)
        )

        // Tracce in basso (bottom margin 11dp, padding orizzontale 16dp)
        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, bottom = 11.dp)
                .height(6.dp)
                .onSizeChanged { trackWidthPx = it.width.toFloat() }
        ) {
            // traccia di sfondo
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(bgTrackColor)
            )
            // traccia di avanzamento (ciano; pieno durante lo scrub)
            Box(
                Modifier
                    .fillMaxWidth(fraction)
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(if (scrubActive) trackActiveColor else trackIdleColor)
            )
            // pallino cursore (thumb 14dp, ingrandito 1.25x durante lo scrub)
            Box(
                Modifier
                    .align(Alignment.CenterStart)
                    .offset {
                        val thumbPx = 14.dp.toPx()
                        val maxOff = (trackWidthPx - thumbPx).coerceAtLeast(0f)
                        IntOffset(
                            (trackWidthPx * fraction - thumbPx / 2f).coerceIn(0f, maxOff).roundToInt(),
                            0
                        )
                    }
                    .graphicsLayer {
                        val s = if (scrubActive) 1.25f else 1f
                        scaleX = s
                        scaleY = s
                    }
                    .size(14.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape)
                    .background(Color.White)
            )
        }
    }
}

/** Formatta i millisecondi come m:ss oppure h:mm:ss ("--:--" se negativo). */
internal fun formatScrubTime(ms: Long): String {
    if (ms < 0) return "--:--"
    val totalSec = ms / 1000
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    else String.format(Locale.US, "%d:%02d", m, s)
}

// ==========================================
// 📱 COMPONENTI ESISTENTI NEL TUO FILE
// ==========================================

@Composable
fun PhonePlayerUI(exoPlayer: ExoPlayer, pipManager: PipManager) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        // PlayerView nativo Media3 (controlli play/pausa/seek inclusi)
        AndroidView(
            factory = { context ->
                PlayerView(context).apply {
                    player = exoPlayer
                    useController = true
                }
            },
            modifier = Modifier.fillMaxSize()
        )
    }
}

@Composable
fun TabletPlayerUI(exoPlayer: ExoPlayer) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center
    ) {
        Text("📱 Tablet Player UI", color = Color.White)
    }
}

@Composable
fun TVPlayerUI(exoPlayer: ExoPlayer) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center
    ) {
        Text("📺 TV/Firestick Player UI", color = Color.White)
    }
}

// Schermata di errore: mostra il motivo del crash invece di chiudere l'app.
@Composable
fun CrashScreen(error: Throwable) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0F172A))
            .padding(16.dp),
        contentAlignment = Alignment.TopStart
    ) {
        Column {
            Text(
                "⚠️ Errore di avvio",
                color = Color(0xFFEF4444),
                style = MaterialTheme.typography.titleLarge
            )
            Spacer(Modifier.height(8.dp))
            Text(
                error.message ?: "Errore sconosciuto",
                color = Color.White
            )
            Spacer(Modifier.height(16.dp))
            Text(
                error.stackTraceToString(),
                color = Color(0xFF94A3B8),
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}
