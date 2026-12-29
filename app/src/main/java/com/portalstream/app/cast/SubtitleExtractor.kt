package com.portalstream.app.cast

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

/**
 * ESTRAZIONE SOTTOTITOLI da file locale (architettura BubbleUPnP/Gemini):
 * la traccia SubRip (S_TEXT/UTF8 dentro MKV, mime application/x-subrip) viene
 * letta con MediaExtractor — ogni sample è il testo della battuta e la sua
 * posizione temporale — e riscritta come file .srt nella cache dell'app,
 * che il LocalStreamServer espone su http://IP:PORT/pslocal/subs.srt.
 *
 * Solo le tracce SubRip sono estraibili (SSA/ASS/PGS non sono leggibili da
 * MediaExtractor: la UI le mostra come non attivabili).
 */
object SubtitleExtractor {

    private const val TAG = "SubtitleExtractor"

    /**
     * Estrae la traccia [track] di [sourceUrl] in cacheDir/subs.srt.
     * Ritorna il file creato, oppure null (traccia non SubRip / lettura
     * impossibile su questo dispositivo).
     */
    fun extractSrt(context: Context, sourceUrl: String, track: SubTrackInfo): File? {
        if (!track.extractable) return null
        val extractor = MediaExtractor()
        var pfd: ParcelFileDescriptor? = null
        return try {
            when {
                sourceUrl.startsWith("content://") -> {
                    val fd = context.contentResolver.openFileDescriptor(Uri.parse(sourceUrl), "r")
                        ?.also { pfd = it }?.fileDescriptor
                        ?: return null
                    extractor.setDataSource(fd)
                }
                sourceUrl.startsWith("file://") -> extractor.setDataSource(context, Uri.parse(sourceUrl), null)
                else -> extractor.setDataSource(sourceUrl)
            }
            if (track.index >= extractor.trackCount) return null
            val fmt = extractor.getTrackFormat(track.index)
            // verifica che la traccia sia ancora la stessa vista dalla sonda
            val mime = fmt.getString(MediaFormat.KEY_MIME)
            if (!mime.equals("application/x-subrip", ignoreCase = true)) return null
            extractor.selectTrack(track.index)

            val maxCueSize = 8 * 1024
            val buffer = ByteBuffer.allocate(maxCueSize)
            val cues = ArrayList<Triple<Long, Long, String>>() // startMs, endMs, testo
            var pendingStart = -1L
            var pendingText: String? = null
            while (true) {
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                val startUs = extractor.sampleTime
                if (startUs < 0) break
                val text = String(buffer.array(), 0, size, Charsets.UTF_8)
                    .trim('\n', '\r', ' ')
                if (pendingText != null && pendingStart >= 0) {
                    // la fine della battuta precedente = inizio della successiva
                    cues.add(Triple(pendingStart, startUs, pendingText))
                }
                pendingStart = startUs
                pendingText = text
                if (cues.size >= 20000) break // paracadute
                if (!extractor.advance()) break
            }
            if (pendingText != null && pendingStart >= 0) {
                // ultima battuta: 5s di coda
                cues.add(Triple(pendingStart, pendingStart + 5_000_000L, pendingText))
            }
            if (cues.isEmpty()) return null

            val out = File(context.cacheDir, "dlna_subs.srt")
            FileOutputStream(out).use { fos ->
                val sb = StringBuilder()
                var idx = 1
                for ((startUs, endUs, text) in cues) {
                    sb.append(idx++).append('\n')
                    sb.append(srtTimestamp(startUs / 1000)).append(" --> ")
                        .append(srtTimestamp(endUs / 1000)).append('\n')
                    sb.append(text).append("\n\n")
                }
                fos.write(sb.toString().toByteArray(Charsets.UTF_8))
            }
            Log.i(TAG, "Estratti ${cues.size} sottotitoli (${out.length()} byte)")
            out
        } catch (e: Exception) {
            Log.w(TAG, "extractSrt: ${e.message}")
            null
        } finally {
            try { extractor.release() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
        }
    }

    /** Microsecondi → "HH:MM:SS,mmm" (formato SubRip). */
    private fun srtTimestamp(us: Long): String {
        val ms = us / 1000
        val h = ms / 3_600_000
        val m = (ms % 3_600_000) / 60_000
        val s = (ms % 60_000) / 1000
        val milli = ms % 1000
        return String.format(java.util.Locale.US, "%02d:%02d:%02d,%03d", h, m, s, milli)
    }
}
