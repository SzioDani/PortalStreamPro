package com.portalstream.app.cast

import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.util.Log

/**
 * ðŸ”’ KEEP-ALIVE della trasmissione (WifiLock + WakeLock), stile BubbleUPnP.
 *
 * Quando trasmetti su Chromecast/DLNA il telefono NON riproduce: Android perÃ²,
 * per risparmiare batteria, dopo un po' spegne la radio Wi-Fi in multicast e
 * congela la CPU dell'app in background:
 *
 *  - WifiLock WIFI_MODE_FULL_HIGH_PERF: mantiene la radio Wi-Fi ad alta
 *    performance finchÃ© dura la trasmissione (niente drop del collegamento al
 *    receiver, niente calo di qualitÃ  del relay dei file locali);
 *  - WakeLock PARTIAL: la CPU resta sveglia cosÃ¬ il LocalStreamServer continua
 *    a servire i byte e i comandi SOAP/Cast partono anche a schermo spento.
 *
 * Si acquisisce all'avvio della trasmissione (CastManager/DlnaManager) e si
 * rilascia alla fine (endSession/shutdown/onDestroy). Non-reference-counted:
 * acquire/release sono idempotenti.
 *
 * NB: il WakeLock da solo NON basta su tutti i telefoni: per questo la v7
 * aggiunge anche il dialog "Consenti attivitÃ  in background" (esenzione
 * ottimizzazione batteria) al primo avvio di una trasmissione.
 */
object StreamKeepAlive {

    private const val TAG = "StreamKeepAlive"
    private const val WIFI_LOCK_TAG = "portalstream_cast_wifi"
    private const val WAKE_LOCK_TAG = "portalstream:cast_keepalive"

    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /** Acquisisce i lock se non giÃ  attivi (idempotente). */
    @Synchronized
    fun acquire(context: Context) {
        val appCtx = context.applicationContext
        try {
            if (wifiLock?.isHeld != true) {
                @Suppress("DEPRECATION") // WIFI_MODE_FULL_HIGH_PERF: deprecata in API 34 ma pienamente funzionante
                val wifi = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                wifiLock = wifi?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, WIFI_LOCK_TAG)?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
                Log.d(TAG, "WifiLock acquisito")
            }
        } catch (e: Exception) {
            Log.w(TAG, "WifiLock non disponibile: ${e.message}")
        }
        try {
            if (wakeLock?.isHeld != true) {
                val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
                Log.d(TAG, "WakeLock acquisito")
            }
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock non disponibile: ${e.message}")
        }
    }

    /** Rilascia i lock se attivi (idempotente, sicuro chiamarlo piÃ¹ volte). */
    @Synchronized
    fun release() {
        try {
            wifiLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        wifiLock = null
        wakeLock = null
        Log.d(TAG, "Lock rilasciati")
    }
}
