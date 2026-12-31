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
import com.google.android.gms.cast.MediaTrack
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastState
import com.google.android.gms.cast.framework.CastStateListener
import com.google.android.gms.common.images.WebImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Locale

object CastManager {

    private const val TAG = "CastManager"

    // v11: id fisso della traccia sottotitoli allegata al MediaInfo.
    private const val SUBS_TRACK_ID = 1L

    var frameworkAvailable by mutableStateOf(false)
        private set
    var isCasting by mutableStateOf(false)
        private set
    var castState by mutableStateOf(CastState.NO_DEVICES_AVAILABLE)
        private set
    var connectionText by mutableStateOf("")
        private set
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
    private var pendingLoad: (() -> Unit)? = null

    // v10: scope per il seek delle sessioni convertite (il riavvio di VLC non
    // deve mai girare sul thread UI: ci mette 2-4 s tra stop e nuovo avvio).
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Toast sicuro anche da thread in background (il Toast vuole il Looper). */
    private fun toastMain(msg: String) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            appContext?.let { Toast.makeText(it, msg, Toast.LENGTH_SHORT).show() }
        }
    }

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
            Log.w(TAG, "CastContext non disponibile su questo dispositivo: ${e.message}")
        }
    }

    fun availableRoutes(): List<Pair<String, String>> {
        val context = appContext ?: return emptyList()
        return try {
            val router = MediaRouter.getInstance(context)
            val castCategory = CastMediaControlIntent.categoryForCast(
                CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID
            )
            val seen = mutableMapOf<String, String>()
            router.routes
                .asSequence()
                .filter { it.isEnabled && !it.isDefault }
                .filter { it.supportsControlCategory(castCategory) }
                .map { it.id to (it.name?.toString() ?: "Dispositivo Cast") }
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

    fun selectDeviceAndLoad(context: Context, routeId: String, url: String, title: String, posterUrl: String?) {
        armReceiverRejectRetry(url, routeId)
        pendingLoad = {
            lastSourceUrl = url
            resetSubsState()
            loadCurrentContent(url, title, posterUrl)
        }
        StreamKeepAlive.acquire(context)
        try {
            val router = MediaRouter.getInstance(context)
            val route = router.routes.firstOrNull { it.id == routeId } ?: run {
                Log.w(TAG, "Route $routeId non trovata")
                pendingLoad = null
                StreamKeepAlive.release()
                return
            }
            val session = try {
                castContext?.sessionManager?.currentCastSession
            } catch (_: Exception) { null }
            val alreadyThisDevice = session != null &&
                session.castDevice?.friendlyName == route.name?.toString()
            if (alreadyThisDevice) {
                pendingLoad?.invoke()
                pendingLoad = null
                return
            }
            router.selectRoute(route)
        } catch (e: Exception) {
            Log.e(TAG, "selectDeviceAndLoad: ${e.message}")
            pendingLoad = null
            StreamKeepAlive.release()
        }
    }

    fun refreshConnectionState() {
        val session = try {
            castContext?.sessionManager?.currentCastSession
        } catch (_: Exception) { null } ?: return
        val connected = try { session.isConnected } catch (_: Exception) { false }
        when {
            connected && !isCasting -> {
                isCasting = true
                connectionText = "Connesso a ${deviceName()}"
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

    private fun isLocalContent(url: String): Boolean =
        url.startsWith("file:") || url.startsWith("content:") ||
            (url.startsWith("/") && !url.contains("torrent_stream"))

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

    fun isCastable(url: String): Boolean {
        val lower = url.substringBefore("?").lowercase(Locale.ROOT)
        if (url.startsWith("file:") || url.startsWith("content:") ||
            (url.startsWith("/") && !url.contains("torrent_stream"))
        ) return true
        return lower.endsWith(".mp4") || lower.endsWith(".m3u8") || lower.endsWith(".mpd") ||
            lower.endsWith(".mkv") || lower.endsWith(".webm") || lower.endsWith(".avi") ||
            lower.endsWith(".mov") ||
            url.contains("/movie/", ignoreCase = true) || url.contains("/series/", ignoreCase = true) ||
            url.contains("hls", ignoreCase = true)
    }

    fun isRiskyForChromecast(url: String): Boolean {
        val lower = url.substringBefore("?").lowercase(Locale.ROOT)
        val isLocalFile = url.startsWith("file:") || url.startsWith("content:") ||
            (url.startsWith("/") && !url.contains("torrent_stream"))
        return when {
            isLocalFile -> {
                val ctx = appContext
                val probe = if (ctx != null) MediaProbe.probe(ctx, url) else null
                if (probe?.videoMime != null) {
                    // v11: anche l'AUDIO può rendere rischioso il cast diretto:
                    // NESSUN Chromecast decodifica DTS/TrueHD (l'AC3/EAC3 invece
                    // gira su Ultra/Google TV). Prima si guardava solo il video:
                    // un H264+DTS partiva diretto e il receiver lo rifiutava.
                    val audioRisky = when (probe.audioMime) {
                        "audio/vnd.dts", "audio/dts", "audio/truehd" -> true
                        else -> false
                    }
                    audioRisky || !MediaProbe.isCastSafeCodec(probe.videoMime)
                } else {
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
    var isTranscodeCast by mutableStateOf(false)
        private set
    // v10: offset (ms) da cui è partita la conversione corrente. Il receiver
    // misura il tempo dal proprio avvio (il flusso HLS è "live"), quindi la
    // posizione REALE del contenuto = base + posizione del receiver. Così UI
    // e seek parlano sempre in tempo reale del film, anche dopo più salti.
    private var transcodeBaseMs = 0L

    // v11 — SOTTOTITOLI SCARICATI SUL RECEIVER (OpenSubtitles → VTT):
    // traccia testuale allegata al MediaInfo e attivata con setActiveTrackIds.
    // [activeSubsLabel] pilota il pallino acceso/spento del pulsante [CC].
    var activeSubsLabel by mutableStateOf<String?>(null)
        private set
    private var currentVttUrl: String? = null
    private var currentVttLabel: String? = null
    // v11: sorgente dell'ultimo load (serve a ricaricare lo stesso contenuto
    // quando si attivano/spengono i sottotitoli su una sessione DIRETTA).
    private var lastSourceUrl: String? = null

    private fun resetSubsState() {
        activeSubsLabel = null
        currentVttUrl = null
        currentVttLabel = null
    }

    fun prepareDirectCast() {
        CastTranscoder.stop()
        isTranscodeCast = false
        transcodeBaseMs = 0L
    }

    // v11: paracadute del cast — se il receiver rifiuta un contenuto che era
    // stato mandato DIRETTO o REMUXATO, si riprova da soli con la conversione
    // completa (senza far ripartire l'utente dal selettore dispositivi).
    private var autoRetrySource: String? = null
    private var autoRetryRouteId: String? = null
    private var autoRetryDone = false

    private fun armReceiverRejectRetry(sourceUrl: String, routeId: String) {
        autoRetrySource = sourceUrl
        autoRetryRouteId = routeId
        autoRetryDone = false
    }

    fun startCastTranscoded(
        context: Context, routeId: String, sourceUrl: String,
        title: String, posterUrl: String?
    ): Boolean {
        val appCtx = context.applicationContext
        armReceiverRejectRetry(sourceUrl, routeId)
        autoRetryDone = true // è GIÀ la conversione completa: niente secondo giro
        // v11: CastTranscoder.start ora VERIFICA la pipeline (attese fino a ~9 s
        // se qualcosa non va): chiamarlo sul thread UI (dove atterra il callback
        // dello stato Cast) rischierebbe l'ANR — si gira sullo scope IO e il
        // load al receiver parte appena la conversione è davvero pronta.
        pendingLoad = {
            scope.launch {
                // v11: sessione nuova → niente traccia/VTT ereditati dalla
                // trasmissione precedente (stesso criterio di selectDeviceAndLoad).
                resetSubsState()
                LocalStreamServer.setVttFile(null)
                val url = CastTranscoder.start(
                    appCtx, sourceUrl, TranscodeMode.TRANSCODE, forChromecast = true
                )
                if (url != null) {
                    isTranscodeCast = true
                    transcodeBaseMs = 0L
                    lastSourceUrl = sourceUrl
                    loadCurrentContent(url, title, posterUrl)
                } else {
                    isTranscodeCast = false
                    toastMain(CastTranscoder.lastError ?: "Errore avvio conversione")
                }
            }
        }
        StreamKeepAlive.acquire(appCtx)
        try {
            val router = MediaRouter.getInstance(appCtx)
            val route = router.routes.firstOrNull { it.id == routeId } ?: run {
                pendingLoad = null
                StreamKeepAlive.release()
                return false
            }
            val session = try {
                castContext?.sessionManager?.currentCastSession
            } catch (_: Exception) { null }
            val alreadyThisDevice = session != null &&
                session.castDevice?.friendlyName == route.name?.toString()
            if (alreadyThisDevice) {
                pendingLoad?.invoke()
                pendingLoad = null
                return true
            }
            router.selectRoute(route)
            return true
        } catch (e: Exception) {
            Log.e(TAG, "startCastTranscoded: ${e.message}")
            pendingLoad = null
            StreamKeepAlive.release()
            return false
        }
    }

    /**
     * v11 — MKV/AVI con codec Cast-friendly (H.264): il receiver NON digerisce
     * il contenitore Matroska/AVI, ma il codec sì. Invece di rifare tutto con
     * la conversione pesante, si fa il REMUX: copia video/audio TALE E QUALE
     * dentro un MPEG-TS che il Chromecast supporta — zero perdita di qualità.
     * [isTranscodeCast] resta true così i pulsanti ±N secondi funzionano col
     * riavvio della pipeline (il TS via proxy è un flusso "live" non seekabile
     * dal receiver).
     */
    fun startCastRemuxed(
        context: Context, routeId: String, sourceUrl: String,
        title: String, posterUrl: String?
    ): Boolean {
        val appCtx = context.applicationContext
        armReceiverRejectRetry(sourceUrl, routeId)
        pendingLoad = {
            scope.launch {
                resetSubsState()
                LocalStreamServer.setVttFile(null)
                val url = CastTranscoder.start(appCtx, sourceUrl, TranscodeMode.REMUX, forChromecast = true)
                if (url != null) {
                    isTranscodeCast = true
                    transcodeBaseMs = 0L
                    lastSourceUrl = sourceUrl
                    loadCurrentContent(url, title, posterUrl)
                } else {
                    isTranscodeCast = false
                    toastMain("Remux non riuscito (${CastTranscoder.lastError}): " +
                        "provo la conversione completa")
                    startCastTranscoded(appCtx, routeId, sourceUrl, title, posterUrl)
                }
            }
        }
        StreamKeepAlive.acquire(appCtx)
        return try {
            val router = MediaRouter.getInstance(appCtx)
            val route = router.routes.firstOrNull { it.id == routeId } ?: run {
                pendingLoad = null
                StreamKeepAlive.release()
                return false
            }
            val session = try {
                castContext?.sessionManager?.currentCastSession
            } catch (_: Exception) { null }
            val alreadyThisDevice = session != null &&
                session.castDevice?.friendlyName == route.name?.toString()
            if (alreadyThisDevice) {
                pendingLoad?.invoke()
                pendingLoad = null
                return true
            }
            router.selectRoute(route)
            true
        } catch (e: Exception) {
            Log.e(TAG, "startCastRemuxed: ${e.message}")
            pendingLoad = null
            StreamKeepAlive.release()
            false
        }
    }

    /**
     * v11 — true se il file è un MKV/AVI locale con video Cast-friendly:
     * il receiver rifiuta questi CONTENITORI ma accetta il codec → remux TS,
     * senza toccare il video (vedi startCastRemuxed).
     */
    fun needsContainerRemuxForCast(url: String): Boolean {
        val lower = url.substringBefore("?").lowercase(Locale.ROOT)
        if (!lower.endsWith(".mkv") && !lower.endsWith(".avi")) return false
        val ctx = appContext ?: return false
        val probe = try { MediaProbe.probe(ctx, url) } catch (_: Exception) { null } ?: return false
        return MediaProbe.isCastSafeCodec(probe.videoMime)
    }

    fun loadCurrentContent(
        url: String, title: String, posterUrl: String?,
        vttUrl: String? = null, vttLabel: String? = null,
        resumePositionMs: Long = -1L
    ) {
        val client = castContext?.sessionManager?.currentCastSession?.remoteMediaClient
        if (client == null) {
            Log.w(TAG, "Nessuna sessione Cast attiva: impossibile trasmettere")
            return
        }
        // v11: la traccia sottotitoli della SESSIONE corrente (il seek di una
        // sessione transcodificata ricarica qui e non deve perdere i subs).
        currentVttUrl = vttUrl ?: currentVttUrl.takeIf { resumePositionMs < 0 }
        currentVttLabel = vttLabel ?: currentVttLabel.takeIf { resumePositionMs < 0 }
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
        val isLive = url.contains("/live/", ignoreCase = true) || lower.endsWith(".m3u8")
        val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE)
        metadata.putString(MediaMetadata.KEY_TITLE, title)
        metadata.putString(MediaMetadata.KEY_SUBTITLE, "PortalStreamPro")
        if (!posterUrl.isNullOrBlank()) {
            metadata.addImage(WebImage(android.net.Uri.parse(posterUrl)))
        }
        val subsTrack = currentVttUrl?.let { vtt ->
            // v11: traccia testuale WebVTT allegata al load: il receiver la
            // scarica da solo dal LocalStreamServer (subs.vtt) e la mostra sopra
            // il video — vale anche per una sessione transcodificata in HLS.
            // v11.1 fix compilazione: nomi API reali di play-services-cast 21.3.0 —
            // Builder(long id, int type) con id PRIMA del tipo, costanti
            // TYPE_TEXT/SUBTYPE_SUBTITLES e metodi setContentId/setContentType
            // (verificati con javap sugli AAR ufficiali, non più "MEDIA_TRACK_*"
            // né "setTrack*" che nel SDK Android non esistono).
            MediaTrack.Builder(SUBS_TRACK_ID, MediaTrack.TYPE_TEXT)
                .setName(currentVttLabel ?: "Sottotitoli")
                .setSubtype(MediaTrack.SUBTYPE_SUBTITLES)
                .setContentId(vtt)
                .setContentType("text/vtt")
                .build()
        }
        val mediaInfo = MediaInfo.Builder(effectiveUrl)
            .setStreamType(if (isLive) MediaInfo.STREAM_TYPE_LIVE else MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(contentType)
            .setMetadata(metadata)
            .apply {
                if (subsTrack != null) setMediaTracks(listOf(subsTrack))
                else setMediaTracks(emptyList())
            }
            .build()
        val request = MediaLoadRequestData.Builder()
            .setMediaInfo(mediaInfo)
            .setAutoplay(true)
            .apply {
                if (subsTrack != null) setActiveTrackIds(longArrayOf(SUBS_TRACK_ID))
            }
            .build()

        try {
            client.load(request).setResultCallback { result ->
                try {
                    val okResult = result?.status?.isSuccess == true
                    if (!okResult) {
                        val source = autoRetrySource
                        val routeIdRetry = autoRetryRouteId
                        // v11 PARACADUTE: il receiver rifiuta il contenuto diretto o
                        // rimuxato → si riprova DA SOLI con la conversione completa
                        // (un solo giro, niente loop). Prima qui c'era solo il toast:
                        // l'utente doveva ripartire dal selettore dispositivi.
                        if (!isTranscodeCast && !autoRetryDone && source != null && routeIdRetry != null &&
                            isLocalContent(source)
                        ) {
                            autoRetryDone = true
                            toastMain("Il receiver non accetta questo formato: " +
                                "converto in H.264 in tempo reale e riprovo...")
                            appContext?.let { ctx ->
                                startCastTranscoded(ctx, routeIdRetry, source, currentTitle, currentPosterUrl)
                            }
                        } else {
                            appContext?.let {
                                Toast.makeText(
                                    it,
                                    "Il receiver non riesce a riprodurre questo contenuto: " +
                                        "formato non supportato (prova il DLNA della Smart TV)",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                        Log.w(TAG, "Load rifiutato dal receiver (status=${result?.status})")
                    } else if (resumePositionMs > 0 && !isLive) {
                        // v11: il load ricomincia da 0 (toggle sottotitoli su una
                        // sessione DIRETTA): si riottiene la posizione catturata
                        // prima del reload. Sulle sessioni HLS live è impossibile
                        // per natura (la conversione riparte già dal punto giusto).
                        try {
                            client.seek(
                                com.google.android.gms.cast.MediaSeekOptions.Builder()
                                    .setPosition(resumePositionMs)
                                    .build()
                            )
                        } catch (_: Exception) {}
                    }
                } catch (_: Exception) {
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "setResultCallback non disponibile: ${e.message}")
        }
        Log.d(TAG, "Load inviato al receiver: $effectiveUrl (mime=$contentType, subs=${subsTrack != null})")
    }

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
            // v10: con la conversione attiva il receiver conta dal proprio avvio:
            // sommando la base si espone alla UI la posizione REALE del contenuto
            // (funziona anche per le sessioni normali, dove la base è 0).
            remotePositionMs = transcodeBaseMs + status.streamPosition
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
     * v10 — SEEK SULLE SESSIONI CAST CODIFICATE: il flusso HLS spedito al
     * Chromecast è "live" e il receiver NON può saltarci dentro (prima di
     * questa fix il pulsante ±N secondi non faceva nulla). Come già fa il
     * DLNA, il seek si fa RIAVVIANDO la conversione con :start-time al punto
     * richiesto e ricaricando il receiver: 2-4 s di buffering e il film
     * riparte da lì. Disponibile solo per i FILE LOCALI: su un live del
     * portale "riavvolgere" non esiste e lo si dice all'utente.
     */
    fun seekTranscodedBy(deltaMs: Long) {
        seekTranscodedTo(remotePositionMs + deltaMs)
    }

    fun seekTranscodedTo(targetMs: Long) {
        if (!isTranscodeCast) {
            seekTo(targetMs)
            return
        }
        if (!CastTranscoder.isActiveSourceLocal()) {
            toastMain("Impossibile saltare su uno stream live")
            return
        }
        val clamped = targetMs.coerceAtLeast(0L)
        scope.launch {
            val url = CastTranscoder.restart(clamped / 1000.0) ?: run {
                toastMain("Salto non riuscito: ${CastTranscoder.lastError ?: "riprova"}")
                return@launch
            }
            transcodeBaseMs = clamped
            remotePositionMs = clamped
            // v11: il reload passa da loadCurrentContent, che ricompone il
            // MediaInfo CON la traccia sottotitoli corrente (se attiva).
            loadCurrentContent(url, currentTitle, currentPosterUrl)
        }
    }

    /**
     * v11 — Attiva i sottotitoli SCARICATI (OpenSubtitles → VTT) sul receiver.
     * Sulla sessione DIRETTA il load viene rifatto con la traccia allegata e
     * attiva, poi si riottiene la posizione (il reload riparte da 0).
     * Sulla sessione TRANSCODIFICATA la conversione riparte dal punto reale e
     * il reload porta traccia + posizione insieme (come il seek v10).
     */
    fun loadWithSubtitleTrack(vttUrl: String, label: String) {
        if (isTranscodeCast) {
            val targetMs = remotePositionMs.coerceAtLeast(0L)
            scope.launch {
                val url = CastTranscoder.restart(targetMs / 1000.0) ?: run {
                    toastMain("Attivazione sottotitoli non riuscita: " +
                        "${CastTranscoder.lastError ?: "riprova"}")
                    return@launch
                }
                transcodeBaseMs = targetMs
                remotePositionMs = targetMs
                currentVttUrl = vttUrl
                currentVttLabel = label
                activeSubsLabel = label
                loadCurrentContent(url, currentTitle, currentPosterUrl, vttUrl, label)
            }
        } else {
            val src = lastSourceUrl ?: run {
                toastMain("Contenuto non più disponibile: riavvia la trasmissione")
                return
            }
            val resumeMs = remotePositionMs
            currentVttUrl = vttUrl
            currentVttLabel = label
            activeSubsLabel = label
            loadCurrentContent(src, currentTitle, currentPosterUrl, vttUrl, label, resumeMs)
        }
    }

    /**
     * v11 — Spegne i sottotitoli sul receiver: basta deselezionare la traccia
     * (nessun reload, il video NON si interrompe).
     */
    fun disableSubtitleTrack() {
        activeSubsLabel = null
        val client = remoteClientOrNull() ?: return
        try {
            // v11.1 fix compilazione: il metodo reale del RemoteMediaClient è
            // setActiveMediaTracks (senza "Ids", verificato sull'AAR 21.3.0).
            client.setActiveMediaTracks(longArrayOf())
            Log.d(TAG, "Tracce sottotitoli deselezionate")
        } catch (e: Exception) {
            Log.w(TAG, "disableSubtitleTrack: ${e.message}")
        }
    }
    
    fun selectAudioTrack(audioOrder: Int) {
        val src = lastSourceUrl ?: return
        val ctx = appContext ?: return
        val targetMs = remotePositionMs.coerceAtLeast(0L)
        scope.launch {
            val mode = CastTranscoder.currentMode() ?: TranscodeMode.TRANSCODE
            val url = CastTranscoder.start(
                context = ctx,
                sourceUrl = src,
                mode = mode,
                startSeconds = targetMs / 1000.0,
                forChromecast = true,
                audioTrackOverride = audioOrder
            )
            if (url != null) {
                isTranscodeCast = true
                transcodeBaseMs = targetMs
                remotePositionMs = targetMs
                loadCurrentContent(url, currentTitle, currentPosterUrl, currentVttUrl, currentVttLabel)
            } else {
                toastMain("Cambio traccia audio non riuscito")
            }
        }
    }

    fun applySubtitleStyle(styleId: String, sizeScale: Float) {
        val client = remoteClientOrNull() ?: return
        try {
            val fgColor = when (styleId) {
                "yellow" -> android.graphics.Color.parseColor("#FFFFEA00")
                "cyan" -> android.graphics.Color.parseColor("#FF00E5FF")
                "green" -> android.graphics.Color.parseColor("#FF00E676")
                else -> android.graphics.Color.WHITE
            }
            val bgColor = if (styleId == "box") {
                android.graphics.Color.parseColor("#CC000000")
            } else {
                android.graphics.Color.TRANSPARENT
            }
            val edgeType = if (styleId == "box") {
                com.google.android.gms.cast.TextTrackStyle.EDGE_TYPE_NONE
            } else {
                com.google.android.gms.cast.TextTrackStyle.EDGE_TYPE_DROP_SHADOW
            }
            val trackStyle = com.google.android.gms.cast.TextTrackStyle().apply {
                foregroundColor = fgColor
                backgroundColor = bgColor
                this.edgeType = edgeType
                edgeColor = android.graphics.Color.BLACK
                fontScale = sizeScale.coerceIn(0.75f, 1.75f)
            }
            client.setTextTrackStyle(trackStyle)
        } catch (e: Exception) {
            Log.w(TAG, "applySubtitleStyle: ${e.message}")
        }
    }
    
    fun endSession() {
        try {
            castContext?.sessionManager?.endCurrentSession(true)
        } catch (e: Exception) {
            Log.w(TAG, "endSession: ${e.message}")
        }
        CastTranscoder.stop()
        isTranscodeCast = false
        transcodeBaseMs = 0L
        resetSubsState()
        lastSourceUrl = null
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
        transcodeBaseMs = 0L
        resetSubsState()
        lastSourceUrl = null
        StreamKeepAlive.release()
    }
}
