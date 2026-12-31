package com.portalstream.app.cast

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import com.portalstream.app.ui.player.SubtitleCue
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

object SubtitleExtractor {

    private const val TAG = "SubtitleExtractor"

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
                    sb.append(srtTimestamp(startUs)).append(" --> ")
                        .append(srtTimestamp(endUs)).append('\n')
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

    fun buildSrtFromCues(
        context: Context,
        cues: List<SubtitleCue>,
        syncOffsetMs: Int,
        hexColor: String? = null
    ): File? {
        return writeSubtitleFile(
            context,
            "opensubs.srt",
            buildSubtitleBody(cues, syncOffsetMs, vtt = false, hexColor = hexColor)
        )
    }

    fun buildVttFromCues(context: Context, cues: List<SubtitleCue>, syncOffsetMs: Int): File? {
        return writeSubtitleFile(context, "opensubs.vtt", buildSubtitleBody(cues, syncOffsetMs, vtt = true))
    }

    private fun buildSubtitleBody(
        cues: List<SubtitleCue>,
        syncOffsetMs: Int,
        vtt: Boolean,
        hexColor: String? = null
    ): String {
        val shifted = cues
            .map { it.copy(startMs = it.startMs + syncOffsetMs, endMs = it.endMs + syncOffsetMs) }
            .filter { it.endMs > 0 }
            .sortedBy { it.startMs }
        val sb = StringBuilder()
        if (vtt) sb.append("WEBVTT\n\n")
        var idx = 1
        for (cue in shifted) {
            sb.append(idx++).append('\n')
            sb.append(subTimestamp(cue.startMs.coerceAtLeast(0), vtt))
                .append(" --> ")
                .append(subTimestamp(cue.endMs, vtt))
                .append('\n')
            val cleanText = cue.text.replace(HTML_TAG_REGEX, "").trim()
            val formattedText = if (!vtt && !hexColor.isNullOrBlank()) {
                "<font color=\"$hexColor\">$cleanText</font>"
            } else {
                cleanText
            }
            sb.append(formattedText).append("\n\n")
        }
        return sb.toString()
    }

    private val HTML_TAG_REGEX = Regex("<[^>]*>|\\{\\\\[^}]*\\}")

    /** Millisecondi → "HH:MM:SS,mmm" (SubRip) o "HH:MM:SS.mmm" (WebVTT). */
    private fun subTimestamp(ms: Long, vtt: Boolean): String {
        val h = ms / 3_600_000
        val m = (ms % 3_600_000) / 60_000
        val s = (ms % 60_000) / 1000
        val milli = ms % 1000
        return if (vtt) {
            String.format(java.util.Locale.US, "%02d:%02d:%02d.%03d", h, m, s, milli)
        } else {
            String.format(java.util.Locale.US, "%02d:%02d:%02d,%03d", h, m, s, milli)
        }
    }

    private fun writeSubtitleFile(context: Context, fileName: String, body: String): File? {
        return try {
            if (body.isBlank()) return null
            val out = File(context.cacheDir, fileName)
            FileOutputStream(out).use { it.write(body.toByteArray(Charsets.UTF_8)) }
            Log.i(TAG, "Scritto $fileName (${out.length()} byte)")
            out
        } catch (e: Exception) {
            Log.w(TAG, "writeSubtitleFile($fileName): ${e.message}")
            null
        }
    }
}
