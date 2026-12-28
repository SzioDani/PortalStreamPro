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
 * Risultato della sonda codec di un file (MediaExtractor): dice QUALI codec
 * contiene realmente il video, prima di trasmetterlo.
 */
data class MediaProbeInfo(
    val videoMime: String?,   // "video/avc" (H.264), "video/hevc", "video/mp4v-ES", "video/x-vnd.on2.vp9"...
    val width: Int,
    val height: Int,
    val audioMime: String?,   // "audio/mp4a-latm" (AAC), "audio/ac3", "audio/eac3"...
    val avcProfile: Int       // per AVC: 66=Baseline, 77=Main, 100=High
)

/**
 * Sonda dei codec con MediaExtractor: legge solo gli header del file
 * (costo: pochi millisecondi, niente decodifica).
 */
object MediaProbe {

    fun probe(context: Context, url: String): MediaProbeInfo? {
        if (url.startsWith("http://") || url.startsWith("https://") || url.startsWith("rt")) return null
        val extractor = MediaExtractor()
        var pfd: ParcelFileDescriptor? = null
        try {
            if (url.startsWith("content://")) {
                // Come fa VlcPlayerManager: per i content:// serve il FileDescriptor
                val fd = context.contentResolver.openFileDescriptor(Uri.parse(url), "r")
                    ?.also { pfd = it }?.fileDescriptor
                    ?: return null
                extractor.setDataSource(fd)
            } else if (url.startsWith("/")) {
                extractor.setDataSource(url)
            } else {
                extractor.setDataSource(url)
            }
            var videoMime: String? = null
            var audioMime: String? = null
            var width = 0
            var height = 0
            var profile = -1
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                when {
                    mime.startsWith("video/") && videoMime == null -> {
                        videoMime = mime
                        width = fmt.getInteger(MediaFormat.KEY_WIDTH)
                        height = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                        profile = try {
                            fmt.getInteger(MediaFormat.KEY_PROFILE)
                        } catch (_: Exception) {
                            -1
                        }
                    }
                    mime.startsWith("audio/") && audioMime == null -> audioMime = mime
                }
            }
            if (videoMime == null && audioMime == null) return null
            return MediaProbeInfo(videoMime, width, height, audioMime, profile)
        } catch (e: Exception) {
            Log.w("MediaProbe", "probe($url): ${e.message}")
            return null
        } finally {
            try { extractor.release() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
        }
    }

    /**
     * Codec video che OGNI Chromecast (anche 1a/2a generazione) decodifica
     * nativamente. Documentazione ufficiale Google Cast: 1a/2a gen = H.264 + VP8;
     * Ultra/Google TV aggiungono HEVC/VP9/AV1. Per essere sicuri su TUTTI i
     * dispositivi il set "safe" resta H.264 + VP8.
     */
    fun isCastSafeCodec(videoMime: String?): Boolean = when (videoMime) {
        "video/avc", "video/x-vnd.on2.vp8" -> true
        else -> false   // hevc, mpeg2, mp4v-es, 3gpp, vp9, av01...
    }
}

/**
 * TRASCODIFICA IN TEMPO REALE per il Chromecast (lo stesso meccanismo di
 * BubbleUPnP quando il formato non è supportato dal ricevitore).
 *
 * Perché serve: il Chromecast classico NON decodifica HEVC/H.265, MPEG-2 e
 * non legge bene MKV/AVI — quando il codec video manca, parte comunque la sola
 * traccia AUDIO (il sintomo "solo audio" dei tuoi test). BubbleUPnP risolve
 * convertendo il video in tempo reale: lo facciamo anche noi, col motore
 * libVLC già dentro l'app (i moduli x264, "HTTP stream output" e
 * stream_out_transcode sono presenti in libvlc-all 3.6.0 — verificati sul
 * binario: jni/arm64-v8a/libvlc.so).
 *
 * CATENA libVLC (sintassi verificata sui sorgenti VLC, transcode.c):
 *   :sout=#transcode{vcodec=h264,vb=1500[,width=1280,height=720],
 *                    acodec=mp4a,ab=160,channels=2,samplerate=48000}
 *         :http{mux=ts,dst=IP:PORT/stream.ts}
 *
 * Il receiver legge http://IP:PORT/stream.ts (MPEG-TS H.264/AAC — contenitore
 * MP2T e codec supportati da TUTTI i Chromecast; l'HEVC nei Transport Stream
 * è esplicitamente NON supportato dalla documentazione Google).
 */
object CastTranscoder {

    private const val TAG = "CastTranscoder"

    private var libVLC: LibVLC? = null
    private var player: MediaPlayer? = null
    private var media: Media? = null
    private var pfd: ParcelFileDescriptor? = null

    var isTranscoding by mutableStateOf(false)
        private set
    var lastError by mutableStateOf<String?>(null)
        private set
    var streamUrl by mutableStateOf<String?>(null)
        private set

    /**
     * Avvia la conversione in tempo reale di [sourceUrl] e ritorna l'URL locale
     * (MPEG-TS) da passare al ricevitore, oppure null se il motore non riesce
     * a partire (l'app in quel caso trasmette senza conversione).
     */
    fun start(context: Context, sourceUrl: String): String? {
        stop()
        val appCtx = context.applicationContext
        val ip = LocalStreamServer.getLocalIpAddress() ?: run {
            lastError = "nessuna rete locale (collega il telefono al WiFi del Chromecast)"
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
            add("--no-spu")                 // niente sottotitoli nel flusso convertito
            add("--no-osd")
            add("--x264-preset=ultrafast")  // CPU del telefono: preset più leggero
            add("--x264-tune=zerolatency")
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
                        stop()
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
            stop()
            return null
        }
        val isLocal = sourceUrl.startsWith("content://") || sourceUrl.startsWith("/") ||
            sourceUrl.startsWith("file:")
        media?.apply {
            if (isLocal) {
                addOption(":file-caching=2500")
                addOption(":demux=avformat")
                addOption(":avi-index=2")
            } else {
                addOption(":network-caching=3000")
            }
            addOption(":no-spu")
            addOption(":audio-language=it,ita,italiano,en,eng,und")
            addOption(soutChain(ip, port, probe))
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
        isTranscoding = true
        val url = "http://$ip:$port/stream.ts"
        streamUrl = url
        Log.i(TAG, "Conversione in tempo reale avviata → $url (codec=${probe?.videoMime ?: "?"})")
        return url
    }

    /**
     * Catena di transcodifica: H.264 (x264) + AAC in MPEG-TS servito via HTTP.
     * Se la sorgente è più larga di 1280px si scala a 1280 di larghezza
     * mantenendo l'aspect ratio (dimensioni pari, richieste da x264).
     */
    private fun soutChain(ip: String, port: Int, probe: MediaProbeInfo?): String {
        val sb = StringBuilder(":sout=#transcode{vcodec=h264,vb=1500")
        if (probe != null && probe.width > 1280 && probe.width > 0) {
            val scaled = (probe.height * 1280.0 / probe.width).toInt().coerceAtLeast(2)
            val even = if (scaled % 2 == 0) scaled else scaled + 1
            sb.append(",width=1280,height=$even")
        }
        sb.append(",acodec=mp4a,ab=160,channels=2,samplerate=48000")
        sb.append("}:http{mux=ts,dst=$ip:$port/stream.ts}")
        return sb.toString()
    }

    /** Cerca una porta libera nella 8210-8249 (verifica con bind reale). */
    private fun findFreePort(): Int? {
        for (p in 8210 until 8250) {
            var sock: ServerSocket? = null
            try {
                sock = ServerSocket(p)
                sock.close()
                return p
            } catch (_: Exception) {
            } finally {
                try { sock?.close() } catch (_: Exception) {}
            }
        }
        return null
    }

    /** Ferma la conversione e rilascia tutto (chiamata da endSession/release). */
    fun stop() {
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
    }
}
