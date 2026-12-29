package com.portalstream.app.cast

import android.content.Context
import android.util.Log
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.CastMediaControlIntent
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
     *
     * FIX DUPLICATI (v5.1→v6): prima si filtrava per NOME ("cast" nel nome o
     * descrizione): il MediaRouter espone più route per lo stesso Chromecast
     * (route del framework + route "Cast" secondarie della TV) e la Smart TV
     * col Chromecast integrato appariva 2-3 volte. Ora si accetta SOLO chi
     * supporta la CATEGORIA DI CONTROLLO Cast (la stessa del OptionsProvider):
     * è il criterio con cui il framework dichiara un vero receiver Cast.
     * La dedupe per nome amichevole rimuove gli eventuali doppioni residui.
     */
    fun availableRoutes(): List<Pair<String, String>> {
        val context = appContext ?: return emptyList()
        return try {
            val router = MediaRouter.getInstance(context)
            val castCategory = CastMediaControlIntent.categoryForCast(
                CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID
            )
            val seen = mutableMapOf<String, String>() // nome amichevole -> routeId
            router.routes
                .asSequence()
                .filter { it.isEnabled && !it.isDefault }
                .filter { it.supportsControlCategory(castCategory) }
                .map { it.id to (it.name?.toString() ?: "Dispositivo Cast") }
                // dedupe per nome: due route diverse con lo stesso nome amichevole
                // sono lo stesso receiver visto due volte (framework + MediaRouter)
                .filter { (id, name) ->
                    val key = name.trim().lowercase(Locale.ROOT)
                    seen.putIfAbsent(key, id) == null || seen[key] == id
                }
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
     *
     * FIX "LO STREAM NON PARTE MAI" (v5.1→v6): se l'utente sceglie un route mentre
     * la sessione era GIÀ connessa su quel device, lo stato Cast non attraversa
     * nessun cambiamento e pendingLoad restava in attesa PER SEMPRE: l'app diceva
     * "collegato" ma il video non partiva mai. Ora, se la sessione è già attiva sul
     * device scelto, il load parte immediatamente.
     */
    fun selectDeviceAndLoad(context: Context, routeId: String, url: String, title: String, posterUrl: String?) {
        pendingLoad = { loadCurrentContent(url, title, posterUrl) }
        // La trasmissione può durare a schermo spento: tiene sveglia radio Wi-Fi
        // e CPU finché dura la sessione (rilasciato in endSession/release).
        StreamKeepAlive.acquire(context)
        try {
            val router = MediaRouter.getInstance(context)
            val route = router.routes.firstOrNull { it.id == routeId } ?: run {
                Log.w(TAG, "Route $routeId non trovata")
                pendingLoad = null
                StreamKeepAlive.release()
                return
            }
            // Sessione GIÀ connessa su questo stesso device -> il listener sullo
            // stato NON scatterà (nessun cambio di stato): load immediato invece
            // di aspettare un evento che non arriverà mai.
            val session = try {
                castContext?.sessionManager?.currentCastSession
            } catch (_: Exception) { null }
            val alreadyThisDevice = session != null &&
                session.castDevice?.friendlyName == route.name?.toString()
            if (alreadyThisDevice) {
                Log.d(TAG, "Sessione già attiva su ${route.name}: load immediato")
                pendingLoad?.invoke()
                pendingLoad = null
                return
            }
            router.selectRoute(route)
            // Il listener sullo stato eseguirà pendingLoad quando diventa CONNECTED
        } catch (e: Exception) {
            Log.e(TAG, "selectDeviceAndLoad: ${e.message}")
            pendingLoad = null
            StreamKeepAlive.release()
        }
    }

    /**
     * FIX v7 "IL BOTTONE CAST NON DIVENTA PIENO" (test sul Chromecast salotto):
     * dopo un primo load rifiutato dal receiver può capitare che l'evento di
     * stato del framework arrivi prima che la UI lo legga o si perda del tutto:
     * la sessione È attiva (il receiver suona) ma [isCasting] resta false —
     * niente bottone pieno, il video locale non va in pausa, la barra resta a 0.
     * Questo sync difensivo rilegge la sessione VERA dal SessionManager ogni
     * secondo (lo chiama la UI) e riallinea lo stato osservabile in ogni caso.
     */
    fun refreshConnectionState() {
        val session = try {
            castContext?.sessionManager?.currentCastSession
        } catch (_: Exception) { null } ?: return
        val connected = try { session.isConnected } catch (_: Exception) { false }
        when {
            connected && !isCasting -> {
                isCasting = true
                connectionText = "Connesso a ${deviceName()}"
                // se c'era un load in attesa del CONNECTED, eseguilo ora
                pendingLoad?.let { it() }
                pendingLoad = null
            }
            !connected && isCasting -> {
                isCasting = false
                isRemotePlaying = false
                isRemoteBuffering = false
            }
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

    /** Riconosce un file locale (da trasmettere via LocalStreamServer). */
    private fun isLocalContent(url: String): Boolean =
        url.startsWith("file:") || url.startsWith("content:") ||
            (url.startsWith("/") && !url.contains("torrent_stream"))

    /** MIME per estensione del file locale da servire al receiver. */
    private fun guessMimeType(url: String): String {
        val lower = url.substringBefore("?").lowercase(Locale.ROOT)
        return when {
            lower.endsWith(".mkv") -> "video/x-matroska"
            lower.endsWith(".webm") -> "video/webm"
            lower.endsWith(".avi") -> "video/x-msvideo"
            lower.endsWith(".mov") -> "video/quicktime"
            lower.endsWith(".mp4") || lower.endsWith(".m4v") -> "video/mp4"
            lower.endsWith(".ts") || lower.endsWith(".m2ts") -> "video/mp2t"
            lower.endsWith(".flv") -> "video/x-flv"
            lower.endsWith(".wmv") -> "video/x-ms-wmv"
            lower.endsWith(".3gp") -> "video/3gpp"
            else -> "video/mp4"
        }
    }

    /**
     * Un contenuto è trasmettibile SOLO se il receiver può decodificarlo:
     * sì per mp4/HLS/DASH/mkv/webm/avi/mov e VOD Xtream, NO per i raw MPEG-TS
     * dei portali MAC (che il Chromecast non demuxa da solo).
     * I FILE LOCALI sono sempre trasmettibili: vengono serviti dal telefono
     * tramite LocalStreamServer (streaming locale via HTTP), come BubbleUPnP.
     */
    fun isCastable(url: String): Boolean {
        val lower = url.substringBefore("?").lowercase(Locale.ROOT)
        // File locale (file://, content://, percorso): sempre sì, via LocalStreamServer
        if (url.startsWith("file:") || url.startsWith("content:") ||
            (url.startsWith("/") && !url.contains("torrent_stream"))
        ) return true
        return lower.endsWith(".mp4") || lower.endsWith(".m3u8") || lower.endsWith(".mpd") ||
            lower.endsWith(".mkv") || lower.endsWith(".webm") || lower.endsWith(".avi") ||
            lower.endsWith(".mov") ||
            url.contains("/movie/", ignoreCase = true) || url.contains("/series/", ignoreCase = true) ||
            url.contains("hls", ignoreCase = true)
    }

    /**
     * Contenuti che il Chromecast potrebbe mostrare SOLO AUDIO (o niente).
     * v8: per i FILE LOCALI la decisione non è più a sentimentimento: si sonda
     * il codec video reale con MediaExtractor (MediaProbe). H.264/VP8 si
     * trasmettono senza avvisi (funzionano su OGNI Chromecast); HEVC, MPEG-2,
     * MPEG-4 part 2, VP9, AV1 → avviso con proposta di conversione.
     * Per i flussi remoti resta l'euristica (live IPTV spesso MPEG-2/HEVC).
     */
    fun isRiskyForChromecast(url: String): Boolean {
        val lower = url.substringBefore("?").lowercase(Locale.ROOT)
        val isLocalFile = url.startsWith("file:") || url.startsWith("content:") ||
            (url.startsWith("/") && !url.contains("torrent_stream"))
        return when {
            isLocalFile -> {
                val ctx = appContext
                val probe = if (ctx != null) MediaProbe.probe(ctx, url) else null
                if (probe?.videoMime != null) {
                    // decisione dal codec REALE del file
                    !MediaProbe.isCastSafeCodec(probe.videoMime)
                } else {
                    // sonda non riuscita: euristica prudente
                    lower.endsWith(".mkv") || lower.endsWith(".avi") ||
                        lower.endsWith(".wmv") || lower.endsWith(".flv") || lower.endsWith(".ts")
                }
            }
            else -> url.contains("/live/", ignoreCase = true) ||
                lower.endsWith(".m3u8") ||
                url.contains("extension=ts", ignoreCase = true) ||
                url.contains("live.php", ignoreCase = true)
        }
    }

    /** Trasmissione con conversione in tempo reale (stile BubbleUPnP) attiva. */
    var isTranscodeCast by mutableStateOf(false)
        private set

    /**
     * Da chiamare PRIMA di una trasmissione DIRETTA (senza conversione):
     * ferma l'eventuale conversione ancora attiva da una trasmissione precedente.
     */
    fun prepareDirectCast() {
        CastTranscoder.stop()
        isTranscodeCast = false
    }

    /**
     * AVVIO CON CONVERSIONE: trasforma il contenuto in H.264/AAC MPEG-TS via
     * libVLC (CastTranscoder) e lo passa al receiver come flusso live.
     * Ritorna false se il motore non parte: in quel caso la UI trasmette senza
     * conversione.
     */
    fun startCastTranscoded(
        context: Context, routeId: String, sourceUrl: String,
        title: String, posterUrl: String?
    ): Boolean {
        val url = CastTranscoder.start(context, sourceUrl, TranscodeMode.TRANSCODE) ?: return false
        isTranscodeCast = true
        selectDeviceAndLoad(context, routeId, url, title, posterUrl)
        return true
    }

    /**
     * Lancia la trasmissione del contenuto sul dispositivo Cast già connesso (la sessione
     * viene avviata dal selettore di sistema quando l'utente sceglie il device).
     * Se [url] è un file locale, lo mette in streaming dal telefono tramite
     * LocalStreamServer e trasmette l'URL locale al receiver.
     */
    fun loadCurrentContent(url: String, title: String, posterUrl: String?) {
        val client = castContext?.sessionManager?.currentCastSession?.remoteMediaClient
        if (client == null) {
            Log.w(TAG, "Nessuna sessione Cast attiva: impossibile trasmettere")
            return
        }
        // File locale? Servilo dal telefono (il receiver NON può aprire content://)
        val effectiveUrl: String
        val effectiveMime: String?
        val ctx = appContext
        if (ctx != null && isLocalContent(url)) {
            effectiveUrl = try {
                LocalStreamServer.startFor(ctx, android.net.Uri.parse(url), guessMimeType(url))
            } catch (e: Exception) {
                Log.e(TAG, "Impossibile servire il file locale: ${e.message}")
                return
            }
            effectiveMime = LocalStreamServer.servedMimeType
        } else {
            effectiveUrl = url
            effectiveMime = null
        }

        currentTitle = title
        currentPosterUrl = posterUrl
        isRemoteBuffering = true

        val lower = url.substringBefore("?").lowercase(Locale.ROOT)
        val contentType = when {
            effectiveMime != null -> effectiveMime
            lower.endsWith(".m3u8") -> "application/x-mpegurl"
            lower.endsWith(".mpd") -> "application/dash+xml"
            lower.endsWith(".webm") -> "video/webm"
            lower.endsWith(".mkv") -> "video/x-matroska"
            lower.endsWith(".avi") -> "video/x-msvideo"
            lower.endsWith(".ts") || lower.endsWith(".m2ts") -> "video/mp2t"
            else -> "video/mp4"
        }
        // I live (m3u8/Xtream live) vanno dichiarati LIVE al receiver per seek corretti.
        // v8: anche i MPEG-TS (raw dei portali o flusso CONVERTITO in tempo reale)
        // sono da trattare come live: durata sconosciuta, seek non affidabile.
        val isLive = url.contains("/live/", ignoreCase = true) ||
            lower.endsWith(".m3u8") || lower.endsWith(".ts")

        val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE)
        metadata.putString(MediaMetadata.KEY_TITLE, title)
        metadata.putString(MediaMetadata.KEY_SUBTITLE, "PortalStreamPro")
        if (!posterUrl.isNullOrBlank()) {
            metadata.addImage(WebImage(android.net.Uri.parse(posterUrl)))
        }

        // FIX CRITICO (v5.1→v6): qui si passava l'URL ORIGINALE ("url") invece di
        // effectiveUrl: per i file locali il receiver riceveva un content:// che
        // NON può aprire, e restava in buffering eterno. Il MediaInfo deve
        // puntare all'URL effettivo (server locale http:// per i file locali).
        val mediaInfo = MediaInfo.Builder(effectiveUrl)
            .setStreamType(if (isLive) MediaInfo.STREAM_TYPE_LIVE else MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(contentType)
            .setMetadata(metadata)
            .build()

        val request = MediaLoadRequestData.Builder()
            .setMediaInfo(mediaInfo)
            .setAutoplay(true)
            .build()

        // FIX v7 "PRIMA VOLTA NON PARTE, LOGO DEL CAST FERMO": ora il risultato
        // del load viene controllato: se il receiver rifiuta il contenuto
        // (contenitore/codec non supportato, come MKV su Chromecast classico)
        // l'app lo DICE subito, invece di lasciare il logo del cast a girare
        // a vuoto senza nessun feedback.
        try {
            client.load(request).setResultCallback { result ->
                try {
                    val okResult = result?.status?.isSuccess == true
                    if (!okResult) {
                        appContext?.let {
                            Toast.makeText(
                                it,
                                "Il receiver non riesce a riprodurre questo contenuto: " +
                                    "formato non supportato (prova il DLNA della Smart TV)",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        Log.w(TAG, "Load rifiutato dal receiver (status=${result?.status})")
                    }
                } catch (_: Exception) {
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "setResultCallback non disponibile: ${e.message}")
        }
        Log.d(TAG, "Load inviato al receiver: $effectiveUrl (mime=$contentType)")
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
            // FIX UTENTE (v4→v5): MediaInfo.duration NON esiste nel cast-framework
            // 21.3.0 ("Unresolved reference: duration"); il campo reale è
            // streamDuration, già in millisecondi.
            remoteDurationMs = status.mediaInfo?.streamDuration?.coerceAtLeast(0L) ?: 0L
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
        // v8: ferma anche l'eventuale conversione in tempo reale
        CastTranscoder.stop()
        isTranscodeCast = false
        isCasting = false
        isRemotePlaying = false
        isRemoteBuffering = false
        remotePositionMs = 0L
        remoteDurationMs = 0L
        connectionText = "Trasmissione interrotta"
        StreamKeepAlive.release()
    }

    fun release() {
        stateListener?.let { castContext?.removeCastStateListener(it) }
        stateListener = null
        CastTranscoder.stop()
        isTranscodeCast = false
        StreamKeepAlive.release()
    }
}
