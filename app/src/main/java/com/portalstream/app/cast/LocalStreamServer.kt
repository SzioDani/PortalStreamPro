package com.portalstream.app.cast

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.File
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object LocalStreamServer {

    private const val TAG = "LocalStreamServer"
    const val SERVER_ID = "pslocal"

    private const val DLNA_CONTENT_FEATURES =
        "DLNA.ORG_OP=11;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"

    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private val threadPool = Executors.newCachedThreadPool()

    @Volatile private var servedUri: Uri? = null
    @Volatile private var proxyTargetUrl: String? = null
    @Volatile private var hlsFolder: File? = null
    @Volatile private var servedMime: String = "video/mp4"
    @Volatile private var servedSize: Long = -1L
    // v11: durata (ms) del file locale servito, dichiarata dal DlnaManager col
    // DIDL: serve a convertire le richieste TimeSeekRange.dlna.org ("salta al
    // minuto X") in offset in byte, il solo linguaggio che un file capisce.
    @Volatile private var servedDurationMs: Long = 0L
    @Volatile private var resolverContext: Context? = null
    @Volatile private var subtitleFile: File? = null
    // v11: variante WebVTT degli stessi sottotitoli (il Chromecast non digerisce
    // l'SRT: le tracce testuali del receiver vogliono VTT).
    @Volatile private var subtitleVttFile: File? = null
    @Volatile private var contentFeaturesOverride: String? = null

    // v11: serializza i seek a tempo richiesti dalla TV sul flusso convertito:
    // due richieste NPT ravvicinate devono produrre UN solo riavvio di VLC.
    private val proxySeekLock = Any()

    class LocalStreamException(message: String) : Exception(message)

    private fun ensureServerStarted(): Pair<String, Int> {
        if (!running.get()) {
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
        return ip to port
    }

    @Synchronized
    fun startFor(context: Context, fileUri: Uri, mime: String): String {
        resolverContext = context.applicationContext
        proxyTargetUrl = null
        hlsFolder = null
        servedUri = fileUri
        servedMime = mime.ifBlank { "video/mp4" }
        servedSize = measureSize(fileUri)
        if (servedSize <= 0) {
            throw LocalStreamException("File non leggibile o vuoto: $fileUri")
        }
        val (ip, port) = ensureServerStarted()
        val rawName = fileNameOf(fileUri, mime)
        val encodedName = java.net.URLEncoder.encode(rawName, "UTF-8")
            .replace("+", "%20")
            .replace("%2E", ".")
        return "http://$ip:$port/$SERVER_ID/$encodedName"
    }

    @Synchronized
    fun proxyTranscode(internalVlcUrl: String, fileName: String = "stream.ts"): String {
        servedUri = null
        hlsFolder = null
        servedSize = -1L
        servedMime = "video/mp2t"
        proxyTargetUrl = internalVlcUrl
        val (ip, port) = ensureServerStarted()
        return "http://$ip:$port/$SERVER_ID/$fileName"
    }
    
    @Synchronized
        fun serveHlsFolder(dir: File, indexName: String = "stream.m3u8"): String {
            servedUri = null
            proxyTargetUrl = null
            servedSize = -1L
            servedMime = "application/x-mpegurl"
            hlsFolder = dir
            val (ip, port) = ensureServerStarted()
            return "http://$ip:$port/$SERVER_ID/$indexName"
        }
        
    val servedMimeType: String
        get() = servedMime

    val servedSourceUri: String?
        get() = servedUri?.toString()

    fun setSubtitleFile(file: File?) {
        subtitleFile = file
    }

    fun subtitleUrl(): String? {
        val port = serverSocket?.localPort ?: return null
        val ip = getLocalIpAddress() ?: return null
        return "http://$ip:$port/$SERVER_ID/subs.srt"
    }

    // v11 — variante VTT per il Chromecast (vedi subtitleVttFile).
    fun setVttFile(file: File?) {
        subtitleVttFile = file
    }

    fun subtitleVttUrl(): String? {
        val port = serverSocket?.localPort ?: return null
        val ip = getLocalIpAddress() ?: return null
        return "http://$ip:$port/$SERVER_ID/subs.vtt"
    }

    // v11 — durata del contenuto locale corrente (file DIRETTO o CONVERTITO):
    // la dichiara il DlnaManager quando costruisce il DIDL (attributo duration)
    // così qui e lì c'è LA STESSA verità, come piace alle TV (NetCast su tutte).
    fun setMediaDurationMs(ms: Long) {
        servedDurationMs = ms
    }

    fun mediaDurationMs(): Long = servedDurationMs

    fun setDlnaContentFeatures(fourthField: String?) {
        contentFeaturesOverride = fourthField?.ifBlank { null }
    }

    val servedFileSize: Long
        get() = servedSize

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

    @Synchronized
    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null
        servedUri = null
        proxyTargetUrl = null
        hlsFolder = null
        resolverContext = null
        // v10: azzera anche lo stato residuo (mime, dimensione, sottotitoli,
        // header DLNA): una sessione nuova non deve ereditare nulla dalla
        // precedente (stop() viene chiamato solo a teardown completo).
        subtitleFile = null
        subtitleVttFile = null
        contentFeaturesOverride = null
        servedMime = "video/mp4"
        servedSize = -1L
        servedDurationMs = 0L
    }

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
            val reader = input.bufferedReader(Charsets.UTF_8)
            val requestLine = reader.readLine() ?: return
            Log.d(TAG, "Richiesta: $requestLine da ${client.inetAddress.hostAddress}")
            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                respondError(client, 400, "Bad Request")
                return
            }
            if (parts[0] == "OPTIONS") {
                val optHeaders = buildString {
                    append("HTTP/1.1 204 No Content\r\n")
                    append("Access-Control-Allow-Origin: *\r\n")
                    append("Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n")
                    append("Access-Control-Allow-Headers: Range, Content-Type\r\n")
                    append("Connection: close\r\n\r\n")
                }
                client.getOutputStream().write(optHeaders.toByteArray(Charsets.UTF_8))
                client.getOutputStream().flush()
                return
            }
            if (parts[0] != "GET" && parts[0] != "HEAD") {
                respondError(client, 405, "Method Not Allowed")
                return
            }
            if (!parts[1].startsWith("/$SERVER_ID/")) {
                respondError(client, 404, "Not Found")
                return
            }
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
            // v11: sottotitoli in formato WebVTT per il receiver Chromecast
            // (le tracce testuali di Cast vogliono VTT, non SRT).
            if (parts[1].endsWith("/subs.vtt")) {
                val vtt = subtitleVttFile
                if (vtt == null || !vtt.exists()) {
                    respondError(client, 404, "Subtitles Not Available")
                    return
                }
                if (parts[0] == "GET") respondSubtitles(client, vtt, "text/vtt; charset=utf-8")
                else writeSubsHead(client, vtt, "text/vtt; charset=utf-8")
                return
            }
            var rangeHeader: String? = null
            // v11: si cattura anche TimeSeekRange.dlna.org — è COSÌ che le Smart
            // TV LG NetCast (e le Samsung con flussi convertiti) chiedono di
            // saltare a un punto del film: "TimeSeekRange.dlna.org: npt=1:02:03-".
            // Ignorarlo significava barra del seek morta su NetCast.
            var timeSeekHeader: String? = null
            var line = reader.readLine()
            while (line != null && line.isNotBlank()) {
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val key = line.substring(0, idx).trim()
                    if (key.equals("Range", ignoreCase = true)) {
                        rangeHeader = line.substring(idx + 1).trim()
                    } else if (key.contains("TimeSeekRange", ignoreCase = true)) {
                        timeSeekHeader = line.substring(idx + 1).trim()
                    }
                }
                line = reader.readLine()
            }
            
            val hlsDir = hlsFolder
            if (hlsDir != null) {
                val requestedName = parts[1].substringAfter("/$SERVER_ID/").substringBefore("?")
                val targetFile = File(hlsDir, requestedName)
                var retries = 0
                while ((!targetFile.exists() || targetFile.length() == 0L) && retries < 4) {
                    try { Thread.sleep(150) } catch (_: Exception) { break }
                    retries++
                }
                if (!targetFile.canonicalPath.startsWith(hlsDir.canonicalPath) || !targetFile.exists()) {
                    respondError(client, 404, "HLS Segment Not Found")
                    return
                }
                val isM3u8 = requestedName.endsWith(".m3u8", ignoreCase = true)
                val mime = if (isM3u8) "application/x-mpegurl" else "video/mp2t"
                val len = targetFile.length()
                val out = client.getOutputStream()
                val headers = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Server: PortalStreamPro\r\n")
                    append("Content-Type: ").append(mime).append("\r\n")
                    append("Access-Control-Allow-Origin: *\r\n")
                    append("Content-Length: ").append(len).append("\r\n")
                    append("Cache-Control: no-store\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(headers.toByteArray(Charsets.UTF_8))
                if (parts[0] == "GET") {
                    targetFile.inputStream().use { input ->
                        copyStream(input, out, len)
                    }
                }
                out.flush()
                return
            }

            val targetProxy = proxyTargetUrl
            if (targetProxy != null) {
                respondProxy(client, targetProxy, headOnly = (parts[0] == "HEAD"), timeSeekHeader)
                return
            }

            val uri = servedUri ?: run {
                respondError(client, 503, "Service Unavailable")
                return
            }
            when (parts[0]) {
                "HEAD" -> respondHead(client, uri, rangeHeader, timeSeekHeader)
                "GET" -> respondGet(client, uri, rangeHeader, timeSeekHeader)
            }
        } catch (e: Exception) {
            Log.w(TAG, "handleClient: ${e.message}")
        } finally {
            try { client.close() } catch (_: Exception) {}
        }
    }

    private fun respondProxy(
        client: Socket,
        targetUrl: String,
        headOnly: Boolean,
        timeSeekHeader: String?
    ) {
        val out = client.getOutputStream()
        // v10 FIX: l'header contentFeatures.dlna.org ora usa l'override impostato
        // da DlnaManager.connectAndPlay (4° campo del protocolInfo del DIDL),
        // come già faceva writeHeaders per i file diretti. NetCast confronta i
        // DUE valori prima di accettare il flusso: header e DIDL devono
        // coincidere al 100% (prima il proxy li ignorava e cablava OP=00;CI=1).
        val dlnaFeatures = contentFeaturesOverride
            ?: "DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=01700000000000000000000000000000"

        // v11 FIX SEEK (NetCast su tutti): le TV chiedono di saltare dentro il
        // flusso convertito con l'header TimeSeekRange.dlna.org: npt=SEC-.
        // La v10 lo ignorava del tutto: la TV chiedeva il minuto 40, si sentiva
        // rispondere col flusso dal punto in cui era, e la barra restava muta.
        // Ora: se il punto richiesto è diverso da quello in replica, la
        // conversione VLC viene RIAVVIATA da quel secondo (restart() ripunta
        // QUESTO stesso proxy sul nuovo flusso interno) e si serve quella.
        // Solo per file locali: su un live del portale "riavvolgere" non esiste.
        var effectiveTarget = targetUrl
        var timeSeekResp: String? = null
        val startSec = parseTimeSeekStartSeconds(timeSeekHeader)
        if (startSec != null) {
            val durSec = CastTranscoder.activeDurationSeconds()
            val seekable = durSec > 0 && CastTranscoder.isActiveSourceLocal()
            if (seekable) {
                val clamped = startSec.coerceIn(0.0, (durSec - 1.0).coerceAtLeast(0.0))
                val cur = CastTranscoder.activeStartPositionSeconds()
                if (kotlin.math.abs(clamped - cur) > 1.5) {
                    synchronized(proxySeekLock) {
                        // ricontrollo dentro il lock: un'altra richiesta è già
                        // potuta arrivare e riavviare la conversione per me.
                        val cur2 = CastTranscoder.activeStartPositionSeconds()
                        if (kotlin.math.abs(clamped - cur2) > 1.5) {
                            val restarted = CastTranscoder.restart(clamped)
                            if (restarted != null) {
                                // restart→start→proxyTranscode ha già aggiornato
                                // il target interno: si rilegge e si serve quello.
                                effectiveTarget = proxyTargetUrl ?: targetUrl
                                Log.i(TAG, "Seek NPT della TV: flusso ripartito da ${clamped}s")
                            } else {
                                Log.w(TAG, "Seek NPT non riuscito: ${CastTranscoder.lastError}")
                            }
                        }
                    }
                }
                val respStart = CastTranscoder.activeStartPositionSeconds()
                timeSeekResp = "TimeSeekRange.dlna.org: npt=" +
                    formatNptSeconds(respStart) + "-" + formatNptSeconds(durSec) +
                    "/" + formatNptSeconds(durSec) + "\r\n"
            }
        }

        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Server: PortalStreamPro\r\n")
            append("Content-Type: video/mp2t\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Expose-Headers: Content-Type, transferMode.dlna.org, contentFeatures.dlna.org, TimeSeekRange.dlna.org\r\n")
            append("Accept-Ranges: none\r\n")
            if (timeSeekResp != null) append(timeSeekResp)
            append("transferMode.dlna.org: Streaming\r\n")
            append("contentFeatures.dlna.org: ").append(dlnaFeatures).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.flush()
        if (headOnly) return

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(effectiveTarget).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 15000
                requestMethod = "GET"
            }
            conn.inputStream.use { input ->
                val buf = ByteArray(64 * 1024)
                while (running.get() && proxyTargetUrl != null) {
                    val read = input.read(buf)
                    if (read < 0) break
                    out.write(buf, 0, read)
                }
            }
            out.flush()
        } catch (e: Exception) {
            Log.d(TAG, "Proxy stream chiuso: ${e.message}")
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    /**
     * v11 — Estrae il punto di partenza (secondi) da un header
     * TimeSeekRange.dlna.org. Formati DLNA accettati: "npt=123.45-",
     * "npt=1:02:03.500-", "npt=00:01:40.000-00:02:00.000".
     */
    private fun parseTimeSeekStartSeconds(header: String?): Double? {
        if (header == null) return null
        val m = Regex("npt\\s*=\\s*([0-9]+(?::[0-9]{1,2}){0,2}(?:\\.[0-9]+)?)", RegexOption.IGNORE_CASE)
            .find(header) ?: return null
        val parts = m.groupValues[1].split(":")
        return try {
            when (parts.size) {
                1 -> parts[0].toDouble()
                2 -> parts[0].toDouble() * 60 + parts[1].toDouble()
                else -> parts[0].toDouble() * 3600 + parts[1].toDouble() * 60 + parts[2].toDouble()
            }
        } catch (_: Exception) { null }
    }

    /** v11 — Formatta i secondi per gli header NPT: "npt=123.400-...". */
    private fun formatNptSeconds(sec: Double): String =
        String.format(java.util.Locale.US, "%.3f", sec)

    private fun respondHead(client: Socket, uri: Uri, rangeHeader: String?, timeSeekHeader: String?) {
        val size = servedSize.takeIf { it > 0 } ?: measureSize(uri)
        if (size <= 0) {
            respondError(client, 404, "Not Found")
            return
        }
        val plan = planDirectRange(size, rangeHeader, timeSeekHeader)
        if (plan == null) {
            respondError(client, 416, "Range Not Satisfiable")
            return
        }
        writeHeaders(client, size, plan.start, plan.end, plan.partial, body = false, plan.extraHeaders)
    }

    private fun respondGet(client: Socket, uri: Uri, rangeHeader: String?, timeSeekHeader: String?) {
        val context = resolverContext ?: return
        val size = servedSize.takeIf { it > 0 } ?: measureSize(uri)
        if (size <= 0) {
            respondError(client, 404, "Not Found")
            return
        }
        val plan = planDirectRange(size, rangeHeader, timeSeekHeader)
        if (plan == null) {
            respondError(client, 416, "Range Not Satisfiable")
            return
        }
        writeHeaders(client, size, plan.start, plan.end, plan.partial, body = true, plan.extraHeaders)
        val out = client.getOutputStream()
        context.contentResolver.openInputStream(uri)?.use { input ->
            var toSkip = plan.start
            while (toSkip > 0) {
                val skipped = input.skip(toSkip)
                if (skipped <= 0) break
                toSkip -= skipped
            }
            copyStream(input, out, plan.end - plan.start + 1)
        }
        out.flush()
    }

    private class DirectRangePlan(
        val start: Long,
        val end: Long,
        val partial: Boolean,
        val extraHeaders: String
    )

    /**
     * v11 — Decide da quale byte servire il file DIRETTO. Due linguaggi di
     * seek, entrambi onorati (come fa UMS con le TV LG/Samsung):
     *  - TimeSeekRange.dlna.org "npt=X-" → X secondi convertiti in byte con
     *    la proporzione dimensione/durata (è così che NetCast chiede il seek);
     *  - Range "bytes=A-B" → byte diretti (Tizen, player generici).
     * Risponde sempre con l'header TimeSeekRange che dichiara l'intervallo
     * servito, così la TV sa a che punto del film è finita.
     */
    private fun planDirectRange(size: Long, rangeHeader: String?, timeSeekHeader: String?): DirectRangePlan? {
        var start = 0L
        var end = size - 1
        var partial = false
        var extra = ""
        val durMs = servedDurationMs
        val npt = parseTimeSeekStartSeconds(timeSeekHeader)
        if (npt != null && durMs > 0) {
            val durSec = durMs / 1000.0
            val clamped = npt.coerceIn(0.0, durSec)
            if (clamped > 0.5) {
                // stima del byte: proporzione lineare (UMS fa lo stesso per i
                // file diretti; il demuxer della TV risincronizza al cluster)
                start = ((clamped / durSec) * size).toLong().coerceIn(0L, size - 1)
                partial = true
            }
            extra += "TimeSeekRange.dlna.org: npt=" + formatNptSeconds(clamped) + "-" +
                formatNptSeconds(durSec) + "/" + formatNptSeconds(durSec) + "\r\n"
        } else if (rangeHeader != null) {
            val m = Regex("bytes=(\\d*)-(\\d*)").find(rangeHeader)
            if (m != null) {
                partial = true
                start = m.groupValues[1].toLongOrNull() ?: 0L
                end = m.groupValues[2].toLongOrNull()?.coerceAtMost(size - 1) ?: (size - 1)
                if (start > end || start >= size) return null
            }
        }
        // v11: extent dichiarato una volta per tutte, così la TV sa QUANTO può
        // cercare (senza questo le LG disegnano una barra che non si può usare).
        if (durMs > 0) {
            val durSec = durMs / 1000.0
            extra += "availableSeekRange.dlna.org: npt=0.000-" + formatNptSeconds(durSec) +
                "/" + formatNptSeconds(durSec) + " bytes=0-" + (size - 1) + "\r\n"
        }
        return DirectRangePlan(start, end, partial, extra)
    }

    private fun writeHeaders(
        client: Socket, size: Long, start: Long, end: Long, partial: Boolean, body: Boolean,
        extraHeaders: String = ""
    ) {
        val out = client.getOutputStream()
        val status = if (partial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
        val bodyLength = (end - start + 1).coerceAtLeast(0L)
        val headers = buildString {
            append(status).append("\r\n")
            append("Server: PortalStreamPro\r\n")
            append("Content-Type: ").append(servedMime).append("\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: ").append(bodyLength).append("\r\n")
            if (partial) {
                append("Content-Range: bytes ").append(start).append('-').append(end)
                    .append('/').append(size).append("\r\n")
            }
            append(extraHeaders)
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

    private fun subsHeaders(subs: File, body: Boolean, contentType: String = "text/srt; charset=utf-8"): String = buildString {
        append("HTTP/1.1 200 OK\r\n")
        append("Server: PortalStreamPro\r\n")
        append("Content-Type: ").append(contentType).append("\r\n")
        append("Access-Control-Allow-Origin: *\r\n")
        append("Content-Length: ").append(subs.length()).append("\r\n")
        append("Accept-Ranges: none\r\n")
        append("transferMode.dlna.org: Interactive\r\n")
        append("Connection: close\r\n")
        append("Cache-Control: no-store\r\n")
        append("\r\n")
    }

    private fun writeSubsHead(client: Socket, subs: File, contentType: String = "text/srt; charset=utf-8") {
        try {
            client.getOutputStream().use { it.write(subsHeaders(subs, body = false, contentType).toByteArray(Charsets.UTF_8)) }
        } catch (_: Exception) {}
    }

    private fun respondSubtitles(client: Socket, subs: File, contentType: String = "text/srt; charset=utf-8") {
        try {
            val out = client.getOutputStream()
            out.write(subsHeaders(subs, body = true, contentType).toByteArray(Charsets.UTF_8))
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
            } catch (_: Exception) {}
        }
        if (name.isNullOrBlank()) {
            name = uri.lastPathSegment?.substringAfterLast('/')
        }
        var result = name?.takeIf { it.isNotBlank() } ?: "video"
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
