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
import java.io.File
import java.net.DatagramPacket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.xml.parsers.DocumentBuilderFactory

object DlnaManager {

    private const val TAG = "DlnaManager"
    private const val SSDP_HOST = "239.255.255.250"
    private const val SSDP_PORT = 1900
    private const val AV_TRANSPORT_TYPE = "urn:schemas-upnp-org:service:AVTransport:1"
    private const val CONNECTION_MANAGER_TYPE = "urn:schemas-upnp-org:service:ConnectionManager:1"

    /** Come viene consegnato il contenuto al renderer (v9):
     *  DIRECT = file servito tale e quale dal LocalStreamServer (seek REL_TIME);
     *  REMUX = contenitore cambiato in MPEG-TS senza ricodifica (sottotitoli
     *          rimossi; seek riavviando il flusso);
     *  TRANSCODE = H.264+AAC in tempo reale (seek come REMUX). */
    enum class StreamKind { DIRECT, REMUX, TRANSCODE }

    /** Flag DLNA "contenuto nativo, seek possibile" (identici a UniversalMediaServer). */
    private const val DLNA_CONTENT_FEATURES =
        "DLNA.ORG_OP=11;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"

    /** Cache dei SinkProtocolInfo per renderer (yaacc: GetProtocolInfo sincrono). */
    private val sinkInfoCache = java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    /** Renderer DLNA trovato sulla rete durante il discovery. */
    data class DlnaRenderer(
        val id: String,          // UDN/USN univoco del dispositivo
        val name: String,        // nome amichevole (friendlyName del descrittore)
        val controlUrl: URL,       // URL SOAP assoluto del servizio AVTransport
        val cmControlUrl: URL? = null  // URL SOAP del ConnectionManager (GetProtocolInfo)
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

    // ---- Stato v9: modalità di consegna + sottotitoli + fallback --------
    /** Come viene consegnato il flusso corrente (per il routing del seek). */
    var currentKind by mutableStateOf(StreamKind.DIRECT)
        private set
    /** Tracce sottotitoli del file in trasmissione (per il pulsante [CC]). */
    var availableSubtitleTracks by mutableStateOf<List<SubTrackInfo>>(emptyList())
        private set
    /** Sottotitoli attualmente ATTIVI sulla TV (null = spenti). */
    var activeSubtitleTrack by mutableStateOf<SubTrackInfo?>(null)
        private set
    /** Messaggio di notifica del fallback automatico (toast una tantum). */
    var fallbackNotice by mutableStateOf<String?>(null)
        private set

    /** La UI chiama questo dopo aver mostrato il toast del fallback. */
    fun clearFallbackNotice() {
        fallbackNotice = null
    }

    private var currentSourceUrl: String? = null
    private var currentStreamUrl: String? = null
    private var currentTitle: String = ""
    private var currentProbe: MediaProbeInfo? = null
    private var fallbackTried = false
    private var stalledTicks = 0
    // v10: contatore separato per lo stallo "silenzioso": TV che restano in
    // TRANSITIONING con l'errore a schermo senza mai passare per STOPPED.
    private var transitionTicks = 0
    private var pendingSubsUrl: String? = null
    // v11: base (ms) da cui è partita la sessione convertita CORRENTE. Dopo un
    // seek riavviando il flusso, la TV riporta RelTime da 0: senza questa base
    // la UI mostrerebbe il film ricominciato da capo. remotePositionMs esposta
    // alla UI = dlnaBaseMs + RelTime della TV (stesso schema del Cast v10).
    private var dlnaBaseMs = 0L
    // v11: etichetta dei sottotitoli SCARICATI da OpenSubtitles attivi sulla TV
    // (null = spenti). Sostituisce activeSubtitleTrack nel pilotare il pallino
    // acceso/spento del pulsante [CC], perché ora le tracce non vengono più
    // estratte dal file ma scaricate da internet.
    var activeSubsLabel by mutableStateOf<String?>(null)
        private set

    private fun clearStreamState() {
        currentSourceUrl = null
        currentStreamUrl = null
        currentTitle = ""
        currentProbe = null
        currentKind = StreamKind.DIRECT
        availableSubtitleTracks = emptyList()
        activeSubtitleTrack = null
        pendingSubsUrl = null
        fallbackTried = false
        stalledTicks = 0
        transitionTicks = 0
        dlnaBaseMs = 0L
        activeSubsLabel = null
    }

    // v11: true se la sessione DLNA corrente trasmette un FILE LOCALE (e non un
    // live del portale): lo usa la UI per mostrare il pulsante [CC] (i
    // sottotitoli OpenSubtitles hanno senso solo per un video locale con un
    // titolo riconoscibile).
    fun currentSourceIsLocalFile(): Boolean {
        val src = currentSourceUrl ?: return false
        return src.startsWith("content://") || src.startsWith("file") ||
            (src.startsWith("/") && !com.portalstream.app.streaming.TorrentStreamEngine.isTorrentSource(src))
    }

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

    //Cache dei descrittori giÃ  scaricati (il discovery ripete spesso)
    private val descriptionCache = ConcurrentHashMap<String, String>()

    @SuppressLint("WifiManagerPotentialLeak") // MulticastLock sempre rilasciato nel finally
    suspend fun discover(context: Context, timeoutMs: Long = 5000L): List<DlnaRenderer> {
        isScanning = true
        val wifiLock = acquireMulticastLock(context)
        try {
            val locations = ssdpSearch(timeoutMs)
            val found = mutableListOf<DlnaRenderer>()
            val seen = mutableSetOf<String>()
            for (location in locations) {
                val renderer = parseRendererDescription(location) ?: continue
                // dedup per UDN (stesso device visto da M-SEARCH + NOTIFY + ST diversi)
                if (renderer.id.isNotBlank() && !seen.add(renderer.id)) continue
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
            
            wifi.createMulticastLock("portalstream_ssdp").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "MulticastLock non disponibile: ${e.message}")
            null
        }
    }

    private fun bestIPv4Interface(): NetworkInterface? {
        return try {
            val candidates = NetworkInterface.getNetworkInterfaces().asSequence()
                .filter { it.isUp && !it.isLoopback }
                .filter { nif -> nif.inetAddresses.asSequence().any { it is java.net.Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress } }
                .toList()
            if (candidates.isEmpty()) return null
            // 1) interfacce Wi-Fi/hotspot/ethernet con IP privato
            candidates.firstOrNull { nif ->
                val name = nif.name.lowercase(Locale.ROOT)
                (name.contains("wlan") || name.contains("ap") || name.contains("eth") || name.contains("usb")) &&
                    nif.hasPrivateIPv4()
            }
                // 2) qualsiasi interfaccia con IP privato (hotspot con nomi strani)
                ?: candidates.firstOrNull { it.hasPrivateIPv4() }
                // 3) ultima spiaggia: la prima con un IPv4 qualsiasi
                ?: candidates.first()
        } catch (e: Exception) {
            Log.w(TAG, "bestIPv4Interface: ${e.message}")
            null
        }
    }

    private fun NetworkInterface.hasPrivateIPv4(): Boolean {
        return inetAddresses.asSequence().any { addr ->
            addr is java.net.Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress &&
                (addr.isSiteLocalAddress || addr.hostAddress?.startsWith("10.") == true)
        }
    }

    private fun ssdpSearch(timeoutMs: Long): List<String> {
        val foundLocations = ConcurrentHashMap.newKeySet<String>()
        val started = System.currentTimeMillis()
        val iface = bestIPv4Interface()
        if (iface != null) {
            Log.d(TAG, "SSDP bind su interfaccia: ${iface.name}")
        } else {
            Log.w(TAG, "SSDP: nessuna interfaccia IPv4 disponibile (rete?)")
        }

        // --- CANALE 1: risposte unicast alle M-SEARCH (socket effimero) ---
        val searchSocket = MulticastSocket(0).apply {
            broadcast = true
            soTimeout = 800
            reuseAddress = true
            try {
                if (iface != null) networkInterface = iface
            } catch (_: Exception) {}
        }

        val notifySocket: MulticastSocket? = try {
            val s = MulticastSocket(null as SocketAddress?)   // NON ancora legato
            s.reuseAddress = true
            s.bind(InetSocketAddress(SSDP_PORT))
            s.soTimeout = 800
            try {
                if (iface != null) s.networkInterface = iface
            } catch (_: Exception) {}
            val group = InetAddress.getByName(SSDP_HOST)
            @Suppress("DEPRECATION")
            s.joinGroup(InetSocketAddress(group, SSDP_PORT), iface ?: s.networkInterface)
            s
        } catch (e: Exception) {
            Log.w(TAG, "Listener NOTIFY su :1900 non attivabile: ${e.message}")
            null
        }

        val notifyThread = Thread {
            val buf = ByteArray(4096)
            while (System.currentTimeMillis() - started < timeoutMs) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    notifySocket?.receive(packet)
                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    // solo annunci ssdp:alive con LOCATION (byebye non serve)
                    if (text.startsWith("NOTIFY", ignoreCase = true) &&
                        text.contains("ssdp:alive", ignoreCase = true)
                    ) {
                        extractLocation(text)?.let { foundLocations.add(it) }
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: Exception) {
                }
            }
        }.apply {
            name = "SsdpNotifyListener"
            isDaemon = true
        }
        notifyThread.start()

        // ST multipli: le webOS ignorano ssdp:all e rispondono agli ST specifici
        val targets = listOf(
            "urn:schemas-upnp-org:device:MediaRenderer:1",
            "urn:schemas-upnp-org:device:MediaRenderer:2",
            "urn:schemas-upnp-org:device:MediaRenderer:3",
            "urn:schemas-upnp-org:service:AVTransport:1",
            "urn:schemas-upnp-org:service:AVTransport:2",
            "urn:schemas-upnp-org:service:RenderingControl:1",
            "upnp:rootdevice",
            "ssdp:all"
        )
        val group = InetAddress.getByName(SSDP_HOST)
        try {
            val buf = ByteArray(4096)
            // Raffiche di M-SEARCH per tutto il timeout: SSDP Ã¨ in UDP = lossy,
            // e MX=2 sparge le risposte su 2 secondi (BubbleUPnP "raffica" cosÃ¬).
            while (System.currentTimeMillis() - started < timeoutMs) {
                for (st in targets) {
                    val search = ("M-SEARCH * HTTP/1.1\r\n" +
                        "HOST: $SSDP_HOST:$SSDP_PORT\r\n" +
                        "MAN: \"ssdp:discover\"\r\n" +
                        "MX: 2\r\n" +
                        "ST: $st\r\n\r\n").toByteArray(Charsets.UTF_8)
                    try {
                        searchSocket.send(DatagramPacket(search, search.size, group, SSDP_PORT))
                    } catch (e: Exception) {
                        Log.w(TAG, "M-SEARCH $st: ${e.message}")
                    }
                }
                // ricevi le risposte per ~600ms prima della raffica successiva
                val burstDeadline = System.currentTimeMillis() + 600
                while (System.currentTimeMillis() < burstDeadline) {
                    val packet = DatagramPacket(buf, buf.size)
                    try {
                        searchSocket.receive(packet)
                        val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        if (text.startsWith("HTTP/1.", ignoreCase = true)) {
                            Log.d(TAG, "SSDP risposta da ${packet.address?.hostAddress}")
                            extractLocation(text)?.let { foundLocations.add(it) }
                        }
                    } catch (_: SocketTimeoutException) {
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "ssdpSearch: ${e.message}")
        } finally {
            try { searchSocket.close() } catch (_: Exception) {}
            try { notifySocket?.close() } catch (_: Exception) {}
        }
        Log.d(TAG, "SSDP terminato: ${foundLocations.size} LOCATION (${foundLocations.joinToString().take(300)})")
        return foundLocations.toList()
    }

    private fun extractLocation(text: String): String? {
        return Regex("(?i)^LOCATION:\\s*(.+)$", RegexOption.MULTILINE)
            .find(text)?.groupValues?.get(1)?.trim()
            ?.takeIf { it.startsWith("http") }
    }

    private fun parseRendererDescription(locationUrl: String): DlnaRenderer? {
            return try {
                val xml = descriptionCache[locationUrl] ?: fetchText(URL(locationUrl), timeoutMs = 3000)
                    ?.also { descriptionCache[locationUrl] = it } ?: return null
                val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                    .parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
        
                // 1. Cerca prima i servizi: se ha AVTransport è un renderer valido,
                // anche se il root deviceType su webOS è "Basic:1" o altro.
                val services = doc.getElementsByTagName("service")
                var avUrl: URL? = null
                var cmUrl: URL? = null
                for (i in 0 until services.length) {
                    val node = services.item(i) as? org.w3c.dom.Element ?: continue
                    val type = findFirstText(node, "serviceType") ?: continue
                    val controlPath = findFirstText(node, "controlURL") ?: continue
                    when {
                        type.contains("AVTransport", ignoreCase = true) && avUrl == null ->
                            avUrl = URL(URL(locationUrl), controlPath)
                        type.contains("ConnectionManager", ignoreCase = true) && cmUrl == null ->
                            cmUrl = URL(URL(locationUrl), controlPath)
                    }
                }
                if (avUrl == null) return null
        
                // 2. Recupera il nome amichevole (friendlyName o modelDescription)
                val modelDescription = findFirstText(doc.documentElement, "modelDescription")
                val friendlyName = findFirstText(doc.documentElement, "friendlyName")
                    ?: modelDescription
                    ?: return null
        
                // 3. Costruisce e restituisce il renderer
                val udn = findFirstText(doc.documentElement, "UDN")
                DlnaRenderer(
                    id = udn?.substringAfter("uuid:") ?: locationUrl,
                    name = friendlyName,
                    controlUrl = avUrl,
                    cmControlUrl = cmUrl
                )
            } catch (e: Exception) {
                Log.w(TAG, "parseRendererDescription($locationUrl): ${e.message}")
                null
            }
        }

    /**
     * MIME "DLNA-friendly" per il protocolInfo: i raw MPEG-TS vanno dichiarati
     * video/mpeg (video/mp2t NON Ã¨ un MIME registrato DLNA e NetCast lo rifiuta).
     */
    fun dlnaMimeFor(url: String): String {
        val lower = url.substringBefore("?").lowercase(Locale.ROOT)
        return when {
            lower.endsWith(".mkv") -> "video/x-matroska"
            lower.endsWith(".webm") -> "video/webm"
            lower.endsWith(".avi") -> "video/x-msvideo"
            lower.endsWith(".mov") -> "video/quicktime"
            lower.endsWith(".mp4") || lower.endsWith(".m4v") -> "video/mp4"
            lower.endsWith(".ts") || lower.endsWith(".m2ts") || lower.endsWith(".mts") -> "video/mpeg"
            lower.endsWith(".flv") -> "video/x-flv"
            lower.endsWith(".wmv") -> "video/x-ms-wmv"
            lower.endsWith(".3gp") -> "video/3gpp"
            else -> "video/mp4"
        }
    }

    suspend fun connectAndPlay(
        rendererId: String,
        url: String,
        title: String,
        sourceUrl: String? = null,
        kind: StreamKind = StreamKind.DIRECT,
        probeInfo: MediaProbeInfo? = null,
        subsUrl: String? = null,
        fresh: Boolean = true
    ): Boolean = kotlinx.coroutines.withContext(Dispatchers.IO) {
        
        val renderer = renderers.firstOrNull { it.id == rendererId } ?: currentRenderer ?: run {
            Log.w(TAG, "Renderer $rendererId non in elenco")
            return@withContext false
        }
        currentRenderer = renderer
        currentDeviceName = renderer.name
        appContext?.let { StreamKeepAlive.acquire(it) }

        val mime = dlnaMimeFor(url)
        val isLocalFile = url.contains("/${LocalStreamServer.SERVER_ID}/")
        val sizeBytes = LocalStreamServer.servedFileSize.takeIf { isLocalFile && it > 0 }

        val probe = probeInfo ?: if (isLocalFile) {
            val src = LocalStreamServer.servedSourceUri
            if (src != null) appContext?.let { MediaProbe.probe(it, src) } else null
        } else null

        // ---- Stato v9 della sessione corrente ----
        currentSourceUrl = sourceUrl
        currentStreamUrl = url
        currentTitle = title
        currentProbe = probe
        currentKind = kind
        availableSubtitleTracks = probe?.subtitleTracks ?: emptyList()
        pendingSubsUrl = subsUrl
        if (fresh) {
            fallbackTried = false
            activeSubtitleTrack = null
            LocalStreamServer.setSubtitleFile(null)
        }
        stalledTicks = 0
        transitionTicks = 0
        // v11: sessione nuova → niente base ereditata dalla precedente e
        // sottotitoli scaricati azzerati (coerente col fresh che spegne tutto).
        dlnaBaseMs = 0L
        if (fresh) activeSubsLabel = null
        val converted = kind != StreamKind.DIRECT
        // v11 FIX SEEK NETCAST (parte 1 di 3): la durata va dichiarata nel DIDL
        // PER TUTTI i contenuti locali, non solo per i file diretti. Senza
        // durata la TV tratta il flusso convertito come un live e NON mostra
        // nemmeno la barra del seek (è esattamente il sintomo della NetCast:
        // "il video parte ma non posso spostarmi"). La durata vera è nota
        // dalla sonda; per il file diretto è rimasta la v9.
        val isLocalSource = sourceUrl != null && (
            sourceUrl!!.startsWith("content://") || sourceUrl!!.startsWith("file") ||
                (sourceUrl!!.startsWith("/") && !com.portalstream.app.streaming.TorrentStreamEngine.isTorrentSource(sourceUrl!!))
            )
        val durationMs = when {
            isLocalSource -> probe?.durationMs ?: 0L
            else -> 0L
        }
        // v11: la stessa durata va anche al LocalStreamServer, che ne ha bisogno
        // per rispondere alle richieste TimeSeekRange.dlna.org (NPT → byte per
        // i file diretti) e per gli header "npt=X-Y/Z".
        if (isLocalFile) {
            LocalStreamServer.setMediaDurationMs(durationMs)
        }

        val sink = fetchSinkProtocolInfo(renderer)
        // v11 FIX SEEK NETCAST (parte 2 di 3): isLive ora è vero SOLO per i live
        // veri (portale) o per i convertiti SENZA durata nota. Un file locale
        // convertito CON durata è "seekabile a tempo": OP=11 lo dichiara e il
        // proxy del LocalStreamServer lo onora riavviando la conversione al
        // secondo richiesto dalla TV.
        val contentIsLive = !isLocalFile || (converted && durationMs <= 0L)
        val protocolInfo = buildProtocolInfo(
            renderer, mime, probe,
            isLive = contentIsLive, converted = converted, sink = sink
        )
        // v9 (consiglio di Gemini applicato): l'header HTTP contentFeatures.dlna.org
        // del LocalStreamServer deve coincidere AL 100% col 4° campo del protocolInfo
        // del DIDL — NetCast li confronta prima di accettare il flusso.
        if (isLocalFile) {
            LocalStreamServer.setDlnaContentFeatures(protocolInfo.split(":").getOrNull(3))
        }
        val didl = buildDidlMetadata(url, title, mime, sizeBytes, protocolInfo, durationMs, subsUrl)
        val setArgs = { ns: String ->
            instanceId(ns) +
            "<CurrentURI>${xmlEscape(url)}</CurrentURI>" +
            "<CurrentURIMetaData>${xmlEscape(didl)}</CurrentURIMetaData>"
        }

        // --- cascata di tentativi ---
        var setOk = soapCallLogged(renderer.controlUrl, "SetAVTransportURI", setArgs)
        if (!setOk) {
            Log.w(TAG, "SetAVTransportURI rifiutato (PN/flag): riprovo dopo 500ms")
            kotlinx.coroutines.delay(500)
            setOk = soapCallLogged(renderer.controlUrl, "SetAVTransportURI", setArgs)
        }
        if (!setOk) {
            val flagsDidl = buildDidlMetadata(url, title, mime, sizeBytes, "http-get:*:$mime:$DLNA_CONTENT_FEATURES", durationMs, subsUrl)
            setOk = soapCallLogged(renderer.controlUrl, "SetAVTransportURI") {
                instanceId(it) +
                "<CurrentURI>${xmlEscape(url)}</CurrentURI>" +
                "<CurrentURIMetaData>${xmlEscape(flagsDidl)}</CurrentURIMetaData>"
            }
        }
        if (!setOk) {
            val genericDidl = buildDidlMetadata(url, title, mime, sizeBytes, "http-get:*:$mime:*", durationMs, subsUrl)
            setOk = soapCallLogged(renderer.controlUrl, "SetAVTransportURI") {
                instanceId(it) +
                "<CurrentURI>${xmlEscape(url)}</CurrentURI>" +
                "<CurrentURIMetaData>${xmlEscape(genericDidl)}</CurrentURIMetaData>"
            }
        }
        if (!setOk) {
            setOk = soapCallLogged(renderer.controlUrl, "SetAVTransportURI") {
                instanceId(it) +
                "<CurrentURI>${xmlEscape(url)}</CurrentURI>" +
                "<CurrentURIMetaData></CurrentURIMetaData>"
            }
        }
        if (!setOk) {
            kotlinx.coroutines.delay(700)
            if (isRendererPlaying(renderer)) {
                lastDlnaError = null
                setOk = true
            }
        }

        if (!setOk && (kind == StreamKind.DIRECT || kind == StreamKind.REMUX) && sourceUrl != null) {
		    val ctx = appContext
		    if (ctx != null) {
		        val convUrl = CastTranscoder.start(ctx, sourceUrl, TranscodeMode.TRANSCODE)
		        if (convUrl != null) {
		            return@withContext connectAndPlay(
		                rendererId, convUrl, title, sourceUrl, StreamKind.TRANSCODE, probe, subsUrl, false
		            )
		        }
		    }
        }
        
        if (!setOk) {
            Log.e(TAG, "SetAVTransportURI rifiutato da ${renderer.name}: $lastDlnaError")
            StreamKeepAlive.release()
            return@withContext false
        }

        kotlinx.coroutines.delay(if (converted) 1200 else 300)
        var playOk = soapCall(renderer.controlUrl, "Play") { instanceId(it) + "<Speed>1</Speed>" }
        if (!playOk && isRendererPlaying(renderer)) {
            playOk = true
        }
        if (!playOk) {
            Log.e(TAG, "Play rifiutato da ${renderer.name}")
            StreamKeepAlive.release()
            return@withContext false
        }

        isDlnaCasting = true
        isRemotePlaying = true
        lastDlnaError = null
        stalledTicks = 0
        startPoller()
        Log.d(TAG, "DLNA attivo su ${renderer.name}: $url (kind=$kind)")
        true
    }

    private suspend fun fetchSinkProtocolInfo(renderer: DlnaRenderer): List<String> {
        sinkInfoCache[renderer.id]?.let { return it }
        val cm = renderer.cmControlUrl ?: return emptyList()
        val body = soapCallRaw(cm, "GetProtocolInfo", CONNECTION_MANAGER_TYPE) { "<InstanceID>0</InstanceID>" }
        val sink = body?.let { findFirstTextByLocalName(it, "Sink") } ?: return emptyList()
        val list = sink.split(",").map { it.trim() }.filter { it.isNotBlank() }
        if (list.isNotEmpty()) sinkInfoCache[renderer.id] = list
        Log.d(TAG, "SinkProtocolInfo ${renderer.name}: ${list.size} formati")
        return list
    }

    /**
     * v10 — DECISIONE SINK-BASED (stile yaacc/UMS): chiede alla TV, tramite il
     * ConnectionManager (GetProtocolInfo → SinkProtocolInfo), se dichiara di
     * decodificare un certo codec. La chiama startDlnaSmart PRIMA del primo
     * tentativo, così un file HEVC:
     *   - su una TV 2016+ (che dichiara HEVC nel sink) → va DIRETTO, piena qualità;
     *   - su una TV pre-2016 (NetCast: HEVC assente dal sink) → viene CONVERTITO
     *     in H.264 subito, senza passare dal rifiuto + doppio fallback lento.
     * Se la TV non risponde a GetProtocolInfo (sink vuota) si assume che NON
     * supporti il codec: meglio convertire inutilmente che fallire.
     */
    suspend fun rendererSupportsVideoMime(rendererId: String, mimeKeyword: String): Boolean {
        val renderer = renderers.firstOrNull { it.id == rendererId } ?: currentRenderer ?: return false
        val sink = fetchSinkProtocolInfo(renderer)
        if (sink.isEmpty()) return false
        return sink.any { it.contains(mimeKeyword, ignoreCase = true) }
    }

    private fun dlnaProfileName(mime: String, probe: MediaProbeInfo?): String? {
        if (probe == null || probe.videoMime != "video/avc") return null
        val res = if (probe.height >= 720) "HD" else "SD"
        val profile = when (probe.avcProfile) {
            66 -> "BL"; 77 -> "MP"; else -> "HP"   // 100=High; -1/altro â†’ High (il piÃ¹ comune)
        }
        return when (mime) {
            "video/x-matroska" -> {
                val audio = when (probe.audioMime) {
                    "audio/mp4a-latm" -> "_AAC_MULT5"
                    "audio/ac3" -> "_AC3"
                    "audio/eac3" -> "_EAC3"
                    "audio/vnd.dts", "audio/dts" -> "_DTS"
                    else -> ""
                }
                "AVC_MKV_${profile}_${res}$audio"
            }
            "video/mp4" -> "AVC_MP4_${profile}_${res}"
            else -> null
        }
    }

    private fun buildProtocolInfo(
        renderer: DlnaRenderer,
        mime: String,
        probe: MediaProbeInfo?,
        isLive: Boolean,
        converted: Boolean,
        sink: List<String>
    ): String {
        // v11 FIX SEEK NETCAST (parte 3 di 3): OP=11 = seek per BYTE (b=1) e per
        // TEMPO (a=1), perché adesso il LocalStreamServer onora ENTRAMBI:
        //  - byte-Range sui file diretti (già dalla v8);
        //  - TimeSeekRange.dlna.org sui file diretti (NPT → byte stimato) e sui
        //    flussi convertiti (riavvio della conversione al secondo chiesto).
        // La v9 dichiarava OP=01 (solo byte): le LG NetCast cercano con NPT,
        // vedevano il flag a 0 e lasciavano la barra morta.
        // Per i live veri l'op-param resta OMESSO (come UMS con entrambi a 0).
        val opParam = if (isLive) "" else "DLNA.ORG_OP=11;"
        val ci = if (converted) "DLNA.ORG_CI=1;" else "DLNA.ORG_CI=0;"
        val pn = if (!converted) dlnaProfileName(mime, probe) else null
        val base = when {
            pn != null -> "DLNA.ORG_PN=$pn;$opParam${ci}DLNA.ORG_FLAGS=01700000000000000000000000000000"
            else -> "${opParam}${ci}DLNA.ORG_FLAGS=01700000000000000000000000000000"
        }
        return "http-get:*:$mime:$base"
    }

    private suspend fun isRendererPlaying(renderer: DlnaRenderer): Boolean {
        val body = soapCallRaw(renderer.controlUrl, "GetTransportInfo") { "<InstanceID>0</InstanceID>" }
        val state = body?.let { findFirstTextByLocalName(it, "CurrentTransportState") }
        Log.d(TAG, "GetTransportInfo ${renderer.name}: $state")
        return state == "PLAYING" || state == "PAUSED_PLAYBACK" || state == "TRANSITIONING"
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

    fun seekTo(positionMs: Long) {
        val r = currentRenderer ?: return
        when (currentKind) {
            StreamKind.DIRECT -> scope.launch {
                val playing = waitUntilPlaying(r, maxTries = 6)
                if (!playing) Log.w(TAG, "Seek: renderer non in PLAYING, provo comunque")
                val relTime = formatRelTime(positionMs)
                var ok = false
                var tries = 0
                while (!ok && tries < 3) {
                    tries++
                    ok = soapCall(r.controlUrl, "Seek") { instanceId(it) +
                        "<Unit>REL_TIME</Unit><Target>$relTime</Target>" }
                    if (!ok) kotlinx.coroutines.delay(400)
                }
                if (ok) remotePositionMs = positionMs
                else Log.w(TAG, "Seek REL_TIME rifiutato 3 volte da ${r.name}")
            }
            else -> scope.launch {
                val ok = restartConvertedAt(positionMs)
                if (!ok) Log.w(TAG, "Seek tramite riavvio flusso non riuscito")
            }
        }
    }

    /** Attende che il trasporto sia PLAYING/PAUSED prima di un comando delicato
     *  (come fa yaacc prima del Play: GetTransportInfo + attesa). */
    private suspend fun waitUntilPlaying(renderer: DlnaRenderer, maxTries: Int): Boolean {
        var tries = 0
        while (tries < maxTries) {
            val state = transportState(renderer)
            when {
                state == null -> return true // TV che non risponde: non bloccare il comando
                state.equals("PLAYING", true) || state.equals("PAUSED_PLAYBACK", true) -> return true
                else -> kotlinx.coroutines.delay(300)
            }
            tries++
        }
        return false
    }

    private suspend fun transportState(renderer: DlnaRenderer): String? {
        val body = soapCallRaw(renderer.controlUrl, "GetTransportInfo") { "<InstanceID>0</InstanceID>" }
        return body?.let { findFirstTextByLocalName(it, "CurrentTransportState") }
    }

    private suspend fun restartConvertedAt(positionMs: Long): Boolean {
        val renderer = currentRenderer ?: return false
        if (currentSourceUrl == null) return false
        val url = CastTranscoder.restart(positionMs / 1000.0) ?: run {
            Log.w(TAG, "Riavvio flusso convertito non riuscito")
            return false
        }
        currentStreamUrl = url
        // v11: la TV riporterà RelTime da 0 per il nuovo flusso: la base fa sì
        // che la posizione esposta alla UI (base + RelTime) resti quella REALE
        // del film, anche dopo più salti di fila (stesso schema del Cast v10).
        dlnaBaseMs = positionMs
        remotePositionMs = positionMs
        return reissueCurrent(renderer, url)
    }

    /** Riemette SetAVTransportURI + Play per l'URL corrente (fallback e toggle). */
        private suspend fun reissueCurrent(renderer: DlnaRenderer, url: String): Boolean {
        val mime = dlnaMimeFor(url)
        // v11: la riemissione (fallback, seek, toggle sottotitoli) deve dire la
        // verità SU QUESTO contenuto, non "sempre live convertito" come la v10:
        // durata reale per i file locali (senza la quale la TV non disegna la
        // barra del seek) e OP=11, ora che il proxy onora il TimeSeekRange.
        val converted = currentKind != StreamKind.DIRECT
        val isLocalSource = currentSourceIsLocalFile()
        val durationMs = if (isLocalSource) currentProbe?.durationMs ?: 0L else 0L
        val contentIsLive = !isLocalSource || (converted && durationMs <= 0L)
        if (isLocalSource) {
            LocalStreamServer.setMediaDurationMs(durationMs)
        }
        val protocolInfo = buildProtocolInfo(
            renderer, mime, currentProbe,
            isLive = contentIsLive, converted = converted, sink = fetchSinkProtocolInfo(renderer)
        )
        LocalStreamServer.setDlnaContentFeatures(protocolInfo.split(":").getOrNull(3))
        val didl = buildDidlMetadata(url, currentTitle, mime, null, protocolInfo, durationMs, pendingSubsUrl)
        kotlinx.coroutines.delay(900)
        var setOk = soapCallLogged(renderer.controlUrl, "SetAVTransportURI") { instanceId(it) +
            "<CurrentURI>${xmlEscape(url)}</CurrentURI>" +
            "<CurrentURIMetaData>${xmlEscape(didl)}</CurrentURIMetaData>" }
        if (!setOk) {
            kotlinx.coroutines.delay(500)
            setOk = soapCallLogged(renderer.controlUrl, "SetAVTransportURI") { instanceId(it) +
                "<CurrentURI>${xmlEscape(url)}</CurrentURI>" +
                "<CurrentURIMetaData></CurrentURIMetaData>" }
        }
        if (!setOk && isRendererPlaying(renderer)) setOk = true
        if (!setOk) return false
        kotlinx.coroutines.delay(300)
        var playOk = soapCall(renderer.controlUrl, "Play") { instanceId(it) + "<Speed>1</Speed>" }
        if (!playOk && isRendererPlaying(renderer)) playOk = true
        if (playOk) {
            // v10: flusso appena (ri)emesso → i contatori di stallo ripartono da
            // zero, altrimenti il poller rischierebbe di contare la fase di
            // avvio di VLC (2-4 s) come se fosse uno stallo.
            stalledTicks = 0
            transitionTicks = 0
        }
        return playOk
    }

    suspend fun selectSubtitleTrack(track: SubTrackInfo?): Boolean = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val ctx = appContext ?: return@withContext false
        val source = currentSourceUrl ?: return@withContext false
        if (track != null && currentKind == StreamKind.DIRECT) return@withContext false
        val pos = remotePositionMs
        if (track == null) {
            LocalStreamServer.setSubtitleFile(null)
            pendingSubsUrl = null
        } else {
            if (!track.extractable) return@withContext false
            val srt = SubtitleExtractor.extractSrt(ctx, source, track) ?: return@withContext false
            LocalStreamServer.setSubtitleFile(srt)
            pendingSubsUrl = LocalStreamServer.subtitleUrl()
            // paracadute: server locale non attivo → non attivare la traccia
            if (pendingSubsUrl == null) return@withContext false
        }
        activeSubtitleTrack = track
        if (currentKind == StreamKind.DIRECT) return@withContext true
        val ok = restartConvertedAt(pos)
        if (!ok) Log.w(TAG, "Riemissione con sottotitoli non riuscita")
        ok
    }

    /**
     * v11 — SOTTOTITOLI SCARICATI DA OPENSUBTITLES sul renderer DLNA.
     * È il nuovo flusso, voluto dall'utente: niente più tracce estratte dal
     * file (che con SSA/ASS erano un vicolo cieco e rimettevano in campo i
     * sottotitoli "di fabbrica", spesso in inglese): la UI scarica l'SRT
     * scelto, lo scrive in cache (SubtitleExtractor.buildSrtFromCues) e qui
     * lo si aggancia al DIDL (secondo <res> text/srt + sec:CaptionInfoEx,
     * sintassi Samsung/LG che le TV capiscono) riemettendo il flusso dal
     * punto in cui era. [srtFile] = null → sottotitoli SPENTI.
     */
    suspend fun applyDownloadedSubtitles(srtFile: File?, label: String?): Boolean =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            if (srtFile == null) {
                LocalStreamServer.setSubtitleFile(null)
                pendingSubsUrl = null
                activeSubsLabel = null
            } else {
                LocalStreamServer.setSubtitleFile(srtFile)
                val url = LocalStreamServer.subtitleUrl()
                if (url == null) {
                    activeSubsLabel = null
                    Log.w(TAG, "Server locale non attivo: sottotitoli non attivabili")
                    return@withContext false
                }
                pendingSubsUrl = url
                activeSubsLabel = label
            }
            if (currentKind == StreamKind.DIRECT) {
                // v11: prima era vietato; ora anche il file diretto può portare
                // i sottotitoli nel DIDL: si riemette e si RIOTTIENE la posizione
                // con Seek REL_TIME (il SetAVTransportURI fa ripartire da 0).
                val renderer = currentRenderer ?: return@withContext false
                val streamUrl = currentStreamUrl ?: return@withContext false
                val pos = remotePositionMs
                val ok = reissueCurrent(renderer, streamUrl)
                if (ok && srtFile != null && pos > 3000) {
                    kotlinx.coroutines.delay(1500)
                    val relTime = formatRelTime(pos)
                    var seekOk = false
                    var tries = 0
                    while (!seekOk && tries < 3) {
                        tries++
                        seekOk = soapCall(renderer.controlUrl, "Seek") { instanceId(it) +
                            "<Unit>REL_TIME</Unit><Target>$relTime</Target>" }
                        if (!seekOk) kotlinx.coroutines.delay(400)
                    }
                    if (seekOk) remotePositionMs = pos
                }
                return@withContext ok
            }
            // REMUX/TRANSCODE: riavvio della conversione dal punto corrente con
            // il DIDL aggiornato (meccanismo v10, invariato).
            val ok = restartConvertedAt(remotePositionMs)
            if (!ok) Log.w(TAG, "Riemissione con sottotitoli scaricati non riuscita")
            ok
        }

    fun seekBy(deltaMs: Long) {
        seekTo((remotePositionMs + deltaMs).coerceIn(0L, if (remoteDurationMs > 0) remoteDurationMs else Long.MAX_VALUE))
    }

    fun selectAudioTrack(audioOrder: Int) {
        val renderer = currentRenderer ?: return
        val source = currentSourceUrl ?: return
        val ctx = appContext ?: return
        val posMs = remotePositionMs.coerceAtLeast(0L)
        scope.launch {
            val mode = if (currentKind == StreamKind.TRANSCODE) TranscodeMode.TRANSCODE else TranscodeMode.REMUX
            val url = CastTranscoder.start(
                context = ctx,
                sourceUrl = source,
                mode = mode,
                startSeconds = posMs / 1000.0,
                forChromecast = false,
                audioTrackOverride = audioOrder
            )
            if (url != null) {
                currentKind = if (mode == TranscodeMode.TRANSCODE) StreamKind.TRANSCODE else StreamKind.REMUX
                currentStreamUrl = url
                dlnaBaseMs = posMs
                remotePositionMs = posMs
                reissueCurrent(renderer, url)
            }
        }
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
        // v9: ferma anche l'eventuale flusso convertito/remuxato e pulisce
        // lo stato della sessione (sottotitoli, header DLNA del server locale)
        CastTranscoder.stop()
        LocalStreamServer.setSubtitleFile(null)
        LocalStreamServer.setVttFile(null)
        LocalStreamServer.setMediaDurationMs(0L)
        LocalStreamServer.setDlnaContentFeatures(null)
        clearStreamState()
        StreamKeepAlive.release()
    }

    /** Da chiamare in onDestroy dell'activity: cancella poller e comandi pendenti. */
    fun shutdown() {
        pollJob?.cancel()
        pollJob = null
        // i comandi SOAP in volo vengono lasciati finire (graceful): il renderer
        // riceve comunque lo Stop di endSession se la trasmissione era attiva
        StreamKeepAlive.release()
    }

    /**
     * v10: codec video che le TV pre-2016 (NetCast 2014 in primis) NON
     * decodificano anche quando il contenitore è supportato. Per questi il
     * REMUX non serve a nulla (copia il video tale e quale dentro il TS):
     * serve la CONVERSIONE in H.264. Vale per HEVC, VP9, AV1, Dolby Vision.
     */
    private fun isCodecUnsupportedByTv(videoMime: String?): Boolean = when (videoMime) {
        "video/hevc", "video/x-vnd.on2.vp9", "video/av01", "video/dolby-vision" -> true
        else -> false
    }

    private fun launchAutoFallback() {
        val renderer = currentRenderer ?: return
        val source = currentSourceUrl ?: return
        val ctx = appContext ?: return
        // v10 FIX HEVC: la scelta del fallback ora guarda il CODEC, non più il
        // bit depth. Finora un HEVC 8-bit rifiutato andava in REMUX → ma il REMUX
        // copia l'HEVC tale e quale → la TV lo rifiutava di nuovo e servivano DUE
        // catene di fallback (~15 s di schermo nero), spesso senza esito.
        // Ora: codec non supportato → TRANSCODE subito; REMUX resta per i
        // problemi di contenitore (codec OK: sottotitoli muxati, DTS, MKV ostico).
        val mode = when {
            isCodecUnsupportedByTv(currentProbe?.videoMime) -> TranscodeMode.TRANSCODE
            currentKind == StreamKind.DIRECT -> TranscodeMode.REMUX
            else -> TranscodeMode.TRANSCODE
        }
        // Se passiamo a REMUX, lasciamo una seconda possibilità verso TRANSCODE se la TV rifiuta ancora
        fallbackTried = (mode == TranscodeMode.TRANSCODE)
        stalledTicks = 0
        transitionTicks = 0

        fallbackNotice = if (mode == TranscodeMode.REMUX)
            "La TV non ha avviato il contenuto: passo al flusso TS (senza sottotitoli)"
        else
            "La TV non supporta questo formato: converto in H.264 in tempo reale"
        scope.launch {
            val url = CastTranscoder.start(ctx, source, mode)
            if (url == null) {
                // v11: prima il fallimento del fallback era SOLO nei log: sullo
                // schermo restava il messaggio della fase di tentativo e poi
                // più nulla. Ora l'errore reale di VLC arriva all'utente.
                fallbackNotice = "Conversione automatica non riuscita " +
                    "(${CastTranscoder.lastError ?: "motivo sconosciuto"})"
                Log.w(TAG, "Fallback automatico non riuscito: ${CastTranscoder.lastError}")
                return@launch
            }
            currentKind = if (mode == TranscodeMode.REMUX) StreamKind.REMUX else StreamKind.TRANSCODE
            currentStreamUrl = url
            val ok = reissueCurrent(renderer, url)
            if (!ok) Log.w(TAG, "Riemissione dopo fallback rifiutata da ${renderer.name}")
        }
    }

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
                            // v11: se la conversione è stata riavviata DA FUORI
                            // (il seek guidato dalla TV passa dal LocalStreamServer,
                            // non da restartConvertedAt), la TV continua a contare
                            // dal punto che ha chiesto lei: la base si azzera per
                            // evitare il conteggio doppio.
                            if (currentKind != StreamKind.DIRECT) {
                                val engineStartMs =
                                    (CastTranscoder.activeStartPositionSeconds() * 1000).toLong()
                                if (kotlin.math.abs(engineStartMs - dlnaBaseMs) > 2000L) {
                                    dlnaBaseMs = 0L
                                }
                            }
                            remotePositionMs = dlnaBaseMs + posMs
                            if (durMs > 0) remoteDurationMs = durMs
                        }
                    }
                    // ogni 2 tick interroga anche lo stato PLAYING/PAUSED
                    if (tick % 2 == 0) {
                        val tBody = soapCallRaw(renderer.controlUrl, "GetTransportInfo") { instanceId(it) }
                        val state = tBody?.let { findFirstTextInXml(it, "CurrentTransportState") }
                        if (state != null) {
                            isRemotePlaying = state.equals("PLAYING", ignoreCase = true)

                            // v10: appena la TV riproduce, azzera i contatori di stallo
                            if (isRemotePlaying) {
                                stalledTicks = 0
                                transitionTicks = 0
                            }
                
                            when {
                                // Rifiuto esplicito: STOPPED senza aver mai riprodotto
                                // (comportamento v9: 2 rilevamenti consecutivi → fallback)
                                !fallbackTried && currentKind != StreamKind.TRANSCODE &&
                                    state.equals("STOPPED", ignoreCase = true) && remotePositionMs <= 0L -> {
                                    stalledTicks++
                                    if (stalledTicks >= 2) {
                                        launchAutoFallback()
                                    }
                                }
                                // v10 NUOVO: molte TV vecchie restano impantanate in
                                // TRANSITIONING con l'errore a schermo senza MA passare
                                // per STOPPED → prima nessun fallback partiva. Dopo 5
                                // rilevamenti (~10 s) si considera stallo anche questo.
                                !fallbackTried && currentKind != StreamKind.TRANSCODE &&
                                    state.equals("TRANSITIONING", ignoreCase = true) -> {
                                    transitionTicks++
                                    if (transitionTicks >= 5) {
                                        launchAutoFallback()
                                    }
                                }
                                else -> {
                                    stalledTicks = 0
                                    transitionTicks = 0
                                }
                            }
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
        
    private fun buildDidlMetadata(
            url: String,
            title: String,
            mime: String,
            sizeBytes: Long?,
            protocolInfo: String,
            durationMs: Long = 0L,
            subsUrl: String? = null
        ): String {
            val cleanTitle = title.ifBlank { "Video" }
            val sizeAttr = if (sizeBytes != null && sizeBytes > 0) " size=\"$sizeBytes\"" else ""
            // v9 FIX SEEK webOS: attributo duration nel <res> (come UMS DidlHelper
            // riga 354): senza durata dichiarata la TV tratta il file come live e
            // rifiuta il Seek. Formato UPnP "H:MM:SS".
            val durAttr = if (durationMs > 0) " duration=\"${formatRelTime(durationMs)}\"" else ""
            // v9 SOTTOTITOLI ON-DEMAND: attributi pv: sul res video (LG/Philips) —
            // sintassi UMS DidlHelper righe 343-344 — più il secondo <res> text/srt
            // e l'elemento sec:CaptionInfoEx (Samsung, righe 612-617). I namespace
            // sono quelli di UMS (HTTPXMLHelper: sec=http://www.sec.co.kr/,
            // pv=http://www.pv.com/pvns/).
            val pvAttrs = if (subsUrl != null) {
                " pv:subtitleFileType=\"SRT\" pv:subtitleFileUri=\"${xmlEscape(subsUrl)}\""
            } else ""
            val subsRes = if (subsUrl != null) {
                "<res protocolInfo=\"http-get:*:text/srt:*\">${xmlEscape(subsUrl)}</res>" +
                    "<sec:CaptionInfoEx sec:type=\"srt\">${xmlEscape(subsUrl)}</sec:CaptionInfoEx>"
            } else ""
            return ("<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
                "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
                "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" " +
                "xmlns:dlna=\"urn:schemas-dlna-org:metadata-1-0/\" " +
                "xmlns:sec=\"http://www.sec.co.kr/\" " +
                "xmlns:pv=\"http://www.pv.com/pvns/\">" +
                "<item id=\"0\" parentID=\"-1\" restricted=\"1\">" +
                "<dc:title>${xmlEscape(cleanTitle)}</dc:title>" +
                "<upnp:class>object.item.videoItem.movie</upnp:class>" +
                "<res protocolInfo=\"${xmlEscape(protocolInfo)}\"$sizeAttr$durAttr$pvAttrs>${xmlEscape(url)}</res>" +
                subsRes +
                "</item></DIDL-Lite>")
        }

    /** Invia l'azione SOAP AVTransport; ritorna true se HTTP 200. */
    private suspend fun soapCall(
        controlUrl: URL, action: String, buildArgs: (String) -> String
    ): Boolean = soapCallRaw(controlUrl, action, AV_TRANSPORT_TYPE, buildArgs) != null

    private suspend fun soapCallLogged(
        controlUrl: URL, action: String, buildArgs: (String) -> String
    ): Boolean {
        lastDlnaError = null
        val ok = soapCallRaw(controlUrl, action, AV_TRANSPORT_TYPE, buildArgs) != null
        if (!ok) {
            lastDlnaError = lastSoapError ?: "Comando $action rifiutato dal renderer"
        }
        return ok
    }

    private suspend fun soapCallRaw(
        controlUrl: URL, action: String, serviceType: String = AV_TRANSPORT_TYPE,
        buildArgs: (String) -> String
    ): String? = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val body = ("<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body>" +
            "<u:$action xmlns:u=\"$serviceType\">" +
            buildArgs(action) +
            "</u:$action>" +
            "</s:Body></s:Envelope>")
        var conn: HttpURLConnection? = null
        try { // <--- Rimosso "return" qui davanti
            conn = (controlUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4000
                readTimeout = 8000
                doOutput = true
                setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                setRequestProperty("SOAPACTION", "\"$serviceType#$action\"")
                setRequestProperty("Connection", "close")
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code in 200..299) {
                conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            } else {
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
            lastSoapError = "${e.javaClass.simpleName}: ${e.message}"
            Log.w(TAG, "SOAP $action: $lastSoapError")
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

    /** Cerca un elemento per NOME LOCALE, ignorando il prefisso namespace
     *  (le risposte UPnP arrivano come <u:Sink>...</u:Sink>). */
    private fun findFirstTextByLocalName(xml: String, localName: String): String? {
        return try {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
            val nodes = doc.getElementsByTagName("*")
            for (i in 0 until nodes.length) {
                val node = nodes.item(i)
                if (node.localName == localName || node.nodeName == localName ||
                    node.nodeName.endsWith(":$localName")) {
                    return node.textContent?.trim()
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }
}
