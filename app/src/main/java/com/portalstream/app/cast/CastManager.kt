package com.portalstream.app.cast

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastState
import com.google.android.gms.cast.framework.CastStateListener
import com.google.android.gms.common.images.WebImage
import java.util.Locale

/**
 * Gestione Google Cast (Chromecast / TV con Cast integrato) per PortalStreamPro.
 *
 * ARCHITETTURA (stile "incrocio VLC × BubbleUPnP" richiesto):
 *  - Rileva i dispositivi Cast sulla rete tramite CastContext (il framework gira in un
 *    servizio, NON consuma batteria finché non trasmetti).
 *  - Quando lanci la trasmissione, l'app passa l'URL del canale al ricevitore: è il
 *    CHROMECAST a scaricare lo stream dal portale con l'IP della tua rete WiFi.
 *  - Il telefono resta il "pupazzoventre" della sessione: il pulsante Riprova sul
 *    telefono continua a rigenerare token e a riagganciare in caso di errore.
 *
 * NB: il receiver Chromecast supporta mp4/HLS(m3u8)/DASH/mkv(H.264/AAC). I raw MPEG-TS
 * dei portali Stalker (extension=ts) NON sono trasmettibili: in quel caso l'app lo dice
 * chiaramente invece di fallire in silenzio (vedi isCastable).
 */
object CastManager {

    private const val TAG = "CastManager"

    // Stato osservabile dalla UI Compose
    var frameworkAvailable by mutableStateOf(false)
        private set
    var isCasting by mutableStateOf(false)
        private set
    var castState by mutableStateOf(CastState.NO_DEVICES_AVAILABLE)
        private set
    var connectionText by mutableStateOf("")
        private set
    // Metadati del contenuto attualmente trasmesso (per locandina/seek nell'overlay)
    var currentTitle by mutableStateOf("")
        private set
    var currentPosterUrl by mutableStateOf<String?>(null)
        private set
    var isRemotePlaying by mutableStateOf(false)
        private set
    var isRemoteBuffering by mutableStateOf(false)
        private set
    var remotePositionMs by mutableStateOf(0L)
        private set
    var remoteDurationMs by mutableStateOf(0L)
        private set

    private var castContext: CastContext? = null
    private var stateListener: CastStateListener? = null
    private var appContext: Context? = null
    // Contenuto in attesa che la sessione Cast diventi CONNECTED: verrà inviato al receiver
    // appena il framework completa la connessione (il load va fatto DOPO il CONNECTED).
    private var pendingLoad: (() -> Unit)? = null

    fun initialize(context: Context) {
        if (castContext != null) return
        appContext = context.applicationContext
        try {
            castContext = CastContext.getSharedInstance(context)
            val listener = object : CastStateListener {
                override fun onCastStateChanged(newState: Int) {
                    castState = newState
                    isCasting = (newState == CastState.CONNECTED)
                    connectionText = when (newState) {
                        CastState.NO_DEVICES_AVAILABLE -> ""
                        CastState.NOT_CONNECTED -> "Connetti dispositivi Cast"
                        CastState.CONNECTING -> "Connessione in corso..."
                        CastState.CONNECTED -> "Connesso a ${deviceName()}"
                        else -> ""
                    }
                    if (newState != CastState.CONNECTED) {
                        isRemotePlaying = false
                        isRemoteBuffering = false
                    } else {
                        // La sessione è appena diventata attiva: invia il contenuto al receiver.
                        pendingLoad?.let { it() }
                        pendingLoad = null
                    }
                }
            }
            stateListener = listener
            castContext?.addCastStateListener(listener)
            castState = castContext?.castState ?: CastState.NO_DEVICES_AVAILABLE
            isCasting = (castState == CastState.CONNECTED)
            frameworkAvailable = true
        } catch (e: Exception) {
            // Dispositivo senza servizi Google (es. ROM senza GMS): il cast semplicemente
            // non sarà disponibile, l'app funziona perfettamente senza.
            Log.w(TAG, "CastContext non disponibile su questo dispositivo: ${e.message}")
        }
    }

    /**
     * Elenco dei dispositivi Cast rilevati sulla rete (per il selettore in Compose).
     * Usa il MediaRouter di sistema: API sincrona, nessun listener da gestire.
     * Restituisce coppie (routeId, nome amichevole del dispositivo).
     */
    fun availableRoutes(): List<Pair<String, String>> {
        val context = appContext ?: return emptyList()
        return try {
            val router = MediaRouter.getInstance(context)
            router.routes
                .asSequence()
                .filter { it.isEnabled && !it.isDefault }
                .filter { r ->
                    // Un route Cast è riconoscibile da: category con CONTROL_CATEGORY Cast
                    // oppure descrizione/nome che cita "cast"/"chromecast".
                    val desc = r.description?.toString()?.lowercase(Locale.ROOT).orEmpty()
                    val name = r.name?.toString()?.lowercase(Locale.ROOT).orEmpty()
                    desc.contains("cast") || name.contains("cast") || desc.contains("chromecast")
                }
                .map { it.id to (it.name?.toString() ?: "Dispositivo Cast") }
                .toList()
        } catch (e: Exception) {
            Log.w(TAG, "availableRoutes: ${e.message}")
            emptyList()
        }
    }

    /**
     * Seleziona il dispositivo e avvia la trasmissione del contenuto. La connessione al
     * receiver è ASINCRONA: il contenuto viene caricato quando la sessione è CONNECTED
     * (vedi il CastStateListener in initialize: esegue pendingLoad al CONNECTED).
     */
    fun selectDeviceAndLoad(context: Context, routeId: String, url: String, title: String, posterUrl: String?) {
        pendingLoad = { loadCurrentContent(url, title, posterUrl) }
        try {
            val router = MediaRouter.getInstance(context)
            val route = router.routes.firstOrNull { it.id == routeId } ?: run {
                Log.w(TAG, "Route $routeId non trovata")
                pendingLoad = null
                return
            }
            router.selectRoute(route)
            // Il listener sullo stato eseguirà pendingLoad quando diventa CONNECTED
        } catch (e: Exception) {
            Log.e(TAG, "selectDeviceAndLoad: ${e.message}")
            pendingLoad = null
        }
    }

    private fun deviceName(): String {
        return try {
            castContext?.sessionManager?.currentCastSession?.castDevice?.friendlyName
                ?: "Dispositivo Cast"
        } catch (e: Exception) {
            "Dispositivo Cast"
        }
    }

    /**
     * Un contenuto è trasmettibile SOLO se il receiver Chromecast può decodificarlo:
     * sì per mp4/HLS/DASH/mkv/webm e VOD Xtream, NO per i raw MPEG-TS dei portali MAC.
     */
    fun isCastable(url: String): Boolean {
        val lower = url.substringBefore("?").lowercase(Locale.ROOT)
        return lower.endsWith(".mp4") || lower.endsWith(".m3u8") || lower.endsWith(".mpd") ||
            lower.endsWith(".mkv") || lower.endsWith(".webm") ||
            url.contains("/movie/", ignoreCase = true) || url.contains("/series/", ignoreCase = true) ||
            url.contains("hls", ignoreCase = true)
    }

    /**
     * Lancia la trasmissione del contenuto sul dispositivo Cast già connesso (la sessione
     * viene avviata dal selettore di sistema quando l'utente sceglie il device).
     */
    fun loadCurrentContent(url: String, title: String, posterUrl: String?) {
        val client = castContext?.sessionManager?.currentCastSession?.remoteMediaClient
        if (client == null) {
            Log.w(TAG, "Nessuna sessione Cast attiva: impossibile trasmettere")
            return
        }
        currentTitle = title
        currentPosterUrl = posterUrl
        isRemoteBuffering = true

        val lower = url.substringBefore("?").lowercase(Locale.ROOT)
        val contentType = when {
            lower.endsWith(".m3u8") -> "application/x-mpegurl"
            lower.endsWith(".mpd") -> "application/dash+xml"
            lower.endsWith(".webm") -> "video/webm"
            else -> "video/mp4" // mkv e container generici: il receiver prova la demux
        }
        // I live (m3u8/Xtream live) vanno dichiarati LIVE al receiver per seek corretti
        val isLive = url.contains("/live/", ignoreCase = true) || lower.endsWith(".m3u8")

        val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE)
        metadata.putString(MediaMetadata.KEY_TITLE, title)
        metadata.putString(MediaMetadata.KEY_SUBTITLE, "PortalStreamPro")
        if (!posterUrl.isNullOrBlank()) {
            metadata.addImage(WebImage(android.net.Uri.parse(posterUrl)))
        }

        val mediaInfo = MediaInfo.Builder(url)
            .setStreamType(if (isLive) MediaInfo.STREAM_TYPE_LIVE else MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(contentType)
            .setMetadata(metadata)
            .build()

        val request = MediaLoadRequestData.Builder()
            .setMediaInfo(mediaInfo)
            .setAutoplay(true)
            .build()

        client.load(request)
        Log.d(TAG, "Load inviato al receiver: $url")
    }

    /**
     * Aggiorna lo stato di riproduzione remota. Chiamata dalla UI ogni secondo (polling:
     * più robusto dei listener del framework, che cambiano firma tra le versioni).
     */
    fun pollRemoteState() {
        val client = try {
            castContext?.sessionManager?.currentCastSession?.remoteMediaClient
        } catch (e: Exception) {
            null
        } ?: run {
            isRemotePlaying = false
            isRemoteBuffering = false
            return
        }
        try {
            val status = client.mediaStatus ?: return
            isRemotePlaying = (status.playerState == MediaStatus.PLAYER_STATE_PLAYING)
            isRemoteBuffering = (status.playerState == MediaStatus.PLAYER_STATE_BUFFERING)
            remotePositionMs = status.streamPosition
            val durationSec = status.mediaInfo?.duration ?: 0.0
            remoteDurationMs = if (durationSec > 0) (durationSec * 1000).toLong() else 0L
        } catch (e: Exception) {
            Log.w(TAG, "pollRemoteState: ${e.message}")
        }
    }

    private fun remoteClientOrNull(): com.google.android.gms.cast.framework.media.RemoteMediaClient? =
        try {
            castContext?.sessionManager?.currentCastSession?.remoteMediaClient
        } catch (e: Exception) {
            null
        }

    fun play() { remoteClientOrNull()?.play() }
    fun pause() { remoteClientOrNull()?.pause() }
    fun seekTo(positionMs: Long) { remoteClientOrNull()?.seek(positionMs) }
    fun seekBy(deltaMs: Long) { seekTo((remotePositionMs + deltaMs).coerceAtLeast(0)) }

    /**
     * Chiude la trasmissione (chiamato dal pulsante Disconnetti): termina la sessione
     * e resetta lo stato osservabile.
     */
    fun endSession() {
        try {
            castContext?.sessionManager?.endCurrentSession(true)
        } catch (e: Exception) {
            Log.w(TAG, "endSession: ${e.message}")
        }
        isCasting = false
        isRemotePlaying = false
        isRemoteBuffering = false
        remotePositionMs = 0L
        remoteDurationMs = 0L
        connectionText = "Trasmissione interrotta"
    }

    fun release() {
        stateListener?.let { castContext?.removeCastStateListener(it) }
        stateListener = null
    }
}
