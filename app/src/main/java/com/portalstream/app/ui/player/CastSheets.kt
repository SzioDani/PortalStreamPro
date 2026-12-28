package com.portalstream.app.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.portalstream.app.cast.CastManager
import com.portalstream.app.cast.DlnaManager
import kotlinx.coroutines.delay

/**
 * ðŸ“¡ SELETTORE DISPOSITIVI UNIFICATO (Google Cast + DLNA), stile BubbleUPnP.
 *
 * Elenca INSIEME i dispositivi Cast (framework Google) e i renderer DLNA
 * (SSDP discovery di DlnaManager), con refresh automatico finchÃ© il foglio
 * Ã¨ aperto. Ogni voce dichiara la tecnologia (badge "CAST" / "DLNA") cosÃ¬
 * l'utente sa cosa scegliere: il Chromecast per mp4/HLS/mkv, il renderer DLNA
 * per tutto il resto (inclusi i raw MPEG-TS del portale che il Cast rifiuta).
 */
@OptIn(ExperimentalMaterial3Api::class) // ModalBottomSheet Ã¨ API sperimentale in material3 1.1.2
@Composable
fun CastDevicePickerSheet(
    onDismiss: () -> Unit,
    onDeviceSelected: (routeId: String, deviceName: String) -> Unit
) {
    var castRoutes by remember { mutableStateOf(CastManager.availableRoutes()) }
    var dlnaRenderers by remember { mutableStateOf(DlnaManager.renderers) }
    var dlnaScanning by remember { mutableStateOf(false) }
    // v7: round del discovery DLNA â€” parte subito all'apertura e si ripete a
    // ogni pressione del pulsante di ricerca (utile con le TV webOS che a
    // volte rispondono al SECONDO giro di M-SEARCH).
    var dlnaScanRound by remember { mutableIntStateOf(0) }

    // Discovery DLNA: subito all'apertura e a ogni "Riprova ricerca".
    // I device Cast si rinfrescano invece ogni 3s (il framework li trova da solo).
    LaunchedEffect(dlnaScanRound) {
        dlnaScanning = true
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            DlnaManager.discoverSafe()
        }
        dlnaScanning = false
        dlnaRenderers = DlnaManager.renderers
    }
    LaunchedEffect(Unit) {
        while (true) {
            castRoutes = CastManager.availableRoutes()
            dlnaRenderers = DlnaManager.renderers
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
                Spacer(modifier = Modifier.weight(1f))
                // v7: ripete la ricerca SSDP dei renderer DLNA (un giro completo
                // di M-SEARCH a raffica + NOTIFY dura ~5 secondi)
                IconButton(onClick = { dlnaScanRound++ }) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "Ripeti ricerca dispositivi",
                        tint = Color(0xFF00E5FF),
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Chromecast / TV con Cast e renderer DLNA sulla tua rete",
                style = MaterialTheme.typography.bodySmall,
                color = Color.White.copy(alpha = 0.55f)
            )
            Spacer(modifier = Modifier.height(16.dp))

            if (castRoutes.isEmpty() && dlnaRenderers.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (dlnaScanning) "Ricerca dispositivi in corso...\n(SSDP a raffica + NOTIFY, ~5 secondi)"
                        else "Nessun dispositivo trovato.\nVerifica che TV/Chromecast e telefono siano sulla stessa rete WiFi,\npoi riprova con la freccia in alto.",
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
                    // --- Dispositivi GOOGLE CAST ---
                    items(castRoutes) { (routeId, name) ->
                        DeviceRow(
                            name = name,
                            badge = "CAST",
                            badgeColor = Color(0xFF00E5FF),
                            onClick = { onDeviceSelected(routeId, name) }
                        )
                    }
                    // --- Renderer DLNA (UPnP) ---
                    items(dlnaRenderers) { renderer ->
                        DeviceRow(
                            name = renderer.name,
                            badge = "DLNA",
                            badgeColor = Color(0xFFFF6D00),
                            onClick = { onDeviceSelected(renderer.id, renderer.name) }
                        )
                    }
                }
            }
        }
    }
}

/** Riga di un dispositivo: icona + nome + badge della tecnologia. */
@Composable
private fun DeviceRow(
    name: String,
    badge: String,
    badgeColor: Color,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color(0xFF161922),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 14.dp)
        ) {
            Icon(
                imageVector = Icons.Default.CastConnected,
                contentDescription = null,
                tint = badgeColor,
                modifier = Modifier.size(22.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = name,
                color = Color.White,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            // Badge tecnologia
            Text(
                text = badge,
                color = badgeColor,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .background(badgeColor.copy(alpha = 0.12f), RoundedCornerShape(6.dp))
                    .border(1.dp, badgeColor.copy(alpha = 0.5f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 2.dp)
            )
        }
    }
}

/**
 * ðŸ“º TRASMISSIONE ATTIVA (v6): il vecchio telecomando gigante (CastPlayingOverlay)
 * Ã¨ STATO RIMOSSO su richiesta: durante la trasmissione la UI resta QUELLA NORMALE
 * del player (riga [-30s | Pausa/Play | Stop | +30s] + barra seek), con i comandi
 * instradati al receiver da PlayerActivity (vedi "castSessionActive").
 */
