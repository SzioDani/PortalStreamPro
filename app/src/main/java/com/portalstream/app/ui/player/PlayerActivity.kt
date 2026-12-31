package com.portalstream.app.ui.player

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.material.ripple.rememberRipple
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.draw.shadow
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.portalstream.app.cast.CastManager
import com.portalstream.app.cast.CastTranscoder
import com.portalstream.app.cast.MediaProbe
import com.portalstream.app.cast.TranscodeMode
import com.portalstream.app.cast.DlnaManager
import com.portalstream.app.cast.LocalStreamServer
import com.portalstream.app.cast.SubtitleExtractor
import com.portalstream.app.network.ExoPlayerManager
import com.portalstream.app.network.StreamNetworkHelper
import com.portalstream.app.network.StreamErrorResult
import com.portalstream.app.network.StreamErrorType
import com.portalstream.app.network.UiAudioTrack
import com.portalstream.app.network.VlcPlayerManager
import com.portalstream.app.streaming.TorrentStreamEngine
import com.portalstream.app.streaming.TorrentStreamState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.videolan.libvlc.util.VLCVideoLayout
import com.portalstream.app.network.StalkerClient

@OptIn(UnstableApi::class)
class PlayerActivity : ComponentActivity() {

    private lateinit var vlcManager: VlcPlayerManager
    private lateinit var exoManager: ExoPlayerManager
    private lateinit var pipManager: PipManager
    private var torrentEngine: TorrentStreamEngine? = null

    private var streamUrl: String = ""
    private var channelName: String = ""
    private var userAgent: String? = null
    private var posterUrl: String? = null   // locandina/logo del contenuto (per il cast e la UI)
    // True quando lo stream è un file locale aperto dal file manager (mkv/avi/mp4...):
    // niente diagnosi HTTP, niente watchdog live, niente User-Agent del portale.
    private val isLocalFile: Boolean
        get() = streamUrl.startsWith("file:") || streamUrl.startsWith("content:") ||
            (streamUrl.startsWith("/") && !TorrentStreamEngine.isTorrentSource(streamUrl))

    private var isInPipMode by mutableStateOf(false)

    private val prefs by lazy {
        getSharedPreferences("player_settings", Context.MODE_PRIVATE)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pipManager = PipManager(this)
        vlcManager = VlcPlayerManager(this)
        exoManager = ExoPlayerManager(this)
        CastManager.initialize(this)
        DlnaManager.initialize(this)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            WindowInsetsControllerCompat(window, window.decorView).let { controller ->
                controller.hide(WindowInsetsCompat.Type.systemBars())
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
                    android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.BLACK

        streamUrl = intent.getStringExtra(EXTRA_STREAM_URL)
            ?: intent.getStringExtra("STREAM_URL")
            ?: intent.dataString
            ?: ""

        val isTorrentInput = TorrentStreamEngine.isTorrentSource(streamUrl)
        val rawExtraName = intent.getStringExtra(EXTRA_CHANNEL_NAME)
            ?: intent.getStringExtra("CHANNEL_NAME")

        channelName = if (isTorrentInput) {
            val magnetDn = TorrentStreamEngine.extractDisplayNameFromMagnet(streamUrl)
            when {
                magnetDn.isNotBlank() -> magnetDn
                !rawExtraName.isNullOrBlank() && !rawExtraName.startsWith("Torrent ") -> rawExtraName
                else -> "Caricamento titolo Torrent..."
            }
        } else if (isLocalFile) {
            // FILE LOCALE (mkv/avi/...): mostra il NOME del file, non l'URI incomprensibile.
            resolveLocalFileName(intent.data) ?: "Video locale"
        } else {
            rawExtraName ?: "Canale Live"
        }

        userAgent = intent.getStringExtra(EXTRA_USER_AGENT)
            ?.takeIf { it.isNotBlank() }
            ?: if (!isTorrentInput && !isLocalFile) {
                "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG250 stbapp ver: 2 rev: 250 Safari/533.3"
            } else {
                null
            }
        posterUrl = intent.getStringExtra(EXTRA_POSTER_URL)?.takeIf { it.isNotBlank() }

        if (streamUrl.isBlank()) {
            Toast.makeText(this, "URL dello stream non valido", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        if (isTorrentInput) {
            torrentEngine = TorrentStreamEngine(applicationContext).also {
                it.startStream(streamUrl)
            }
        }
        setContent {
            MaterialTheme {
                PlayerScreen(
                    initialChannelName = channelName,
                    posterUrl = posterUrl,
                    onExitAndClearCache = { stopStreamAndExit() }
                )
            }
        }
    }
    /**
     * Estrae un nome file leggibile da un URI file:// o content:// (MediaStore / SAF / file manager).
     */
    private fun resolveLocalFileName(uri: Uri?): String? {
        if (uri == null) return null
        return try {
            var name: String? = null
            // Percorso content:// (file manager, MediaStore): interroga il provider
            if (uri.scheme == "content") {
                contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0 && !cursor.isNull(idx)) name = cursor.getString(idx)
                    }
                }
            }
            // Fallback file:// o ultima parte del percorso
            if (name.isNullOrBlank()) {
                name = uri.lastPathSegment?.substringAfterLast('/')
            }
            name?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            Log.w("PlayerDebug", "Nome file locale non estraibile: ${e.message}")
            null
        }
    }

    /**
     * FIX SINGLETASK: PlayerActivity è singleTask: se è già aperta su un canale e apri un
     * video dal file manager, l'intent arriva QUI e non al onCreate. Senza questo override
     * il nuovo video non verrebbe mai riprodotto. Si ricrea l'activity in modo pulito.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val newUrl = intent.getStringExtra(EXTRA_STREAM_URL)
            ?: intent.getStringExtra("STREAM_URL")
            ?: intent.dataString
            ?: return
        if (newUrl == streamUrl) return
        Log.d("PlayerDebug", "🔁 [onNewIntent] Nuovo contenuto richiesto mentre il player era aperto: $newUrl")
        // Ricrea l'activity con il nuovo intent: unica via pulita per resettare TUTTO lo
        // stato Compose (player, watchdog, sottotitoli) senza residui dello stream precedente.
        finish()
        startActivity(
            Intent(this, PlayerActivity::class.java).apply {
                putExtras(intent)
                data = intent.data
            }
        )
    }

    /**
     * Ferma la riproduzione, svuota immediatamente la cache del file Torrent e chiude il player.
     */
    private fun stopStreamAndExit() {
        exoManager.release()
        vlcManager.release()
        torrentEngine?.stopAndClearCache()
        torrentEngine = null
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        torrentEngine?.stopAndClearCache()
        torrentEngine = null
        exoManager.release()
        vlcManager.release()
        CastManager.release()
        DlnaManager.shutdown()
        LocalStreamServer.stop()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        Log.d("PlayerDebug", "Configurazione cambiata: ${newConfig.orientation}")
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val appPrefs = getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        val playerMode = appPrefs.getString("player_mode", "both")

        val currentlyPlaying = (exoManager.exoPlayer?.isPlaying == true) ||
            (vlcManager.mediaPlayer?.isPlaying == true)
        if ((playerMode == "pip" || playerMode == "both") && currentlyPlaying && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            pipManager.enterPipMode()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isInPipMode = isInPictureInPictureMode
        if (!isInPictureInPictureMode && isFinishing) {
            stopStreamAndExit()
        }
    }

    @Composable
    fun PlayerScreen(initialChannelName: String, posterUrl: String?, onExitAndClearCache: () -> Unit) {
        BackHandler {
            onExitAndClearCache()
        }

        val savedAspectRatio = remember { prefs.getString("aspect_ratio", null) }
        val savedScale = remember { prefs.getFloat("scale", 0f) }
        val savedSubLang = remember { prefs.getString("sub_lang", "it") ?: "it" }
        val savedSubScale = remember { prefs.getFloat("sub_scale", 1.0f) }
        val savedSubStyleId = remember { prefs.getString("sub_style", SubtitleStylePreset.WHITE_OUTLINE.id) }

        val isTorrent = remember(streamUrl) { TorrentStreamEngine.isTorrentSource(streamUrl) }
        val torrentState = torrentEngine?.state?.collectAsState()

        var displayTitle by remember { mutableStateOf(initialChannelName) }
        var playbackUrl by remember { mutableStateOf(if (isTorrent) "" else streamUrl) }

        var useExoPlayer by remember { mutableStateOf<Boolean?>(null) }
        var isPlaying by remember { mutableStateOf(false) }
        var isBuffering by remember { mutableStateOf(true) }
        // FIX WATCHDOG: pausa richiesta volontariamente dall'utente. Il watchdog di riaggancio
        // live NON deve riavviare la riproduzione se sei tu ad averla messa in pausa.
        var userPaused by remember { mutableStateOf(false) }
        
        // Sostituito errorMessage con StreamErrorResult strutturato
        var errorResult by remember { mutableStateOf<StreamErrorResult?>(null) }
        
        var showControls by remember { mutableStateOf(true) }
        var showSettingsSheet by remember { mutableStateOf(false) }
        var showCastSheet by remember { mutableStateOf(false) }   // selettore dispositivi Cast
        // v7: consenso attività in background all'avvio della trasmissione
        var pendingAfterConsent by remember { mutableStateOf<(() -> Unit)?>(null) }
        var showBgConsentDialog by remember { mutableStateOf(false) }
        // v7: avviso formato a rischio per Chromecast (possibile solo audio)
        var pendingRiskyCast by remember { mutableStateOf<(() -> Unit)?>(null) }
        var pendingRiskyTranscodeCast by remember { mutableStateOf<(() -> Unit)?>(null) }
        var showRiskyCastDialog by remember { mutableStateOf(false) }
        var isMinimized by remember { mutableStateOf(false) }
        // v6: sessione di trasmissione attiva (Google Cast o DLNA). Letta a ogni
        // recomposition: la UI (controlli, barra, pulsante Cast) diventa "remota".
        val castSessionActive = CastManager.isCasting || DlnaManager.isDlnaCasting
        // Stato "sta suonando" EFFETTIVO: durante il cast è quello del receiver.
        val remotePlayingState = if (castSessionActive) {
            if (DlnaManager.isDlnaCasting) DlnaManager.isRemotePlaying
            else CastManager.isRemotePlaying
        } else false

        var uiAudioTracks by remember { mutableStateOf<List<UiAudioTrack>>(emptyList()) }
        var currentAudioTrackId by remember { mutableIntStateOf(-1) }
        var currentAudioInfo by remember { mutableStateOf("Rilevamento audio...") }

        var openSubtitleItems by remember { mutableStateOf<List<OpenSubtitleItem>>(emptyList()) }
        var selectedOpenSubId by remember { mutableStateOf("") }
        var activeSubtitleCues by remember { mutableStateOf<List<SubtitleCue>>(emptyList()) }
        var currentSubtitleText by remember { mutableStateOf<String?>(null) }
        var isLoadingSubtitles by remember { mutableStateOf(false) }
        var preferredSubLanguage by remember { mutableStateOf(savedSubLang) }
        var subtitleSizeScale by remember { mutableFloatStateOf(savedSubScale) }
        var subtitleStyle by remember { mutableStateOf(SubtitleStylePreset.fromId(savedSubStyleId)) }
        // v9: secondi di salto configurabili (Impostazioni > Salto) e sincronizzazione
        // sottotitoli ±ms (pannello opzioni del player)
        val skipStepMs = remember { (prefs.getInt("skip_seconds", 30) * 1000L).coerceAtLeast(1000L) }
        var subtitleSyncOffsetMs by remember { mutableStateOf(prefs.getInt("subtitle_sync_offset_ms", 0)) }
        // v9: dialog dei sottotitoli da mostrare SULLA TV durante il DLNA
        var showDlnaSubsDialog by remember { mutableStateOf(false) }
        // v11: risultati OpenSubtitles per i sottotitoli SULLA TV (DLNA o
        // Chromecast). L'utente NON vuole le tracce incorporate nel file (la
        // TV le mostra di suo, tipicamente in inglese, senza controllo) ma
        // quelle SCARICATE, come nella riproduzione locale — con scelta della
        // lingua (preferita + inglese) e possibilità di spegnerle.
        var tvSubsItems by remember { mutableStateOf<List<OpenSubtitleItem>>(emptyList()) }
        var tvSubsSearched by remember { mutableStateOf(false) }
        var tvSubsApplying by remember { mutableStateOf(false) }
        // v11: cambia il contenuto → i risultati già cercati non valgono più
        LaunchedEffect(playbackUrl, displayTitle) {
            tvSubsItems = emptyList()
            tvSubsSearched = false
        }
        // v11: apertura del dialog → ricerca su OpenSubtitles se non già fatta
        LaunchedEffect(showDlnaSubsDialog, displayTitle, preferredSubLanguage) {
            if (showDlnaSubsDialog && !tvSubsSearched && displayTitle.isNotBlank()) {
                tvSubsSearched = true
                try {
                    val primary = OpenSubtitlesManager.searchSubtitles(displayTitle, preferredSubLanguage)
                    val secondary = if (!preferredSubLanguage.equals("en", ignoreCase = true)) {
                        OpenSubtitlesManager.searchSubtitles(displayTitle, "en")
                    } else emptyList()
                    tvSubsItems = primary.take(8) + secondary.take(5)
                } catch (_: Exception) {
                    tvSubsItems = emptyList()
                }
            }
        }

        var currentAspectRatio by remember { mutableStateOf(savedAspectRatio) }
        var currentScale by remember { mutableFloatStateOf(savedScale) }

        var vlcVideoLayout by remember { mutableStateOf<VLCVideoLayout?>(null) }
        var exoPlayerView by remember { mutableStateOf<PlayerView?>(null) }

        val configuration = LocalConfiguration.current
        val coroutineScope = rememberCoroutineScope()

        // Auto-riprovi della diagnosi errori (VLC+Stalker): se il portale consegna il link ma
        // lo stream non parte comunque, si riprova max 2 volte con token nuovo, poi errore onesto.
        // (Dichiarato QUI perché la funzione locale resolveStreamError, più sotto, lo usa.)
        var autoErrorRetries by remember { mutableStateOf(0) }

        // ============================================================
        // DIAGNOSI ERRORI IN TEMPO REALE (456 geoblocco, 458/459 limite
        // connessioni, 424 sessione/VPN, 401/403 credenziali, 5xx server).
        // Fonte di verità UNICA: StreamNetworkHelper.diagnoseHttpCode.
        //
        // PERCORSO EXOPLAYER: usa il codice HTTP REALE ricevuto dal player.
        // Prima il codice veniva buttato via e l'app rifaceva la richiesta:
        // con i play_token monouso dei portali Stalker la seconda richiesta
        // arrivava con token consumato -> 401/403 fuorviante ("verifica
        // MAC") invece del vero errore (es. 456 geoblocco).
        //
        // PERCORSO VLC (portali MAC): LibVLC non espone il codice HTTP.
        // Allora NON si rifà la richiesta sul token consumato (mentirebbe
        // con un 401): si chiede al portale un link NUOVO con token vergine
        // (StalkerClient.requestFreshStreamUrlForDiagnosis). Così il portale
        // dice la sua verità in tempo reale: 456/424/458/459/401/403.
        // Se invece il portale consegna il link, lo stream riparte DA SOLO
        // con il token nuovo (max 2 volte, poi errore onesto).
        // ============================================================
        suspend fun resolveStreamError(
            url: String, ua: String?, httpCode: Int?, errorDesc: String?
        ): StreamErrorResult? {
            // 0) FILE LOCALE: nessuna diagnostica HTTP ha senso (il file è sul dispositivo).
            //    Se non si apre è un problema di decodifica/permessi, non di geolocalizzazione.
            if (url.startsWith("file:") || url.startsWith("content:") || url.startsWith("/")) {
                return StreamErrorResult(
                    "Impossibile riprodurre il file locale: formato non supportato o permessi insufficienti" +
                        (errorDesc?.let { " ($it)" } ?: ""),
                    StreamErrorType.DECODE_ERROR
                )
            }
            // 1) ExoPlayer con codice HTTP reale: diagnosi immediata veritiera, ZERO richieste extra.
            if (httpCode != null) return StreamNetworkHelper.diagnoseHttpCode(httpCode, errorDesc)
            // 2) Errore di parsing/decodifica ExoPlayer: i dati ERANO arrivati, quindi lo stream
            //    era raggiungibile → è un problema di formato, NON di geolocalizzazione/credenziali.
            if (errorDesc != null && (
                    errorDesc.startsWith("ERROR_CODE_PARSING") ||
                    errorDesc.startsWith("ERROR_CODE_DECODING") ||
                    errorDesc.contains("DECODER")
                )) {
                return StreamErrorResult(
                    "Impossibile decodificare il flusso (formato non supportato). Dettaglio: $errorDesc",
                    StreamErrorType.DECODE_ERROR
                )
            }
            // 3) Errore I/O ExoPlayer (timeout/DNS/connessione): il server NON ha mai risposto.
            if (errorDesc != null && errorDesc.startsWith("ERROR_CODE_IO")) {
                return StreamErrorResult(
                    "Connessione allo stream non riuscita (rete lenta, server offline o VPN instabile).",
                    StreamErrorType.NETWORK_FAILURE
                )
            }
            // 4) VLC su stream MAC/Stalker (nessun codice disponibile): diagnosi VERITIERA con
            //    token fresco. Il portale risponde con la verità o consegna il link per ripartire.
            if (url.contains("play_token=") || url.contains("live.php")) {
                val (diagError, freshUrl) = StalkerClient.requestFreshStreamUrlForDiagnosis(url)
                if (diagError != null) return diagError   // 456/424/458/459/401/403 in tempo reale
                if (freshUrl != url) {
                    if (autoErrorRetries < 2) {
                        autoErrorRetries++
                        Log.w("PlayerDebug", "🔄 [Auto-Riprovo] Il portale è OK: riapro lo stream con token nuovo ($autoErrorRetries/2)")
                        isBuffering = true
                        playbackUrl = freshUrl   // cambia lo stato -> il player si ricrea con il link vergine
                        return null              // nessuna error card: riproduzione in corso
                    }
                    return StreamErrorResult(
                        "Il portale risponde correttamente, ma lo stream non si apre nemmeno con un token nuovo: " +
                            "il canale è probabilmente offline o in guasto sul server.",
                        StreamErrorType.SERVER_ERROR
                    )
                }
            }
            // 5) Fallback generico (VLC su URL non-Stalker, es. m3u8/Xtream): unica richiesta diagnostica.
            val probed = StreamNetworkHelper.checkHttpError(url, ua)
            // Probe 401/403 su URL con play_token: il token era già stato consumato dal player,
            // NON è colpa del MAC. Messaggio onesto per non mandarti a caccia di credenziali giuste.
            if ((probed.type == StreamErrorType.UNAUTHORIZED) && url.contains("play_token=")) {
                return StreamErrorResult(
                    "Token di riproduzione scaduto o già usato (HTTP ${probed.httpCode}). " +
                        "Premi Riprova per generarne uno nuovo.",
                    StreamErrorType.UNAUTHORIZED, probed.httpCode
                )
            }
            return probed
        }

        // ============================================================
        // FIX STALLO LIVE (stile TiviMate): watchdog che monitora la
        // riproduzione e riaggancia automaticamente lo stream se il
        // server smette di mandare dati senza chiudere la connessione.
        // I player restano in BUFFERING/indefinitamente "playing" ma
        // congelati: qui rileviamo lo stallo e riapriamo lo stream.
        // ============================================================
        var lastProgressMs by remember { mutableStateOf<Long>(-1L) }        // ultimo valore di avanzamento visto (live: tempo di riproduzione)
        var lastProgressChangeAt by remember { mutableStateOf<Long>(0L) }   // timestamp dell'ultimo cambiamento
        val manualRetryCounter = remember { mutableIntStateOf(0) }          // incrementato dal pulsante Riprova per forzare il riaggancio
        // Riagganci automatici CONSECUTIVI senza che lo stream riparta: oltre 3 il canale è
        // considerato morto e si mostra l'errore (il Riprova manuale resta sempre disponibile).
        var autoReattachCount by remember { mutableStateOf(0) }

        // ============================================================
        // FIX MINI PLAYER "RIPARTE DA CAPO" (v6→v7): posizione corrente del
        // video tenuta SEMPRE aggiornata (anche a controlli nascosti / mini
        // player). Se il player dovesse venire ricreato (ritorno a schermo
        // intero dal mini, cambio motore VLC↔EXO), la riproduzione RIPRENDE
        // da qui invece di ripartire dall'inizio. Azzerata quando cambia il
        // contenuto (playbackUrl); i live non vengono riposizionati.
        // ============================================================
        var lastKnownPositionMs by remember { mutableStateOf(0L) }
        LaunchedEffect(playbackUrl) { lastKnownPositionMs = 0L }

        fun currentPlaybackPositionMs(): Long = if (useExoPlayer == true) {
            exoManager.exoPlayer?.currentPosition ?: -1L
        } else {
            vlcManager.mediaPlayer?.time ?: -1L
        }

        // Poller leggero della posizione (sempre attivo, anche a controlli
        // nascosti e in mini player): alimenta lastKnownPositionMs per il
        // ripristino della posizione quando si torna a schermo intero.
        LaunchedEffect(playbackUrl, castSessionActive) {
            while (true) {
                kotlinx.coroutines.delay(500)
                if (!castSessionActive) {
                    val pos = currentPlaybackPositionMs()
                    if (pos > 0) lastKnownPositionMs = pos
                }
            }
        }

        // Solo analisi dell'URL: usata sia dal watchdog sia dal EndReached di VLC, dove un
        // VOD (film) che finisce naturalmente NON va riagganciato, solo i live sì.
        fun isLiveUrl(): Boolean =
            playbackUrl.contains("extension=ts", ignoreCase = true) ||
                playbackUrl.contains("live.php", ignoreCase = true) ||
                playbackUrl.contains("/live/", ignoreCase = true) ||
                playbackUrl.substringBefore("?").contains(Regex("\\.(ts|m3u8)", RegexOption.IGNORE_CASE))

        /**
         * URL effettivo da trasmettere al receiver (DLNA o Cast): per i FILE
         * LOCALI il telefono serve il file via LocalStreamServer (il renderer
         * non può aprire content://); per gli stream del portale l'URL originale.
         * Chiamata in un coroutineScope.launch (può fare I/O).
         */
        suspend fun resolveCastableUrl(url: String, mimeOverride: String? = null): String {
            val isLocal = url.startsWith("file:") || url.startsWith("content:") ||
                (url.startsWith("/") && !TorrentStreamEngine.isTorrentSource(url))
            if (!isLocal) return url
            return try {
                LocalStreamServer.startFor(
                    this@PlayerActivity,
                    android.net.Uri.parse(url),
                    mimeOverride ?: LocalStreamServer.guessMimeFor(url)
                )
            } catch (e: Exception) {
                Log.w("PlayerDebug", "LocalStreamServer non avviabile: ${e.message}")
                url // fallback improbabile: prova l'URL originale
            }
        }

        /**
         * v10 — AVVIO DLNA "SMART" (decisione basata sulla sonda REALE del file
         * E sulla verità dichiarata dalla TV, come fanno BubbleUPnP/yaacc prima
         * di scegliere come servire il contenuto):
         *  1) codec video che la TV NON dichiara di decodificare (GetProtocolInfo
         *     → SinkProtocolInfo: HEVC assente su NetCast/TV pre-2016, VP9, AV1)
         *     → TRANSCODE H.264+AAC in tempo reale. Su una TV 2016+ che dichiara
         *     HEVC il file va invece DIRETTO a piena qualità;
         *  2) file con sottotitoli muxati (codec OK) → REMUX in MPEG-TS SENZA
         *     sottotitoli: partono SPENTI (come richiesto) e si attivano col
         *     pulsante [CC] tramite DIDL (res text/srt + sec:CaptionInfoEx);
         *  3) tutto il resto → file DIRETTO dal LocalStreamServer (seek REL_TIME
         *     e durata dichiarata nel DIDL).
         * Il fallback automatico di DlnaManager resta come rete di sicurezza
         * (stream del portale: sonda impossibile, la TV può comunque rifiutare).
         */
        suspend fun startDlnaSmart(
            routeId: String,
            sourceUrl: String,
            title: String,
            deviceName: String
        ) {
            val isLocalFile = sourceUrl.startsWith("file:") || sourceUrl.startsWith("content:") ||
                (sourceUrl.startsWith("/") && !TorrentStreamEngine.isTorrentSource(sourceUrl))
            val probe = if (isLocalFile) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    MediaProbe.probe(this@PlayerActivity, sourceUrl)
                }
            } else null
            CastManager.prepareDirectCast()
            val videoMime = probe?.videoMime
            // v10 FIX HEVC: decisione basata sul codec REALE (sonda) e sulla
            // dichiarazione della TV (SinkProtocolInfo). La v9.1 di Gemini
            // mandava sempre il file DIRETTO (hasSubs/unsafeVideo cablati a
            // false) contando sul fallback: ma per un HEVC 8-bit rifiutato il
            // primo fallback era il REMUX, che copia l'HEVC tale e quale → la
            // TV lo rifiutava di nuovo → doppia catena lenta, spesso senza esito.
            val codecUnsupportedByTv = when (videoMime) {
                "video/hevc" ->
                    // è la TV a dire se lo regge: HEVC nel sink → diretto a
                    // piena qualità; assente (NetCast/TV pre-2016) → conversione
                    !DlnaManager.rendererSupportsVideoMime(routeId, "hevc")
                "video/x-vnd.on2.vp9", "video/av01", "video/dolby-vision" -> true
                else -> false // H.264, MPEG-2, MPEG-4 parte 2, VP8: le Smart TV li digeriscono
            }
            val hasSubs = !probe?.subtitleTracks.isNullOrEmpty()
            // v11 (richiesta dell'utente): i sottotitoli del file NON devono
            // MAI arrivare alla TV. Oltre ai file con tracce rilevate dalla
            // sonda, si rimuxa SEMPRE il contenitore MKV: su alcuni telefoni
            // la sonda non vede le tracce SSA/ASS, e il file diretto sulla
            // Tizen partiva coi sottotitoli IN INGLESE attivati dalla TV —
            // senza alcun modo di gestirli. Il remux copia video/audio tale
            // e quale (nessuna perdita di qualità) dentro un MPEG-TS pulito e
            // senza tracce testo; il seek resta garantito dal TimeSeekRange
            // v11 del proxy (le LG cercano a tempo, le Samsung a byte: entrambe
            // ora servite).
            val isMatroska = DlnaManager.dlnaMimeFor(sourceUrl) == "video/x-matroska"

            fun toastOk(note: String) {
                val extra = if (note.isNotBlank()) " ($note)" else ""
                Toast.makeText(
                    this@PlayerActivity,
                    "Trasmissione DLNA avviata su $deviceName$extra",
                    Toast.LENGTH_SHORT
                ).show()
            }

            fun toastRejected() {
                val diag = DlnaManager.lastDlnaError
                Toast.makeText(
                    this@PlayerActivity,
                    if (diag != null) "Il renderer DLNA ha rifiutato il contenuto ($diag)"
                    else "Il renderer DLNA ha rifiutato il contenuto",
                    Toast.LENGTH_LONG
                ).show()
            }
            // 1) codec non digeribile dalla TV → conversione in tempo reale
            if (codecUnsupportedByTv) {
                // v11: le attese di verifica della pipeline (fino a ~9 s nel caso
                // peggiore) non possono girare sul thread UI → thread IO.
                val streamUrl = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    CastTranscoder.start(
                        this@PlayerActivity, sourceUrl, TranscodeMode.TRANSCODE
                    )
                }
                if (streamUrl != null) {
                    val ok = DlnaManager.connectAndPlay(
                        routeId, streamUrl, title,
                        sourceUrl = sourceUrl,
                        kind = DlnaManager.StreamKind.TRANSCODE,
                        probeInfo = probe
                    )
                    if (ok) {
                        toastOk("convertito in H.264")
                        return
                    }
                    toastRejected()
                    return
                }
                Toast.makeText(
                    this@PlayerActivity,
                    "Conversione non disponibile (${CastTranscoder.lastError}): trasmetto il file diretto",
                    Toast.LENGTH_LONG
                ).show()
            }
            // 2) sottotitoli muxati o contenitore MKV → remux in MPEG-TS SENZA
            //    sottotitoli (partono SPENTI: si scelgono quelli scaricati, [CC])
            if (hasSubs || isMatroska) {
                // v11: anche il remux verifica la pipeline → thread IO (come sopra).
                val streamUrl = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    CastTranscoder.start(
                        this@PlayerActivity, sourceUrl, TranscodeMode.REMUX
                    )
                }
                if (streamUrl != null) {
                    val ok = DlnaManager.connectAndPlay(
                        routeId, streamUrl, title,
                        sourceUrl = sourceUrl,
                        kind = DlnaManager.StreamKind.REMUX,
                        probeInfo = probe
                    )
                    if (ok) {
                        toastOk("senza sottotitoli incorporati: sceglili col tasto CC")
                        return
                    }
                    toastRejected()
                    return
                }
                Toast.makeText(
                    this@PlayerActivity,
                    "Remux non disponibile (${CastTranscoder.lastError}): trasmetto il file diretto",
                    Toast.LENGTH_LONG
                ).show()
            }
            // 3) file diretto (comportamento v8: il LocalStreamServer lo serve intero)
            val castUrl = resolveCastableUrl(sourceUrl, DlnaManager.dlnaMimeFor(sourceUrl))
            val ok = DlnaManager.connectAndPlay(
                routeId, castUrl, title,
                sourceUrl = sourceUrl,
                kind = DlnaManager.StreamKind.DIRECT,
                probeInfo = probe
            )
            if (ok) toastOk("") else toastRejected()
        }

        // ============================================================
        // v7 — CONSENSO ATTIVITÀ IN BACKGROUND (come richiesto): al primo
        // avvio di una trasmissione l'app chiede "Consenti attività in
        // background" Sì/No, con lo stile dell'app. Sì => apre la richiesta
        // DI SISTEMA di esenzione dalle ottimizzazioni batteria, poi la
        // trasmissione parte. No => la trasmissione parte UGUALMENTE (sarà
        // Android a decidere se interromperla). Non si chiede più se il
        // consenso è già stato dato E l'esenzione è attiva.
        // ============================================================
        fun maybeAskBackgroundConsentThen(action: () -> Unit) {
            val appPrefs = getSharedPreferences("app_settings", Context.MODE_PRIVATE)
            val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            val consentGiven = appPrefs.getBoolean("bg_activity_consent", false)
            val exempted = try {
                pm?.isIgnoringBatteryOptimizations(packageName) == true
            } catch (_: Exception) {
                false
            }
            if (consentGiven && exempted) {
                action()
            } else {
                pendingAfterConsent = action
                showBgConsentDialog = true
            }
        }

        fun isLiveLikeContent(): Boolean = isTorrent ||
            (useExoPlayer == true && exoManager.exoPlayer?.isCurrentMediaItemDynamic == true) ||
            (useExoPlayer == false && isLiveUrl())

        fun forceReattach() {
            if (isTorrent) return
            // Azzera il timer di stallo SUBITO: senza questo, il prossimo giro del watchdog
            // (2s dopo) rivedrebbe la condizione di stallo ancora vera e rispingerebbe un
            // altro riaggancio → loop di richieste al server ogni 2 secondi.
            lastProgressChangeAt = System.currentTimeMillis()
            // Limite anti-loop: dopo 3 riagganci consecutivi falliti il canale è morto,
            // fermati e mostra l'errore invece di bruciare play_token all'infinito.
            if (autoReattachCount >= 3) {
                errorResult = StreamErrorResult(
                    message = "Stream irraggiungibile dopo 3 tentativi automatici. " +
                        "Il canale potrebbe essere offline, geo-bloccato o il server è saturo. " +
                        "Premi Riprova per un nuovo tentativo.",
                    type = StreamErrorType.NETWORK_FAILURE
                )
                return
            }
            autoReattachCount++
            coroutineScope.launch {
                isBuffering = true
                // Richiede a StalkerClient un play_token vergine (nuova sessione se serve)
                val freshUrl = StalkerClient.refreshStreamForRetry(playbackUrl)
                if (freshUrl != playbackUrl) {
                    playbackUrl = freshUrl   // cambia lo stato -> il DisposableEffect ricrea il player
                } else if (useExoPlayer == true) {
                    exoManager.retry(freshUrl)
                } else {
                    vlcManager.retry(freshUrl, userAgent)
                }
            }
        }

        LaunchedEffect(useExoPlayer, playbackUrl) {
            if (isTorrent || playbackUrl.isBlank() || isLocalFile) return@LaunchedEffect
            lastProgressMs = -1L
            lastProgressChangeAt = System.currentTimeMillis()
            while (true) {
                delay(2000)
                val pos = currentPlaybackPositionMs()

                // CASO 1 — Buffering INFINITO: il player non riceve più dati e non è mai partito.
                // Prima la guardia isBuffering saltava il controllo per sempre: buffering eterno =
                // freeze senza riaggancio. Ora il buffering prolungato su contenuto live SCATENA il riaggancio.
                if (isBuffering && !userPaused) {
                    if (isLiveLikeContent() &&
                        System.currentTimeMillis() - lastProgressChangeAt > 25_000L
                    ) {
                        Log.w("PlayerDebug", "⏳ [Watchdog] Buffering live da >25s senza dati: riaggancio automatico...")
                        forceReattach()
                    }
                    continue
                }

                // Niente watchdog se l'utente ha messo in pausa o il player è fermo/in errore
                if (userPaused || !isPlaying) {
                    lastProgressChangeAt = System.currentTimeMillis()
                    // CASO 2 — live terminato in ENDED senza errore (server chiuso lo stream):
                    // l'utente vede il player "in pausa" senza spiegazione. Riaggancia il live.
                    if (isLiveLikeContent() && !userPaused && !isBuffering &&
                        (useExoPlayer == true && exoManager.exoPlayer?.playbackState == Player.STATE_ENDED)
                    ) {
                        Log.w("PlayerDebug", "🔁 [Watchdog] Live finito in ENDED (server ha chiuso): riaggancio automatico...")
                        forceReattach()
                    }
                    continue
                }

                // CASO 3 — Congelamento durante la riproduzione: posizione ferma da >12s.
                if (pos < 0 || pos != lastProgressMs) {
                    lastProgressMs = pos
                    lastProgressChangeAt = System.currentTimeMillis()
                } else if (isLiveLikeContent() &&
                    System.currentTimeMillis() - lastProgressChangeAt > 12_000L
                ) {
                    Log.w("PlayerDebug", "⏱️ [Watchdog] Stream live congelato da >12s: riaggancio automatico...")
                    forceReattach()
                }
            }
        }
        // Riaggancio manuale dal pulsante Riprova: azzera lo stato di stallo
        LaunchedEffect(manualRetryCounter.intValue) {
            if (manualRetryCounter.intValue > 0) {
                lastProgressChangeAt = System.currentTimeMillis()
            }
        }

        fun triggerOpenSubtitlesSearch(titleToSearch: String, langCode: String) {
            if (titleToSearch.isBlank() || titleToSearch.startsWith("Caricamento")) return
            coroutineScope.launch {
                isLoadingSubtitles = true
                val found = OpenSubtitlesManager.searchSubtitles(
                    rawTorrentTitle = titleToSearch,
                    languageCode2 = langCode
                )
                openSubtitleItems = found
                isLoadingSubtitles = false
            }
        }
        // Osserva lo stato del motore Torrent
        LaunchedEffect(torrentState?.value) {
            when (val st = torrentState?.value) {
                is TorrentStreamState.Buffering -> {
                    isBuffering = true
                    if (st.torrentTitle.isNotBlank() && st.torrentTitle != displayTitle) {
                        displayTitle = st.torrentTitle
                    }
                }
                is TorrentStreamState.Ready -> {
                    errorResult = null
                    if (st.torrentTitle.isNotBlank()) {
                        displayTitle = st.torrentTitle
                    }
                    playbackUrl = Uri.fromFile(st.videoFile).toString()
                }
                is TorrentStreamState.Error -> {
                    isBuffering = false
                    errorResult = StreamErrorResult(
                        message = st.message,
                        type = StreamErrorType.UNKNOWN
                    )
                }
                else -> {}
            }
        }

        LaunchedEffect(displayTitle, preferredSubLanguage) {
            if (isTorrent && displayTitle.isNotBlank() && !displayTitle.startsWith("Caricamento")) {
                triggerOpenSubtitlesSearch(displayTitle, preferredSubLanguage)
            }
        }

        LaunchedEffect(activeSubtitleCues, isPlaying, useExoPlayer) {
            if (activeSubtitleCues.isEmpty()) {
                currentSubtitleText = null
                return@LaunchedEffect
            }
            while (true) {
                val posMs = if (useExoPlayer == true) {
                    exoManager.exoPlayer?.currentPosition ?: 0L
                } else {
                    vlcManager.mediaPlayer?.time ?: 0L
                }
                currentSubtitleText = OpenSubtitlesManager.findActiveText(
                    activeSubtitleCues, posMs + subtitleSyncOffsetMs
                )
                delay(180)
            }
        }

        // v9: toast una tantum quando scatta il fallback automatico DLNA
        // (la TV ha accettato il comando ma non riproduce → flusso convertito)
        LaunchedEffect(DlnaManager.fallbackNotice) {
            DlnaManager.fallbackNotice?.let {
                Toast.makeText(this@PlayerActivity, it, Toast.LENGTH_LONG).show()
                DlnaManager.clearFallbackNotice()
            }
        }

        LaunchedEffect(playbackUrl) {
            if (playbackUrl.isNotBlank()) {
                isBuffering = true
                useExoPlayer = if (isTorrent) {
                    false
                } else {
                    StreamNetworkHelper.shouldUseExoPlayer(playbackUrl, userAgent)
                }
            }
        }

        LaunchedEffect(isInPipMode) {
            if (isInPipMode) {
                showControls = false
                showSettingsSheet = false
            }
        }

        LaunchedEffect(showControls, isPlaying, showSettingsSheet, castSessionActive, remotePlayingState) {
            // v6: durante la trasmissione il player locale è in PAUSA, quindi qui si
            // guarda lo stato REMOTO: i controlli si nascondono quando il receiver
            // sta riproducendo (come in locale), restano visibili se è in pausa.
            val effectivelyPlaying = if (castSessionActive) remotePlayingState else isPlaying
            if (showControls && effectivelyPlaying && !isInPipMode && !isMinimized && !showSettingsSheet) {
                delay(4000)
                showControls = false
            }
        }

        LaunchedEffect(currentAspectRatio, currentScale, vlcVideoLayout, useExoPlayer, configuration.orientation) {
            val layout = vlcVideoLayout
            if (layout != null && useExoPlayer == false) {
                vlcManager.applyAspectRatioAndScale(layout, currentAspectRatio, currentScale)
                delay(150)
                vlcManager.applyAspectRatioAndScale(layout, currentAspectRatio, currentScale)
                delay(250)
                vlcManager.applyAspectRatioAndScale(layout, currentAspectRatio, currentScale)
            }
        }

        LaunchedEffect(currentAspectRatio, currentScale, exoPlayerView, useExoPlayer, configuration.orientation) {
            val pv = exoPlayerView
            if (pv != null && useExoPlayer == true) {
                exoManager.applyAspectRatioAndScale(pv, currentAspectRatio, currentScale)
                delay(150)
                exoManager.applyAspectRatioAndScale(pv, currentAspectRatio, currentScale)
            }
        }

        // Collegamento Motore ExoPlayer
        DisposableEffect(useExoPlayer, exoPlayerView, playbackUrl) {
            if (useExoPlayer != true || playbackUrl.isBlank()) return@DisposableEffect onDispose {}
            val pv = exoPlayerView ?: return@DisposableEffect onDispose {}

            try {
                exoManager.attachAndStart(
                    playerView = pv,
                    streamUrl = playbackUrl,
                    userAgent = userAgent,
                    aspectRatio = currentAspectRatio,
                    scale = currentScale,
                    onBuffering = { isBuffering = it },
                    onPlayingState = { playing ->
                        isPlaying = playing
                        if (playing) {
                            errorResult = null
                            // FIX WATCHDOG: quando lo stream riparte, l'utente NON aveva messo pausa
                            userPaused = false
                            // Lo stream FUNZIONA: resetta il contatore dei riagganci automatici falliti
                            autoReattachCount = 0
                            autoErrorRetries = 0
                        }
                        pipManager.updatePipParams(playing)
                    },
                    onAudioTracksUpdated = { tracks, selectedId, info ->
                        uiAudioTracks = tracks
                        currentAudioTrackId = selectedId
                        currentAudioInfo = info
                    },
                    onFormatRefreshNeeded = {
                        exoManager.applyAspectRatioAndScale(pv, currentAspectRatio, currentScale)
                    },
                    onError = { httpCode, errorDesc ->
                        if (isTorrent) {
                            useExoPlayer = false
                        } else {
                            // DIAGNOSI IN TEMPO REALE: usa il codice HTTP REALE ricevuto da
                            // ExoPlayer (niente seconda richiesta che brucerebbe il play_token).
                            // Se la diagnosi restituisce null, l'auto-riprova è già partita.
                            lifecycleScope.launch {
                                val diag = resolveStreamError(playbackUrl, userAgent, httpCode, errorDesc)
                                if (diag != null) errorResult = diag
                            }
                        }
                    }
                )

                // FIX MINI PLAYER (v7): se il player è stato ricreato (mini↔pieno o
                // cambio motore VLC↔EXO) riprendi dall'ULTIMA POSIZIONE NOTA invece
                // di ripartire da capo. Solo per VOD: i live non si riposizionano.
                val resumeAtMs = lastKnownPositionMs
                if (resumeAtMs > 2000 && !isLiveLikeContent() && !isTorrent) {
                    exoManager.exoPlayer?.seekTo(resumeAtMs)
                    Log.d("PlayerDebug", "↩️ [Resume] Player ricreato: riprendo da ${resumeAtMs}ms")
                }

                onDispose {
                    exoManager.stopAndDetach(pv)
                }
            } catch (e: Exception) {
                Log.e("PlayerDebug", "Errore setup ExoPlayer", e)
                errorResult = StreamErrorResult(
                    message = "Errore ExoPlayer: ${e.message}",
                    type = StreamErrorType.UNKNOWN
                )
                onDispose {}
            }
        }

        // Collegamento Motore LibVLC
        DisposableEffect(useExoPlayer, vlcVideoLayout, playbackUrl) {
            if (useExoPlayer != false || playbackUrl.isBlank()) return@DisposableEffect onDispose {}
            val layout = vlcVideoLayout ?: return@DisposableEffect onDispose {}

            try {
                val mp = vlcManager.attachAndPrepare(
                    layout = layout,
                    streamUrl = playbackUrl,
                    userAgent = userAgent,
                    onBuffering = { isBuffering = it },
                    onPlayingState = { playing ->
                        isPlaying = playing
                        if (playing) {
                            errorResult = null
                            // FIX WATCHDOG: quando lo stream riparte, l'utente NON aveva messo pausa
                            userPaused = false
                            // Lo stream FUNZIONA: resetta il contatore dei riagganci automatici falliti
                            autoReattachCount = 0
                            autoErrorRetries = 0
                        }
                        pipManager.updatePipParams(playing)
                    },
                    onAudioTracksUpdated = { tracks, selectedId, info ->
                        uiAudioTracks = tracks
                        currentAudioTrackId = selectedId
                        currentAudioInfo = info
                    },
                    onFormatRefreshNeeded = {
                        vlcManager.applyAspectRatioAndScale(layout, currentAspectRatio, currentScale)
                    },
                    onError = { httpCode, errorDesc ->
                        lifecycleScope.launch {
                            if (isTorrent) {
                                errorResult = StreamErrorResult(
                                    message = "Errore riproduzione file Torrent",
                                    type = StreamErrorType.UNKNOWN
                                )
                            } else {
                                // DIAGNOSI IN TEMPO REALE (VLC): LibVLC non espone il codice HTTP,
                                // quindi per gli stream MAC/Stalker si chiede al portale un link
                                // NUOVO con token vergine: la sua risposta è la verità (456/424/
                                // 458/459/401/403). Se consegna il link, l'app riparte da sola.
                                // Se la diagnosi restituisce null, l'auto-riprova è già partita.
                                val diag = resolveStreamError(playbackUrl, userAgent, httpCode, errorDesc)
                                if (diag != null) errorResult = diag
                            }
                        }
                    },
                    onEnded = {
                        // FIX LIVE TERMINATO (VLC): un live NON finisce mai naturalmente;
                        // EndReached = server ha chiuso lo stream -> riaggancio immediato.
                        // (Per un VOD/torrent/file locale che finisce davvero, niente riaggancio.)
                        if (isLiveUrl() && !isLocalFile) {
                            Log.w("PlayerDebug", "🔁 [VLC EndReached] Live terminato lato server: riaggancio automatico...")
                            forceReattach()
                        }
                    }
                )

                lifecycleScope.launch {
                    delay(400)
                    mp.play()
                    // FIX MINI PLAYER (v7): riprendi dall'ULTIMA POSIZIONE NOTA se il
                    // player è stato ricreato (ritorno dal mini player, cambio motore):
                    // il video CONTINUA invece di ripartire dall'inizio. Solo VOD.
                    val resumeAtMs = lastKnownPositionMs
                    if (resumeAtMs > 2000 && !isLiveLikeContent() && !isTorrent) {
                        delay(800)
                        try {
                            vlcManager.mediaPlayer?.let { it.time = resumeAtMs }
                            Log.d("PlayerDebug", "↩️ [Resume] Player VLC ricreato: riprendo da ${resumeAtMs}ms")
                        } catch (_: Exception) {
                        }
                    }
                }

                onDispose {
                    vlcManager.stopAndDetach()
                }
            } catch (e: Exception) {
                Log.e("PlayerDebug", "Errore nel setup di LibVLC", e)
                errorResult = StreamErrorResult(
                    message = "Errore LibVLC: ${e.message}",
                    type = StreamErrorType.UNKNOWN
                )
                onDispose {}
            }
        }

        DraggableMiniPlayerContainer(
            isMinimized = isMinimized,
            onExpand = { isMinimized = false },
            onClose = onExitAndClearCache,
            isPlaying = isPlaying,
            onTogglePlayPause = {
                // FIX WATCHDOG: registra la pausa/ripresa volontaria dell'utente
                val wasPlaying = if (useExoPlayer == true) exoManager.exoPlayer?.isPlaying == true
                    else vlcManager.mediaPlayer?.isPlaying == true
                userPaused = wasPlaying   // se stava suonando, l'utente l'ha appena messa in pausa
                if (useExoPlayer == true) exoManager.togglePlayPause() else vlcManager.togglePlayPause()
            }
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
            ) {
                when (useExoPlayer) {
                    true -> {
                        AndroidView(
                            factory = { ctx ->
                                PlayerView(ctx).apply {
                                    useController = false
                                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                                    fitsSystemWindows = false
                                    clipChildren = false
                                    clipToPadding = false
                                    exoPlayerView = this
                                }
                            },
                            update = { pv ->
                                exoManager.applyAspectRatioAndScale(pv, currentAspectRatio, currentScale)
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                    false -> {
                        AndroidView(
                            factory = { ctx ->
                                VLCVideoLayout(ctx).also { layout ->
                                    vlcVideoLayout = layout
                                    layout.fitsSystemWindows = false
                                    layout.clipChildren = false
                                    layout.clipToPadding = false
                                }
                            },
                            update = { layout ->
                                vlcManager.applyAspectRatioAndScale(layout, currentAspectRatio, currentScale)
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                    null -> {}
                }

                SubtitleOverlay(
                    text = currentSubtitleText,
                    sizeScale = subtitleSizeScale,
                    stylePreset = subtitleStyle,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                )

                PlayerGestureOverlay(
                    activity = this@PlayerActivity,
                    enabled = !isInPipMode && !isMinimized && !showSettingsSheet,
                    onSingleTap = {
                        if (!isInPipMode && !isMinimized) {
                            showControls = !showControls
                        }
                    }
                )

                AnimatedVisibility(
                    visible = showControls && !isInPipMode && !isMinimized,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier.fillMaxSize()
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.45f))
                    ) {
                        // ============================================================
                        // BARRA SUPERIORE PROFESSIONALE (layout v7):
                        //   [← indietro] [Titolo + formato audio] [chip VLC/EXO] [📡 Cast]
                        // v7: chip VLC/EXO rimpicciolita (30dp) e chip+Cast ancora
                        // più a destra e RAVVICINATI (2dp): più spazio per il titolo.
                        // Il mini player resta in basso a sinistra e il pulsante
                        // opzioni in basso a destra.
                        // ============================================================
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .align(Alignment.TopCenter)
                                .statusBarsPadding()
                                // v7: bordo destro ridotto (16→8dp): chip e Cast
                                // scorrono verso l'estrema destra, il titolo guadagna spazio.
                                .padding(start = 16.dp, top = 16.dp, end = 8.dp, bottom = 16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(onClick = onExitAndClearCache) {
                                Icon(Icons.Default.ArrowBack, contentDescription = "Indietro", tint = Color.White)
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            // v7: il titolo conserva weight(1f) = occupa TUTTO lo spazio
                            // residuo (i pulsanti restano sempre flush a destra) e si
                            // tronca da solo con ellipsis quando è troppo lungo. La chip
                            // VLC/EXO è più COMPATTA (30dp) e con Cast è RAVVICINATA (2dp)
                            // sull'estrema destra: ancora più spazio per il titolo.
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = displayTitle,
                                    color = Color.White,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "Audio: $currentAudioInfo",
                                    color = Color.LightGray,
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            // [STATO PRESSIONE] Rileva quando il dito preme sulla chip
                                                        val chipInteractionSource = remember { MutableInteractionSource() }
                                                        val isChipPressed by chipInteractionSource.collectIsPressedAsState()
                                                        
                                                        // [COLORI DEI MOTORI] Scegli i due colori esadecimali per i rispettivi player
                                                        val exoColor = Color(0xFF00E5FF) // Ciano neon elettrico per EXO
                                                        val vlcColor = Color(0xFFFF6D00) // Arancione neon brillante (stile cono VLC) per VLC
                                                        
                                                        // [COLORE DINAMICO ANIMATO] Sfuma dolcemente da un colore all'altro al cambio motore
                                                        val activeNeonColor by animateColorAsState(
                                                            targetValue = if (useExoPlayer == true) exoColor else vlcColor,
                                                            // [VELOCITÀ TRANSIZIONE] Durata in millisecondi della sfumatura colore (350ms = fluida)
                                                            animationSpec = tween(durationMillis = 350),
                                                            label = "activeNeonColor"
                                                        )
                                                        
                                                        // [BORDO] Spessore del contorno della pillola (Premuto vs Normale)
                                                        val chipBorderWidth by animateDpAsState(
                                                            targetValue = if (isChipPressed) 2.5.dp else 1.5.dp,
                                                            label = "chipBorderWidth"
                                                        )
                                                        
                                                        // [OPACITÀ LUCE] Intensità del bordo e dell'alone quando premi (da 0.0f a 1.0f)
                                                        val chipGlowAlpha by animateFloatAsState(
                                                            targetValue = if (isChipPressed) 1f else 0.75f,
                                                            label = "chipGlowAlpha"
                                                        )
                                                        
                                                        // [SCALA PRESSIONE] Leggero effetto rimpicciolimento al tocco (1f = 100%, 0.95f = 95%)
                                                        val chipScale by animateFloatAsState(
                                                            targetValue = if (isChipPressed) 0.95f else 1f,
                                                            label = "chipScale"
                                                        )
                                                        
                                                        // [AMPIEZZA ALONE] Quanto si espande la sfumatura neon fuori dai bordi della pillola
                                                        val chipBlurRadius by animateDpAsState(
                                                            targetValue = if (isChipPressed) 18.dp else 10.dp,
                                                            label = "chipBlurRadius"
                                                        )
                                                        
                                                        // CHIP DI CAMBIO MOTORE STILE CYBER/NEON DINAMICO
                                                        Surface(
                                                            onClick = {
                                                                isBuffering = true
                                    errorResult = null
                                                                if (useExoPlayer == true) {
                                        exoManager.release()
                                                                    exoPlayerView = null
                                                                } else {
                                                                    vlcManager.release()
                                        vlcVideoLayout = null
                                                                }
                                                                coroutineScope.launch {
                                                                    if (!isTorrent) {
                                                                        playbackUrl = StalkerClient.refreshStreamForRetry(playbackUrl)
                                                                    }
                                                                    useExoPlayer = !(useExoPlayer ?: false)
                                                                }
                                                            },
                                                            // [COLORE SFONDO CHIP] Sfondo scuro interno
                                                            color = Color(0xFF161922),
                                                            // [FORMA E ANGOLI] Arrotondamento degli angoli della pillola
                                                            shape = RoundedCornerShape(14.dp),
                                                            border = BorderStroke(
                                                                width = chipBorderWidth, 
                                                                color = activeNeonColor.copy(alpha = chipGlowAlpha)
                                                            ),
                                                            interactionSource = chipInteractionSource,
                                                            modifier = Modifier
                                                                // [ALTEZZA CHIP] v7: rimpicciolita "un po' senza esagerare": 36→30dp
                                                                .height(30.dp)
                                                                .graphicsLayer(scaleX = chipScale, scaleY = chipScale)
                                                                // ✨ DISEGNA L'ALONE NEON RETTANGOLARE DIETRO LA CHIP
                                                                .drawBehind {
                                                                    drawIntoCanvas { canvas ->
                                                                        val paint = Paint().apply {
                                                                            // [INTENSITÀ ALONE ESTERNO] Trasparenza della luce diffusa
                                                                            color = activeNeonColor.copy(alpha = if (isChipPressed) 0.65f else 0.35f)
                                                                            asFrameworkPaint().apply {
                                                                                isAntiAlias = true
                                                                                // Applica la sfocatura reale che segue i bordi arrotondati
                                                                                maskFilter = android.graphics.BlurMaskFilter(
                                                                                    chipBlurRadius.toPx(),
                                                                                    android.graphics.BlurMaskFilter.Blur.NORMAL
                                                                                )
                                                                            }
                                                                        }
                                                                        // Disegna il rettangolo sfocato leggermente più largo della pillola
                                                                        canvas.drawRoundRect(
                                                                            left = -2.dp.toPx(),
                                                                            top = -2.dp.toPx(),
                                                                            right = size.width + 2.dp.toPx(),
                                                                            bottom = size.height + 2.dp.toPx(),
                                                                            radiusX = 16.dp.toPx(),
                                                                            radiusY = 16.dp.toPx(),
                                                                            paint = paint
                                                                        )
                                                                    }
                                                                }
                                                        ) {
                                                            Row(
                                                                verticalAlignment = Alignment.CenterVertically,
                                                                // [SPAZIATURA INTERNA] Margini interni tra bordo, pallino e testo
                                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                                                            ) {
                                                                // PALLINO INDICATORE CON MICRO-ALONE LED DINAMICO
                                                                Box(
                                                                    modifier = Modifier
                                                                        // [DIMENSIONE PALLINO] Grandezza del punto luminoso
                                                                        .size(6.dp)
                                                                        // ✨ DISEGNA UN PICCOLO BAGLIORE ATTORNO AL PALLINO LED
                                                                        .drawBehind {
                                                                            drawCircle(
                                                                                brush = Brush.radialGradient(
                                                                                    colors = listOf(
                                                                                        activeNeonColor.copy(alpha = 0.85f),
                                                                                        Color.Transparent
                                                                                    ),
                                                                                    // [RAGGIO ALONE PALLINO] Ampiezza bagliore del LED
                                                                                    radius = size.minDimension * 1.1f
                                                                                ),
                                                                                radius = size.minDimension * 1.1f
                                                                            )
                                                                        }
                                                                        .background(activeNeonColor, CircleShape)
                                                                )
                                                                
                                                                // [DISTANZA PALLINO-TESTO] Spazio tra il LED e la scritta
                                                                Spacer(modifier = Modifier.width(6.dp))
                                                                
                                                                Text(
                                                                    // [TESTO MOTORE] Etichetta visualizzata
                                                                    text = if (useExoPlayer == true) "EXO" else "VLC",
                                                                    // [COLORE TESTO] Colore della scritta
                                                                    color = Color.White,
                                                                    style = MaterialTheme.typography.labelSmall,
                                                                    fontWeight = FontWeight.Bold
                                                                )
                                                            }
                            }

                            // v7: chip e Cast RAVVICINATI (2dp) e in fondo a destra
                            Spacer(modifier = Modifier.width(2.dp))

                            // 📡 PULSANTE CAST UNIFICATO (Google Cast + DLNA): apre il
                            // selettore dispositivi. v6: quando la trasmissione è ATTIVA
                            // il pulsante diventa PIENO (icone CastConnected su fondo
                            // ciano pieno), come fanno tutte le app: si capisce al
                            // volo che si è collegati. Toccandolo di nuovo si può
                            // cambiare dispositivo; tienilo premuto per interrompere.
                            IconButton(onClick = {
                                showCastSheet = true
                            }) {
                                val castActive = CastManager.isCasting || DlnaManager.isDlnaCasting
                                val castTint = when {
                                    castActive -> Color(0xFF00E5FF)
                                    else -> Color.White
                                }
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .then(
                                            if (castActive) {
                                                // aspetto PIENO quando connesso
                                                Modifier
                                                    .clip(CircleShape)
                                                    .background(Color(0xFF00E5FF))
                                            } else Modifier
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = if (castActive) Icons.Default.CastConnected else Icons.Default.Cast,
                                        contentDescription = "Trasmetti su Chromecast o DLNA",
                                        // su fondo ciano pieno l'icona diventa NERA per contrasto
                                        tint = if (castActive) Color(0xFF001E26) else castTint,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                            }
                        }

                        // ============================================================
                        // CENTRALE (v6): riga unica [-30s | Pausa/Play | Stop | +30s].
                        // Gli skip passano da 10 a 30 secondi (come YouTube) e lo
                        // STOP è accanto al play. Stessi pulsanti e stesso aspetto
                        // sia in locale sia DURANTE LA TRASMISSIONE (cast): in quel
                        // caso i comandi vanno al receiver (Cast/DLNA) e lo STOP
                        // interrompe la trasmissione.
                        // ============================================================
                        val castActive = CastManager.isCasting || DlnaManager.isDlnaCasting
                        val remotePlayingNow = if (DlnaManager.isDlnaCasting) {
                            DlnaManager.isRemotePlaying
                        } else {
                            CastManager.isRemotePlaying
                        }
                        Row(
                            modifier = Modifier.align(Alignment.Center),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(
                                onClick = {
                                    if (castActive) {
                                        if (DlnaManager.isDlnaCasting) DlnaManager.seekBy(-skipStepMs)
                                        // v10: nelle sessioni Cast CODIFICATE il salto si fa
                                        // riavviando la conversione (il flusso HLS è "live")
                                        else if (CastManager.isTranscodeCast) CastManager.seekTranscodedBy(-skipStepMs)
                                        else CastManager.seekBy(-skipStepMs)
                                    } else if (useExoPlayer == true) exoManager.seekBy(-skipStepMs)
                                    else vlcManager.seekBy(-skipStepMs)
                                },
                                modifier = Modifier
                                    .size(54.dp)
                                    .background(Color(0x99000612), CircleShape)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Replay30,
                                    contentDescription = "Indietro 30 secondi",
                                    tint = Color.White,
                                    modifier = Modifier.size(30.dp)
                                )
                            }

                            IconButton(
                                onClick = {
                                    if (castActive) {
                                        // PLAY/PAUSA REMOTO: prima era il grande pulsante
                                        // inerte al centro dell'overlay: ora pausa/riprendi
                                        // il receiver e l'icona segue lo stato remoto.
                                        if (DlnaManager.isDlnaCasting) {
                                            if (DlnaManager.isRemotePlaying) DlnaManager.pause() else DlnaManager.play()
                                        } else {
                                            if (CastManager.isRemotePlaying) CastManager.pause() else CastManager.play()
                                        }
                                    } else {
                                        // FIX WATCHDOG: registra la pausa/ripresa volontaria dell'utente
                                        val wasPlaying = if (useExoPlayer == true) exoManager.exoPlayer?.isPlaying == true
                                        else vlcManager.mediaPlayer?.isPlaying == true
                                        userPaused = wasPlaying
                                        if (useExoPlayer == true) exoManager.togglePlayPause() else vlcManager.togglePlayPause()
                                    }
                                },
                                modifier = Modifier
                                    .size(54.dp)
                                    .background(Color(0x99000612), CircleShape)
                            ) {
                                Icon(
                                    // durante il cast segue lo stato REMOTO del receiver
                                    imageVector = if (if (castActive) remotePlayingNow else isPlaying)
                                        Icons.Default.Pause else Icons.Default.PlayArrow,
                                    contentDescription = if (if (castActive) remotePlayingNow else isPlaying) "Pausa" else "Play",
                                    tint = Color.White,
                                    modifier = Modifier.size(30.dp)
                                )
                            }

                            // STOP (v7): accanto a Pausa/Play, STESSE DIMENSIONI degli
                            // altri pulsanti. Durante la trasmissione la INTERROMPE;
                            // in locale ferma la riproduzione e TORNA INDIETRO (come
                            // nell'app di riferimento: stop + chiusura), prima invece
                            // restava solo lo schermo nero.
                            IconButton(
                                onClick = {
                                    if (castActive) {
                                        if (CastManager.isCasting) CastManager.endSession()
                                        if (DlnaManager.isDlnaCasting) DlnaManager.endSession()
                                        LocalStreamServer.stop()
                                        Toast.makeText(this@PlayerActivity, "Trasmissione interrotta", Toast.LENGTH_SHORT).show()
                                    } else {
                                        // LOCALE: interrompi e torna indietro
                                        onExitAndClearCache()
                                    }
                                },
                                modifier = Modifier
                                    .size(54.dp)
                                    .background(Color(0x99000612), CircleShape)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Stop,
                                    contentDescription = if (castActive) "Interrompi trasmissione" else "Ferma la riproduzione",
                                    tint = Color.White,
                                    modifier = Modifier.size(30.dp)
                                )
                            }

                            IconButton(
                                onClick = {
                                    if (castActive) {
                                        if (DlnaManager.isDlnaCasting) DlnaManager.seekBy(skipStepMs)
                                        // v10: nelle sessioni Cast CODIFICATE il salto si fa
                                        // riavviando la conversione (il flusso HLS è "live")
                                        else if (CastManager.isTranscodeCast) CastManager.seekTranscodedBy(skipStepMs)
                                        else CastManager.seekBy(skipStepMs)
                                    } else if (useExoPlayer == true) exoManager.seekBy(skipStepMs)
                                    else vlcManager.seekBy(skipStepMs)
                                },
                                modifier = Modifier
                                    .size(54.dp)
                                    .background(Color(0x99000612), CircleShape)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Forward30,
                                    contentDescription = "Avanti 30 secondi",
                                    tint = Color.White,
                                    modifier = Modifier.size(30.dp)
                                )
                            }
                        }

                        // ============================================================
                        // BARRA INFERIORE (nuovo layout):
                        //   [mini player] ←–––– barra seek YouTube ––––→ [opzioni]
                        // La barra è trascinabile al punto desiderato e mostra i tempi
                        // correnti/totali; sparisce (assieme ai controlli) dopo 4s.
                        // ============================================================
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .align(Alignment.BottomCenter)
                                .navigationBarsPadding()
                                .padding(horizontal = 16.dp, vertical = 12.dp)
                        ) {
                            // --- BARRA DI SCORRIMENTO (v7, STILE PlayerOverlayUi) ---
                            // Copiata fedelmente dall'app di riferimento: pillola scura
                            // con minutaggio "cur / tot", traccia ciano e thumb bianco.
                            // FIX REATTIVITÀ: alla PRESSIONE e a OGNI MOVIMENTO il seek
                            // locale è IMMEDIATO (VLC/Exo cercano in tempo reale): la
                            // barra non "torna indietro" come prima, quando lo seek partiva
                            // solo al rilascio e il polling sovrascriveva la posizione.
                            // In TRASMISSIONE il dito resta reattivo e il seek remoto
                            // (Cast/DLNA) parte al rilascio, come fa BubbleUPnP.
                            // FIX TEMPO IN CAST: posizione/durata REMOTE sempre mostrate
                            // (durata sconosciuta = "--:--"); la barra NON sparisce più.
                            var seekPosMs by remember { mutableStateOf(0L) }
                            var seekDurMs by remember { mutableStateOf(0L) }
                            LaunchedEffect(showControls, castSessionActive, useExoPlayer) {
                                while (showControls) {
                                    if (castSessionActive) {
                                        // DLNA ha già il poller interno; Cast va interrogato
                                        if (!DlnaManager.isDlnaCasting) {
                                            CastManager.pollRemoteState()
                                        }
                                        seekPosMs = if (DlnaManager.isDlnaCasting) {
                                            DlnaManager.remotePositionMs
                                        } else {
                                            CastManager.remotePositionMs
                                        }
                                        seekDurMs = if (DlnaManager.isDlnaCasting) {
                                            DlnaManager.remoteDurationMs
                                        } else {
                                            CastManager.remoteDurationMs
                                        }
                                    } else {
                                        val pos = if (useExoPlayer == true) {
                                            exoManager.exoPlayer?.currentPosition ?: 0L
                                        } else {
                                            vlcManager.mediaPlayer?.time ?: 0L
                                        }
                                        val dur = if (useExoPlayer == true) {
                                            exoManager.exoPlayer?.duration ?: 0L
                                        } else {
                                            vlcManager.mediaPlayer?.length ?: 0L
                                        }
                                        seekPosMs = pos
                                        seekDurMs = dur
                                        // FIX MINI PLAYER: ultima posizione nota, per
                                        // riprendere se il player venisse ricreato
                                        if (pos > 0) lastKnownPositionMs = pos
                                    }
                                    kotlinx.coroutines.delay(400)
                                }
                            }
                            NeonScrubBar(
                                positionMs = seekPosMs,
                                durationMs = seekDurMs,
                                onScrubStart = { targetMs ->
                                    if (!castSessionActive) {
                                        if (useExoPlayer == true) exoManager.exoPlayer?.seekTo(targetMs)
                                        else vlcManager.mediaPlayer?.let { it.time = targetMs }
                                    }
                                },
                                onScrubMove = { targetMs ->
                                    if (!castSessionActive) {
                                        if (useExoPlayer == true) exoManager.exoPlayer?.seekTo(targetMs)
                                        else vlcManager.mediaPlayer?.let { it.time = targetMs }
                                    }
                                },
                                onScrubEnd = { targetMs ->
                                    // feedback immediato: la barra resta dove l'hai lasciata
                                    seekPosMs = targetMs
                                    if (castSessionActive) {
                                        if (DlnaManager.isDlnaCasting) DlnaManager.seekTo(targetMs)
                                        // v10: seek della sessione Cast codificata via riavvio
                                        else if (CastManager.isTranscodeCast) CastManager.seekTranscodedTo(targetMs)
                                        else CastManager.seekTo(targetMs)
                                    }
                                }
                            )
                            Spacer(modifier = Modifier.height(10.dp))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                // MINI PLAYER in basso a SINISTRA (nuova posizione)
                                IconButton(onClick = { isMinimized = true }) {
                                    Icon(
                                        imageVector = Icons.Default.FullscreenExit,
                                        contentDescription = "Mini player",
                                        tint = Color.White
                                    )
                                }
                                Spacer(modifier = Modifier.weight(1f))
                                // v11 [CC]: sottotitoli SCARICATI da OpenSubtitles da
                                // mostrare SULLA TV — visibile durante QUALSIASI trasmissione
                                // di un file LOCALE (DLNA o Chromecast). Il flusso parte SEMPRE
                                // senza i sottotitoli incorporati (il remux v11 li elimina):
                                // sono solo quelli scelti qui a comparire, con lingua a scelta
                                // e possibilità di spegnerli (prima il pulsante appariva solo
                                // col DLNA e solo per le tracce estraibili dal file).
                                val ccCastingLocalFile = (DlnaManager.isDlnaCasting || CastManager.isCasting) &&
                                    (isLocalFile || isTorrent)
                                if (ccCastingLocalFile) {
                                    IconButton(onClick = { showDlnaSubsDialog = true }) {
                                        val subsOn = if (DlnaManager.isDlnaCasting)
                                            DlnaManager.activeSubsLabel != null
                                        else CastManager.activeSubsLabel != null
                                        Box(
                                            modifier = Modifier
                                                .size(40.dp)
                                                .then(
                                                    if (subsOn) {
                                                        Modifier
                                                            .clip(CircleShape)
                                                            .background(Color(0xFF00E5FF))
                                                    } else Modifier
                                                ),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.ClosedCaption,
                                                contentDescription = "Sottotitoli sulla TV",
                                                tint = if (subsOn) Color(0xFF001E26) else Color.White,
                                                modifier = Modifier.size(22.dp)
                                            )
                                        }
                                    }
                                }
                                // OPZIONI in basso a DESTRA (nuova posizione)
                                IconButton(
                                    onClick = {
                                        showControls = false
                                        showSettingsSheet = true
                                    }
                                ) {
                                    Icon(Icons.Default.Settings, contentDescription = "Impostazioni", tint = Color.White)
                                }
                            }
                        }
                    }
                }

                // CONTROLLO BUFFERING AGGIORNATO CON errorResult == null
                if (isBuffering && errorResult == null && !isInPipMode && !isMinimized) {
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        CircularProgressIndicator(color = Color(0xFF00E5FF))
                        val st = torrentState?.value
                        if (st is TorrentStreamState.Buffering) {
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = st.statusText,
                                color = Color.White,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "Peer: ${st.peers} • ${st.downloadSpeedKbps} KB/s",
                                color = Color.LightGray,
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                }

                // =================================================================
                // CARD ERRORE DI RIPRODUZIONE (PULSANTE CIRCOLARE CYBER/NEON)
                // =================================================================
                errorResult?.let { result ->
                    if (!isInPipMode && !isMinimized) {
                        val errorIcon = when (result.type) {
                            StreamErrorType.UNAUTHORIZED -> Icons.Default.Lock
                            StreamErrorType.NOT_FOUND -> Icons.Default.SearchOff
                            StreamErrorType.GEO_BLOCKED -> Icons.Default.PublicOff
                            StreamErrorType.CONNECTION_LIMIT -> Icons.Default.Group
                            StreamErrorType.SERVER_ERROR -> Icons.Default.CloudOff
                            StreamErrorType.NETWORK_FAILURE -> Icons.Default.WifiOff
                            StreamErrorType.DECODE_ERROR -> Icons.Default.MovieCreation
                            else -> Icons.Default.ErrorOutline
                        }

                        Surface(
                            color = Color.Black.copy(alpha = 0.92f),
                            shape = RoundedCornerShape(20.dp),
                            tonalElevation = 8.dp,
                            modifier = Modifier
                                .align(Alignment.Center)
                                .padding(24.dp)
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.padding(24.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(bottom = 8.dp)
                                ) {
                                    Icon(
                                        imageVector = errorIcon,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(30.dp)
                                    )
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Text(
                                        text = when (result.type) {
                                            StreamErrorType.UNAUTHORIZED -> "Accesso Non Autorizzato"
                                            StreamErrorType.GEO_BLOCKED -> "Blocco Geografico / VPN"
                                            StreamErrorType.NOT_FOUND -> "Contenuto Non Trovato"
                                            StreamErrorType.SERVER_ERROR -> "Errore del Server"
                                            StreamErrorType.CONNECTION_LIMIT -> "Limite Raggiunto"
                                            else -> "Errore di Riproduzione"
                                        },
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.error,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                
                                Text(
                                    text = result.message,
                                    color = Color.White.copy(alpha = 0.85f),
                                    style = MaterialTheme.typography.bodyMedium,
                                    textAlign = TextAlign.Center
                                )
                                
                                Spacer(modifier = Modifier.height(20.dp))
                                
                                                                // 🔄 PULSANTE CIRCOLARE "RIPROVA" CON EFFETTO LUMINOSO AL TOCCO
                                val interactionSource = remember { MutableInteractionSource() }
                                                                val isPressed by interactionSource.collectIsPressedAsState()
                                                                
                                                                // [BORDO] Spessore del contorno del pulsante (Premuto vs Normale)
                                                                val borderWidth by animateDpAsState(
                                                                    targetValue = if (isPressed) 3.5.dp else 2.dp, // Aumentato leggermente per marcare il bordo
                                                                    label = "borderWidth"
                                                                )
                                                                
                                                                // [OPACITÀ BORDO E ICONA] Intensità della luce del bordo e dell'icona (da 0.0f a 1.0f)
                                                                val glowAlpha by animateFloatAsState(
                                                                    targetValue = if (isPressed) 1f else 0.8f, // Più luminoso anche a riposo
                                                                    label = "glowAlpha"
                                                                )
                                                                
                                                                // [SCALA PRESSIONE] Rimpicciolimento al tocco (1f = dimensione originale, 0.92f = 92%)
                                                                val scale by animateFloatAsState(
                                                                    targetValue = if (isPressed) 0.92f else 1f,
                                                                    label = "scale"
                                                                )
                                                                
                                                                // [AMPIEZZA ALONE] Quanto si estende la luce fuori dal pulsante (1.0f = bordo esatto del pulsante)
                                                                val glowRadiusMultiplier by animateFloatAsState(
                                                                    targetValue = if (isPressed) 2.1f else 1.65f, // AMPLIATO: prima era 1.55f e 1.25f
                                                                    label = "glowRadius"
                                                                )
                                                                
                                                                // [COLORE PRINCIPALE] Colore della luce e del tema del pulsante
                                                                val cyanColor = Color(0xFF00E5FF)
                                                                
                                                                Surface(
                                                                    onClick = {
                errorResult = null
                isBuffering = true
                userPaused = false // il Riprova esplicito riattiva sempre la riproduzione
                manualRetryCounter.intValue++ // azzera lo stato di stallo del watchdog
                autoReattachCount = 0 // il Riprova manuale riparte sempre da zero tentativi
                autoErrorRetries = 0 // e azzera anche gli auto-riprovi della diagnosi errori

                if (isTorrent && playbackUrl.isBlank()) {
                                                                            torrentEngine?.startStream(streamUrl)
                                                                        } else {
                                                                            coroutineScope.launch {
                                                                                // Richiede a StalkerClient un nuovo Handshake (utile se hai cambiato VPN)
                                                                                // e un nuovo play_token vergine!
                                                                                val freshUrl = if (!isTorrent) {
                                                                                    StalkerClient.refreshStreamForRetry(playbackUrl)
                                                                                } else {
                                                                                    playbackUrl
                                                                                }
                                                                                if (freshUrl != playbackUrl) {
                                                                                    playbackUrl = freshUrl
                                                                                } else if (useExoPlayer == true) {
                                                                                    exoManager.retry(freshUrl)
                                                                                } else {
                                                                                    vlcManager.retry(freshUrl, userAgent)
                                                                                }
                                                                            }
                                                                        }
                                                                    },
                                                                    modifier = Modifier
                                                                        // [DIMENSIONE PULSANTE] Larghezza e altezza del cerchio centrale
                                                                        .size(64.dp)
                                                                        .graphicsLayer(scaleX = scale, scaleY = scale)
                                                                        // ✨ DISEGNA L'ALONE LUMINOSO DIETRO AL PULSANTE
                                                                        .drawBehind {
                                                                            val radius = (size.minDimension / 2f) * glowRadiusMultiplier
                                                                            drawCircle(
                                                                                brush = Brush.radialGradient(
                                                                                    // [INTENSITÀ E SFUMATURA ALONE] Più colori metti, più l'alone resta pieno prima di svanire
                                                                                    colors = listOf(
                                                                                        // 1. Centro: luce molto forte (era 0.55f / 0.25f)
                                                                                        cyanColor.copy(alpha = if (isPressed) 0.85f else 0.45f), 
                                                                                        // 2. Fascia intermedia: mantiene l'alone marcato più a lungo
                                                                                        cyanColor.copy(alpha = if (isPressed) 0.40f else 0.18f), 
                                                                                        // 3. Bordo esterno: sfuma completamente nel nulla
                                                                                        Color.Transparent 
                                                                                    ),
                                                                                    center = center,
                                                                                    radius = radius
                                                                                ),
                                                                                radius = radius,
                                                                                center = center
                                                                            )
                                                                        },
                                                                    shape = CircleShape,
                                                                    // [COLORE SFONDO PULSANTE] Il colore scuro interno del cerchio
                                                                    color = Color(0xFF161922),
                                                                    border = BorderStroke(
                                                                        width = borderWidth, 
                                                                        color = cyanColor.copy(alpha = glowAlpha)
                                                                    ),
                                                                    interactionSource = interactionSource
                                                                ) {
                                                                    Box(contentAlignment = Alignment.Center) {
                                                                        Icon(
                                                                            imageVector = Icons.Default.Refresh,
                                                                            contentDescription = "Riprova",
                                                                            tint = cyanColor.copy(alpha = glowAlpha),
                                                                            // [DIMENSIONE ICONA] Grandezza della freccia interna
                                                                            modifier = Modifier.size(34.dp)
                                                                        )
                                                                    }
                                                            }
                            }
                        }
                    }
                }
                fun subtitleStyleHex(style: SubtitleStylePreset): String? = when (style) {
                    SubtitleStylePreset.CINEMA_YELLOW -> "#FFFF00"
                    SubtitleStylePreset.CYAN_NEON -> "#00E5FF"
                    SubtitleStylePreset.GREEN_NEON -> "#00E676"
                    else -> null
                }

                fun sendActiveCuesToTv(
                    cues: List<SubtitleCue>,
                    label: String,
                    offsetMs: Int,
                    style: SubtitleStylePreset,
                    sizeScale: Float
                ) {
                    if (cues.isEmpty()) return
                    coroutineScope.launch {
                        if (DlnaManager.isDlnaCasting) {
                            val srt = SubtitleExtractor.buildSrtFromCues(
                                this@PlayerActivity, cues, offsetMs, subtitleStyleHex(style)
                            )
                            if (srt != null) {
                                DlnaManager.applyDownloadedSubtitles(srt, label)
                            }
                        } else if (CastManager.isCasting) {
                            val vtt = SubtitleExtractor.buildVttFromCues(
                                this@PlayerActivity, cues, offsetMs
                            )
                            if (vtt != null) {
                                LocalStreamServer.setVttFile(vtt)
                                val vttUrl = LocalStreamServer.subtitleVttUrl()
                                if (vttUrl != null) {
                                    CastManager.loadWithSubtitleTrack(vttUrl, label)
                                    CastManager.applySubtitleStyle(style.id, sizeScale)
                                }
                            }
                        }
                    }
                }

                PlayerOptionsMenu(
                    visible = showSettingsSheet && !isInPipMode && !isMinimized,
                    onDismiss = { showSettingsSheet = false },
                    audioTracks = uiAudioTracks,
                    currentAudioTrackId = currentAudioTrackId,
                    currentAudioInfo = currentAudioInfo,
                    onAudioTrackSelected = { track ->
                        val audioOrder = uiAudioTracks.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
                        if (DlnaManager.isDlnaCasting) {
                            DlnaManager.selectAudioTrack(audioOrder)
                        } else if (CastManager.isCasting) {
                            CastManager.selectAudioTrack(audioOrder)
                        } else if (useExoPlayer == true) {
                            exoManager.selectAudioTrack(track)
                        } else {
                            vlcManager.selectAudioTrack(track.id)
                        }
                        currentAudioTrackId = track.id
                        currentAudioInfo = track.formattedInfo
                    },
                    currentAspectRatio = currentAspectRatio,
                    currentScale = currentScale,
                    onAspectRatioSelected = { newRatio ->
                        currentAspectRatio = newRatio
                        prefs.edit().apply {
                            if (newRatio != null) putString("aspect_ratio", newRatio)
                            else remove("aspect_ratio")
                            apply()
                        }

                        val newScale = when (newRatio) {
                            "FILL"    -> 1.45f
                            "ZOOM110" -> 1.10f
                            "ZOOM120" -> 1.20f
                            "ZOOM125" -> 1.25f
                            "ZOOM130" -> 1.30f
                            "ZOOM135" -> 1.35f
                            else      -> 0f
                        }
                        currentScale = newScale
                        prefs.edit().putFloat("scale", newScale).apply()

                        if (castSessionActive) {
                            Toast.makeText(
                                this@PlayerActivity,
                                "Durante la trasmissione usa il tasto formato immagine del telecomando TV",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else if (useExoPlayer == false) {
                            vlcManager.applyAspectRatioAndScale(vlcVideoLayout, newRatio, newScale)
                        } else if (useExoPlayer == true) {
                            exoManager.applyAspectRatioAndScale(exoPlayerView, newRatio, newScale)
                        }
                    },
                    openSubtitleItems = openSubtitleItems,
                    selectedOpenSubId = selectedOpenSubId,
                    isLoadingSubtitles = isLoadingSubtitles,
                    preferredSubLanguage = preferredSubLanguage,
                    onPreferredSubLanguageChanged = { langCode ->
                        preferredSubLanguage = langCode
                        prefs.edit().putString("sub_lang", langCode).apply()
                        triggerOpenSubtitlesSearch(displayTitle, langCode)
                    },
                    onOpenSubtitleSelected = { item ->
                        if (item == null) {
                            selectedOpenSubId = ""
                            activeSubtitleCues = emptyList()
                            currentSubtitleText = null
                            if (DlnaManager.isDlnaCasting) {
                                coroutineScope.launch { DlnaManager.applyDownloadedSubtitles(null, null) }
                            } else if (CastManager.isCasting) {
                                CastManager.disableSubtitleTrack()
                            }
                        } else {
                            selectedOpenSubId = item.id
                            coroutineScope.launch {
                                isLoadingSubtitles = true
                                val parsedCues = OpenSubtitlesManager.downloadAndParseSubtitle(item)
                                activeSubtitleCues = parsedCues
                                isLoadingSubtitles = false
                                if (parsedCues.isEmpty()) {
                                    Toast.makeText(
                                        this@PlayerActivity,
                                        "Impossibile scaricare questo sottotitolo, provane un altro dalla lista",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                } else if (castSessionActive) {
                                    sendActiveCuesToTv(
                                        parsedCues, item.title, subtitleSyncOffsetMs, subtitleStyle, subtitleSizeScale
                                    )
                                }
                            }
                        }
                    },
                    onRefreshSubtitles = {
                        triggerOpenSubtitlesSearch(displayTitle, preferredSubLanguage)
                    },
                    subtitleSyncOffsetMs = subtitleSyncOffsetMs,
                    onSubtitleSyncOffsetChanged = { newOffset ->
                        subtitleSyncOffsetMs = newOffset
                        prefs.edit().putInt("subtitle_sync_offset_ms", newOffset).apply()
                        vlcManager.applySubtitleDelay(newOffset)
                        if (castSessionActive && activeSubtitleCues.isNotEmpty()) {
                            val activeLabel = openSubtitleItems.firstOrNull { it.id == selectedOpenSubId }?.title ?: "OpenSubtitles"
                            sendActiveCuesToTv(activeSubtitleCues, activeLabel, newOffset, subtitleStyle, subtitleSizeScale)
                        }
                    },
                    subtitleSizeScale = subtitleSizeScale,
                    subtitleStyle = subtitleStyle,
                    onSubtitleSizeChanged = { newSize ->
                        subtitleSizeScale = newSize
                        prefs.edit().putFloat("sub_scale", newSize).apply()
                        if (CastManager.isCasting) {
                            CastManager.applySubtitleStyle(subtitleStyle.id, newSize)
                        }
                    },
                    onSubtitleStyleChanged = { newStyle ->
                        subtitleStyle = newStyle
                        prefs.edit().putString("sub_style", newStyle.id).apply()
                        if (CastManager.isCasting) {
                            CastManager.applySubtitleStyle(newStyle.id, subtitleSizeScale)
                        } else if (DlnaManager.isDlnaCasting && activeSubtitleCues.isNotEmpty()) {
                            val activeLabel = openSubtitleItems.firstOrNull { it.id == selectedOpenSubId }?.title ?: "OpenSubtitles"
                            sendActiveCuesToTv(activeSubtitleCues, activeLabel, subtitleSyncOffsetMs, newStyle, subtitleSizeScale)
                        }
                    }
                )

                // ============================================================
                // 📡 SELETTORE DISPOSITIVI UNIFICATO (Google Cast + DLNA)
                // Elenco combinato dei dispositivi rilevati. Sulla scelta:
                //  - dispositivo CAST  → CastManager (file locali via LocalStreamServer)
                //  - dispositivo DLNA  → DlnaManager (SOAP AVTransport)
                //  - stream MPEG-TS    → suggerito il DLNA (il receiver Cast
                //    non demuxa i raw TS): se scelgono Cast viene spiegato.
                // ============================================================
                if (showCastSheet && !isInPipMode && !isMinimized) {
                    CastDevicePickerSheet(
                        onDismiss = { showCastSheet = false },
                        onDeviceSelected = { routeId, deviceNameSelected ->
                            showCastSheet = false
                            val isDlna = DlnaManager.renderers.any { it.id == routeId }
                            if (isDlna) {
                                // --- TRASMISSIONE DLNA ---
                                // v7: prima del collegamento si chiede (una volta) il
                                // consenso all'attività in background, poi si avvia con
                                // il MIME "DLNA-friendly" (video/mpeg per i TS): server
                                // locale e DIDL-Lite devono dichiarare la STESSA cosa.
                                maybeAskBackgroundConsentThen {
                                    coroutineScope.launch {
                                        startDlnaSmart(routeId, playbackUrl, displayTitle, deviceNameSelected)
                                    }
                                }
                            } else if (CastManager.isCastable(playbackUrl)) {
                                // --- TRASMISSIONE GOOGLE CAST ---
                                val startCast = {
                                    CastManager.prepareDirectCast()
                                    CastManager.selectDeviceAndLoad(
                                        this@PlayerActivity, routeId, playbackUrl, displayTitle, posterUrl
                                    )
                                    Toast.makeText(
                                        this@PlayerActivity,
                                        "Trasmissione avviata su $deviceNameSelected",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                                maybeAskBackgroundConsentThen {
                                    // v8: la sonda codec (MediaExtractor) va fuori dal thread UI.
                                    // La decisione "rischio solo audio" ora si basa sul codec
                                    // REALE del file (sonda), non sull'estensione: H.264 non
                                    // avvisa più. Ai codec non supportati si propone la
                                    // CONVERSIONE IN TEMPO REALE (come BubbleUPnP).
                                    coroutineScope.launch {
                                        val risky = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                            CastManager.isRiskyForChromecast(playbackUrl)
                                        }
                                        if (risky) {
                                            pendingRiskyCast = startCast
                                            pendingRiskyTranscodeCast = {
                                                val ok = CastManager.startCastTranscoded(
                                                    this@PlayerActivity, routeId, playbackUrl, displayTitle, posterUrl
                                                )
                                                if (!ok) {
                                                    Toast.makeText(
                                                        this@PlayerActivity,
                                                        "Conversione non disponibile (${CastTranscoder.lastError}): " +
                                                            "trasmetto senza conversione",
                                                        Toast.LENGTH_LONG
                                                    ).show()
                                                    startCast()
                                                } else {
                                                    Toast.makeText(
                                                        this@PlayerActivity,
                                                        "Conversione in tempo reale avviata (come BubbleUPnP): " +
                                                            "il video viene convertito mentre lo guardi",
                                                        Toast.LENGTH_LONG
                                                    ).show()
                                                }
                                            }
                                            showRiskyCastDialog = true
                                        } else {
                                            // v11: codec Cast-friendly (H.264) ma contenitore
                                            // MKV/AVI → REMUX in MPEG-TS senza ricodificare:
                                            // il receiver rifiuta Matroska/AVI, ma lo stesso
                                            // codec dentro un TS lo accetta (qualità intatta).
                                            // Prima questi file partivano DIRETTI e il
                                            // receiver li rifiutava senza rimedio.
                                            val needsRemux = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                                CastManager.needsContainerRemuxForCast(playbackUrl)
                                            }
                                            if (needsRemux) {
                                                val ok = CastManager.startCastRemuxed(
                                                    this@PlayerActivity, routeId, playbackUrl, displayTitle, posterUrl
                                                )
                                                if (ok) {
                                                    Toast.makeText(
                                                        this@PlayerActivity,
                                                        "Rimuxo in MPEG-TS senza ricodificare: qualità intatta",
                                                        Toast.LENGTH_SHORT
                                                    ).show()
                                                } else {
                                                    startCast()
                                                }
                                            } else {
                                                startCast()
                                            }
                                        }
                                    }
                                }
                            } else {
                                Toast.makeText(
                                    this@PlayerActivity,
                                    "Questo stream è un MPEG-TS raw del portale: il Chromecast non " +
                                        "supporta i raw TS. Scegli un renderer DLNA dalla lista " +
                                        "(le Smart TV li supportano).",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    )
                }

                // ============================================================
                // v7 — DIALOG "CONSENTI ATTIVITÀ IN BACKGROUND" (stile app):
                // la trasmissione parte in OGNI CASO; con il Sì Android non la
                // interromperà più quando lo schermo si spegne.
                // ============================================================
                if (showBgConsentDialog) {
                    Dialog(onDismissRequest = {
                        showBgConsentDialog = false
                        pendingAfterConsent = null
                    }) {
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = Color(0xFF10131A),
                            border = BorderStroke(1.5.dp, Color(0xFF00E5FF))
                        ) {
                            Column(
                                modifier = Modifier.padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Icon(
                                    imageVector = Icons.Default.BatteryChargingFull,
                                    contentDescription = null,
                                    tint = Color(0xFF00E5FF),
                                    modifier = Modifier.size(34.dp)
                                )
                                Spacer(modifier = Modifier.height(12.dp))
                                Text(
                                    text = "Consenti attività in background",
                                    color = Color.White,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    textAlign = TextAlign.Center
                                )
                                Spacer(modifier = Modifier.height(10.dp))
                                Text(
                                    text = "Consentendo l'attività in background, Android non interromperà la trasmissione quando lo schermo si spegne o l'app va in background.\n\nSe scegli No la trasmissione parte comunque, ma dopo un po' Android potrebbe bloccarla.",
                                    color = Color.White.copy(alpha = 0.75f),
                                    style = MaterialTheme.typography.bodyMedium,
                                    textAlign = TextAlign.Center
                                )
                                Spacer(modifier = Modifier.height(18.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Button(
                                        onClick = {
                                            getSharedPreferences("app_settings", Context.MODE_PRIVATE)
                                                .edit().putBoolean("bg_activity_consent", true).apply()
                                            try {
                                                startActivity(
                                                    android.content.Intent(
                                                        android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                                        android.net.Uri.parse("package:$packageName")
                                                    )
                                                )
                                            } catch (e: Exception) {
                                                Log.w("PlayerDebug", "Richiesta esenzione batteria non disponibile: ${e.message}")
                                                Toast.makeText(
                                                    this@PlayerActivity,
                                                    "Imposta manualmente: Impostazioni > App > PortalStreamPro > Batteria > Senza restrizioni",
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            }
                                            showBgConsentDialog = false
                                            pendingAfterConsent?.invoke()
                                            pendingAfterConsent = null
                                        },
                                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF)),
                                        shape = RoundedCornerShape(12.dp)
                                    ) {
                                        Text("Sì", color = Color(0xFF001E26), fontWeight = FontWeight.Bold)
                                    }
                                    Button(
                                        onClick = {
                                            showBgConsentDialog = false
                                            pendingAfterConsent?.invoke()
                                            pendingAfterConsent = null
                                        },
                                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E293B)),
                                        shape = RoundedCornerShape(12.dp)
                                    ) {
                                        Text("No", color = Color.White)
                                    }
                                }
                            }
                        }
                    }
                }

                // ============================================================
                // v8 — DIALOG "CODEC NON SUPPORTATO": ora offre la CONVERSIONE IN
                // TEMPO REALE (meccanismo di BubbleUPnP), la trasmissione diretta
                // (solo audio) o l'annullamento. Il codec è quello rilevato dalla
                // sonda reale del file (MediaProbe), non l'estensione.
                // ============================================================
                if (showRiskyCastDialog) {
                    Dialog(onDismissRequest = {
                        showRiskyCastDialog = false
                        pendingRiskyCast = null
                        pendingRiskyTranscodeCast = null
                    }) {
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = Color(0xFF10131A),
                            border = BorderStroke(1.5.dp, Color(0xFFFF6D00))
                        ) {
                            Column(
                                modifier = Modifier.padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Warning,
                                    contentDescription = null,
                                    tint = Color(0xFFFF6D00),
                                    modifier = Modifier.size(34.dp)
                                )
                                Spacer(modifier = Modifier.height(12.dp))
                                Text(
                                    text = "Attenzione: codec non supportato dal Chromecast",
                                    color = Color.White,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Spacer(modifier = Modifier.height(10.dp))
                                Text(
                                    text = "Questo video usa un codec (HEVC/H.265, MPEG-2...) o un contenitore che il Chromecast non sa decodificare: senza conversione partirà il SOLO AUDIO.\n\nL'app può convertirlo in tempo reale, come fa BubbleUPnP: usa la CPU del telefono (più batteria) e durante la conversione la barra seek non è disponibile, ma il video si vede. In alternativa le Smart TV via DLNA riproducono questi formati nativamente.",
                                    color = Color.White.copy(alpha = 0.75f),
                                    style = MaterialTheme.typography.bodyMedium,
                                    textAlign = TextAlign.Center
                                )
                                Spacer(modifier = Modifier.height(18.dp))
                                Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    // PRIMA OPZIONE (consigliata): conversione in tempo reale
                                    Button(
                                        onClick = {
                                            showRiskyCastDialog = false
                                            pendingRiskyTranscodeCast?.invoke()
                                            pendingRiskyCast = null
                                            pendingRiskyTranscodeCast = null
                                        },
                                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF)),
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("Converti e trasmetti (consigliato)", color = Color(0xFF001E26), fontWeight = FontWeight.Bold)
                                    }
                                    // SECONDA: trasmissione diretta (possibile solo audio)
                                    Button(
                                        onClick = {
                                            showRiskyCastDialog = false
                                            pendingRiskyCast?.invoke()
                                            pendingRiskyCast = null
                                            pendingRiskyTranscodeCast = null
                                        },
                                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFF6D00)),
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("Trasmetti comunque (solo audio)", color = Color.White, fontWeight = FontWeight.Bold)
                                    }
                                    Button(
                                        onClick = {
                                            showRiskyCastDialog = false
                                            pendingRiskyCast = null
                                            pendingRiskyTranscodeCast = null
                                        },
                                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E293B)),
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("Annulla", color = Color.White)
                                    }
                                }
                            }
                        }
                    }
                }

                // ============================================================
                // v7 — SYNC DIFENSIVO DELLO STATO CAST (1 secondo): se l'evento
                // di stato del framework si perde (es. primo load rifiutato dal
                // receiver), il pulsante Cast torna comunque PIENO, il player
                // locale va in pausa e la barra legge il tempo remoto.
                // ============================================================
                LaunchedEffect(Unit) {
                    while (true) {
                        CastManager.refreshConnectionState()
                        kotlinx.coroutines.delay(1000)
                    }
                }

                // ============================================================
                // v11 — DIALOG SOTTOTITOLI SULLA TV (DLNA e Chromecast)
                // Le tracce NON si estraggono più dal file (con SSA/ASS era un
                // vicolo cieco e la TV finiva per mostrare le proprie, in
                // inglese): si SCARICANO da OpenSubtitles come nel player
                // locale, con scelta della lingua e spegnimento.
                // ============================================================
                if (showDlnaSubsDialog) {
                    Dialog(onDismissRequest = { showDlnaSubsDialog = false }) {
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = Color(0xFF10131A),
                            border = BorderStroke(1.5.dp, Color(0xFF00E5FF))
                        ) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "Sottotitoli sulla TV",
                                    color = Color.White,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = "Il video trasmesso non contiene MAI i sottotitoli " +
                                        "incorporati nel file: se ne usano quelli scaricati da " +
                                        "OpenSubtitles (come nel player locale). Il film riprende " +
                                        "dal punto in cui era.",
                                    color = Color.White.copy(alpha = 0.7f),
                                    style = MaterialTheme.typography.bodySmall
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                if (tvSubsItems.isEmpty() && !tvSubsSearched) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        CircularProgressIndicator(
                                            color = Color(0xFF00E5FF),
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(modifier = Modifier.width(10.dp))
                                        Text(
                                            "Cerco i sottotitoli su OpenSubtitles...",
                                            color = Color.White.copy(alpha = 0.7f),
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
                                } else if (tvSubsItems.isEmpty()) {
                                    Text(
                                        text = "Nessun sottotitolo trovato per \"$displayTitle\". " +
                                            "Verifica la connessione o riprova più tardi.",
                                        color = Color(0xFF94A3B8),
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                } else {
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        tvSubsItems.forEach { item ->
                                            val langName = when (item.languageCode.lowercase()) {
                                                "it" -> "Italiano"
                                                "en" -> "Inglese"
                                                else -> item.languageCode.uppercase()
                                            }
                                            val activeLabel = if (DlnaManager.isDlnaCasting)
                                                DlnaManager.activeSubsLabel
                                            else CastManager.activeSubsLabel
                                            val selected = activeLabel != null &&
                                                activeLabel!!.startsWith(langName)
                                            Surface(
                                                onClick = {
                                                    if (tvSubsApplying) return@Surface
                                                    coroutineScope.launch {
                                                        tvSubsApplying = true
                                                        try {
                                                            val cues = OpenSubtitlesManager
                                                                .downloadAndParseSubtitle(item)
                                                            if (cues.isEmpty()) {
                                                                Toast.makeText(
                                                                    this@PlayerActivity,
                                                                    "Download del sottotitolo non riuscito: riprova",
                                                                    Toast.LENGTH_LONG
                                                                ).show()
                                                                return@launch
                                                            }
                                                            if (DlnaManager.isDlnaCasting) {
                                                                val srt = SubtitleExtractor.buildSrtFromCues(
                                                                    this@PlayerActivity, cues, subtitleSyncOffsetMs, subtitleStyleHex(subtitleStyle)
                                                                )
                                                                if (srt == null) {
                                                                    Toast.makeText(
                                                                        this@PlayerActivity,
                                                                        "Sottotitolo vuoto o non scrivibile",
                                                                        Toast.LENGTH_LONG
                                                                    ).show()
                                                                } else {
                                                                    val ok = DlnaManager.applyDownloadedSubtitles(
                                                                        srt, "$langName (OpenSubtitles)"
                                                                    )
                                                                    if (ok) {
                                                                        showDlnaSubsDialog = false
                                                                        Toast.makeText(
                                                                            this@PlayerActivity,
                                                                            "Sottotitoli in $langName sulla TV",
                                                                            Toast.LENGTH_SHORT
                                                                        ).show()
                                                                    } else {
                                                                        Toast.makeText(
                                                                            this@PlayerActivity,
                                                                            "Attivazione non riuscita " +
                                                                                "(${DlnaManager.lastDlnaError ?: "riprova"})",
                                                                            Toast.LENGTH_LONG
                                                                        ).show()
                                                                    }
                                                                }
                                                            } else if (CastManager.isCasting) {
                                                                val vtt = SubtitleExtractor.buildVttFromCues(
                                                                    this@PlayerActivity, cues, subtitleSyncOffsetMs
                                                                )
                                                                if (vtt == null) {
                                                                    Toast.makeText(
                                                                        this@PlayerActivity,
                                                                        "Sottotitolo vuoto o non scrivibile",
                                                                        Toast.LENGTH_LONG
                                                                    ).show()
                                                                } else {
                                                                    LocalStreamServer.setVttFile(vtt)
                                                                    val vttUrl = LocalStreamServer.subtitleVttUrl()
                                                                    if (vttUrl == null) {
                                                                        Toast.makeText(
                                                                            this@PlayerActivity,
                                                                            "Server locale non attivo: riavvia la trasmissione",
                                                                            Toast.LENGTH_LONG
                                                                        ).show()
                                                                    } else {
                                                                        CastManager.loadWithSubtitleTrack(
                                                                            vttUrl, "$langName (OpenSubtitles)"
                                                                        )
                                                                        showDlnaSubsDialog = false
                                                                        Toast.makeText(
                                                                            this@PlayerActivity,
                                                                            "Sottotitoli in $langName sul Chromecast",
                                                                            Toast.LENGTH_SHORT
                                                                        ).show()
                                                                    }
                                                                }
                                                            }
                                                        } finally {
                                                            tvSubsApplying = false
                                                        }
                                                    }
                                                },
                                                shape = RoundedCornerShape(12.dp),
                                                color = if (selected) Color(0xFF00E5FF).copy(alpha = 0.2f) else Color(0xFF1E293B),
                                                border = BorderStroke(
                                                    1.dp,
                                                    if (selected) Color(0xFF00E5FF) else Color(0xFF374151)
                                                ),
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                                                ) {
                                                    Column(modifier = Modifier.weight(1f)) {
                                                        Text(
                                                            text = item.title,
                                                            color = Color.White,
                                                            style = MaterialTheme.typography.bodyMedium,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis
                                                        )
                                                        Text(
                                                            text = langName,
                                                            color = Color(0xFF00E5FF),
                                                            style = MaterialTheme.typography.labelSmall
                                                        )
                                                    }
                                                    if (selected) {
                                                        Text(
                                                            text = "attivi",
                                                            color = Color(0xFF00E5FF),
                                                            style = MaterialTheme.typography.labelSmall
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                val anySubsActive = (DlnaManager.isDlnaCasting && DlnaManager.activeSubsLabel != null) ||
                                    (CastManager.isCasting && CastManager.activeSubsLabel != null)
                                if (anySubsActive) {
                                    Surface(
                                        onClick = {
                                            showDlnaSubsDialog = false
                                            coroutineScope.launch {
                                                if (DlnaManager.isDlnaCasting) {
                                                    DlnaManager.applyDownloadedSubtitles(null, null)
                                                } else if (CastManager.isCasting) {
                                                    CastManager.disableSubtitleTrack()
                                                }
                                            }
                                        },
                                        shape = RoundedCornerShape(12.dp),
                                        color = Color(0xFF1E293B),
                                        border = BorderStroke(1.dp, Color(0xFF374151)),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            text = "Spegni sottotitoli",
                                            color = Color.White,
                                            style = MaterialTheme.typography.bodyMedium,
                                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Button(
                                    onClick = { showDlnaSubsDialog = false },
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E293B)),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("Chiudi", color = Color.White)
                                }
                            }
                        }
                    }
                }

                // ============================================================
                // 📺 TRASMISSIONE ATTIVA (v6): la UI resta QUELLA NORMALE del
                // player (come chiesto): la stessa riga controlli -30/Pausa-
                // Play/Stop/+30 e la stessa barra seek, ma i comandi vengono
                // instradati al receiver (CastManager/DlnaManager) invece che
                // ai player locali. Il player locale si mette in pausa appena
                // la trasmissione parte, così il telefono non consuma dati.
                // ============================================================
                if (CastManager.isCasting || DlnaManager.isDlnaCasting) {
                    // Paused una volta sola all'inizio della trasmissione
                    LaunchedEffect(Unit) {
                        if (useExoPlayer == true) {
                            exoManager.exoPlayer?.pause()
                        } else {
                            vlcManager.mediaPlayer?.pause()
                        }
                    }
                    // v6: polling dello stato remoto ogni secondo: aggiorna
                    // isRemotePlaying/remotePositionMs/remoteDurationMs, che la
                    // riga controlli e la barra seek (visibili con showControls)
                    // leggono a ogni recomposition. Il polling del solo timer dei
                    // controlli (500ms) NON bastava quando i controlli sono nascosti.
                    LaunchedEffect(DlnaManager.isDlnaCasting) {
                        if (!DlnaManager.isDlnaCasting) {
                            while (true) {
                                CastManager.pollRemoteState()
                                kotlinx.coroutines.delay(1000)
                            }
                        }
                        // DLNA: DlnaManager ha già il suo poller interno
                    }
                }
            }
        }
    }

    companion object {
        const val EXTRA_STREAM_URL = "extra_stream_url"
        const val EXTRA_CHANNEL_NAME = "extra_channel_name"
        const val EXTRA_USER_AGENT = "extra_user_agent"
        const val EXTRA_POSTER_URL = "extra_poster_url"   // locandina/logo: mostrata in UI e inviata al Chromecast
    }
}