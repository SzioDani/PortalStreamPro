package com.portalstream.app.cast

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import java.io.File
import java.net.ServerSocket

/**
 * Traccia sottotitoli rilevata dentro il file (sonda MediaExtractor).
 */
data class SubTrackInfo(
    val index: Int,          // indice della traccia nel contenitore
    val mime: String?,       // application/x-subrip, text/vtt, application/x-ssa...
    val language: String?,   // "ita", "eng"...
    val extractable: Boolean // true = estraibile in .srt (solo SubRip)
) {
    val label: String
        get() {
            val lang = when (language?.lowercase(java.util.Locale.ROOT)) {
                "ita", "it", "italiano" -> "Italiano"
                "eng", "en", "english" -> "Inglese"
                null, "" -> "Lingua sconosciuta"
                else -> language!!.uppercase(java.util.Locale.ROOT)
            }
            val fmt = when {
                mime?.contains("subrip", ignoreCase = true) == true -> "SRT"
                mime?.contains("vtt", ignoreCase = true) == true -> "WebVTT"
                mime?.contains("ssa", ignoreCase = true) == true ||
                    mime?.contains("ass", ignoreCase = true) == true -> "SSA/ASS"
                mime?.contains("ttml", ignoreCase = true) == true -> "TTML"
                else -> mime ?: "?"
            }
            return "$lang ($fmt)"
        }
}

/**
 * Risultato della sonda codec di un file (MediaExtractor): codec video/audio,
 * durata, risoluzione e tracce sottotitoli — TUTTO letto solo dagli header
 * (costo: millisecondi, nessuna decodifica).
 */
data class MediaProbeInfo(
    val videoMime: String?,   // "video/avc" (H.264), "video/hevc", "video/mp4v-ES"...
    val width: Int,
    val height: Int,
    val audioMime: String?,   // "audio/mp4a-latm" (AAC), "audio/ac3", "audio/eac3", "audio/vnd.dts"...
    val avcProfile: Int,      // per AVC: 66=Baseline, 77=Main, 100=High
    val durationMs: Long,     // durata del contenuto (0 se sconosciuta)
    val subtitleTracks: List<SubTrackInfo>
)

/**
 * Sonda dei codec con MediaExtractor (nessuna decodifica, solo header).
 */
object MediaProbe {

    fun probe(context: Context, url: String): MediaProbeInfo? {
        if (url.startsWith("http://") || url.startsWith("https://") || url.startsWith("rt")) return null
        val extractor = MediaExtractor()
        var pfd: ParcelFileDescriptor? = null
        try {
            when {
                url.startsWith("content://") -> {
                    // Come fa VlcPlayerManager: per i content:// serve il FileDescriptor
                    val fd = context.contentResolver.openFileDescriptor(Uri.parse(url), "r")
                        ?.also { pfd = it }?.fileDescriptor
                        ?: return null
                    extractor.setDataSource(fd)
                }
                url.startsWith("file://") -> extractor.setDataSource(context, Uri.parse(url), null)
                else -> extractor.setDataSource(url)
            }
            var videoMime: String? = null
            var audioMime: String? = null
            var width = 0
            var height = 0
            var profile = -1
            var durationMs = 0L
            val subs = ArrayList<SubTrackInfo>()
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                when {
                    mime.startsWith("video/") && videoMime == null -> {
                        videoMime = mime
                        width = try { fmt.getInteger(MediaFormat.KEY_WIDTH) } catch (_: Exception) { 0 }
                        height = try { fmt.getInteger(MediaFormat.KEY_HEIGHT) } catch (_: Exception) { 0 }
                        profile = try { fmt.getInteger(MediaFormat.KEY_PROFILE) } catch (_: Exception) { -1 }
                        // KEY_DURATION è in MICROsecondi
                        durationMs = try { fmt.getLong(MediaFormat.KEY_DURATION) / 1000L } catch (_: Exception) { 0L }
                    }
                    mime.startsWith("audio/") && audioMime == null -> {
                        audioMime = mime
                        if (durationMs <= 0) {
                            durationMs = try { fmt.getLong(MediaFormat.KEY_DURATION) / 1000L } catch (_: Exception) { 0L }
                        }
                    }
                    mime.startsWith("application/") || mime.startsWith("text/") -> {
                        // possibile traccia sottotitoli: SubRip è l'unica estraibile in .srt
                        val lang = try { fmt.getString(MediaFormat.KEY_LANGUAGE) } catch (_: Exception) { null }
                        subs.add(
                            SubTrackInfo(
                                index = i,
                                mime = mime,
                                language = lang,
                                extractable = mime.equals("application/x-subrip", ignoreCase = true)
                            )
                        )
                    }
                }
            }
            if (videoMime == null && audioMime == null && subs.isEmpty()) return null
            return MediaProbeInfo(videoMime, width, height, audioMime, profile, durationMs, subs)
        } catch (e: Exception) {
            Log.w("MediaProbe", "probe($url): ${e.message}")
            return null
        } finally {
            try { extractor.release() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
        }
    }

    /**
     * Codec video che OGNI Chromecast e ogni Smart TV DLNA digeriscono:
     * H.264 (AVC). È l'unico che si può trasmettere DIRETTO ovunque senza
     * conversione (documentazione Google Cast: 1a/2a gen = solo H.264 e VP8).
     */
    fun isCastSafeCodec(videoMime: String?): Boolean = when (videoMime) {
        "video/avc", "video/x-vnd.on2.vp8" -> true
        else -> false   // hevc, mpeg2, mp4v-es, vp9, av01...
    }
}

/** Cosa sta facendo il motore di conversione. */
enum class TranscodeMode {
    /** Ricodifica video in H.264 + AAC dentro MPEG-TS (per codec non supportati). */
    TRANSCODE,
    /** Remux senza ricodifica (vcodec=copy): cambia solo il contenitore in TS,
     *  video e audio restano IDENTICI (zero carico CPU) e i SOTTOTITOLI
     *  muxati vengono eliminati dal flusso. */
    REMUX
}

/**
 * MOTORE DI CONVERSIONE/REMUX IN TEMPO REALE (stile BubbleUPnP), basato su
 * libVLC già dentro l'app. Due modalità:
 *
 *  - TRANSCODE (Chromecast con HEVC, NetCast con HEVC...):
 *    catena verificata sui sorgenti VLC (modules/stream_out/transcode.c,
 *    modules/codec/x264.c): le opzioni dell'encoder x264 si chiamano
 *    "sout-x264-preset" / "sout-x264-tune" — nel v8 usavo "--x264-preset"
 *    (prefisso ERRATO, opzione ignorata) e x264 girava col preset "medium",
 *    lentissimo: il video non arrivava MAI al receiver e si sentiva solo
 *    l'audio. v9: preset applicato DAVVERO + fps=25 (attiva il master sync
 *    del transcode, che scarta i frame in ritardo invece di accumularli) +
 *    decode HARDWARE senza direct rendering (la GPU decodifica l'HEVC, la
 *    CPU resta libera per x264).
 *
 *  - REMUX (file H.264 con sottotitoli muxati, o TV che rifiutano il
 *    contenitore MKV): :sout=#transcode{vcodec=copy,acodec=copy}:http{mux=ts}
 *    — nel modulo transcode i flussi non configurati (i sottotitoli, senza
 *    scodec) vengono SCARTATI: la TV riceve un MPEG-TS pulito senza
 *    sottotitoli e non può attivarli da sola. Se l'audio è DTS/EAC3/TrueHD
 *    (che molte TV vecchie non decodificano) viene ricodificato solo l'audio
 *    in AAC (costo CPU minimo). Se serve, il flusso riparte da un punto
 *    preciso con :start-time (usato dal seek e dal toggle sottotitoli).
 */
object CastTranscoder {

    private const val TAG = "CastTranscoder"

    private var libVLC: LibVLC? = null
    private var player: MediaPlayer? = null
    private var media: Media? = null
    private var pfd: ParcelFileDescriptor? = null

    private var activeMode: TranscodeMode? = null
    private var activeSourceUrl: String? = null
    private var activeContext: Context? = null
    private var activeStartSeconds: Double = 0.0
    private var activeScaleNeeded: Boolean = false
    private var activeAudioToAac: Boolean = false
    private var outPort: Int = 0
    private var outPath: String = "stream.ts"

    var isTranscoding by mutableStateOf(false)
        private set
    var lastError by mutableStateOf<String?>(null)
        private set
    var streamUrl by mutableStateOf<String?>(null)
        private set

    /**
     * Avvia la conversione/remux di [sourceUrl] e ritorna l'URL locale
     * (MPEG-TS via HTTP) da passare al receiver, oppure null (errore salvata
     * in [lastError]).
     *
     * @param startSeconds punto di inizio (seek durante il remux/transcode)
     */
    @Synchronized
    fun start(
        context: Context,
        sourceUrl: String,
        mode: TranscodeMode,
        startSeconds: Double = 0.0
    ): String? {
        stopLocked()
        val appCtx = context.applicationContext
        val ip = LocalStreamServer.getLocalIpAddress() ?: run {
            lastError = "nessuna rete locale (collega il telefono al WiFi della TV)"
            return null
        }
        val probe = try {
            MediaProbe.probe(appCtx, sourceUrl)
        } catch (_: Exception) { null }
        val port = findFreePort() ?: run {
            lastError = "nessuna porta libera per il flusso convertito"
            return null
        }
        lastError = null
        // Le opzioni dell'encoder x264 sono "sout-x264-*" (modules/codec/x264.c:
        // #define SOUT_CFG_PREFIX "sout-x264-"): con questo prefisso il preset
        // ultrafast viene applicato DAVVERO (nel v8 "--x264-preset" era ignorato).
        val options = ArrayList<String>().apply {
            add("--no-spu")
            add("--no-osd")
            if (mode == TranscodeMode.TRANSCODE) {
                add("--sout-x264-preset=ultrafast")
                add("--sout-x264-tune=zerolatency")
                add("--sout-x264-keyint=30")
                add("--sout-x264-min-keyint=15")
                add("--sout-x264-profile=main")
                add("--sout-mux-caching=1500")
            }
        }
        libVLC = try {
            LibVLC(appCtx, options)
        } catch (e: Exception) {
            lastError = "impossibile avviare il motore di conversione (${e.message})"
            return null
        }
        val vlc = libVLC ?: return null
        try {
            media = if (sourceUrl.startsWith("content://")) {
                val fd = appCtx.contentResolver.openFileDescriptor(Uri.parse(sourceUrl), "r")
                    ?.also { pfd = it }?.fileDescriptor
                    ?: run {
                        lastError = "impossibile aprire il file da convertire"
                        stopLocked()
                        return null
                    }
                Media(vlc, fd)
            } else if (sourceUrl.startsWith("/")) {
                Media(vlc, Uri.fromFile(File(sourceUrl)))
            } else {
                Media(vlc, Uri.parse(sourceUrl))
            }
        } catch (e: Exception) {
            lastError = "impossibile aprire la sorgente (${e.message})"
            stopLocked()
            return null
        }
        val isLocal = sourceUrl.startsWith("content://") || sourceUrl.startsWith("/") ||
            sourceUrl.startsWith("file:")
        activeScaleNeeded = mode == TranscodeMode.TRANSCODE &&
            probe != null && probe.width > 1280 && probe.width > 0
        activeAudioToAac = mode == TranscodeMode.REMUX && isAudioNeedingTranscode(probe?.audioMime)
        media?.apply {
            // In TRANSCODE su Android serve decodifica software per passare i frame a x264;
            // in REMUX (vcodec=copy) non c'è decodifica video.
            setHWDecoderEnabled(false, false)
            if (isLocal) {
                addOption(":file-caching=1500")
                addOption(":demux=avformat")
                addOption(":avi-index=2")
            } else {
                addOption(":network-caching=3000")
            }
            addOption(":no-spu")
            addOption(":audio-language=it,ita,italiano,en,eng,und")
            if (startSeconds > 0) addOption(":start-time=$startSeconds")
            addOption(soutChain(mode, port, probe))
        }
        player = MediaPlayer(vlc)
        player?.setEventListener { event ->
            when (event.type) {
                MediaPlayer.Event.EncounteredError -> {
                    Log.w(TAG, "Errore durante la conversione in tempo reale")
                    lastError = "il motore non è riuscito a convertire questo contenuto"
                    isTranscoding = false
                }
            }
        }
        player?.media = media
        player?.play()
        activeMode = mode
        activeSourceUrl = sourceUrl
        activeContext = appCtx
        activeStartSeconds = startSeconds
        outPort = port
        outPath = if (mode == TranscodeMode.TRANSCODE) "stream.ts" else "video.ts"
        isTranscoding = true
        val url = "http://$ip:$port/$outPath"
        streamUrl = url
        Log.i(TAG, "${mode.name} avviato → $url (codec=${probe?.videoMime ?: "?"}, audio=${probe?.audioMime ?: "?"}, start=${startSeconds}s)")
        return url
    }

    /**
     * Riavvia il flusso corrente da [startSeconds] (seek dei flussi convertiti
     * e toggle sottotitoli): stesso contenuto, stessa porta, stesso URL.
     */
    @Synchronized
    fun restart(startSeconds: Double): String? {
        val ctx = activeContext
        val src = activeSourceUrl
        val mode = activeMode
        if (ctx == null || src == null || mode == null) return null
        return start(ctx, src, mode, startSeconds)
    }

    /** La modalità correntemente attiva (o null). */
    fun currentMode(): TranscodeMode? = activeMode

    /** L'audio DTS/EAC3/TrueHD non viene decodificato dalle TV più vecchie
     *  (NetCast 4.0 in primis): nel remux lo si ricodifica in AAC. */
    private fun isAudioNeedingTranscode(audioMime: String?): Boolean = when (audioMime) {
        "audio/vnd.dts", "audio/dts", "audio/eac3", "audio/truehd" -> true
        else -> false
    }

    /**
     * Catena di conversione/remux (sintassi verificata sui sorgenti VLC):
     *  TRANSCODE: transcode{vcodec=h264,vb=1500[,width,height][,fps=25],
     *                        acodec=mp4a,ab=160,channels=2,samplerate=48000}
     *             → fps=25 attiva il master sync (scarta i frame in ritardo
     *               invece di accumulare ritardo: senza di lui il video
     *               restava indietro e non si vedeva mai)
     *  REMUX:     transcode{vcodec=copy,acodec=copy|mp4a} — nessuna ricodifica
     *             video, sottotitoli scartati (nessuno scodec configurato)
     */
    private fun soutChain(mode: TranscodeMode, port: Int, probe: MediaProbeInfo?): String {
        val sb = StringBuilder(":sout=#transcode{")
        when (mode) {
            TranscodeMode.TRANSCODE -> {
                sb.append("vcodec=h264,venc=x264,vb=1500")
                if (activeScaleNeeded && probe != null) {
                    val scaled = (probe.height * 1280.0 / probe.width).toInt().coerceAtLeast(2)
                    val even = if (scaled % 2 == 0) scaled else scaled + 1
                    sb.append(",width=1280,height=").append(even)
                }
                sb.append(",fps=25")
                sb.append(",acodec=mp4a,ab=160,channels=2,samplerate=48000")
            }
            TranscodeMode.REMUX -> {
                sb.append("vcodec=copy,acodec=")
                    .append(if (activeAudioToAac) "mp4a,ab=192,channels=2,samplerate=48000" else "copy")
            }
        }
        val path = if (mode == TranscodeMode.TRANSCODE) "stream.ts" else "video.ts"
        sb.append("}:http{mux=ts,dst=0.0.0.0:").append(port).append('/').append(path).append('}')
        return sb.toString()
    }
    /** Cerca una porta libera nella 8210-8249 (verifica con bind reale). */
    private fun findFreePort(): Int? {
        for (p in 8210 until 8250) {
            var sock: ServerSocket? = null
            try {
                sock = ServerSocket(p)
                return p
            } catch (_: Exception) {
            } finally {
                try { sock?.close() } catch (_: Exception) {}
            }
        }
        return null
    }

    /** Ferma la conversione e rilascia tutto (chiamata da endSession/release). */
    @Synchronized
    fun stop() {
        stopLocked()
    }

    private fun stopLocked() {
        try { player?.setEventListener(null) } catch (_: Exception) {}
        try { player?.stop() } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
        try { media?.release() } catch (_: Exception) {}
        try { libVLC?.release() } catch (_: Exception) {}
        player = null
        media = null
        libVLC = null
        try { pfd?.close() } catch (_: Exception) {}
        pfd = null
        isTranscoding = false
        streamUrl = null
        activeMode = null
        activeSourceUrl = null
        activeContext = null
        activeStartSeconds = 0.0
    }
}
