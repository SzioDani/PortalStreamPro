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

    private var engine: HardwareTranscodeEngine? = null
    private var activeMode: TranscodeMode? = null
    private var activeSourceUrl: String? = null
    private var activeContext: Context? = null
    private var activeStartSeconds: Double = 0.0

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
        @Suppress("UNUSED_PARAMETER") allowHw: Boolean = true
    ): String? {
        stopLocked()
        val appCtx = context.applicationContext
        val ip = LocalStreamServer.getLocalIpAddress() ?: run {
            lastError = "nessuna rete locale (collega il telefono al WiFi della TV)"
            return null
        }
        val port = findFreePort() ?: run {
            lastError = "nessuna porta libera per il flusso convertito"
            return null
        }
        lastError = null
        val path = if (mode == TranscodeMode.TRANSCODE) "stream.ts" else "video.ts"

        val newEngine = HardwareTranscodeEngine(
            context = appCtx,
            sourceUrl = sourceUrl,
            mode = mode,
            startSeconds = startSeconds,
            port = port,
            path = path,
            onError = { msg ->
                Log.w(TAG, "Errore transcodifica hardware: $msg")
                lastError = msg
                isTranscoding = false
            }
        )
        newEngine.start()
        engine = newEngine

        activeMode = mode
        activeSourceUrl = sourceUrl
        activeContext = appCtx
        activeStartSeconds = startSeconds
        isTranscoding = true

        val internalUrl = "http://127.0.0.1:$port/$path"
        val publicUrl = LocalStreamServer.proxyTranscode(internalUrl, path)
        streamUrl = publicUrl
        Log.i(TAG, "${mode.name} hardware avviato via proxy → $publicUrl (da $internalUrl, start=${startSeconds}s)")
        return publicUrl
    }

    @Synchronized
    fun restart(startSeconds: Double): String? {
        val ctx = activeContext
        val src = activeSourceUrl
        val mode = activeMode
        if (ctx == null || src == null || mode == null) return null
        return start(ctx, src, mode, startSeconds)
    }

    fun currentMode(): TranscodeMode? = activeMode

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
        try { engine?.stop() } catch (_: Exception) {}
        engine = null
        isTranscoding = false
        streamUrl = null
        activeMode = null
        activeSourceUrl = null
        activeContext = null
        activeStartSeconds = 0.0
    }
}
