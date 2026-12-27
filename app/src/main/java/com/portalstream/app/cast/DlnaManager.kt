package com.portalstream.app.cast

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 📡 DLNA / UPnP AVTransport (stile BubbleUPnP Pro) per PortalStreamPro.
 *
 * Complemento del Cast Google: copre Smart TV, soundbar e renderer UPnP che il
 * framework Cast non vede. Funziona in due fasi:
 *
 *  1) DISCOVERY SSDP: si spedisce un M-SEARCH in multicast (239.255.255.250:1900)
 *     e si raccolgono per qualche secondo le risposte LOCATION dei renderer;
 *     poi si scarica il descrittore XML di ogni dispositivo per ricavarne
 *     nome amichevole e URL di controllo AVTransport.
 *
 *  2) TRASMISSIONE SOAP: SetAVTransportURI (con metadati DIDL-Lite minimi,
 *     come fa BubbleUPnP) + Play. Poi un poller ogni secondo legge
 *     GetPositionInfo/GetTransportInfo per posizione, durata e stato sul
 *     telecomando del telefono.
 *
 * I file locali (content:// / file:// / percorsi) non sono raggiungibili dalla
 * TV: per quelli l'activity passa un URL servito da LocalStreamServer, che
 * trasmette il file dal telefono verso il renderer via HTTP con supporto Range.
 */
object DlnaManager {

    private const val TAG = "DlnaManager"
    private const val SSDP_HOST = "239.255.255.250"
    private const val SSDP_PORT = 1900
    private const val AV_TRANSPORT_TYPE = "urn:schemas-upnp-org:service:AVTransport:1"

    /** Renderer DLNA trovato sulal rete durante il discovery. */
    data class DlnaRenderer(
        val id: String,          // USN univoco del dispositivo
        val name: String,        // nome amichevole (friendlyName del descrittore)
        val controlUrl: URL       // URL SOAP assoluto del servizio AVTransport
    )

    // ---- Stato osservabile dalla UI Compose -------------------------------
    var renderers by mutableStateOf<List<DlnaRenderer>>(emptyList())
        private set
    var isScanning by mutableStateOf(false)
        private set
    var isDlnaCasting by mutableStateOf(false)
        private set
    var currentDeviceName by mutableStateOf("")
        private set
    var isRemotePlaying by mutableStateOf(false)
        private set
    var remotePositionMs by mutableStateOf(0L)
        private set
    var remoteDurationMs by mutableStateOf(0L)
        private set

    private var currentRenderer: DlnaRenderer? = null
    private var pollJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    //Contesto applicativo per il discovery chiamato dalla UI (non sempre ha un
    // context: il MulticastLock serve solo se lo SSDP va in multicast WiFi)
    @Volatile private var appContext: Context? = null

    /** Registra il contesto applicativo per discoverSafe (chiamato in onCreate). */
    fun initialize(context: Context) {
        appContext = context.applicationContext
    }

    /** Discovery dalla UI senza passare il contesto (usa quello registrato). */
    suspend fun discoverSafe(): List<DlnaRenderer> {
        val ctx = appContext ?: run {
            renderers = emptyList()
            return emptyList()
        }
        return discover(ctx)
    }

    //Cache dei descrittori già scaricati (il discovery ripete spesso)
    private val descriptionCache = ConcurrentHashMap<String, String>()

    /**
     * Discovery SSDP dei MediaRenderer sulla rete. Raccoglie le risposte per
     * [timeoutMs] (3 M-SEARCH con ST diversi: non tutti i device rispondono a
     * tutti), scarica i descrittori e aggiorna [renderers].
     */
    @SuppressLint("WifiManagerPotentialLeak") // MulticastLock sempre rilasciato nel finally
    suspend fun discover(context: Context, timeoutMs: Long = 4000L): List<DlnaRenderer> {
        isScanning = true
        val wifiLock = acquireMulticastLock(context)
        try {
            val locations = ssdpSearch(timeoutMs)
            val found = mutableListOf<DlnaRenderer>()
            val seen = mutableSetOf<String>()
            for (location in locations) {
                val udn = location.substringAfter("uuid:").substringBefore("::")
                if (udn.isNotBlank() && !seen.add(udn)) continue
                val renderer = parseRendererDescription(location) ?: continue
                if (found.none { it.id == renderer.id }) found.add(renderer)
            }
            renderers = found
            return found
        } finally {
            try { wifiLock?.release() } catch (_: Exception) {}
            isScanning = false
        }
    }

    private fun acquireMulticastLock(context: Context): WifiManager.MulticastLock? {
        return try {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE)
                as? WifiManager ?: return null
            // MulticastLock è una INNER CLASS di WifiManager: NON si costruisce
            // direttamente ("Constructor of inner class MulticastLock can be
            // called only with receiver of containing class") ma tramite il
            // factory del sistema, che la registra sul servizio WiFi.
            wifi.createMulticastLock("portalstream_ssdp").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "MulticastLock non disponibile: ${e.message}")
            null
        }
    }

    /** M-SEARCH in multicast e raccolta delle risposte LOCATION fino al timeout. */
    private suspend fun ssdpSearch(timeoutMs: Long): List<String> = ArrayList<String>().also { out ->
        val socket = DatagramSocket(0).apply {
            broadcast = true
            soTimeout = 1000
        }
        try {
            val targets = listOf(
                "urn:schemas-upnp-org:device:MediaRenderer:1",
                "urn:schemas-upnp-org:device:MediaRenderer:2",
                "ssdp:all"
            )
            val group = InetAddress.getByName(SSDP_HOST)
            val started = System.currentTimeMillis()
            for (st in targets) {
                val search = ("M-SEARCH * HTTP/1.1\r\n" +
                    "HOST: $SSDP_HOST:$SSDP_PORT\r\n" +
                    "MAN: \"ssdp:discover\"\r\n" +
                    "MX: 3\r\n" +
                    "ST: $st\r\n\r\n").toByteArray(Charsets.UTF_8)
                socket.send(DatagramPacket(search, search.size, group, SSDP_PORT))
            }
            val buf = ByteArray(4096)
            while (System.currentTimeMillis() - started < timeoutMs) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                }
                val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                val location = Regex("(?i)^LOCATION:\\s*(.+)$", RegexOption.MULTILINE)
                    .find(text)?.groupValues?.get(1)?.trim()
                    .also { l -> Log.d(TAG, "SSDP risposta: ${text.substringBefore("\r\n\r\n").lineSequence().firstOrNull()}") }
                if (!location.isNullOrBlank() && out.none { it.equals(location, ignoreCase = true) }) {
                    out.add(location)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "ssdpSearch: ${e.message}")
        } finally {
            socket.close()
        }
    }

    /**
     * Scarica il descrittore XML del dispositivo e lo riduce a un DlnaRenderer:
     * serve SOLO se ha un servizio AVTransport (cioè è un renderer, non un
     * media server né un route Wi-Fi).
     */
    private fun parseRendererDescription(locationUrl: String): DlnaRenderer? {
        return try {
            val xml = descriptionCache[locationUrl] ?: fetchText(URL(locationUrl), timeoutMs = 3000)
                ?.also { descriptionCache[locationUrl] = it } ?: return null
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
            // <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
            val deviceType = findFirstText(doc.documentElement, "deviceType") ?: return null
            if (!deviceType.contains("MediaRenderer", ignoreCase = true)) return null
            val friendlyName = findFirstText(doc.documentElement, "friendlyName")
                ?: return null // niente nome = descrittore incompleto, scarta
            // cerca il primo servizio AVTransport del descrittore
            val services = doc.getElementsByTagName("service")
            for (i in 0 until services.length) {
                val node = services.item(i)
                val type = findFirstText(node as org.w3c.dom.Element, "serviceType") ?: continue
                if (!type.contains("AVTransport", ignoreCase = true)) continue
                val controlPath = findFirstText(node, "controlURL") ?: continue
                val controlUrl = URL(URL(locationUrl), controlPath) // risolve i relativi
                val udn = findFirstText(doc.documentElement, "UDN")
                return DlnaRenderer(
                    id = udn?.substringAfter("uuid:") ?: locationUrl,
                    name = friendlyName,
                    controlUrl = controlUrl
                )
            }
            null
        } catch (e: Exception) {
            Log.w(TAG, "parseRendererDescription($locationUrl): ${e.message}")
            null
        }
    }

    /**
     * Connette il renderer scelto e avvia la riproduzione dell'URL
     * (stream remoto del portale OPPURE URL servito da LocalStreamServer per i
     * file locali). Ritorna false se il renderer rifiuta il comando.
     *
     * FIX "IL RENDERER DLNA HA RIFIUTATO IL CONTENUTO" (v5.1→v6):
     *  1. DIDL-Lite ora include <res> con protocolInfo: molte Smart TV
     *     (Samsung/LG) rifiutano metadata senza la risorsa dichiarata.
     *  2. Se SetAVTransportURI fallisce CON metadata, si riprova SENZA
     *     metadata (CurrentURIMetaData vuoto): alcuni renderer accettano
     *     l'URL nudo ma respingono DIDL incompleto.
     *  3. La diagnosi dell'errore SOAP (codice UPnP 701/716) va nel log e
     *     nel messaggio all'utente, così si capisce COSA ha rifiutato la TV.
     */
    suspend fun connectAndPlay(rendererId: String, url: String, title: String): Boolean {
        val renderer = renderers.firstOrNull { it.id == rendererId } ?: currentRenderer ?: run {
            // il renderer può venire da un discovery precedente alla rotazione: usa il nome
            Log.w(TAG, "Renderer $rendererId non in elenco")
            return false
        }
        currentRenderer = renderer
        currentDeviceName = renderer.name

        val didl = buildDidlMetadata(url, title)
        val setOk = soapCallLogged(renderer.controlUrl, "SetAVTransportURI") { instanceId(it) +
            "<CurrentURI>${xmlEscape(url)}</CurrentURI>" +
            "<CurrentURIMetaData>${xmlEscape(didl)}</CurrentURIMetaData>" }
        if (!setOk) {
            // FALLBACK: stesso comando SENZA metadata. Parecchi renderer (spec. TV
            // Samsung) accettano l'URL puro ma rifiutano DIDL senza campi extra.
            Log.w(TAG, "SetAVTransportURI con metadata rifiutato da ${renderer.name}: retry senza metadata")
            val bareOk = soapCallLogged(renderer.controlUrl, "SetAVTransportURI") { instanceId(it) +
                "<CurrentURI>${xmlEscape(url)}</CurrentURI>" +
                "<CurrentURIMetaData></CurrentURIMetaData>" }
            if (!bareOk) {
                Log.e(TAG, "SetAVTransportURI rifiutato da ${renderer.name} anche senza metadata")
                return false
            }
        }
        val playOk = soapCall(renderer.controlUrl, "Play") { instanceId(it) + "<Speed>1</Speed>" }
        if (!playOk) {
            Log.e(TAG, "Play rifiutato da ${renderer.name}")
            return false
        }
        isDlnaCasting = true
        isRemotePlaying = true
        startPoller()
        Log.d(TAG, "DLNA attivo su ${renderer.name}: $url")
        return true
    }

    /** Ulteriore dettaglio dell'errore rifiutato, per la UI (null se tutto ok). */
    var lastDlnaError by mutableStateOf<String?>(null)
        private set

    /** Ultimo errore SOAP estratto dalla risposta del renderer (diagnostica). */
    @Volatile private var lastSoapError: String? = null

    fun play() {
        val r = currentRenderer ?: return
        scope.launch { soapCall(r.controlUrl, "Play") { instanceId(it) + "<Speed>1</Speed>" } }
        isRemotePlaying = true
    }

    fun pause() {
        val r = currentRenderer ?: return
        scope.launch { soapCall(r.controlUrl, "Pause") { instanceId(it) } }
        isRemotePlaying = false
    }

    /** Seek assoluto in millisecondi: la specifica UPnP usa REL_TIME "H:MM:SS". */
    fun seekTo(positionMs: Long) {
        val r = currentRenderer ?: return
        val relTime = formatRelTime(positionMs)
        scope.launch {
            soapCall(r.controlUrl, "Seek") { instanceId(it) +
                "<Unit>REL_TIME</Unit><Target>${relTime}</Target>" }
        }
        remotePositionMs = positionMs
    }

    fun seekBy(deltaMs: Long) {
        seekTo((remotePositionMs + deltaMs).coerceIn(0L, if (remoteDurationMs > 0) remoteDurationMs else Long.MAX_VALUE))
    }

    /** Interrompe la trasmissione: comando Stop al renderer + reset dello stato. */
    fun endSession() {
        val r = currentRenderer
        pollJob?.cancel()
        pollJob = null
        if (r != null) {
            scope.launch {
                try {
                    soapCall(r.controlUrl, "Stop") { instanceId(it) }
                } catch (_: Exception) {}
            }
        }
        currentRenderer = null
        isDlnaCasting = false
        isRemotePlaying = false
        remotePositionMs = 0L
        remoteDurationMs = 0L
        currentDeviceName = ""
        lastDlnaError = null
    }

    /** Da chiamare in onDestroy dell'activity: cancella poller e comandi pendenti. */
    fun shutdown() {
        pollJob?.cancel()
        pollJob = null
        // i comandi SOAP in volo vengono lasciati finire (graceful): il renderer
        // riceve comunque lo Stop di endSession se la trasmissione era attiva
    }

    // (helper rimosso: non serve cancellare lo scope dell'object singleton)

    // =====================================================================
    // Poller dello stato remoto (posizione/durata/stato trasporto)
    // =====================================================================

    private fun startPoller() {
        pollJob?.cancel()
        pollJob = scope.launch {
            var tick = 0
            while (true) {
                val renderer = currentRenderer ?: break
                try {
                    val body = soapCallRaw(renderer.controlUrl, "GetPositionInfo") { instanceId(it) }
                    if (body != null) {
                        parsePositionInfo(body)?.let { (posMs, durMs) ->
                            remotePositionMs = posMs
                            if (durMs > 0) remoteDurationMs = durMs
                        }
                    }
                    // ogni 2 tick interroga anche lo stato PLAYING/PAUSED
                    if (tick % 2 == 0) {
                        val tBody = soapCallRaw(renderer.controlUrl, "GetTransportInfo") { instanceId(it) }
                        val state = tBody?.let { findFirstTextInXml(it, "CurrentTransportState") }
                        if (state != null) {
                            isRemotePlaying = state.equals("PLAYING", ignoreCase = true)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "poll: ${e.message}")
                }
                tick++
                kotlinx.coroutines.delay(1000)
            }
        }
    }

    private fun parsePositionInfo(soapBody: String): Pair<Long, Long>? {
        return try {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(ByteArrayInputStream(soapBody.toByteArray(Charsets.UTF_8)))
            val rel = findFirstText(doc.documentElement, "RelTime")
            val dur = findFirstText(doc.documentElement, "TrackDuration")
            if (rel == null) return null
            Pair(parseRelTime(rel), dur?.let { parseRelTime(it) } ?: 0L)
        } catch (e: Exception) {
            null
        }
    }

    // "1:23:45" (oppure "01:23:45.500" su alcuni renderer) -> millisecondi
    private fun parseRelTime(t: String): Long {
        return try {
            val parts = t.trim().removeSuffix(".000").split(":")
            val h = parts.getOrNull(0)?.toIntOrNull() ?: 0
            val m = parts.getOrNull(1)?.toIntOrNull() ?: 0
            val s = parts.getOrNull(2)?.substringBefore(".")?.toDoubleOrNull()?.toInt() ?: 0
            ((h * 3600L + m * 60L + s) * 1000L)
        } catch (_: Exception) {
            0L
        }
    }

    private fun formatRelTime(ms: Long): String {
        val total = ms / 1000
        return String.format(
            java.util.Locale.US, "%d:%02d:%02d",
            total / 3600, (total % 3600) / 60, total % 60
        )
    }

    // =====================================================================
    // SOAP / XML helpers
    // =====================================================================

    private fun instanceId(@Suppress("UNUSED_PARAMETER") tag: String): String =
        "<InstanceID>0</InstanceID>"

    private fun xmlEscape(s: String): String = s
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

    /**
     * DIDL-Lite completo (v6): titolo + <res> con protocolInfo e size. Molte
     * Smart TV (Samsung/LG) rifiutano metadata senza la risorsa dichiarata:
     * il <res> dice al renderer che protocollo/MIME aspettarsi dall'URL.
     * protocolInfo formato DLNA: "http-get:*:MIME:DLNA.ORG_PN=xxx" — qui si
     * usa il profilo generico, accettato da tutti i renderer.
     */
    private fun buildDidlMetadata(url: String, title: String): String {
        val cleanTitle = title.ifBlank { "Video" }
        val mime = LocalStreamServer.guessMimeFor(url)
        val protocolInfo = "http-get:*:$mime:*"
        return ("<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
            "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
            "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">" +
            "<item id=\"0\" parentID=\"-1\" restricted=\"1\">" +
            "<dc:title>${xmlEscape(cleanTitle)}</dc:title>" +
            "<upnp:class>object.item.videoItem</upnp:class>" +
            "<res protocolInfo=\"$protocolInfo\">${xmlEscape(url)}</res>" +
            "</item></DIDL-Lite>")
    }

    /** Invia l'azione SOAP AVTransport; ritorna true se HTTP 200. */
    private suspend fun soapCall(
        controlUrl: URL, action: String, buildArgs: (String) -> String
    ): Boolean = soapCallRaw(controlUrl, action, buildArgs) != null

    /**
     * Come soapCall ma estrae la diagnosi dell'errore SOAP (errorCode/
     * errorDescription) e la pubblica in [lastDlnaError] per la UI.
     */
    private suspend fun soapCallLogged(
        controlUrl: URL, action: String, buildArgs: (String) -> String
    ): Boolean {
        lastDlnaError = null
        val ok = soapCallRaw(controlUrl, action, buildArgs) != null
        if (!ok) {
            lastDlnaError = lastSoapError ?: "Comando $action rifiutato dal renderer"
        }
        return ok
    }

    /** Come soapCall ma ritorna il body della risposta per le azioni di lettura. */
    private fun soapCallRaw(
        controlUrl: URL, action: String, buildArgs: (String) -> String
    ): String? {
        val body = ("<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body>" +
            "<u:$action xmlns:u=\"$AV_TRANSPORT_TYPE\">" +
            buildArgs(action) +
            "</u:$action>" +
            "</s:Body></s:Envelope>")
        var conn: HttpURLConnection? = null
        return try {
            conn = (controlUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4000
                readTimeout = 8000
                doOutput = true
                setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                setRequestProperty("SOAPACTION", "\"$AV_TRANSPORT_TYPE#$action\"")
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code in 200..299) {
                conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            } else {
                // Diagnosi dell'errore SOAP: la risposta contiene <errorCode> e
                // <errorDescription> UPnP (701 = transition not available,
                // 716 = resource not found, 718 = MIME non supportato...).
                lastSoapError = try {
                    val errBody = conn.errorStream?.use { it.readBytes().toString(Charsets.UTF_8) }
                    if (errBody != null) {
                        val ec = findFirstTextInXml(errBody, "errorCode")
                        val ed = findFirstTextInXml(errBody, "errorDescription")
                        when {
                            ec != null && ed != null -> "UPnP $ec: $ed"
                            ec != null -> "UPnP $ec"
                            else -> "HTTP $code da ${controlUrl.host}"
                        }
                    } else {
                        "HTTP $code da ${controlUrl.host}"
                    }
                } catch (_: Exception) {
                    "HTTP $code da ${controlUrl.host}"
                }
                Log.w(TAG, "SOAP $action -> $lastSoapError")
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "SOAP $action: ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun fetchText(url: URL, timeoutMs: Int): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
            }
            if (conn.responseCode in 200..299) {
                conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            } else null
        } catch (e: Exception) {
            Log.w(TAG, "fetchText(${url.host}): ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** Trova il testo del primo elemento con quel nome (con o senza namespace). */
    private fun findFirstText(root: org.w3c.dom.Element, tag: String): String? {
        return try {
            val nodes = root.getElementsByTagName(tag)
            if (nodes.length > 0) nodes.item(0).textContent?.trim() else null
        } catch (_: Exception) {
            null
        }
    }

    private fun findFirstTextInXml(xml: String, tag: String): String? {
        return try {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
            findFirstText(doc.documentElement, tag)
        } catch (_: Exception) {
            null
        }
    }
}
