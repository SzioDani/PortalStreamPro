package com.portalstream.app.network

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

data class UiAudioTrack(
    val id: Int,
    val name: String,
    val formattedInfo: String,
    val exoGroupIndex: Int = -1,
    val exoTrackIndex: Int = -1
)

/**
 * Tipi di errore mappati per associare facilmente le icone vettoriali nella UI (Jetpack Compose).
 */
enum class StreamErrorType {
    DECODE_ERROR,
    UNAUTHORIZED,      // 401, 403 (Es. MAC errato, abbonamento scaduto)
    NOT_FOUND,          // 404 (Canale inesistente)
    GEO_BLOCKED,        // 456 (Blocco geolocalizzazione / VPN)
    CONNECTION_LIMIT,   // 424, 429, 458, 459, 462 (Limite connessione / dipendenza / VPN)
    SERVER_ERROR,       // 500-504 (Problemi sul server)
    NETWORK_FAILURE,    // Errore di connessione / assenza internet
    UNKNOWN
}

data class StreamErrorResult(
    val message: String,
    val type: StreamErrorType,
    val httpCode: Int? = null
)

object StreamNetworkHelper {

    private const val FALLBACK_MAG_USER_AGENT =
        "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG250 stbapp ver: 250 Safari/533.3"

    /**
     * Rileva automaticamente se lo stream è HLS/Mediaset/DASH (ExoPlayer)
     * oppure un Portale MAC / MPEG-TS / RTSP / FILE LOCALE (LibVLC).
     */
    suspend fun shouldUseExoPlayer(urlStr: String, userAgentStr: String?): Boolean = withContext(Dispatchers.IO) {
        val lower = urlStr.trim().lowercase()
        val pathOnly = lower.substringBefore("?")

        // 0. FILE LOCALE (mkv/avi/mp4 dal dispositivo o SAF): NESSUN probe di rete, VLC gestisce
        //    meglio i contenitori meno comuni e i file con tracce multiple.
        if (lower.startsWith("file://") ||
            lower.startsWith("content://") ||
            (pathOnly.startsWith("/") && Regex("\\.(mkv|avi|mp4|webm|mov|flv|ts|m2ts|3gp|ogm|wmv)$").containsMatchIn(pathOnly))
        ) {
            return@withContext false
        }

        // 1. Se è esplicitamente un manifesto HLS o DASH senza token monouso Stalker, usa ExoPlayer
        if ((pathOnly.endsWith(".m3u8") ||
                pathOnly.endsWith(".mpd") ||
                lower.contains(".isml") ||
                lower.contains("mediaset") ||
                lower.contains("rai.it") ||
                lower.contains("rainews") ||
                lower.contains("akamaized") ||
                lower.contains("manifest")) &&
            !lower.contains("play_token=")
        ) {
            return@withContext true
        }

        // 2. Riconosce tutti i flussi MAC/Stalker/Xtream (inclusi URL con token=, .ts?... o ID numerico finale)
        // restituendo subito false (LibVLC) SENZA aprire connessioni sonda che bruciano il token!
        if (lower.contains("live.php") ||
            lower.contains("extension=ts") ||
            lower.contains("play_token=") ||
            lower.contains("token=") ||
            lower.contains("/play/") ||
            lower.contains("/ch/") ||
            pathOnly.endsWith(".ts") ||
            Regex("/\\d+$").containsMatchIn(pathOnly) ||
            lower.startsWith("rtsp://") ||
            lower.startsWith("udp://") ||
            lower.startsWith("rtp://")
        ) {
            return@withContext false
        }

        try {
            val effectiveUa = if (!userAgentStr.isNullOrBlank()) {
                userAgentStr.trim()
            } else {
                FALLBACK_MAG_USER_AGENT
            }

            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = 2500
                readTimeout = 2500
                setRequestProperty("User-Agent", effectiveUa)
            }

            val code = conn.responseCode
            val contentType = conn.contentType?.lowercase() ?: ""
            val finalUrl = conn.url.toString().lowercase()

            if (finalUrl.contains(".m3u8") ||
                finalUrl.contains(".mpd") ||
                contentType.contains("mpegurl") ||
                contentType.contains("dash")
            ) {
                conn.disconnect()
                return@withContext true
            }

            if (code == 200) {
                val firstBytes = ByteArray(7)
                val read = conn.inputStream.read(firstBytes)
                conn.disconnect()
                if (read >= 7) {
                    val headerStr = String(firstBytes, Charsets.UTF_8)
                    if (headerStr.startsWith("#EXTM3U")) {
                        return@withContext true
                    }
                }
            } else {
                conn.disconnect()
            }
        } catch (e: Exception) {
            Log.w("PlayerDebug", "Controllo tipo stream fallito, fallback su LibVLC", e)
        }

        return@withContext false
    }

    // =========================================================================================
    // TABELLA DIAGNOSTICA UNICA (fonte di verità per TUTTI i messaggi d'errore HTTP dell'app).
    // Usata sia dal percorso ExoPlayer (codice già in mano, zero richieste extra) sia dal
    // percorso VLC (probe con token fresco). Un solo posto da aggiornare = messaggi coerenti.
    //
    // I codici 4xx/5xx non standard sono quelli realmente usati dai portali IPTV Stalker:
    //   424 = Failed Dependency  -> sessione/VPN rifiutata dal server
    //   456 = codice non standard usato dai portali per il GEOBLOCCO dell'IP
    //   458/459/462 = limiti di connessioni/utenti simultanei del portale
    // =========================================================================================
    fun diagnoseHttpCode(code: Int, detail: String? = null): StreamErrorResult {
        val base = when (code) {
            401, 403 -> "Accesso rifiutato dal server (HTTP $code): credenziali, MAC o User-Agent non accettati."
            404 -> "Canale non trovato sul server (HTTP 404): probabilmente rimosso o ID errato."
            424 -> "Connessione rifiutata (HTTP 424 - Failed Dependency): sessione invalida o VPN/posizione non accettata. Prova a cambiare server VPN o a rieffettuare l'accesso."
            429 -> "Troppe richieste in poco tempo (HTTP 429): il server ti chiede di aspettare qualche secondo prima di riprovare."
            456 -> "IP rifiutato dal server (HTTP 456 - geoblocco): il tuo IP non è nella zona consentita. Serve cambiare geolocalizzazione (VPN con nodo adeguato) o il portale è raggiungibile solo dalla nazione giusta."
            458 -> "Raggiunto il limite di connessioni simultanee (HTTP 458): chiudi la riproduzione su altri dispositivi collegati allo stesso abbonamento e riprova."
            459 -> "Raggiunto il limite di utenti collegati (HTTP 459): troppi dispositivi usano l'abbonamento in questo momento."
            462 -> "Connessione rifiutata dal portale (HTTP 462): limite di connessioni raggiunto o sessione non valida."
            in 500..504 -> "Il server del portale ha un problema interno (HTTP $code): è giù, in sovraccarico o in manutenzione. Non dipende dal tuo dispositivo o dalla VPN."
            else -> "Errore HTTP inatteso dal server ($code)."
        }
        val type = when (code) {
            401, 403 -> StreamErrorType.UNAUTHORIZED
            404 -> StreamErrorType.NOT_FOUND
            424 -> StreamErrorType.CONNECTION_LIMIT
            429, 458, 459, 462 -> StreamErrorType.CONNECTION_LIMIT
            456 -> StreamErrorType.GEO_BLOCKED
            in 500..504 -> StreamErrorType.SERVER_ERROR
            else -> StreamErrorType.UNKNOWN
        }
        // Se il server ha fornito un body, lo accodiamo: aiuta a capire la causa REALE.
        val message = if (!detail.isNullOrBlank() && detail.length <= 300) "$base Dettaglio dal server: \"$detail\"" else base
        return StreamErrorResult(message, type, code)
    }

    /**
     * Verifica il codice di errore HTTP aprendo UNA richiesta diagnostica (usata come fallback
     * quando il player non espone il codice, es. LibVLC). Per gli URL con play_token monouso
     * dei portali Stalker, chiamarla con un token GIÀ CONSUMATO dà un 401 fuorviante:
     * per quegli URL usa invece StalkerClient.requestFreshStreamUrlForDiagnosis(...).
     */
    suspend fun checkHttpError(urlStr: String, userAgentStr: String?): StreamErrorResult = withContext(Dispatchers.IO) {
        try {
            val effectiveUa = if (!userAgentStr.isNullOrBlank()) {
                userAgentStr.trim()
            } else {
                FALLBACK_MAG_USER_AGENT
            }

            val url = URL(urlStr)
            val conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.setRequestProperty("User-Agent", effectiveUa)

            val responseCode = conn.responseCode
            val serverDetail = try {
                conn.errorStream?.buffered()?.readBytes()?.toString(Charsets.UTF_8)?.take(300)
            } catch (_: Exception) {
                null
            }
            conn.disconnect()
            diagnoseHttpCode(responseCode, serverDetail)
        } catch (e: Exception) {
            Log.e("PlayerDebug", "Errore HTTP check", e)
            StreamErrorResult(
                message = "Impossibile stabilire una connessione con il server.",
                type = StreamErrorType.NETWORK_FAILURE
            )
        }
    }
}
