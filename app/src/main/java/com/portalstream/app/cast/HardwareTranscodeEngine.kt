package com.portalstream.app.cast

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.BufferedOutputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class HardwareTranscodeEngine(
    private val context: Context,
    private val sourceUrl: String,
    private val mode: TranscodeMode,
    private val startSeconds: Double,
    private val port: Int,
    private val path: String,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val TAG = "HwTranscodeEngine"
        private const val TIMEOUT_US = 10_000L
    }

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var workerThread: Thread? = null

    fun start() {
        running.set(true)
        workerThread = Thread {
            try {
                val server = ServerSocket(port).apply {
                    reuseAddress = true
                    soTimeout = 10_000
                }
                serverSocket = server
                val client: Socket = server.accept()
                client.tcpNoDelay = true
                client.soTimeout = 15_000

                val reader = client.getInputStream().bufferedReader(Charsets.UTF_8)
                var line = reader.readLine()
                while (line != null && line.isNotBlank()) {
                    line = reader.readLine()
                }

                val out = BufferedOutputStream(client.getOutputStream(), 64 * 1024)
                val header = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: video/mp2t\r\n")
                    append("Access-Control-Allow-Origin: *\r\n")
                    append("Accept-Ranges: none\r\n")
                    append("Cache-Control: no-store\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(header.toByteArray(Charsets.UTF_8))
                out.flush()

                runPipeline(out)
                try { out.flush() } catch (_: Exception) {}
                try { client.close() } catch (_: Exception) {}
            } catch (e: Exception) {
                if (running.get()) {
                    Log.w(TAG, "Pipeline terminato: ${e.message}")
                    onError(e.message ?: "Errore transcodifica")
                }
            } finally {
                stop()
            }
        }.apply {
            name = "HwTranscodeWorker"
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        try { workerThread?.interrupt() } catch (_: Exception) {}
        workerThread = null
    }
        private fun openExtractor(): Pair<MediaExtractor, ParcelFileDescriptor?> {
        val extractor = MediaExtractor()
        var pfd: ParcelFileDescriptor? = null
        when {
            sourceUrl.startsWith("content://") -> {
                val fd = context.contentResolver.openFileDescriptor(Uri.parse(sourceUrl), "r")
                    ?.also { pfd = it }?.fileDescriptor
                    ?: throw IllegalStateException("File non leggibile")
                extractor.setDataSource(fd)
            }
            sourceUrl.startsWith("file://") -> {
                extractor.setDataSource(context, Uri.parse(sourceUrl), null)
            }
            else -> {
                extractor.setDataSource(sourceUrl)
            }
        }
        return extractor to pfd
    }

    private fun selectTracks(extractor: MediaExtractor): Triple<Int, Int, MediaFormat?> {
        var videoTrack = -1
        var firstAudioTrack = -1
        var italianAudioTrack = -1
        var videoFormat: MediaFormat? = null

        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/") && videoTrack < 0) {
                videoTrack = i
                videoFormat = fmt
            } else if (mime.startsWith("audio/")) {
                if (firstAudioTrack < 0) firstAudioTrack = i
                val lang = try {
                    fmt.getString(MediaFormat.KEY_LANGUAGE)?.lowercase(Locale.ROOT)
                } catch (_: Exception) { null }
                if (italianAudioTrack < 0 && (lang == "it" || lang == "ita" || lang == "italiano")) {
                    italianAudioTrack = i
                }
            }
        }
        val chosenAudio = if (italianAudioTrack >= 0) italianAudioTrack else firstAudioTrack
        return Triple(videoTrack, chosenAudio, videoFormat)
    }

    private fun runPipeline(out: OutputStream) {
        val (videoExtractor, vPfd) = openExtractor()
        val (audioExtractor, aPfd) = openExtractor()

        var vDecoder: MediaCodec? = null
        var vEncoder: MediaCodec? = null
        var aDecoder: MediaCodec? = null
        var aEncoder: MediaCodec? = null

        try {
            val (videoTrack, audioTrack, vFormat) = selectTracks(videoExtractor)
            if (videoTrack < 0 || vFormat == null) {
                throw IllegalStateException("Nessuna traccia video trovata")
            }

            videoExtractor.selectTrack(videoTrack)
            val aFormat = if (audioTrack >= 0) {
                audioExtractor.selectTrack(audioTrack)
                audioExtractor.getTrackFormat(audioTrack)
            } else null

            val seekUs = (startSeconds * 1_000_000.0).toLong()
            if (seekUs > 0L) {
                videoExtractor.seekTo(seekUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                if (audioTrack >= 0) {
                    audioExtractor.seekTo(seekUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                }
            }

            val inVideoMime = vFormat.getString(MediaFormat.KEY_MIME) ?: "video/hevc"
            val srcW = vFormat.getInteger(MediaFormat.KEY_WIDTH)
            val srcH = vFormat.getInteger(MediaFormat.KEY_HEIGHT)

            val needTranscodeVideo = (mode == TranscodeMode.TRANSCODE) ||
                (inVideoMime != "video/avc")

            val outW = if (needTranscodeVideo && srcW > 1280) 1280 else srcW
            val outH = if (needTranscodeVideo && srcW > 1280) {
                val scaled = (srcH * 1280.0 / srcW).toInt().coerceAtLeast(2)
                if (scaled % 2 == 0) scaled else scaled + 1
            } else srcH

            val inAudioMime = aFormat?.getString(MediaFormat.KEY_MIME)
            val srcSampleRate = try {
                aFormat?.getInteger(MediaFormat.KEY_SAMPLE_RATE) ?: 48000
            } catch (_: Exception) { 48000 }
            val srcChannels = try {
                aFormat?.getInteger(MediaFormat.KEY_CHANNEL_COUNT) ?: 2
            } catch (_: Exception) { 2 }
            val outChannels = srcChannels.coerceIn(1, 2)

            val muxer = MpegTsMuxer(
                out = out,
                hasVideo = true,
                hasAudio = (audioTrack >= 0 && aFormat != null),
                sampleRate = srcSampleRate,
                channelCount = outChannels
            )
            muxer.writePsi()

            if (!needTranscodeVideo && (inAudioMime == null || inAudioMime == "audio/mp4a-latm")) {
                streamRemuxDirect(videoExtractor, audioExtractor, audioTrack >= 0, muxer)
                return
            }

            val encFormat = MediaFormat.createVideoFormat("video/avc", outW, outH).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, 2_200_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 25)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
            vEncoder = MediaCodec.createEncoderByType("video/avc").apply {
                configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            val inputSurface = vEncoder.createInputSurface()
            vEncoder.start()

            vDecoder = MediaCodec.createDecoderByType(inVideoMime).apply {
                configure(vFormat, inputSurface, null, 0)
                start()
            }

            if (audioTrack >= 0 && aFormat != null && inAudioMime != null && inAudioMime != "audio/mp4a-latm") {
                aDecoder = MediaCodec.createDecoderByType(inAudioMime).apply {
                    configure(aFormat, null, null, 0)
                    start()
                }
                val aacOutFmt = MediaFormat.createAudioFormat("audio/mp4a-latm", srcSampleRate, outChannels).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 160_000)
                }
                aEncoder = MediaCodec.createEncoderByType("audio/mp4a-latm").apply {
                    configure(aacOutFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
            }

            runTranscodeLoop(
                videoExtractor, vDecoder, vEncoder,
                audioExtractor, aDecoder, aEncoder,
                audioTrack >= 0, inAudioMime == "audio/mp4a-latm",
                srcChannels, outChannels, muxer
            )
        } finally {
            try { vDecoder?.stop(); vDecoder?.release() } catch (_: Exception) {}
            try { vEncoder?.stop(); vEncoder?.release() } catch (_: Exception) {}
            try { aDecoder?.stop(); aDecoder?.release() } catch (_: Exception) {}
            try { aEncoder?.stop(); aEncoder?.release() } catch (_: Exception) {}
            try { videoExtractor.release() } catch (_: Exception) {}
            try { audioExtractor.release() } catch (_: Exception) {}
            try { vPfd?.close() } catch (_: Exception) {}
            try { aPfd?.close() } catch (_: Exception) {}
        }
    }
        private fun streamRemuxDirect(
        videoExtractor: MediaExtractor,
        audioExtractor: MediaExtractor,
        hasAudio: Boolean,
        muxer: MpegTsMuxer
    ) {
        val vBuf = ByteBuffer.allocate(512 * 1024)
        val aBuf = ByteBuffer.allocate(64 * 1024)
        var vEos = false
        var aEos = !hasAudio

        while (running.get() && (!vEos || !aEos)) {
            val vPts = if (!vEos) videoExtractor.sampleTime else Long.MAX_VALUE
            val aPts = if (!aEos) audioExtractor.sampleTime else Long.MAX_VALUE

            if (!vEos && (vPts <= aPts || aEos)) {
                val size = videoExtractor.readSampleData(vBuf, 0)
                if (size < 0) {
                    vEos = true
                } else {
                    val data = ByteArray(size)
                    vBuf.position(0)
                    vBuf.get(data)
                    val isKey = (videoExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                    muxer.writeVideo(data, vPts, isKey)
                    videoExtractor.advance()
                }
            } else if (!aEos) {
                val size = audioExtractor.readSampleData(aBuf, 0)
                if (size < 0) {
                    aEos = true
                } else {
                    val data = ByteArray(size)
                    aBuf.position(0)
                    aBuf.get(data)
                    muxer.writeAudio(data, aPts)
                    audioExtractor.advance()
                }
            }
        }
    }

    private fun runTranscodeLoop(
        videoExtractor: MediaExtractor,
        vDecoder: MediaCodec,
        vEncoder: MediaCodec,
        audioExtractor: MediaExtractor,
        aDecoder: MediaCodec?,
        aEncoder: MediaCodec?,
        hasAudio: Boolean,
        isPassthroughAac: Boolean,
        srcChannels: Int,
        outChannels: Int,
        muxer: MpegTsMuxer
    ) {
        val vInfo = MediaCodec.BufferInfo()
        val vEncInfo = MediaCodec.BufferInfo()
        val aInfo = MediaCodec.BufferInfo()
        val aEncInfo = MediaCodec.BufferInfo()
        val aacPassthroughBuf = ByteBuffer.allocate(64 * 1024)

        var vInEos = false
        var vOutEos = false
        var aInEos = !hasAudio
        var aOutEos = !hasAudio
        var csdConfig: ByteArray? = null

        while (running.get() && (!vOutEos || !aOutEos)) {
            if (!vInEos) {
                val inIdx = vDecoder.dequeueInputBuffer(TIMEOUT_US)
                if (inIdx >= 0) {
                    val inBuf = vDecoder.getInputBuffer(inIdx)!!
                    val size = videoExtractor.readSampleData(inBuf, 0)
                    if (size < 0) {
                        vDecoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        vInEos = true
                    } else {
                        val pts = videoExtractor.sampleTime
                        vDecoder.queueInputBuffer(inIdx, 0, size, pts, 0)
                        videoExtractor.advance()
                    }
                }
            }

            if (!vOutEos) {
                val outIdx = vDecoder.dequeueOutputBuffer(vInfo, TIMEOUT_US)
                if (outIdx >= 0) {
                    val isEos = (vInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    val render = vInfo.size > 0
                    vDecoder.releaseOutputBuffer(outIdx, render)
                    if (isEos) {
                        vEncoder.signalEndOfInputStream()
                    }
                }

                while (true) {
                    val encIdx = vEncoder.dequeueOutputBuffer(vEncInfo, 0L)
                    if (encIdx < 0) break
                    val encBuf = vEncoder.getOutputBuffer(encIdx)!!
                    if ((vEncInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        csdConfig = ByteArray(vEncInfo.size)
                        encBuf.position(vEncInfo.offset)
                        encBuf.get(csdConfig)
                    } else if (vEncInfo.size > 0) {
                        val isKey = (vEncInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                        val frameData = ByteArray(vEncInfo.size)
                        encBuf.position(vEncInfo.offset)
                        encBuf.get(frameData)
                        val payload = if (isKey && csdConfig != null) {
                            ByteArray(csdConfig!!.size + frameData.size).also {
                                System.arraycopy(csdConfig!!, 0, it, 0, csdConfig!!.size)
                                System.arraycopy(frameData, 0, it, csdConfig!!.size, frameData.size)
                            }
                        } else frameData
                        muxer.writeVideo(payload, vEncInfo.presentationTimeUs, isKey)
                    }
                    if ((vEncInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        vOutEos = true
                    }
                    vEncoder.releaseOutputBuffer(encIdx, false)
                }
            }

            if (!aOutEos) {
                if (isPassthroughAac) {
                    val size = audioExtractor.readSampleData(aacPassthroughBuf, 0)
                    if (size < 0) {
                        aOutEos = true
                    } else {
                        val data = ByteArray(size)
                        aacPassthroughBuf.position(0)
                        aacPassthroughBuf.get(data)
                        muxer.writeAudio(data, audioExtractor.sampleTime)
                        audioExtractor.advance()
                    }
                } else if (aDecoder != null && aEncoder != null) {
                    if (!aInEos) {
                        val inIdx = aDecoder.dequeueInputBuffer(TIMEOUT_US)
                        if (inIdx >= 0) {
                            val inBuf = aDecoder.getInputBuffer(inIdx)!!
                            val size = audioExtractor.readSampleData(inBuf, 0)
                            if (size < 0) {
                                aDecoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                aInEos = true
                            } else {
                                aDecoder.queueInputBuffer(inIdx, 0, size, audioExtractor.sampleTime, 0)
                                audioExtractor.advance()
                            }
                        }
                    }

                    val decIdx = aDecoder.dequeueOutputBuffer(aInfo, TIMEOUT_US)
                    if (decIdx >= 0) {
                        val decBuf = aDecoder.getOutputBuffer(decIdx)!!
                        val isEos = (aInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        if (aInfo.size > 0) {
                            val encInIdx = aEncoder.dequeueInputBuffer(TIMEOUT_US)
                            if (encInIdx >= 0) {
                                val encInBuf = aEncoder.getInputBuffer(encInIdx)!!
                                encInBuf.clear()
                                decBuf.position(aInfo.offset)
                                decBuf.limit(aInfo.offset + aInfo.size)
                                val written = downmixPcmIfNeeded(decBuf, encInBuf, srcChannels, outChannels)
                                aEncoder.queueInputBuffer(
                                    encInIdx, 0, written, aInfo.presentationTimeUs,
                                    if (isEos) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                                )
                            }
                        } else if (isEos) {
                            val encInIdx = aEncoder.dequeueInputBuffer(TIMEOUT_US)
                            if (encInIdx >= 0) {
                                aEncoder.queueInputBuffer(encInIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            }
                        }
                        aDecoder.releaseOutputBuffer(decIdx, false)
                    }

                    while (true) {
                        val encOutIdx = aEncoder.dequeueOutputBuffer(aEncInfo, 0L)
                        if (encOutIdx < 0) break
                        val encOutBuf = aEncoder.getOutputBuffer(encOutIdx)!!
                        if ((aEncInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && aEncInfo.size > 0) {
                            val aacData = ByteArray(aEncInfo.size)
                            encOutBuf.position(aEncInfo.offset)
                            encOutBuf.get(aacData)
                            muxer.writeAudio(aacData, aEncInfo.presentationTimeUs)
                        }
                        if ((aEncInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            aOutEos = true
                        }
                        aEncoder.releaseOutputBuffer(encOutIdx, false)
                    }
                } else {
                    aOutEos = true
                }
            }
        }
    }

    private fun downmixPcmIfNeeded(
        src: ByteBuffer,
        dst: ByteBuffer,
        srcChannels: Int,
        outChannels: Int
    ): Int {
        if (srcChannels <= outChannels || srcChannels < 6) {
            val len = minOf(src.remaining(), dst.remaining())
            val oldLimit = src.limit()
            src.limit(src.position() + len)
            dst.put(src)
            src.limit(oldLimit)
            return len
        }
        val frameBytes = srcChannels * 2
        val frames = minOf(src.remaining() / frameBytes, dst.remaining() / (outChannels * 2))
        var written = 0
        for (i in 0 until frames) {
            val l = src.short.toInt()
            val r = src.short.toInt()
            val c = src.short.toInt()
            src.short
            val ls = src.short.toInt()
            val rs = src.short.toInt()
            for (extra in 6 until srcChannels) src.short
            val leftMix = ((l * 0.7f) + (c * 0.85f) + (ls * 0.4f)).toInt().coerceIn(-32768, 32767)
            val rightMix = ((r * 0.7f) + (c * 0.85f) + (rs * 0.4f)).toInt().coerceIn(-32768, 32767)
            dst.putShort(leftMix.toShort())
            if (outChannels == 2) {
                dst.putShort(rightMix.toShort())
                written += 4
            } else {
                written += 2
            }
        }
        return written
    }
}

