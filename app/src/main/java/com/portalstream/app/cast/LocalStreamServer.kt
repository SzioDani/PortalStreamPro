package com.portalstream.app.cast

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.File
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 🌐 Mini server HTTP locale (per la trasmissione dei FILE LOCALI via Cast/DLNA).
 *
 * Chromecast e renderer DLNA scaricano i contenuti via HTTP: un file content://
 * sul telefono non è raggiungibile dalla TV. Così come fa BubbleUPnP, il
 * telefono apre un server sulla rete WiFi e serve il file locale via
 * http://<ip-del-telefono>:porta/<id>, con pieno supporto Range (seek) e MIME
 * dichiarato per estensione. Il ciclo di vita è gestito dall'activity: si avvia
 * on demand (startFor) e si spegne con stop.
 *
 * Thread-per-connection su un pool ridotto: un Chromecast apre 1-2 connessioni
 * concorrenti, un renderer DLNA tipicamente una sola.
 */
object LocalStreamServer {

    private const val TAG = "LocalStreamServer"
    /** Identificativo del path servito (pubblico: DlnaManager lo riconosce). */
    const val SERVER_ID = "pslocal"

    // Flag DLNA per il header contentFeatures.dlna.org (valori identici a
    // UniversalMediaServer): OP=01 = range/seek supportato, CI=0 = contenuto
    // non convertito, FLAGS 017000... = DLNAv1.5 + stalling + streaming.
    // Le TV LG NetCast SCARTANO il flusso senza questo header.
    private const val DLNA_CONTENT_FEATURES =
        "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"

    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private val threadPool = Executors.newCachedThreadPool()

    // Contesto corrente del file servito: UNO per volta (il player trasmette
    // un contenuto alla volta; quando cambi file si chiama startFor di nuovo).
    @Volatile private var servedUri: Uri? = null
    @Volatile private var servedMime: String = "video/mp4"
    @Volatile private var servedSize: Long = -1L
    @Volatile private var resolverContext: Context? = null

    // v9: file sottotitoli .srt estratti (o sidecar) da servire su /pslocal/subs.srt
    @Volatile private var subtitleFile: File? = null
    // v9: quarto campo del protocolInfo (DLNA.ORG_PN=...;OP=...;CI=...;FLAGS=...)
    // coordinato da DlnaManager PRIMA del SetAVTransportURI: l'header HTTP
    // contentFeatures.dlna.org deve coincidere AL 100% con quello dichiarato
    // nel DIDL-Lite (NetCast li confronta).
    @Volatile private var contentFeaturesOverride: String? = null

    class LocalStreamException(message: String) : Exception(message)

    /**
     * Avvia il server e registra il file da servire. Ritorna l'URL HTTP completo
     * (http://IP:porta/ID) che il receiver userà per scaricare il file.
     * Se il telefono non è su WiFi (nessun IP locale), lancia LocalStreamException.
     */
    @Synchronized
    fun startFor(context: Context, fileUri: Uri, mime: String): String {
        resolverContext = context.applicationContext
        servedUri = fileUri
        servedMime = mime.ifBlank { "video/mp4" }
        servedSize = measureSize(fileUri)
        if (servedSize <= 0) {
            throw LocalStreamException("File non leggibile o vuoto: $fileUri")
        }
        if (!running.get()) {
            // NB: ServerSocket(0) = porta libera automatica. performancePreferences
            // NON esiste su Android (è java.net(Socket) desktop): rimosso.
            val socket = ServerSocket(0).apply {
                reuseAddress = true
            }
            serverSocket = socket
            running.set(true)
            Thread {
                acceptLoop(socket)
            }.apply {
                name = "LocalStreamServer"
                isDaemon = true
            }.start()
        }
        val ip = getLocalIpAddress() ?: throw LocalStreamException(
            "Nessun IP locale: connetti telefono e TV alla stessa rete WiFi"
        )
        val port = serverSocket?.localPort
            ?: throw LocalStreamException("Server locale non avviato")
        // FIX DLNA v7: l'URL deve terminare con l'ESTENSIONE REALE del file:
        // NetCast ignora il MIME dichiarato se l'URL non finisce con
        // ".mkv/.mp4/.ts/..." (un /stream/1234 astratto viene rifiutato).
        // FIX v7 anche il DOPPIO URL-ENCODE: fileNameOf restituisce il nome
        // GREZZO (con il DISPLAY_NAME vero del content://) e SOLO qui viene
        // codificato UNA volta (%20 per gli spazi, formato path).
        val rawName = fileNameOf(fileUri, mime)
        val encodedName = java.net.URLEncoder.encode(rawName, "UTF-8")
            .replace("+", "%20")
            // l'estensione (es. ".mkv") deve restare leggibile: riporta il
            // punto in chiaro (URLEncoder non lo codifica, ma la sequence %2E
            // di vecchie versioni va comunque normalizzata)
            .replace("%2E", ".")
        return "http://$ip:$port/$SERVER_ID/$encodedName"
    }

    /** MIME del file correntemente servito (per la UI e il receiver). */
    val servedMimeType: String
        get() = servedMime

    /** Sorgente originale (content://, file:// o percorso) del file servito:
     *  serve a DlnaManager per la sonda codec (MediaProbe). */
    val servedSourceUri: String?
        get() = servedUri?.toString()

    /** v9: registra il file .srt da servire (null = nessun sottotitolo).
     *  Chiamato da DlnaManager quando l'utente attiva i sottotitoli dalla UI. */
    fun setSubtitleFile(file: File?) {
        subtitleFile = file
    }

    /** v9: URL pubblico del file sottotitoli (null se il server non è attivo). */
    fun subtitleUrl(): String? {
        val port = serverSocket?.localPort ?: return null
        val ip = getLocalIpAddress() ?: return null
        return "http://$ip:$port/$SERVER_ID/subs.srt"
    }

    /** v9: quarto campo del protocolInfo da riflettere nell'header HTTP
     *  contentFeatures.dlna.org (deve essere IDENTICO a quello del DIDL-Lite). */
    fun setDlnaContentFeatures(fourthField: String?) {
        contentFeaturesOverride = fourthField?.ifBlank { null }
    }

    /** Dimensione in byte del file correntemente servito (-1 se sconosciuta).
     *  Serve al DIDL-Lite (attributo size) e alla diagnostica. */
    val servedFileSize: Long
        get() = servedSize

    /** MIME per estensione: usato dall'activity quando avvia una trasmissione. */
    fun guessMimeFor(url: String): String {
        val lower = url.substringBefore("?").lowercase()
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

    /** Ferma il server (chiamato a fine trasmissione o onDestroy dell'activity). */
    @Synchronized
    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null
        servedUri = null
        resolverContext = null
    }

    // =====================================================================
    // Loop di accettazione connessioni
    // =====================================================================

    private fun acceptLoop(server: ServerSocket) {
        while (running.get()) {
            val client = try {
                server.accept()
            } catch (e: Exception) {
                if (running.get()) Log.w(TAG, "accept: ${e.message}")
                break
            }
            threadPool.execute { handleClient(client) }
        }
    }

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 15000
            val input = client.getInputStream()
            // UN SOLO reader per tutta la richiesta: due BufferedReader separati
            // sullo stesso stream si rubano i byte dal buffer interno e gli
            // header successivi (Range!) andrebbero persi -> timeout 15s e
            // connessione morta sul receiver.
            val reader = input.bufferedReader(Charsets.UTF_8)
            val requestLine = reader.readLine() ?: return
            Log.d(TAG, "Richiesta: $requestLine da ${client.inetAddress.hostAddress}")
            val parts = requestLine.split(" ")
            if (parts.size < 2 || parts[0] != "GET" && parts[0] != "HEAD") {
                respondError(client, 405, "Method Not Allowed")
                return
            }
            if (!parts[1].startsWith("/$SERVER_ID/")) {
                respondError(client, 404, "Not Found")
                return
            }
            // v9: ENDPOINT SOTTOTITOLI — /pslocal/subs.srt serve il file .srt
            // registrato da DlnaManager (estratto dalla traccia SubRip del file
            // o sidecar). Le TV Samsung/LG lo scaricano quando il DIDL-Lite
            // dichiara il secondo <res> text/srt (sec:CaptionInfoEx).
            if (parts[1].endsWith("/subs.srt")) {
                val subs = subtitleFile
                if (subs == null || !subs.exists()) {
                    respondError(client, 404, "Subtitles Not Available")
                    return
                }
                if (parts[0] == "GET") respondSubtitles(client, subs)
                else writeSubsHead(client, subs)
                return
            }
            // Legge TUTTI gli header con lo stesso reader finché la riga vuota
            var rangeHeader: String? = null
            var line = reader.readLine()
            while (line != null && line.isNotBlank()) {
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val key = line.substring(0, idx).trim()
                    if (key.equals("Range", ignoreCase = true)) {
                        rangeHeader = line.substring(idx + 1).trim()
                    }
                }
                line = reader.readLine()
            }
            val uri = servedUri ?: run {
                respondError(client, 503, "Service Unavailable")
                return
            }
            when (parts[0]) {
                "HEAD" -> respondHead(client, uri, rangeHeader)
                "GET" -> respondGet(client, uri, rangeHeader)
            }
        } catch (e: Exception) {
            Log.w(TAG, "handleClient: ${e.message}")
        } finally {
            try { client.close() } catch (_: Exception) {}
        }
    }

    private fun respondHead(client: Socket, uri: Uri, rangeHeader: String?) {
        val size = servedSize.takeIf { it > 0 } ?: measureSize(uri)
        if (size <= 0) {
            respondError(client, 404, "Not Found")
            return
        }
        // HEAD: alcuni receiver mandano Range=0- per sondare: risponde 206 con
        // lo stesso intervallo che restituirebbe il GET.
        var start = 0L
        var end = size - 1
        var partial = false
        if (rangeHeader != null) {
            val m = Regex("bytes=(\\d*)-(\\d*)").find(rangeHeader)
            if (m != null) {
                partial = true
                start = m.groupValues[1].toLongOrNull() ?: 0L
                end = m.groupValues[2].toLongOrNull()?.coerceAtMost(size - 1) ?: (size - 1)
                if (start >= size) {
                    respondError(client, 416, "Range Not Satisfiable")
                    return
                }
            }
        }
        writeHeaders(client, size, start, end, partial, body = false)
    }

    private fun respondGet(client: Socket, uri: Uri, rangeHeader: String?) {
        val context = resolverContext ?: return
        val size = servedSize.takeIf { it > 0 } ?: measureSize(uri)
        if (size <= 0) {
            respondError(client, 404, "Not Found")
            return
        }
        var start = 0L
        var end = size - 1
        var partial = false
        if (rangeHeader != null) {
            val m = Regex("bytes=(\\d*)-(\\d*)").find(rangeHeader)
            if (m != null) {
                partial = true
                start = m.groupValues[1].toLongOrNull() ?: 0L
                end = m.groupValues[2].toLongOrNull()?.coerceAtMost(size - 1) ?: (size - 1)
                if (start > end || start >= size) {
                    respondError(client, 416, "Range Not Satisfiable")
                    return
                }
            }
        }
        // 206 + Content-Range CORRETTI: senza di questi il receiver (Chromecast)
        // non può fare seek, e una Content-Length sbagliata corrompe il download.
        writeHeaders(client, size, start, end, partial, body = true)
        val out = client.getOutputStream()
        context.contentResolver.openInputStream(uri)?.use { input ->
            var toSkip = start
            while (toSkip > 0) {
                val skipped = input.skip(toSkip)
                if (skipped <= 0) break
                toSkip -= skipped
            }
            copyStream(input, out, end - start + 1)
        }
        out.flush()
    }

    private fun writeHeaders(
        client: Socket, size: Long, start: Long, end: Long, partial: Boolean, body: Boolean
    ) {
        val out = client.getOutputStream()
        val status = if (partial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
        // Lunghezza del corpo INVIATO: end-start+1 (NON la dimensione totale!)
        val bodyLength = (end - start + 1).coerceAtLeast(0L)
        val headers = buildString {
            append(status).append("\r\n")
            append("Server: PortalStreamPro\r\n")
            append("Content-Type: ").append(servedMime).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: ").append(bodyLength).append("\r\n")
            if (partial) {
                append("Content-Range: bytes ").append(start).append('-').append(end)
                    .append('/').append(size).append("\r\n")
            }
            // --- HEADER DLNA (FIX NetCast v7, come UniversalMediaServer) ---
            // NetCast/webOS ispezionano il server CON HEAD/GET+Range PRIMA di
            // accettare il flusso: senza questi due header scartano lo stream.
            append("contentFeatures.dlna.org: ")
                .append(contentFeaturesOverride ?: DLNA_CONTENT_FEATURES).append("\r\n")
            append("transferMode.dlna.org: Streaming\r\n")
            append("Connection: close\r\n")
            append("Cache-Control: no-store\r\n")
            append("\r\n")
        }
        out.write(headers.toByteArray(Charsets.UTF_8))
        if (!body) out.flush()
    }

    // =====================================================================
    // v9 — SOTTOTITOLI via HTTP (architettura BubbleUPnP / UMS DidlHelper:
    // il DIDL-Lite dichiara <res protocolInfo="http-get:*:text/srt:*"> e
    // sec:CaptionInfoEx; la TV scarica il .srt da questo endpoint).
    // =====================================================================

    private fun subsHeaders(subs: File, body: Boolean): String = buildString {
        append("HTTP/1.1 200 OK\r\n")
        append("Server: PortalStreamPro\r\n")
        append("Content-Type: text/srt; charset=utf-8\r\n")
        append("Content-Length: ").append(subs.length()).append("\r\n")
        append("Accept-Ranges: none\r\n")
        append("transferMode.dlna.org: Interactive\r\n")
        append("Connection: close\r\n")
        append("Cache-Control: no-store\r\n")
        append("\r\n")
    }

    private fun writeSubsHead(client: Socket, subs: File) {
        try {
            client.getOutputStream().use { it.write(subsHeaders(subs, body = false).toByteArray(Charsets.UTF_8)) }
        } catch (_: Exception) {}
    }

    private fun respondSubtitles(client: Socket, subs: File) {
        try {
            val out = client.getOutputStream()
            out.write(subsHeaders(subs, body = true).toByteArray(Charsets.UTF_8))
            out.flush()
            subs.inputStream().use { input ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    out.write(buf, 0, read)
                }
            }
            out.flush()
            Log.d(TAG, "Serviti sottotitoli (${subs.length()} byte) a ${client.inetAddress.hostAddress}")
        } catch (e: Exception) {
            Log.w(TAG, "respondSubtitles: ${e.message}")
        }
    }

    private fun copyStream(input: java.io.InputStream, out: OutputStream, maxBytes: Long) {
        val buf = ByteArray(64 * 1024)
        var remaining = maxBytes
        var sent = 0L
        while (remaining > 0) {
            val read = input.read(buf)
            if (read < 0) break
            val chunk = minOf(read.toLong(), remaining).toInt()
            out.write(buf, 0, chunk)
            remaining -= chunk
            sent += chunk
        }
        if (sent == 0L) Log.w(TAG, "Nessun byte inviato (file non leggibile?)")
    }

    private fun respondError(client: Socket, code: Int, message: String) {
        try {
            val body = "$message\r\n"
            val head = "HTTP/1.1 $code $message\r\n" +
                "Content-Type: text/plain\r\n" +
                "Content-Length: ${body.length}\r\n" +
                "Connection: close\r\n\r\n"
            client.getOutputStream().apply {
                write(head.toByteArray(Charsets.UTF_8))
                write(body.toByteArray(Charsets.UTF_8))
                flush()
            }
        } catch (_: Exception) {}
    }

    // =====================================================================
    // Helper
    // =====================================================================

    private fun measureSize(uri: Uri): Long {
        val ctx = resolverContext ?: return -1L
        return try {
            if (uri.scheme == "file" || uri.scheme == null) {
                File(uri.path ?: uri.toString()).length()
            } else {
                ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            }
        } catch (e: Exception) {
            Log.w(TAG, "measureSize: ${e.message}")
            -1L
        }
    }

    private fun fileNameOf(uri: Uri, mime: String): String {
        // 1) nome VERO per i content:// (file manager / MediaStore / SAF):
        //    l'ultimo segmento del path è spesso un ID numerico inutile
        //    (es. "content://.../video/26") — si interroga il provider.
        var name: String? = null
        val ctx = resolverContext
        if (uri.scheme == "content" && ctx != null) {
            try {
                ctx.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0 && !cursor.isNull(idx)) name = cursor.getString(idx)
                    }
                }
            } catch (_: Exception) {
            }
        }
        // 2) fallback: file:// o ultima parte del percorso
        if (name.isNullOrBlank()) {
            name = uri.lastPathSegment?.substringAfterLast('/')
        }
        var result = name?.takeIf { it.isNotBlank() } ?: "video"
        // 3) assicura l'ESTENSIONE VIDEO: NetCast la richiede nell'URL. Se il
        //    nome non ce l'ha ("video"), la deduce dal MIME servito.
        val lower = result.lowercase()
        val hasVideoExt = listOf(
            ".mkv", ".mp4", ".m4v", ".ts", ".m2ts", ".mts", ".avi", ".webm",
            ".mov", ".wmv", ".flv", ".3gp"
        ).any { lower.endsWith(it) }
        if (!hasVideoExt) {
            result += when {
                mime.contains("matroska") -> ".mkv"
                mime == "video/mp2t" || mime == "video/mpeg" -> ".ts"
                mime == "video/x-msvideo" -> ".avi"
                mime == "video/webm" -> ".webm"
                mime == "video/quicktime" -> ".mov"
                mime == "video/x-ms-wmv" -> ".wmv"
                mime == "video/x-flv" -> ".flv"
                mime == "video/3gpp" -> ".3gp"
                else -> ".mp4"
            }
        }
        return result
    }

    /** IP locale del telefono sulla rete WiFi (null se non connesso). */
    fun getLocalIpAddress(): String? {
        return try {
            java.net.NetworkInterface.getNetworkInterfaces().asSequence()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { nif -> nif.inetAddresses.asSequence() }
                .firstOrNull { addr ->
                    !addr.isLoopbackAddress && addr is java.net.Inet4Address &&
                        !addr.isLinkLocalAddress
                }?.hostAddress
        } catch (e: Exception) {
            Log.w(TAG, "getLocalIpAddress: ${e.message}")
            null
        }
    }
}
