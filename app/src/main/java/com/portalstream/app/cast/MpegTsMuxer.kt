package com.portalstream.app.cast

import java.io.OutputStream
import java.nio.ByteBuffer

class MpegTsMuxer(
    private val out: OutputStream,
    private val hasVideo: Boolean,
    private val hasAudio: Boolean,
    private val sampleRate: Int = 48000,
    private val channelCount: Int = 2
) {
    companion object {
        private const val TS_PACKET_SIZE = 188
        private const val SYNC_BYTE: Byte = 0x47
        private const val PID_PAT = 0x0000
        private const val PID_PMT = 0x1000
        private const val PID_VIDEO = 0x0100
        private const val PID_AUDIO = 0x0101
        private const val STREAM_TYPE_H264: Byte = 0x1B
        private const val STREAM_TYPE_AAC: Byte = 0x0F

        private val CRC32_TABLE = IntArray(256).apply {
            for (i in 0 until 256) {
                var crc = i shl 24
                for (j in 0 until 8) {
                    crc = if ((crc and 0x80000000.toInt()) != 0) {
                        (crc shl 1) xor 0x04C11DB7
                    } else {
                        crc shl 1
                    }
                }
                this[i] = crc
            }
        }
    }

    private var patCc = 0
    private var pmtCc = 0
    private var videoCc = 0
    private var audioCc = 0
    private var videoPacketsSincePsi = 0
    private val packetBuf = ByteArray(TS_PACKET_SIZE)

    @Synchronized
    fun writePsi() {
        writePat()
        writePmt()
    }

    @Synchronized
    fun writeVideo(annexBData: ByteArray, ptsUs: Long, isKeyFrame: Boolean) {
        if (!hasVideo || annexBData.isEmpty()) return
        if (isKeyFrame || videoPacketsSincePsi >= 40) {
            writePsi()
            videoPacketsSincePsi = 0
        }
        val pts90k = (ptsUs * 90L) / 1000L
        val pesHeader = buildPesHeader(streamId = 0xE0, payloadLen = 0, pts90k = pts90k)
        writePesPackets(PID_VIDEO, pesHeader, annexBData, isKeyFrame, isVideo = true)
        videoPacketsSincePsi++
    }

    @Synchronized
    fun writeAudio(rawAacFrame: ByteArray, ptsUs: Long) {
        if (!hasAudio || rawAacFrame.isEmpty()) return
        if (!hasVideo && videoPacketsSincePsi++ >= 25) {
            writePsi()
            videoPacketsSincePsi = 0
        }
        val adtsHeader = buildAdtsHeader(rawAacFrame.size)
        val fullFrame = ByteArray(adtsHeader.size + rawAacFrame.size)
        System.arraycopy(adtsHeader, 0, fullFrame, 0, adtsHeader.size)
        System.arraycopy(rawAacFrame, 0, fullFrame, adtsHeader.size, rawAacFrame.size)

        val pts90k = (ptsUs * 90L) / 1000L
        val pesHeader = buildPesHeader(streamId = 0xC0, payloadLen = fullFrame.size, pts90k = pts90k)
        writePesPackets(PID_AUDIO, pesHeader, fullFrame, isKeyFrame = true, isVideo = false)
    }

    private fun writePat() {
        val section = byteArrayOf(
            0x00, 0x00,
            0xB0.toByte(), 0x0D,
            0x00, 0x01,
            0xC1.toByte(),
            0x00, 0x00,
            0x00, 0x01,
            (0xE0 or ((PID_PMT shr 8) and 0x1F)).toByte(),
            (PID_PMT and 0xFF).toByte()
        )
        val crc = crc32(section, 1, section.size - 1)
        val payload = ByteArray(section.size + 4)
        System.arraycopy(section, 0, payload, 0, section.size)
        payload[section.size] = ((crc shr 24) and 0xFF).toByte()
        payload[section.size + 1] = ((crc shr 16) and 0xFF).toByte()
        payload[section.size + 2] = ((crc shr 8) and 0xFF).toByte()
        payload[section.size + 3] = (crc and 0xFF).toByte()

        buildTsHeader(PID_PAT, payloadUnitStart = true, hasAdaptation = false, cc = patCc)
        patCc = (patCc + 1) and 0x0F
        System.arraycopy(payload, 0, packetBuf, 4, payload.size)
        for (i in (4 + payload.size) until TS_PACKET_SIZE) packetBuf[i] = 0xFF.toByte()
        out.write(packetBuf)
    }

    private fun writePmt() {
        val streams = ArrayList<Byte>()
        if (hasVideo) {
            streams.add(STREAM_TYPE_H264)
            streams.add((0xE0 or ((PID_VIDEO shr 8) and 0x1F)).toByte())
            streams.add((PID_VIDEO and 0xFF).toByte())
            streams.add(0xF0.toByte())
            streams.add(0x00)
        }
        if (hasAudio) {
            streams.add(STREAM_TYPE_AAC)
            streams.add((0xE0 or ((PID_AUDIO shr 8) and 0x1F)).toByte())
            streams.add((PID_AUDIO and 0xFF).toByte())
            streams.add(0xF0.toByte())
            streams.add(0x00)
        }
        val pcrPid = if (hasVideo) PID_VIDEO else PID_AUDIO
        val sectionLen = 9 + streams.size + 4
        val section = ByteArray(1 + 3 + sectionLen - 4)
        var idx = 0
        section[idx++] = 0x00
        section[idx++] = 0x02
        section[idx++] = (0xB0 or ((sectionLen shr 8) and 0x0F)).toByte()
        section[idx++] = (sectionLen and 0xFF).toByte()
        section[idx++] = 0x00
        section[idx++] = 0x01
        section[idx++] = 0xC1.toByte()
        section[idx++] = 0x00
        section[idx++] = 0x00
        section[idx++] = (0xE0 or ((pcrPid shr 8) and 0x1F)).toByte()
        section[idx++] = (pcrPid and 0xFF).toByte()
        section[idx++] = 0xF0.toByte()
        section[idx++] = 0x00
        for (b in streams) section[idx++] = b

        val crc = crc32(section, 1, section.size - 1)
        val payload = ByteArray(section.size + 4)
        System.arraycopy(section, 0, payload, 0, section.size)
        payload[section.size] = ((crc shr 24) and 0xFF).toByte()
        payload[section.size + 1] = ((crc shr 16) and 0xFF).toByte()
        payload[section.size + 2] = ((crc shr 8) and 0xFF).toByte()
        payload[section.size + 3] = (crc and 0xFF).toByte()

        buildTsHeader(PID_PMT, payloadUnitStart = true, hasAdaptation = false, cc = pmtCc)
        pmtCc = (pmtCc + 1) and 0x0F
        System.arraycopy(payload, 0, packetBuf, 4, payload.size)
        for (i in (4 + payload.size) until TS_PACKET_SIZE) packetBuf[i] = 0xFF.toByte()
        out.write(packetBuf)
    }

    private fun buildPesHeader(streamId: Int, payloadLen: Int, pts90k: Long): ByteArray {
        val totalLen = if (payloadLen > 0 && payloadLen + 8 <= 0xFFFF) payloadLen + 8 else 0
        val header = ByteArray(14)
        header[0] = 0x00
        header[1] = 0x00
        header[2] = 0x01
        header[3] = streamId.toByte()
        header[4] = ((totalLen shr 8) and 0xFF).toByte()
        header[5] = (totalLen and 0xFF).toByte()
        header[6] = 0x80.toByte()
        header[7] = 0x80.toByte()
        header[8] = 0x05
        header[9] = (0x21 or (((pts90k shr 30) and 0x07) shl 1).toInt()).toByte()
        header[10] = ((pts90k shr 22) and 0xFF).toByte()
        header[11] = (0x01 or (((pts90k shr 15) and 0x7F) shl 1).toInt()).toByte()
        header[12] = ((pts90k shr 7) and 0xFF).toByte()
        header[13] = (0x01 or ((pts90k and 0x7F) shl 1).toInt()).toByte()
        return header
    }

    private fun writePesPackets(
        pid: Int,
        pesHeader: ByteArray,
        data: ByteArray,
        isKeyFrame: Boolean,
        isVideo: Boolean
    ) {
        val totalBytes = pesHeader.size + data.size
        var offset = 0
        var first = true

        while (offset < totalBytes) {
            val remaining = totalBytes - offset
            val needPcr = first && isVideo
            val maxPayload = if (needPcr) 176 else 184

            if (remaining < maxPayload || needPcr) {
                val stuffLen = (maxPayload - remaining).coerceAtLeast(0)
                val adaptFieldLen = (if (needPcr) 7 else 1) + stuffLen
                val payloadLen = TS_PACKET_SIZE - 4 - 1 - adaptFieldLen

                val cc = nextCc(isVideo)
                buildTsHeader(pid, payloadUnitStart = first, hasAdaptation = true, cc = cc)
                var pos = 4
                packetBuf[pos++] = adaptFieldLen.toByte()
                packetBuf[pos++] = if (needPcr) {
                    if (isKeyFrame) 0x50.toByte() else 0x10.toByte()
                } else {
                    if (first && isKeyFrame) 0x40.toByte() else 0x00.toByte()
                }
                if (needPcr) {
                    val pcrBase = ((System.nanoTime() / 1000L) * 90L) / 1000L
                    packetBuf[pos++] = ((pcrBase shr 25) and 0xFF).toByte()
                    packetBuf[pos++] = ((pcrBase shr 17) and 0xFF).toByte()
                    packetBuf[pos++] = ((pcrBase shr 9) and 0xFF).toByte()
                    packetBuf[pos++] = ((pcrBase shr 1) and 0xFF).toByte()
                    packetBuf[pos++] = (((pcrBase and 0x01) shl 7) or 0x7E).toByte()
                    packetBuf[pos++] = 0x00
                }
                for (s in 0 until stuffLen) {
                    packetBuf[pos++] = 0xFF.toByte()
                }
                copyFromPesAndData(pesHeader, data, offset, packetBuf, pos, payloadLen)
                offset += payloadLen
            } else {
                val cc = nextCc(isVideo)
                buildTsHeader(pid, payloadUnitStart = first, hasAdaptation = false, cc = cc)
                copyFromPesAndData(pesHeader, data, offset, packetBuf, 4, 184)
                offset += 184
            }
            out.write(packetBuf)
            first = false
        }
    }
    private fun copyFromPesAndData(
        pesHeader: ByteArray,
        data: ByteArray,
        srcOffset: Int,
        dst: ByteArray,
        dstOffset: Int,
        length: Int
    ) {
        var copied = 0
        var curSrc = srcOffset
        var curDst = dstOffset
        if (curSrc < pesHeader.size) {
            val fromPes = minOf(length, pesHeader.size - curSrc)
            System.arraycopy(pesHeader, curSrc, dst, curDst, fromPes)
            copied += fromPes
            curSrc += fromPes
            curDst += fromPes
        }
        val rem = length - copied
        if (rem > 0) {
            val dataOff = curSrc - pesHeader.size
            System.arraycopy(data, dataOff, dst, curDst, rem)
        }
    }

    private fun buildTsHeader(pid: Int, payloadUnitStart: Boolean, hasAdaptation: Boolean, cc: Int) {
        packetBuf[0] = SYNC_BYTE
        packetBuf[1] = ((if (payloadUnitStart) 0x40 else 0x00) or ((pid shr 8) and 0x1F)).toByte()
        packetBuf[2] = (pid and 0xFF).toByte()
        val afc = if (hasAdaptation) 0x30 else 0x10
        packetBuf[3] = (afc or (cc and 0x0F)).toByte()
    }

    private fun nextCc(isVideo: Boolean): Int {
        return if (isVideo) {
            val c = videoCc
            videoCc = (videoCc + 1) and 0x0F
            c
        } else {
            val c = audioCc
            audioCc = (audioCc + 1) and 0x0F
            c
        }
    }

    private fun buildAdtsHeader(aacFrameLen: Int): ByteArray {
        val fullLen = aacFrameLen + 7
        val freqIdx = when (sampleRate) {
            96000 -> 0; 88200 -> 1; 64000 -> 2; 48000 -> 3
            44100 -> 4; 32000 -> 5; 24000 -> 6; 22050 -> 7
            16000 -> 8; 12000 -> 9; 11025 -> 10; 8000 -> 11
            else -> 3
        }
        val chanCfg = channelCount.coerceIn(1, 2)
        val adts = ByteArray(7)
        adts[0] = 0xFF.toByte()
        adts[1] = 0xF1.toByte()
        adts[2] = ((1 shl 6) or (freqIdx shl 2) or (chanCfg shr 2)).toByte()
        adts[3] = (((chanCfg and 0x03) shl 6) or (fullLen shr 11)).toByte()
        adts[4] = ((fullLen shr 3) and 0xFF).toByte()
        adts[5] = (((fullLen and 0x07) shl 5) or 0x1F).toByte()
        adts[6] = 0xFC.toByte()
        return adts
    }

    private fun crc32(data: ByteArray, offset: Int, length: Int): Int {
        var crc = -1
        for (i in offset until (offset + length)) {
            val idx = ((crc ushr 24) xor (data[i].toInt() and 0xFF)) and 0xFF
            crc = (crc shl 8) xor CRC32_TABLE[idx]
        }
        return crc
    }
}
