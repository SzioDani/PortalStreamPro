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

/**
 * 📡 DLNA / UPnP AVTransport (stile BubbleUPnP Pro / yaacc / Cling) per PortalStreamPro.
 *
 * FIX v7 — DISCOVERY (TV webOS invisibili): prima il DatagramSocket non veniva
 * LEGATO all'interfaccia Wi-Fi: con hotspot/duale stack il pacchetto multicast
 * M-SEARCH poteva uscire dall'interfaccia cellulare e non raggiungere mai la TV.
 * Ora (come fa Cling su Android, il motore UPnP di yaacc):
 *  1. si individua l'interfaccia IPv4 "di casa" (Wi-Fi/hotspot) e il socket
 *     multicast viene BINDATO esplicitamente su di essa;
 *  2. si inviano RAFFICHE di M-SEARCH con ST diversi (device MediaRenderer 1/2/3,
 *     servizio AVTransport 1/2, upnp:rootdevice, ssdp:all): le TV webOS recenti
 *     ignorano le richieste generiche e rispondono solo a ST specifici;
 *  3. oltre alle risposte unicast si ascolta la porta 1900 in multicast per i
 *     NOTIFY "ssdp:alive" che le TV inviano da sole (SSDP è lossy: 2 canali
 *     raddoppiano le probabilità di scoperta, come fa BubbleUPnP).
 *
 * FIX v7 — "IL RENDERER HA RIFIUTATO IL CONTENUTO" (TV LG NetCast): NetCast è
 * notoriamente rigido sul SOAP SetAVTransportURI. Come consigliato dalla
 * documentazione DLNA e come fanno UniversalMediaServer/BubbleUPnP:
 *  1. <CurrentURIMetaData> contiene DIDL-Lite COMPLETO con <res> e protocolInfo
 *     con i flag DLNA estesi (DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=0170...)
 *     e l'attributo size quando noto — il protocolInfo generico "*:*" viene
 *     rifiutato da NetCast;
 *  2. il MIME dichiarato è "video/mpeg" per i MPEG-TS (DLNA non registra
 *     video/mp2t: NetCast lo rifiuta) e video/x-matroska per gli MKV;
 *  3. l'URL finisce con l'estensione reale del file (vedi LocalStreamServer);
 *  4. il server locale risponde con gli header DLNA (contentFeatures.dlna.org,
 *     transferMode.dlna.org, Accept-Ranges, Range/206, HEAD) — vedi LocalStreamServer;
 *  5. se il renderer rifiuta comunque, si riprova con DIDL senza flag e infine
 *     con l'URL nudo (alcuni renderer accettano solo quello).
 *
 * FIX v8 — DAL CODICE REALE DI yaacc-code E UniversalMediaServer:
 *  a. GetProtocolInfo sul ConnectionManager (yaacc AVTransportPlayer.java righe
 *     552-575): la TV dice quali formati sa riprodurre (SinkProtocolInfo) e il
 *     protocolInfo viene scelto DAL SUO ELENCO (voce identica al nostro MIME):
 *     è la TV stessa a dichiarare cosa accetta;
 *  b. DLNA.ORG_PN calcolato dal codec reale (UMS DlnaHelper.java: getMkvH264OrgPN
 *     riga 396, getMp4H264OrgPN riga 451): AVC_MKV_HP_HD_AC3, AVC_MP4_HP_HD...
 *     + OP/CI/FLAGS (getDlnaOrgOp riga 129: OP=10 per i file, 01 per i live);
 *  c. retry fino a 4 tentativi e attesa prima del Play (yaacc righe 758-800:
 *     "small delay before Play command to let renderer process URI");
 *  d. FIX "RIFIUTATO" FALSO: se la risposta SOAP è negativa MA il renderer risulta
 *     in PLAYING al GetTransportInfo (NetCast lento che accetta e non risponde),
 *     la trasmissione è riuscita e nessun messaggio d'errore viene mostrato.
 */
object DlnaManager {

    private const val TAG = "DlnaManager"
    private const val SSDP_HOST = "239.255.255.250"
    private const val SSDP_PORT = 1900
    private const val AV_TRANSPORT_TYPE = "urn:schemas-upnp-org:service:AVTransport:1"
    private const val CONNECTION_MANAGER_TYPE = "urn:schemas-upnp-org:service:ConnectionManager:1"

    /** Flag DLNA "contenuto nativo, seek possibile" (identici a UniversalMediaServer). */
    private const val DLNA_CONTENT_FEATURES =
        "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"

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
     * Discovery SSDP dei MediaRenderer sulla rete. Raccoglie le risposte e i
     * NOTIFY per [timeoutMs] (raffiche di M-SEARCH con ST diversi: non tutti i
     * device rispondono a tutti — le webOS rispondono solo a ST specifici),
     * scarica i descrittori e aggiorna [renderers].
     */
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
            // MulticastLock è una INNER CLASS di WifiManager: NON si costruisce
            // direttamente ma tramite il factory del sistema, che la registra
            // sul servizio WiFi (senza lock Android scarta i pacchetti UDP
            // multicast in entrata destinati all'app).
            wifi.createMulticastLock("portalstream_ssdp").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "MulticastLock non disponibile: ${e.message}")
            null
        }
    }

    /**
     * Interfaccia IPv4 "di casa" su cui fare il multicast: Wi-Fi, hotspot o
     * ethernet. È il FIX per il discovery via hotspot/personal tethering: senza
     * bind esplicito il M-SEARCH usciva dall'interfaccia sbagliata (cellulare)
     * e la TV non lo riceveva mai. Si preferiscono le interfacce con indirizzo
     * privato (192.168.x / 10.x / 172.16-31.x) e nome wlan/ap/eth.
     */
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

    /**
     * M-SEARCH a raffica + ascolto NOTIFY (stile Cling/yaacc, il motore UPnP
     * delle app DLNA Android che funzionano su tutte le TV).
     */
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

        // --- CANALE 2: NOTIFY ssdp:alive in multicast sulla porta 1900 ---
        // NB: reuseAddress va impostato PRIMA del bind, altrimenti il socket non
        // può coesistere con altre app DLNA già in ascolto sulla 1900.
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
            // Raffiche di M-SEARCH per tutto il timeout: SSDP è in UDP = lossy,
            // e MX=2 sparge le risposte su 2 secondi (BubbleUPnP "raffica" così).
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
            val deviceType = findFirstText(doc.documentElement, "deviceType")
            // FIX webOS DMRplus: alcuni descrittori dichiarano il type nel
            // modello e non nel deviceType radice: basta UNA delle due tracce.
            val modelDescription = findFirstText(doc.documentElement, "modelDescription")
            val isRenderer = deviceType?.contains("MediaRenderer", ignoreCase = true) == true ||
                modelDescription?.contains("DMR", ignoreCase = true) == true
            if (!isRenderer) return null
            // nome amichevole: friendlyName, altrimenti modelDescription (webOS)
            val friendlyName = findFirstText(doc.documentElement, "friendlyName")
                ?: modelDescription
                ?: return null // niente nome = descrittore incompleto, scarta
            // cerca i servizi AVTransport E ConnectionManager del descrittore
            // (v8: il ConnectionManager serve per GetProtocolInfo — yaacc)
            val services = doc.getElementsByTagName("service")
            var avUrl: URL? = null
            var cmUrl: URL? = null
            for (i in 0 until services.length) {
                val node = services.item(i)
                val type = findFirstText(node as org.w3c.dom.Element, "serviceType") ?: continue
                val controlPath = findFirstText(node, "controlURL") ?: continue
                when {
                    type.contains("AVTransport", ignoreCase = true) && avUrl == null ->
                        avUrl = URL(URL(locationUrl), controlPath)
                    type.contains("ConnectionManager", ignoreCase = true) && cmUrl == null ->
                        cmUrl = URL(URL(locationUrl), controlPath)
                }
            }
            if (avUrl != null) {
                val udn = findFirstText(doc.documentElement, "UDN")
                return DlnaRenderer(
                    id = udn?.substringAfter("uuid:") ?: locationUrl,
                    name = friendlyName,
                    controlUrl = avUrl,
                    cmControlUrl = cmUrl
                )
            }
            null
        } catch (e: Exception) {
            Log.w(TAG, "parseRendererDescription($locationUrl): ${e.message}")
            null
        }
    }

    /**
     * MIME "DLNA-friendly" per il protocolInfo: i raw MPEG-TS vanno dichiarati
     * video/mpeg (video/mp2t NON è un MIME registrato DLNA e NetCast lo rifiuta).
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

    /**
     * Connette il renderer scelto e avvia la riproduzione dell'URL
     * (stream remoto del portale OPPURE URL servito da LocalStreamServer per i
     * file locali). Ritorna false se il renderer rifiuta il comando.
     *
     * FIX v8 (dal codice reale di yaacc-code e UniversalMediaServer):
     *  1. sonda codec del file (MediaProbe) + GetProtocolInfo dal renderer;
     *  2. protocolInfo: voce IDENTICA dal Sink della TV se esiste, altrimenti PN
     *     calcolato col codec (AVC_MKV_HP_HD_AC3...) + OP=10 (file) o 01 (live);
     *  3. retry fino a 4 tentativi (yaacc: setAVTransportURI.hasFailures → riesegui);
     *  4. attesa di 300ms prima del Play (yaacc: "let renderer process URI");
     *  5. FIX "RIFIUTATO FALSO": se la risposta SOAP è negativa MA il renderer è in
     *     PLAYING al GetTransportInfo (NetCast lento che accetta e risponde male),
     *     la trasmissione È partita e nessun messaggio d'errore viene mostrato.
     */
    suspend fun connectAndPlay(rendererId: String, url: String, title: String): Boolean {
        val renderer = renderers.firstOrNull { it.id == rendererId } ?: currentRenderer ?: run {
            Log.w(TAG, "Renderer $rendererId non in elenco")
            return false
        }
        currentRenderer = renderer
        currentDeviceName = renderer.name
        appContext?.let { StreamKeepAlive.acquire(it) }

        val mime = dlnaMimeFor(url)
        val isLocalFile = url.contains("/${LocalStreamServer.SERVER_ID}/")
        val sizeBytes = LocalStreamServer.servedFileSize.takeIf { isLocalFile && it > 0 }
        // sonda codec del file locale (per il PN e la scelta del protocolInfo)
        val probe = if (isLocalFile) {
            val src = LocalStreamServer.servedSourceUri
            if (src != null) kotlinx.coroutines.withContext(Dispatchers.IO) {
                appContext?.let { MediaProbe.probe(it, src) }
            } else null
        } else null
        // la TV ci dice cosa sa riprodurre (yaacc: GetProtocolInfo sincrono)
        val sink = kotlinx.coroutines.withContext(Dispatchers.IO) {
            fetchSinkProtocolInfo(renderer)
        }
        val protocolInfo = buildProtocolInfo(renderer, mime, probe, isLive = !isLocalFile, sink)
        val didl = buildDidlMetadata(url, title, mime, sizeBytes, protocolInfo)
        val setArgs = { _: String ->
            "<CurrentURI>${xmlEscape(url)}</CurrentURI>" +
            "<CurrentURIMetaData>${xmlEscape(didl)}</CurrentURIMetaData>"
        }
        // --- cascata di tentativi (yaacc: fino a 4) ---
        var setOk = soapCallLogged(renderer.controlUrl, "SetAVTransportURI", setArgs)
        if (!setOk) {
            Log.w(TAG, "SetAVTransportURI rifiutato (PN/flag): riprovo dopo 500ms (NetCast lento)")
            kotlinx.coroutines.delay(500)
            setOk = soapCallLogged(renderer.controlUrl, "SetAVTransportURI", setArgs)
        }
        if (!setOk) {
            Log.w(TAG, "Rifiutato con PN: retry con flag senza PN (comportamento v7)")
            val flagsDidl = buildDidlMetadata(url, title, mime, sizeBytes, "http-get:*:$mime:$DLNA_CONTENT_FEATURES")
            setOk = soapCallLogged(renderer.controlUrl, "SetAVTransportURI") { instanceId(it) +
                "<CurrentURI>${xmlEscape(url)}</CurrentURI>" +
                "<CurrentURIMetaData>${xmlEscape(flagsDidl)}</CurrentURIMetaData>" }
        }
        if (!setOk) {
            Log.w(TAG, "Rifiutato con flag: retry con metadata generico")
            val genericDidl = buildDidlMetadata(url, title, mime, sizeBytes, "http-get:*:$mime:*")
            setOk = soapCallLogged(renderer.controlUrl, "SetAVTransportURI") { instanceId(it) +
                "<CurrentURI>${xmlEscape(url)}</CurrentURI>" +
                "<CurrentURIMetaData>${xmlEscape(genericDidl)}</CurrentURIMetaData>" }
        }
        if (!setOk) {
            Log.w(TAG, "Rifiutato anche generico: ultimo tentativo SENZA metadata")
            setOk = soapCallLogged(renderer.controlUrl, "SetAVTransportURI") { instanceId(it) +
                "<CurrentURI>${xmlEscape(url)}</CurrentURI>" +
                "<CurrentURIMetaData></CurrentURIMetaData>" }
        }
        if (!setOk) {
            // FIX "RIFIUTATO FALSO" (test NetCast): il renderer può avere accettato
            // il contenuto pur rispondendo in modo anomalo. Se GetTransportInfo lo
            // dà in riproduzione, la trasmissione È partita.
            kotlinx.coroutines.delay(700)
            if (isRendererPlaying(renderer)) {
                Log.w(TAG, "${renderer.name} ha ACCETTATO il contenuto (PLAYING nonostante risposta negativa)")
                lastDlnaError = null
                setOk = true
            }
        }
        if (!setOk) {
            Log.e(TAG, "SetAVTransportURI rifiutato da ${renderer.name} in tutti i modi")
            StreamKeepAlive.release()
            return false
        }
        // yaacc: "small delay before Play command to let renderer process URI"
        kotlinx.coroutines.delay(300)
        var playOk = soapCall(renderer.controlUrl, "Play") { instanceId(it) + "<Speed>1</Speed>" }
        if (!playOk && isRendererPlaying(renderer)) {
            Log.w(TAG, "${renderer.name}: Play respinto ma già in riproduzione")
            playOk = true
        }
        if (!playOk) {
            Log.e(TAG, "Play rifiutato da ${renderer.name}")
            StreamKeepAlive.release()
            return false
        }
        isDlnaCasting = true
        isRemotePlaying = true
        lastDlnaError = null
        startPoller()
        Log.d(TAG, "DLNA attivo su ${renderer.name}: $url (mime=$mime, codec=${probe?.videoMime ?: "?"}, PN=${dlnaProfileName(mime, probe) ?: "-"})")
        return true
    }

    /**
     * GetProtocolInfo dal ConnectionManager (yaacc AVTransportPlayer righe 552-575):
     * la TV elenca i formati che SA riprodurre (SinkProtocolInfo). Risposta lenta
     * o assente → lista vuota (si usa il PN calcolato).
     */
    private fun fetchSinkProtocolInfo(renderer: DlnaRenderer): List<String> {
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
     * Profilo DLNA.ORG_PN di UniversalMediaServer (DlnaHelper.java):
     * MKV+H.264 → AVC_MKV_{HP|MP|BL}_{HD|SD}_{AC3|AAC_MULT5|EAC3}
     * MP4+H.264 → AVC_MP4_{HP|MP|BL}_{HD|SD}
     */
    private fun dlnaProfileName(mime: String, probe: MediaProbeInfo?): String? {
        if (probe == null || probe.videoMime != "video/avc") return null
        val res = if (probe.height >= 720) "HD" else "SD"
        val profile = when (probe.avcProfile) {
            66 -> "BL"; 77 -> "MP"; else -> "HP"   // 100=High; -1/altro → High (il più comune)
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

    /**
     * Composizione del protocolInfo (strategia yaacc + UMS):
     *  1. voce IDENTICA dal Sink della TV (massima compatibilità: è la TV stessa
     *     che dichiara di saperlo gestire);
     *  2. PN calcolato + OP/CI/FLAGS (UMS getDlnaOrgOp riga 129: OP=10 per i file
     *     con byte-seek, 01 per i live);
     *  3. flag senza PN (v7).
     */
    private fun buildProtocolInfo(
        renderer: DlnaRenderer,
        mime: String,
        probe: MediaProbeInfo?,
        isLive: Boolean,
        sink: List<String>
    ): String {
        sink.firstOrNull { entry ->
            val parts = entry.split(":")
            parts.size >= 3 && parts[2].equals(mime, ignoreCase = true)
        }?.let { return it }
        val op = if (isLive) "01" else "10"
        val pn = dlnaProfileName(mime, probe)
        val base = if (pn != null) {
            "DLNA.ORG_PN=$pn;DLNA.ORG_OP=$op;DLNA.ORG_CI=0;" +
                "DLNA.ORG_FLAGS=01700000000000000000000000000000"
        } else {
            "DLNA.ORG_OP=$op;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
        }
        return "http-get:*:$mime:$base"
    }

    /**
     * GetTransportInfo: dice se il renderer è effettivamente in riproduzione.
     * Serve al fix del "rifiutato falso" (NetCast che accetta ma risponde male).
     */
    private fun isRendererPlaying(renderer: DlnaRenderer): Boolean {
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
     * DIDL-Lite completo: titolo + upnp:class + <res> con il protocolInfo scelto
     * (voce del Sink della TV, PN calcolato o flag — vedi buildProtocolInfo).
     * L'attributo size (quando noto, file locali) permette il seek immediato.
     */
    private fun buildDidlMetadata(
        url: String,
        title: String,
        mime: String,
        sizeBytes: Long?,
        protocolInfo: String
    ): String {
        val cleanTitle = title.ifBlank { "Video" }
        val sizeAttr = if (sizeBytes != null && sizeBytes > 0) " size=\"$sizeBytes\"" else ""
        return ("<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
            "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
            "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" " +
            "xmlns:dlna=\"urn:schemas-dlna-org:metadata-1-0/\">" +
            "<item id=\"1\" parentID=\"0\" restricted=\"1\">" +
            "<dc:title>${xmlEscape(cleanTitle)}</dc:title>" +
            "<upnp:class>object.item.videoItem</upnp:class>" +
            "<res protocolInfo=\"$protocolInfo\"$sizeAttr>${xmlEscape(url)}</res>" +
            "</item></DIDL-Lite>")
    }

    /** Invia l'azione SOAP AVTransport; ritorna true se HTTP 200. */
    private suspend fun soapCall(
        controlUrl: URL, action: String, buildArgs: (String) -> String
    ): Boolean = soapCallRaw(controlUrl, action, AV_TRANSPORT_TYPE, buildArgs) != null

    /**
     * Come soapCall ma estrae la diagnosi dell'errore SOAP (errorCode/
     * errorDescription) e la pubblica in [lastDlnaError] per la UI.
     */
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

    /** Come soapCall ma ritorna il body della risposta per le azioni di lettura.
     *  [serviceType] distingue AVTransport da ConnectionManager (GetProtocolInfo). */
    private fun soapCallRaw(
        controlUrl: URL, action: String, serviceType: String = AV_TRANSPORT_TYPE,
        buildArgs: (String) -> String
    ): String? {
        val body = ("<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body>" +
            "<u:$action xmlns:u=\"$serviceType\">" +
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
                setRequestProperty("SOAPACTION", "\"$serviceType#$action\"")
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
