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
    private const val SERVER_ID = "pslocal"

    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private val threadPool = Executors.newCachedThreadPool()

    // Contesto corrente del file servito: UNO per volta (il player trasmette
    // un contenuto alla volta; quando cambi file si chiama startFor di nuovo).
    @Volatile private var servedUri: Uri? = null
    @Volatile private var servedMime: String = "video/mp4"
    @Volatile private var servedSize: Long = -1L
    @Volatile private var resolverContext: Context? = null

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
            val socket = ServerSocket(0).apply {
                reuseAddress = true
                performancePreferences(0, 1, 2) // priorità latenza > banda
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
        return "http://$ip:${socket.localPort}/$SERVER_ID/${fileNameOf(fileUri)}"
    }

    /** MIME del file correntemente servito (per la UI e il receiver). */
    val servedMimeType: String
        get() = servedMime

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
            val requestLine = client.getInputStream().bufferedReader(Charsets.UTF_8).readLine() ?: return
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
            val rangeHeader = readHeader(client, "Range")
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

    // Legge gli header fino alla riga vuota e restituisce il valore di [name]
    private fun readHeader(client: Socket, name: String): String? {
        val reader = client.getInputStream().bufferedReader(Charsets.UTF_8)
        var current: String? = reader.readLine()
        while (current != null && current.isNotBlank()) {
            val idx = current.indexOf(':')
            if (idx > 0) {
                val key = current.substring(0, idx).trim()
                if (key.equals(name, ignoreCase = true)) {
                    return current.substring(idx + 1).trim()
                }
            }
            current = reader.readLine()
        }
        return null
    }

    private fun respondHead(client: Socket, uri: Uri, rangeHeader: String?) {
        val size = servedSize.takeIf { it > 0 } ?: measureSize(uri)
        writeHeaders(client, size, rangeHeader, body = false)
        client.getOutputStream().flush()
    }

    private fun respondGet(client: Socket, uri: Uri, rangeHeader: String?) {
        val context = resolverContext ?: return
        val size = servedSize.takeIf { it > 0 } ?: measureSize(uri)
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
        writeHeaders(client, size, if (partial) "bytes=$start-$end" else null, body = true, partial = partial)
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
        client: Socket, size: Long, contentRange: String?, body: Boolean, partial: Boolean = false
    ) {
        val out = client.getOutputStream()
        val status = if (partial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
        val headers = buildString {
            append(status).append("\r\n")
            append("Server: PortalStreamPro\r\n")
            append("Content-Type: ").append(servedMime).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: ").append(if (contentRange != null) {
                contentRange.substringAfter("bytes=").substringBefore('.').let {
                    // "start-end" -> lunghezza = end-start+1
                    val s = it.substringBefore('-').toLongOrNull() ?: 0L
                    val e = size - 1
                    (e - s + 1).coerceAtLeast(0)
                }
            } else size).append("\r\n")
            if (contentRange != null) append("Content-Range: bytes ").append(contentRange).append("/").append(size).append("\r\n")
            append("Connection: close\r\n")
            append("Cache-Control: no-store\r\n")
            append("\r\n")
        }
        out.write(headers.toByteArray(Charsets.UTF_8))
        if (!body) out.flush()
    }

    private fun copyStream(input: java.io.InputStream, out: OutputStream, maxBytes: Long) {
        val buf = ByteArray(64 * 1024)
        var remaining = maxBytes
        var read: Int
        while (remaining > 0 && input.read(buf).also { read = it } >= 0) {
            val chunk = minOf(read, remaining.toInt())
            out.write(buf, 0, chunk)
            remaining -= chunk
        }
        if (remaining == maxBytes) Log.w(TAG, "Nessun byte inviato (file non leggibile?)")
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

    private fun fileNameOf(uri: Uri): String {
        val name = uri.lastPathSegment?.substringAfterLast('/')
            ?: "video.mp4"
        return java.net.URLEncoder.encode(name, "UTF-8")
            .replace("+", "%20")
            .replace("%2E", ".")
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
