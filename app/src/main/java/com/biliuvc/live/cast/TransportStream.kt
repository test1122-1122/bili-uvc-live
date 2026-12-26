package com.biliuvc.live.cast

import com.biliuvc.live.rtmp.AacConfig
import java.io.ByteArrayOutputStream

/** MPEG-TS with one H.264 program, optional AAC-LC, and a 90 kHz video clock. */
internal class TransportStream(sampleRate: Int, channels: Int, private val audio: Boolean) {
    private val continuity = IntArray(0x103)
    private val asc = AacConfig.buildAudioSpecificConfig(sampleRate, channels)
    private val pat = section(0, listOf(0, 0xb0, 13, 0, 1, 0xc1, 0, 0, 0, 1, 0xe1, 0))
    private val pmt = section(0x100, buildList {
        addAll(listOf(2, 0xb0, if (audio) 23 else 18, 0, 1, 0xc1, 0, 0, 0xe1, 1, 0xf0, 0))
        addAll(listOf(0x1b, 0xe1, 1, 0xf0, 0))
        if (audio) addAll(listOf(0x0f, 0xe1, 2, 0xf0, 0))
    })
    private var lastTablesUs = -1L

    private fun section(pid: Int, data: List<Int>): ByteArray {
        val packet = ByteArray(188) { 0xff.toByte() }
        packet[0] = 0x47
        packet[1] = (0x40 or (pid shr 8)).toByte()
        packet[2] = pid.toByte()
        packet[4] = 0 // pointer_field
        var crc = -1
        for ((index, value) in data.withIndex()) {
            packet[index + 5] = value.toByte()
            crc = crc xor (value shl 24)
            repeat(8) {
                crc = if (crc < 0) (crc shl 1) xor 0x04c11db7 else crc shl 1
            }
        }
        repeat(4) { packet[5 + data.size + it] = (crc ushr (24 - it * 8)).toByte() }
        return packet
    }

    fun video(frame: ByteArray, timeUs: Long, key: Boolean): ByteArray {
        val output = ByteArrayOutputStream(frame.size + frame.size / 40 + 1024)
        if (key || lastTablesUs < 0 || timeUs - lastTablesUs >= 250_000) {
            pat[3] = (0x10 or nextCounter(0)).toByte()
            pmt[3] = (0x10 or nextCounter(0x100)).toByte()
            output.write(pat)
            output.write(pmt)
            lastTablesUs = timeUs
        }
        // Access unit delimiter before the SPS/PPS or first slice.
        val hasAud = frame.size >= 5 && (frame[4].toInt() and 31) == 9
        val prefix = if (hasAud) byteArrayOf() else byteArrayOf(0, 0, 0, 1, 9, 0xf0.toByte())
        packetize(output, frame, prefix, timeUs, video = true, key = key)
        return output.toByteArray()
    }

    fun audio(frame: ByteArray, timeUs: Long): ByteArray {
        val length = frame.size + 7
        require(length <= 8191)
        val rateIndex = ((asc[0].toInt() and 7) shl 1) or ((asc[1].toInt() ushr 7) and 1)
        val channels = (asc[1].toInt() ushr 3) and 15
        val adts = byteArrayOf(
            -1, 0xf1.toByte(), (0x40 or (rateIndex shl 2) or (channels shr 2)).toByte(),
            ((channels shl 6) or (length shr 11)).toByte(), (length shr 3).toByte(),
            ((length shl 5) or 31).toByte(), 0xfc.toByte()
        )
        val output = ByteArrayOutputStream()
        packetize(output, frame, adts, timeUs, video = false, key = false)
        return output.toByteArray()
    }

    private fun nextCounter(pid: Int) = continuity[pid]++ and 15

    private fun packetize(
        output: ByteArrayOutputStream, frame: ByteArray, prefix: ByteArray,
        timeUs: Long, video: Boolean, key: Boolean
    ) {
        val pid = if (video) 0x101 else 0x102
        val clock = timeUs * 9 / 100
        val pts = clock + 45_000 // give the decoder half a second after PCR
        val length = if (video) 0 else frame.size + prefix.size + 8
        val header = byteArrayOf(
            0, 0, 1, (if (video) 0xe0 else 0xc0).toByte(),
            (length shr 8).toByte(), length.toByte(), 0x80.toByte(), 0x80.toByte(), 5,
            (0x21L or ((pts shr 29) and 14)).toByte(), (pts shr 22).toByte(),
            ((pts shr 14) or 1).toByte(), (pts shr 7).toByte(), ((pts shl 1) or 1).toByte()
        )
        val packet = ByteArray(188)
        var offset = 0
        while (offset < frame.size) {
            val first = offset == 0
            val pcr = first && video
            val overhead = if (first) header.size + prefix.size else 0
            val count = minOf(frame.size - offset, 184 - overhead - if (pcr) 8 else 0)
            val padding = 184 - overhead - count
            packet[0] = 0x47
            packet[1] = ((pid shr 8) or if (first) 0x40 else 0).toByte()
            packet[2] = pid.toByte()
            packet[3] = (nextCounter(pid) or if (padding > 0) 0x30 else 0x10).toByte()
            if (padding > 0) {
                packet[4] = (padding - 1).toByte()
                if (padding > 1) {
                    packet[5] = (if (pcr) (if (key) 0x50 else 0x10) else 0).toByte()
                    if (pcr) {
                        repeat(4) { packet[6 + it] = (clock shr (25 - 8 * it)).toByte() }
                        packet[10] = ((clock shl 7) or 0x7e).toByte()
                        packet[11] = 0
                    }
                    packet.fill(0xff.toByte(), if (pcr) 12 else 6, 4 + padding)
                }
            }
            if (first) {
                header.copyInto(packet, 4 + padding)
                prefix.copyInto(packet, 4 + padding + header.size)
            }
            frame.copyInto(packet, 188 - count, offset, offset + count)
            output.write(packet)
            offset += count
        }
    }
}
