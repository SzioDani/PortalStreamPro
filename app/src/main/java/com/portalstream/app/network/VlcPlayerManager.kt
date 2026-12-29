package com.portalstream.app.network

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.ViewGroup
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.File
import java.io.FileInputStream
import java.io.IOException

class VlcPlayerManager(private val context: Context) {

    var libVLC: LibVLC? = null
        private set
    var mediaPlayer: MediaPlayer? = null
        private set

    private var currentTorrentMode: Boolean? = null

    // FileDescriptor del file locale content:// correntemente aperto (va chiuso
    // quando il media viene rilasciato per non leakare fd).
    private var currentPfd: ParcelFileDescriptor? = null

    // Layout video attualmente attaccato: serve al retry per riattaccare le viste dopo lo
    // stop (LibVLC 3.x le rilascia -> schermo nero se non si riattaccano).
    private var currentLayout: VLCVideoLayout? = null

    private val initialBufferThreshold = 85f

    fun ensureInitialized(isTorrent: Boolean = false): MediaPlayer {
        if (libVLC != null && mediaPlayer != null && currentTorrentMode == isTorrent) {
            return mediaPlayer!!
        }

        if (currentTorrentMode != null && currentTorrentMode != isTorrent) {
            release()
        }

        val options = ArrayList<String>().apply {
            if (isTorrent) {
                // =========================================================
                // PROFILO LEGGERO E VELOCE PER TORRENT (Sottotitoli delegati a OpenSubtitles)
                // =========================================================
                add("--no-drop-late-frames")
                add("--no-skip-frames")
                add("--file-caching=2500")
                add("--disc-caching=2500")
                add("--no-spu") // Disabilita il motore sottotitoli interno di LibVLC per risparmiare RAM e CPU!
                add("--audio-language=it,ita,italiano,en,eng,und")
                add("--avcodec-fast")
            } else {
                // =========================================================
                // PROFILO ORIGINALE INTATTO PER FLUSSI MAC .TS E IPTV
                // v9: la latenza è configurabile (Impostazioni > Latenza Buffer
                // Live: 1s/3s/8s) — prima era fissa a 8000ms
                // =========================================================
                val latencyMs = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
                    .getInt("live_latency_ms", 8000)
                add("--no-drop-late-frames")
                add("--no-skip-frames")
                add("--rtsp-tcp")
                add("--network-caching=$latencyMs")
                add("--live-caching=$latencyMs")
                add("--disc-caching=$latencyMs")
                add("--file-caching=$latencyMs")
                add("--clock-jitter=-1")
                add("--clock-synchro=0")
                add("--http-reconnect")
                add("--udp-timeout=40000")
                add("--audio-language=it,ita,italiano")
            }
        }

        libVLC = LibVLC(context, options).apply {
            setUserAgent(
                "MAG250",
                "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG250 stbapp ver: 2 rev: 250 Safari/533.3"
            )
        }
        mediaPlayer = MediaPlayer(libVLC)
        currentTorrentMode = isTorrent
        Log.d("PlayerDebug", "LibVLC inizializzato (modalità Torrent=$isTorrent)")
        return mediaPlayer!!
    }

    fun attachAndPrepare(
        layout: VLCVideoLayout,
        streamUrl: String,
        userAgent: String?,
        onBuffering: (Boolean) -> Unit,
        onPlayingState: (Boolean) -> Unit,
        onAudioTracksUpdated: (List<UiAudioTrack>, Int, String) -> Unit,
        onFormatRefreshNeeded: () -> Unit,
        // FIX DIAGNOSI ERRORI: LibVLC non espone il codice HTTP dell'errore; passa null e
        // lascia che l'activity usi checkHttpError solo come fallback diagnostico.
        onError: (httpCode: Int?, errorDescription: String?) -> Unit,
        // FIX LIVE TERMINATO: VLC non emette errore quando lo stream live finisce lato server,
        // solo EndReached. Senza questo callback l'app resterebbe congelata senza riaggancio.
        onEnded: () -> Unit
    ): MediaPlayer {
        val trimmedUrl = streamUrl.trim()
        val lowerUrl = trimmedUrl.lowercase()

        val isLocalFile = isLocalFileUrl(trimmedUrl)

        val mp = ensureInitialized(isTorrent = isLocalFile)
        val vlc = libVLC!!

        // Sottotitoli nativi VLC disabilitati (terzo parametro = false) perché usiamo OpenSubtitles + Compose Overlay
        mp.attachViews(layout, null, false, true)
        currentLayout = layout // ricordato per il retry (riattacco viste dopo stop)

        val isRawMacStream = !isLocalFile && (
                lowerUrl.contains("live.php") ||
                lowerUrl.contains("extension=ts") ||
                lowerUrl.endsWith(".ts")
            )

            if (mp.media != null) {
                mp.stop()
        }
        val media = buildMedia(vlc, trimmedUrl, userAgent)
        mp.media = media
        media.release()
        

        var hasAutoSelectedBestTrack = false

        fun refreshAudio(allowAutoSelect: Boolean) {
            val tracks = mp.audioTracks?.toList() ?: emptyList()
            val validTracks = tracks.filter { it.id != -1 }
            var currentId = mp.audioTrack

            if (allowAutoSelect && validTracks.isNotEmpty() && !hasAutoSelectedBestTrack) {
                hasAutoSelectedBestTrack = true

                val bestTrack = validTracks.firstOrNull { t ->
                    val n = t.name.lowercase()
                    (n.contains("ita") || n.contains("it") || n.contains("main") || n.contains("traccia 1") || n.contains("track 1")) &&
                        !n.contains("oth") && !n.contains("descri")
                } ?: validTracks.firstOrNull { t ->
                    val n = t.name.lowercase()
                    !n.contains("oth") && !n.contains("descri")
                } ?: validTracks.first()

                if (currentId == -1 || validTracks.none { it.id == currentId }) {
                    mp.audioTrack = bestTrack.id
                    currentId = bestTrack.id
                } else if (isLocalFile) {
                    val explicitItalian = validTracks.firstOrNull { t ->
                        val n = t.name.lowercase()
                        (n.contains("ita") || n.contains("italiano")) && !n.contains("oth") && !n.contains("descri")
                    }
                    if (explicitItalian != null && currentId != explicitItalian.id) {
                        mp.audioTrack = explicitItalian.id
                        currentId = explicitItalian.id
                    }
                }
            }

            val mapped = validTracks.map { t ->
                val cleanName = t.name.replace("main - ", "")
                UiAudioTrack(
                    id = t.id,
                    name = cleanName,
                    formattedInfo = formatAudioTrackInfo(mp, tracks, t.id)
                )
            }

            val info = formatAudioTrackInfo(mp, tracks, currentId)
            onAudioTracksUpdated(mapped, currentId, info)
        }

        mp.setEventListener { event ->
            when (event.type) {
                MediaPlayer.Event.Opening -> {
                    Log.d("PlayerDebug", "🎬 [LibVLC Opening] Apertura stream in corso: $trimmedUrl")
                }
                MediaPlayer.Event.EncounteredError -> {
                    Log.e("PlayerDebug", "❌ [LibVLC EncounteredError] Impossibile aprire o decodificare: $trimmedUrl")
                    onBuffering(false)
                    onPlayingState(false)
                    onError(null, null) // LibVLC non espone il codice HTTP: fallback su checkHttpError
                }
                MediaPlayer.Event.Buffering -> {
                    if (isLocalFile) {
                        onBuffering(!mp.isPlaying && event.buffering < 50f)
                    } else {
                        onBuffering(event.buffering < initialBufferThreshold)
                    }
                }
                MediaPlayer.Event.Playing -> {
                    onBuffering(false)
                    onPlayingState(true)
                    layout.post { onFormatRefreshNeeded() }
                    refreshAudio(allowAutoSelect = true)
                }
                MediaPlayer.Event.Vout -> {
                    if (event.voutCount > 0) {
                        if (isLocalFile) onBuffering(false)
                        layout.post { onFormatRefreshNeeded() }
                        refreshAudio(allowAutoSelect = true)
                    }
                }
                MediaPlayer.Event.Paused, MediaPlayer.Event.Stopped -> {
                    onPlayingState(false)
                }
                MediaPlayer.Event.EndReached -> {
                    onPlayingState(false)
                    // Un live NON finisce mai "naturalmente": EndReached = il server ha chiuso.
                    // Notifica l'activity così il watchdog può riagganciare il live.
                    onEnded()
                }
                MediaPlayer.Event.ESAdded -> {
                    if (isLocalFile && mp.isPlaying) {
                        refreshAudio(allowAutoSelect = !hasAutoSelectedBestTrack)
                    }
                }
                MediaPlayer.Event.ESSelected -> {
                    if (mp.isPlaying) {
                        refreshAudio(allowAutoSelect = false)
                    }
                }
            }
        }

        return mp
    }

    /**
     * Svuota la cache, distrugge il media precedente e rinegozia una nuova connessione da zero.
     */
    fun retry(streamUrl: String, userAgent: String?) {
        val mp = mediaPlayer ?: return
        val vlc = libVLC ?: return

        // 1. Ferma la riproduzione attuale. NOTA: su LibVLC 3.x mp.stop() può staccare le
        //    surface (vout=0): senza riattaccare le viste, dopo il retry lo schermo resta NERO.
        mp.stop()

        // 2. FIX SCHERMO NERO: riattacca le viste se il sistema le ha rilasciate con lo stop.
        currentLayout?.let { layout ->
            try {
                mp.attachViews(layout, null, false, true)
            } catch (_: Exception) {
                // viste già attaccate: ignora
            }
        }

        val media = buildMedia(vlc, streamUrl, userAgent)
        mp.media = media
        media.release()

        mp.play()
    }
    private fun buildMedia(vlc: LibVLC, streamUrl: String, userAgent: String?): Media {
        val trimmedUrl = streamUrl.trim()
        val lowerUrl = trimmedUrl.lowercase()

        val isLocal = isLocalFileUrl(trimmedUrl)

        // ---- FILE LOCALE content:// (file manager / MediaStore / SAF) ----
        // LibVLC non apre i content:// come farebbe per http://: l'unico modo
        // affidabile è passare il FileDescriptor del ContentResolver (come fa
        // l'app VLC ufficiale). Il ParcelFileDescriptor resta aperto finché il
        // media vive: lo si chiude in stopAndDetach/release.
        if (isLocal && trimmedUrl.startsWith("content://")) {
            val pfd = try {
                context.contentResolver.openFileDescriptor(Uri.parse(trimmedUrl), "r")
            } catch (e: Exception) {
                throw IOException("Permesso negato sul file locale: ${e.message}", e)
            } ?: throw IOException("Impossibile aprire il file locale (non più disponibile)")
            closeCurrentPfd()
            currentPfd = pfd
            return Media(vlc, pfd.fileDescriptor).apply {
                addLocalFileOptions(lowerUrl)
            }
        }

        // ---- FILE LOCALE file:// o percorso diretto ----
        val mediaUri: Uri = if (isLocal && trimmedUrl.startsWith("/")) {
            Uri.fromFile(File(trimmedUrl))
        } else {
            Uri.parse(trimmedUrl)
        }

        return Media(vlc, mediaUri).apply {
            if (isLocal) {
                addLocalFileOptions(lowerUrl)
            } else {
                setHWDecoderEnabled(true, true)
                val hasOneTimeToken = lowerUrl.contains("play_token=") || lowerUrl.contains("token=")
                if (!hasOneTimeToken) {
                    addOption(":http-reconnect")
                }
                // v9: latenza live configurabile (default 3000 come prima)
                val latencyMs = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
                    .getInt("live_latency_ms", 3000)
                addOption(":network-caching=$latencyMs")
                addOption(":live-caching=$latencyMs")
                addOption(":audio-language=it,ita,italiano")
                // v9: deinterlaccia on/off per i canali 1080i (Impostazioni)
                if (context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
                    .getBoolean("deinterlace", false)) {
                    addOption(":deinterlace=1")
                    addOption(":deinterlace-mode=yadif")
                }

                val isRawMacStream = (lowerUrl.contains("live.php") ||
                    lowerUrl.contains("extension=ts") ||
                    lowerUrl.endsWith(".ts")) && !hasOneTimeToken

                if (isRawMacStream) {
                    addOption(":http-continuous")
                    addOption(":clock-jitter=0")
                }

                val effectiveUserAgent = if (!userAgent.isNullOrBlank()) {
                    userAgent.trim()
                } else {
                    "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG250 stbapp ver: 2 rev: 250 Safari/533.3"
                }
                addOption(":http-user-agent=$effectiveUserAgent")
            }
        }
    }

    /**
     * Opzioni per i file locali (mkv/avi/mp4/torrent .part): profilo collaudato
     * dell'app UltimateMule. :demux=avformat + :avi-index=2 permettono di aprire
     * anche AVI con indice corrotto e MKV con tracce multiple; :no-spu spegne
     * il motore sottotitoli interno (risparmio RAM); l'audio italiano ha la
     * priorità ma senza escludere le altre lingue.
     */
    private fun Media.addLocalFileOptions(lowerUrl: String) {
        setHWDecoderEnabled(true, false)
        addOption(":file-caching=2500")
        addOption(":no-spu")
        addOption(":audio-language=it,ita,italiano,en,eng,und")
        // File .part (download in corso) o AVI: forza il demuxer libavformat e
        // ricostruzione indice, come nell'app di riferimento.
        if (lowerUrl.endsWith(".part") || lowerUrl.endsWith(".avi") || lowerUrl.contains("/temp/")) {
            addOption(":demux=avformat")
            addOption(":avi-index=2")
        }
    }

    /**
     * Riconosce TUTTI i file locali: percorsi diretti, file://, content:// (file
     * manager moderni) e i file temporanei del motore torrent. Prima qui c'era
     * solo "startsWith(/)" e "file://": i content:// dei file manager finivano
     // nel ramo rete (opzioni HTTP, user-agent del portale) e il file non partiva.
     */
    private fun isLocalFileUrl(url: String): Boolean {
        val lower = url.lowercase()
        return url.startsWith("/") || url.startsWith("file://") ||
            url.startsWith("content://") || lower.contains("torrent_stream")
    }

    private fun closeCurrentPfd() {
        try { currentPfd?.close() } catch (_: Exception) {}
        currentPfd = null
    }
    
    fun applyAspectRatioAndScale(
        vlcLayout: VLCVideoLayout?,
        aspectRatio: String?,
        scale: Float
    ) {
        val mp = mediaPlayer ?: return

        vlcLayout?.let { layout ->
            layout.clipChildren = false
            layout.clipToPadding = false
            (layout.parent as? ViewGroup)?.let { parent ->
                parent.clipChildren = false
                parent.clipToPadding = false
            }
        }

        val isZoomOrFill = scale > 0f || aspectRatio?.startsWith("ZOOM") == true || aspectRatio == "FILL"

        // 1. Formati standard e cinematografici (Originale, 16:9, 4:3, 21:9, 1.85:1, 2.35:1, 2.39:1)
        if (!isZoomOrFill) {
            vlcLayout?.scaleX = 1f
            vlcLayout?.scaleY = 1f
            mp.scale = 0f
            mp.videoScale = MediaPlayer.ScaleType.SURFACE_BEST_FIT

            // LibVLC in C accetta solo frazioni di numeri interi (NUM:DEN) e ignora i punti decimali!
            val vlcNativeRatio = when (aspectRatio) {
                "1.85:1" -> "185:100"
                "2.35:1" -> "235:100"
                "2.39:1" -> "239:100"
                else -> aspectRatio // "16:9", "4:3", "21:9" o null (Originale)
            }

            mp.aspectRatio = vlcNativeRatio
            vlcLayout?.post {
                vlcLayout.requestLayout()
                vlcLayout.invalidate()
            }
            return
        }

        // 2. Zoom personalizzati (ZOOM110..ZOOM135 e FILL)
        mp.scale = 0f
        mp.videoScale = MediaPlayer.ScaleType.SURFACE_BEST_FIT
        mp.aspectRatio = null // Lasciamo gestire al layout via scaleX/scaleY

        val zoomLati = when (aspectRatio) {
            "ZOOM110" -> 1.06f
            "ZOOM120" -> 1.12f
            "ZOOM125" -> 1.16f
            "ZOOM130" -> 1.20f
            "ZOOM135" -> 1.24f
            "FILL"    -> 1.28f
            else -> when (scale) {
                1.10f -> 1.06f
                1.20f -> 1.12f
                1.25f -> 1.16f
                1.30f -> 1.20f
                1.35f -> 1.24f
                1.45f -> 1.28f
                else  -> 1.0f
            }
        }

        val zoomAltoBasso = when (aspectRatio) {
            "ZOOM110" -> 0.90f
            "ZOOM120" -> 0.94f
            "ZOOM125" -> 0.98f
            "ZOOM130" -> 1.00f
            "ZOOM135" -> 1.02f
            "FILL"    -> 1.04f
            else -> when (scale) {
                1.10f -> 0.90f
                1.20f -> 0.94f
                1.25f -> 0.98f
                1.30f -> 1.00f
                1.35f -> 1.02f
                1.45f -> 1.04f
                else  -> 0.85f
            }
        }

        vlcLayout?.scaleX = zoomLati
        vlcLayout?.scaleY = zoomAltoBasso
        vlcLayout?.post {
            vlcLayout.requestLayout()
            vlcLayout.invalidate()
        }
    }

    private fun formatAudioTrackInfo(
        mp: MediaPlayer,
        tracks: List<MediaPlayer.TrackDescription>,
        activeId: Int
    ): String {
        if (activeId == -1) {
            val validTracks = tracks.filter { it.id != -1 }
            return if (validTracks.isEmpty()) "Nessun audio" else "Disattivato"
        }

        val selectedTrackDesc = tracks.firstOrNull { it.id == activeId }
        val trackName = (selectedTrackDesc?.name ?: "Traccia $activeId")
            .replace("main - ", "")

        var media: IMedia? = null
        try {
            media = mp.media
            if (media != null) {
                val count = media.trackCount
                for (i in 0 until count) {
                    val t = media.getTrack(i)
                    if (t != null && t.type == IMedia.Track.Type.Audio && t.id == activeId && t is IMedia.AudioTrack) {
                        val codec = when (t.codec?.uppercase()) {
                            "MPGA", "MP2", "MP3" -> "MP2"
                            "A52", "AC3" -> "AC3"
                            "EAC3" -> "EAC3"
                            "DTS" -> "DTS"
                            "AAC", "MP4A" -> "AAC"
                            else -> t.codec?.uppercase()
                        }
                        val channels = when (t.channels) {
                            1 -> "Mono"
                            2 -> "Stereo 2.0"
                            6 -> "5.1"
                            8 -> "7.1"
                            else -> if (t.channels > 0) "${t.channels}ch" else null
                        }
                        val lang = t.language?.takeIf { it.isNotBlank() }?.uppercase()
                        val details = listOfNotNull(lang, codec, channels).joinToString(" • ")
                        if (details.isNotBlank()) {
                            return "$trackName ($details)"
                        }
                    }
                }
            }
        } catch (_: Exception) {
            Log.e("PlayerDebug", "Errore nel parsing audio info")
        } finally {
            media?.release()
        }

        return trackName
    }

    fun selectAudioTrack(trackId: Int) {
        mediaPlayer?.audioTrack = trackId
    }

    fun togglePlayPause() {
        mediaPlayer?.let { if (it.isPlaying) it.pause() else it.play() }
    }

    /**
     * v9 — SINCRONIZZAZIONE SOTTOTITOLI INTERNI (espressa in ms di ANTICIPO
     * rispetto al video; [advanceMs] > 0 = i sottotitoli compaiono PRIMA).
     * libVLC vuole i MICROsecondi col segno OPPOSTO (spu-delay positivo =
     * sottotitoli in ritardo). I sottotitoli dell'overlay OpenSubtitles sono
     * gestiti separatamente dalla UI del player.
     */
    fun applySubtitleDelay(advanceMs: Int) {
        try {
            mediaPlayer?.setSpuDelay(-advanceMs.toLong() * 1000L)
        } catch (e: Exception) {
            Log.w("PlayerDebug", "setSpuDelay non riuscito: ${e.message}")
        }
    }

    fun seekBy(deltaMs: Long) {
        mediaPlayer?.let {
            it.time = (it.time + deltaMs).coerceAtLeast(0L)
        }
    }

    fun stopAndDetach() {
        mediaPlayer?.setEventListener(null)
        mediaPlayer?.stop()
        mediaPlayer?.detachViews()
        closeCurrentPfd()
    }

    fun release() {
        mediaPlayer?.release()
        libVLC?.release()
        mediaPlayer = null
        libVLC = null
        currentTorrentMode = null
        closeCurrentPfd()
    }
}
