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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Locale

object CastManager {

    private const val TAG = "CastManager"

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
        pendingLoad = { loadCurrentContent(url, title, posterUrl) }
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
                    !MediaProbe.isCastSafeCodec(probe.videoMime)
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
    private var transcodeBaseMs = 0L

    fun prepareDirectCast() {
        CastTranscoder.stop()
        isTranscodeCast = false
        transcodeBaseMs = 0L
    }

    fun startCastTranscoded(
        context: Context, routeId: String, sourceUrl: String,
        title: String, posterUrl: String?
    ): Boolean {
        val appCtx = context.applicationContext
        pendingLoad = {
            val url = CastTranscoder.start(
                appCtx, sourceUrl, TranscodeMode.TRANSCODE, forChromecast = true
            )
            if (url != null) {
                isTranscodeCast = true
                transcodeBaseMs = 0L
                loadCurrentContent(url, title, posterUrl)
            } else {
                isTranscodeCast = false
                Toast.makeText(
                    appCtx,
                    CastTranscoder.lastError ?: "Errore avvio conversione",
                    Toast.LENGTH_LONG
                ).show()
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

    fun loadCurrentContent(url: String, title: String, posterUrl: String?) {
        val client = castContext?.sessionManager?.currentCastSession?.remoteMediaClient
        if (client == null) {
            Log.w(TAG, "Nessuna sessione Cast attiva: impossibile trasmettere")
            return
        }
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
        val mediaInfo = MediaInfo.Builder(effectiveUrl)
            .setStreamType(if (isLive) MediaInfo.STREAM_TYPE_LIVE else MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(contentType)
            .setMetadata(metadata)
            .build()
        val request = MediaLoadRequestData.Builder()
            .setMediaInfo(mediaInfo)
            .setAutoplay(true)
            .build()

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
            loadCurrentContent(url, currentTitle, currentPosterUrl)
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
        StreamKeepAlive.release()
    }
}
