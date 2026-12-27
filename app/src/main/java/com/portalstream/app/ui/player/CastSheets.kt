package com.portalstream.app.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay30
import androidx.compose.material.icons.filled.Forward30
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.portalstream.app.cast.CastManager
import kotlinx.coroutines.delay

/**
 * ðŸ“¡ SELETTORE DISPOSITIVI CAST (bottom sheet cyber/neon).
 * Elenca i dispositivi Cast sulla rete (con refresh automatico finchÃ© il foglio Ã¨
 * aperto) e avvia la trasmissione quando l'utente ne sceglie uno.
 */
@OptIn(ExperimentalMaterial3Api::class) // ModalBottomSheet Ã¨ API sperimentale in material3 1.1.2
@Composable
fun CastDevicePickerSheet(
    onDismiss: () -> Unit,
    onDeviceSelected: (routeId: String, deviceName: String) -> Unit
) {
    var routes by remember { mutableStateOf(CastManager.availableRoutes()) }

    // Refresh periodico dell'elenco finchÃ© il foglio Ã¨ aperto (i device compaiono
    // sulla rete anche dopo pochi secondi dallo zapping).
    LaunchedEffect(Unit) {
        while (true) {
            routes = CastManager.availableRoutes()
            delay(3000)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF10131A)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Cast,
                    contentDescription = null,
                    tint = Color(0xFF00E5FF),
                    modifier = Modifier.size(28.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = "Trasmetti su...",
                    style = MaterialTheme.typography.titleLarge,
                    color = Color.White,
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Dispositivi Chromecast / TV con Cast sulla tua rete",
                style = MaterialTheme.typography.bodySmall,
                color = Color.White.copy(alpha = 0.55f)
            )
            Spacer(modifier = Modifier.height(16.dp))

            if (routes.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Nessun dispositivo trovato.\nVerifica che Chromecast/TV e telefono siano sulla stessa rete WiFi.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.7f),
                        textAlign = TextAlign.Center
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(routes) { (routeId, name) ->
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = Color(0xFF161922),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onDeviceSelected(routeId, name) }
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 14.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.CastConnected,
                                    contentDescription = null,
                                    tint = Color(0xFF00E5FF),
                                    modifier = Modifier.size(22.dp)
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Text(
                                    text = name,
                                    color = Color.White,
                                    style = MaterialTheme.typography.bodyLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * ðŸ“º OVERLAY DI TRASMISSIONE (mostrato sul telefono mentre il Chromecast riproduce).
 * Locandina del contenuto + titolo + play/pausa + seek Â±30s + disconnetti: il
 * " telecomando" mancante in BubbleUPnP, con la grafica cyber/neon dell'app.
 */
@Composable
fun CastPlayingOverlay(
    title: String,
    posterUrl: String?,
    onDisconnect: () -> Unit
) {
    // Polling dello stato remoto (posizione/play-pausa) ogni secondo: piÃ¹ robusto dei
    // listener del framework Cast che cambiano firma tra le versioni.
    LaunchedEffect(Unit) {
        while (true) {
            CastManager.pollRemoteState()
            delay(1000)
        }
    }

    Surface(
        color = Color.Black.copy(alpha = 0.93f),
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp)
        ) {
            // Locandina (se disponibile): il dettaglio che BubbleUPnP non mostra.
            if (!posterUrl.isNullOrBlank()) {
                AsyncImage(
                    model = posterUrl,
                    contentDescription = null,
                    modifier = Modifier
                        .size(width = 200.dp, height = 300.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .border(1.dp, Color(0xFF00E5FF).copy(alpha = 0.35f), RoundedCornerShape(12.dp)),
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop
                )
                Spacer(modifier = Modifier.height(18.dp))
            }

            Icon(
                imageVector = Icons.Default.CastConnected,
                contentDescription = null,
                tint = Color(0xFF00E5FF),
                modifier = Modifier.size(34.dp)
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = CastManager.connectionText.ifBlank { "Trasmissione attiva" },
                color = Color(0xFF00E5FF),
                style = MaterialTheme.typography.labelLarge
            )
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = title,
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            if (CastManager.isRemoteBuffering) {
                Spacer(modifier = Modifier.height(8.dp))
                Text("Buffering...", color = Color.White.copy(alpha = 0.6f), fontSize = 13.sp)
            }

            Spacer(modifier = Modifier.height(22.dp))

            // Controlli: -30s / play-pausa / +30s
            Row(
                horizontalArrangement = Arrangement.spacedBy(28.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = { CastManager.seekBy(-30000L) },
                    modifier = Modifier
                        .size(52.dp)
                        .background(Color.White.copy(alpha = 0.12f), CircleShape)
                ) {
                    Icon(
                        imageVector = Icons.Default.Replay30,
                        contentDescription = "Indietro 30 secondi",
                        tint = Color.White,
                        modifier = Modifier.size(28.dp)
                    )
                }
                IconButton(
                    onClick = { if (CastManager.isRemotePlaying) CastManager.pause() else CastManager.play() },
                    modifier = Modifier
                        .size(64.dp)
                        .background(
                            Brush.radialGradient(listOf(Color(0xFF00E5FF).copy(alpha = 0.25f), Color.Transparent)),
                            shape = CircleShape
                        )
                        .border(1.5.dp, Color(0xFF00E5FF), CircleShape)
                ) {
                    Icon(
                        imageVector = if (CastManager.isRemotePlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = if (CastManager.isRemotePlaying) "Pausa" else "Play",
                        tint = Color(0xFF00E5FF),
                        modifier = Modifier.size(38.dp)
                    )
                }
                IconButton(
                    onClick = { CastManager.seekBy(30000L) },
                    modifier = Modifier
                        .size(52.dp)
                        .background(Color.White.copy(alpha = 0.12f), CircleShape)
                ) {
                    Icon(
                        imageVector = Icons.Default.Forward30,
                        contentDescription = "Avanti 30 secondi",
                        tint = Color.White,
                        modifier = Modifier.size(28.dp)
                    )
                }
            }

            // Barra di avanzamento (solo VOD con durata nota)
            if (CastManager.remoteDurationMs > 0) {
                Spacer(modifier = Modifier.height(20.dp))
                val progress = (CastManager.remotePositionMs.toFloat() / CastManager.remoteDurationMs)
                    .coerceIn(0f, 1f)
                @Suppress("DEPRECATION") // material3 1.1.2: overload classico (il lambda arriva nel 1.2)
                LinearProgressIndicator(
                    progress = progress,
                    color = Color(0xFF00E5FF),
                    trackColor = Color.White.copy(alpha = 0.15f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = formatMs(CastManager.remotePositionMs),
                        color = Color.White.copy(alpha = 0.6f),
                        fontSize = 12.sp
                    )
                    Spacer(modifier = Modifier.weight(1f))
                    Text(
                        text = formatMs(CastManager.remoteDurationMs),
                        color = Color.White.copy(alpha = 0.6f),
                        fontSize = 12.sp
                    )
                }
            }

            Spacer(modifier = Modifier.height(26.dp))

            // Disconnetti
            Button(
                onClick = onDisconnect,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF161922),
                    contentColor = Color.White
                ),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.2f))
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Interrompi trasmissione")
            }
        }
    }
}

private fun formatMs(ms: Long): String {
    val totalSec = ms / 1000
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) String.format(java.util.Locale.ITALY, "%d:%02d:%02d", h, m, s)
    else String.format(java.util.Locale.ITALY, "%02d:%02d", m, s)
}
