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

data class SubTrackInfo(
    val index: Int,
    val mime: String?,
    val language: String?,
    val extractable: Boolean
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

data class MediaProbeInfo(
    val videoMime: String?,
    val width: Int,
    val height: Int,
    val audioMime: String?,
    val avcProfile: Int,
    val durationMs: Long,
    val subtitleTracks: List<SubTrackInfo>,
    val preferredAudioOrder: Int = 0
)

object MediaProbe {

    fun probe(context: Context, url: String): MediaProbeInfo? {
        if (url.startsWith("http://") || url.startsWith("https://") || url.startsWith("rt")) return null
        val extractor = MediaExtractor()
        var pfd: ParcelFileDescriptor? = null
        try {
            when {
                url.startsWith("content://") -> {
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
            var audioCount = 0
            var italianAudioOrder = 0
            var foundItalian = false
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
                        durationMs = try { fmt.getLong(MediaFormat.KEY_DURATION) / 1000L } catch (_: Exception) { 0L }
                    }
                    mime.startsWith("audio/") -> {
                        val lang = try {
                            fmt.getString(MediaFormat.KEY_LANGUAGE)?.lowercase(java.util.Locale.ROOT)
                        } catch (_: Exception) { null }
                        if (!foundItalian && (lang == "it" || lang == "ita" || lang == "italiano")) {
                            italianAudioOrder = audioCount
                            foundItalian = true
                        }
                        if (audioMime == null) {
                            audioMime = mime
                        }
                        if (durationMs <= 0) {
                            durationMs = try { fmt.getLong(MediaFormat.KEY_DURATION) / 1000L } catch (_: Exception) { 0L }
                        }
                        audioCount++
                    }
                    mime.startsWith("application/") || mime.startsWith("text/") -> {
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
            return MediaProbeInfo(
                videoMime = videoMime,
                width = width,
                height = height,
                audioMime = audioMime,
                avcProfile = profile,
                durationMs = durationMs,
                subtitleTracks = subs,
                preferredAudioOrder = italianAudioOrder
            )
        } catch (e: Exception) {
            Log.w("MediaProbe", "probe($url): ${e.message}")
            return null
        } finally {
            try { extractor.release() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
        }
    }

    fun isCastSafeCodec(videoMime: String?): Boolean = when (videoMime) {
        "video/avc", "video/x-vnd.on2.vp8" -> true
        else -> false
    }
}

enum class TranscodeMode {
    TRANSCODE,
    REMUX
}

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
    // v11: durata REALE del contenuto in conversione (dalla sonda): serve al
    // LocalStreamServer per rispondere alle richieste TimeSeekRange.dlna.org
    // delle TV ("npt=X-Y/Z") senza dover rilanciare la sonda per ogni seek.
    private var activeDurationMs: Long = 0L
    private var activeScaleNeeded: Boolean = false
    private var activeAudioToAac: Boolean = false
    // v10 FIX: restart() deve ricordare SE la sessione era HLS (Chromecast) o
    // TS via proxy (DLNA): finora il flag si perdeva e un seek su una sessione
    // Chromecast transcodificata ricadeva nella catena TS per DLNA, con il
    // receiver che si trovava davanti un flusso del tipo sbagliato.
    private var activeForChromecast: Boolean = false
    private var outPort: Int = 0
    private var outPath: String = "stream.ts"

    var isTranscoding by mutableStateOf(false)
        private set
    var lastError by mutableStateOf<String?>(null)
        private set
    var streamUrl by mutableStateOf<String?>(null)
        private set

    @Synchronized
    fun start(
        context: Context,
        sourceUrl: String,
        mode: TranscodeMode,
        startSeconds: Double = 0.0,
        forChromecast: Boolean = false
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
        val options = ArrayList<String>().apply {
            add("--no-spu")
            add("--no-osd")
            add("--no-sout-all")
            add("--audio-language=ita,it,italiano")
            if (mode == TranscodeMode.TRANSCODE) {
                // v11: ultrafast+zerolatency restano (il telefono deve convertire
                // in tempo reale), ma vb 2500 (era 1800: troppo infangato sui
                // TV grandi) e vbv 3000 (era 2000: strozzava il flusso).
                add("--sout-x264-preset=ultrafast")
                add("--sout-x264-tune=zerolatency")
                add("--sout-x264-keyint=48")
                add("--sout-x264-min-keyint=24")
                add("--sout-x264-profile=baseline")
                add("--sout-x264-vbv-maxrate=3000")
                add("--sout-x264-vbv-bufsize=3000")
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
            probe != null && probe.width > 960 && probe.width > 0
        activeAudioToAac = mode == TranscodeMode.REMUX && isAudioNeedingTranscode(probe?.audioMime)
        val audioIdx = probe?.preferredAudioOrder ?: 0

        val hlsDir = File(appCtx.cacheDir, "cast_hls").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }

        media?.apply {
            // v11 FIX TRANSCODIFICA: decodifica SOFTWARE per la conversione.
            // Con setHWDecoderEnabled(true) MediaCodec entra nella pipeline di
            // transcode e su molti telefonini muore senza rumore proprio sui
            // file HEVC (è il caso "solo l'H264 andava"): decodificare in
            // software è più lento ma affidabile, e x264 ultrafast a 960px
            // assorbe la differenza su qualunque telefono degli ultimi anni.
            setHWDecoderEnabled(false, false)
            if (isLocal) {
                addOption(":file-caching=2000")
                addOption(":demux=avformat")
                addOption(":avi-index=2")
            } else {
                addOption(":network-caching=3000")
            }
            addOption(":no-spu")
            addOption(":no-sout-all")
            addOption(":audio-language=ita,it,italiano")
            addOption(":audio-track=$audioIdx")
            if (startSeconds > 0) addOption(":start-time=$startSeconds")
            addOption(soutChain(mode, ip, port, probe, forChromecast, hlsDir))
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
        activeDurationMs = probe?.durationMs ?: 0L
        activeForChromecast = forChromecast
        outPort = port
        isTranscoding = true

        // v11 FIX TRANSCODIFICA (il problema "sull'unico file H264 che va, gli
        // altri no"): PRIMA di consegnare l'URL al Chromecast o al proxy DLNA si
        // verifica che la pipeline giri DAVVERO. La v10 dava per buono un URL
        // dopo 2,5-4 s di attesa anche se VLC era morto sul nascere (HEVC):
        // il receiver riceveva un 404 sul file .m3u8 e la TV un flusso vuoto,
        // senza NESSUN errore mostrato all'utente. Ora:
        //  - VLC morto (EncounteredError) → errore immediato, niente URL morto;
        //  - VLC che non parte mai (file illeggibile/codec impossibile) → dopo
        //    9 s l'errore "la conversione non parte", con fallback gestiti dai
        //    chiamanti (startDlnaSmart / dialog "risky" del Cast).
        if (!waitForPipelineMoving(9000L)) {
            val err = lastError ?: "la conversione non sta producendo dati"
            Log.w(TAG, "Pipeline non avviata: $err")
            stopLocked()
            return null
        }

        if (forChromecast) {
            val m3u8File = File(hlsDir, "stream.m3u8")
            // v11: la playlist DEVE esistere prima di servirla: prima si aspettava
            // 4 s e poi si consegnava l'URL comunque → 404 silenzioso al receiver.
            waitForFileReady(m3u8File, 8000L)
            if (!m3u8File.exists() || m3u8File.length() <= 30L) {
                lastError = "il flusso HLS non è stato creato in tempo"
                Log.w(TAG, "m3u8 assente dopo l'attesa: conversione non consegnata")
                stopLocked()
                return null
            }
            val publicUrl = LocalStreamServer.serveHlsFolder(hlsDir, "stream.m3u8")
            streamUrl = publicUrl
            Log.i(TAG, "TRANSCODE HLS avviato per Chromecast → $publicUrl")
            return publicUrl
        } else {
            waitForPortReady(ip, port, 2500L)
            outPath = if (mode == TranscodeMode.TRANSCODE) "stream.ts" else "video.ts"
            val internalUrl = "http://$ip:$port/$outPath"
            val publicUrl = LocalStreamServer.proxyTranscode(internalUrl, outPath)
            streamUrl = publicUrl
            Log.i(TAG, "${mode.name} DLNA avviato via proxy → $publicUrl")
            return publicUrl
        }
    }

    private fun waitForFileReady(file: File, timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (file.exists() && file.length() > 30L) return
            try { Thread.sleep(150) } catch (_: Exception) { return }
        }
    }

    /**
     * v11 — Verifica che la pipeline VLC stia davvero girando prima di
     * consegnare l'URL al receiver/TV. Due modalità di morte silenziosa:
     *  - VLC emette EncounteredError subito (decoder mancante, file rotto,
     *    decodifica hw incompatibile): il listener azzera [isTranscoding]
     *    → qui si torna false SUBITO, senza aspettare il timeout;
     *  - VLC non esce mai dallo stato di apertura (rema fermo senza "suonare"):
     *    dopo [timeoutMs] si arrende anche lui.
     * Un VLC in stato "playing" sta spingendo byte nel sout: sufficiente.
     * (getTime() durante il sout non è affidabile su tutte le build: NON lo
     * usiamo come condizione, per non bocciare conversioni in realtà buone.)
     */
    private fun waitForPipelineMoving(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!isTranscoding) {
                if (lastError == null) lastError = "il motore di conversione si è fermato"
                return false
            }
            val p = player ?: return false
            val playing = try { p.isPlaying } catch (_: Exception) { false }
            if (playing) return true
            try { Thread.sleep(200) } catch (_: Exception) { return false }
        }
        if (lastError == null) {
            lastError = "la conversione non parte (file illeggibile o codec troppo pesante per questo telefono)"
        }
        return false
    }

    private fun waitForPortReady(ip: String, port: Int, timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                java.net.Socket().use { s ->
                    s.connect(java.net.InetSocketAddress(ip, port), 150)
                    return
                }
            } catch (_: Exception) {
                try { Thread.sleep(100) } catch (_: Exception) { return }
            }
        }
    }

    @Synchronized
    fun restart(startSeconds: Double): String? {
        val ctx = activeContext
        val src = activeSourceUrl
        val mode = activeMode
        if (ctx == null || src == null || mode == null) return null
        // v10 FIX: preserva il tipo di uscita della sessione in corso (HLS per
        // Chromecast / TS via proxy per DLNA) invece di ripartire sempre in DLNA.
        return start(ctx, src, mode, startSeconds, activeForChromecast)
    }

    fun currentMode(): TranscodeMode? = activeMode

    /** v10: URL della sorgente in conversione (serve a capire se il seek è
     *  possibile: i live del portale non si possono riavvolgere). */
    fun activeSource(): String? = activeSourceUrl

    /** v11: posizione (secondi) da cui è partita la conversione corrente.
     * La usa il LocalStreamServer per decidere se una richiesta
     * TimeSeekRange.dlna.org della TV richiede un riavvio o è già lì. */
    fun activeStartPositionSeconds(): Double = activeStartSeconds

    /** v11: durata in secondi del contenuto locale in conversione (0 se live
     * o sconosciuta): va nell'header TimeSeekRange.dlna.org "npt=X-Y/Z". */
    fun activeDurationSeconds(): Double {
        if (!isActiveSourceLocal()) return 0.0
        return activeDurationMs / 1000.0
    }

    /** v10: true se la sessione transcodificata parte da un file locale
     *  (quindi seek/riavvio a piacere) e non da uno stream live del portale. */
    fun isActiveSourceLocal(): Boolean {
        val src = activeSourceUrl ?: return false
        return src.startsWith("content://") || src.startsWith("file") || src.startsWith("/")
    }

    private fun isAudioNeedingTranscode(audioMime: String?): Boolean = when (audioMime) {
        "audio/vnd.dts", "audio/dts", "audio/eac3", "audio/truehd" -> true
        else -> false
    }

    private fun soutChain(
        mode: TranscodeMode,
        ip: String,
        port: Int,
        probe: MediaProbeInfo?,
        forChromecast: Boolean,
        hlsDir: File
    ): String {
        val sb = StringBuilder(":sout=#transcode{")
        when (mode) {
            TranscodeMode.TRANSCODE -> {
                sb.append("vcodec=h264,vb=2500")
                if (activeScaleNeeded && probe != null) {
                    val scaled = (probe.height * 960.0 / probe.width).toInt().coerceAtLeast(2)
                    val even = if (scaled % 2 == 0) scaled else scaled + 1
                    sb.append(",width=960,height=").append(even)
                }
                // v11: RIMOSSO ",fps=24" — forzare 24 fps su contenuti 23,976
                // (praticamente tutti i film) allungava i PTS video rispetto
                // all'audio e produceva un desync che cresceva col durare del
                // film (~7 s su 2 ore). VLC mantiene l'fps della sorgente.
                sb.append(",acodec=mp4a,ab=192,channels=2,samplerate=48000")
            }
            TranscodeMode.REMUX -> {
                sb.append("vcodec=copy,acodec=")
                    .append(if (activeAudioToAac) "mp4a,ab=192,channels=2,samplerate=48000" else "copy")
            }
        }
        if (forChromecast) {
            val m3u8Path = File(hlsDir, "stream.m3u8").absolutePath
            val segPattern = File(hlsDir, "seg-######.ts").absolutePath
            sb.append("}:std{access=livehttp{seglen=3,delsegs=true,numsegs=5,index=")
                .append(m3u8Path)
                .append(",index-url=seg-######.ts},mux=ts{use-key-frames},dst=")
                .append(segPattern)
                .append('}')
        } else {
            val path = if (mode == TranscodeMode.TRANSCODE) "stream.ts" else "video.ts"
            sb.append("}:http{mux=ts,dst=").append(ip).append(':').append(port).append('/').append(path).append('}')
        }
        return sb.toString()
    }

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
        activeDurationMs = 0L
        activeForChromecast = false
        activeScaleNeeded = false
        activeAudioToAac = false
    }
}
