package com.biliuvc.live.cast

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.biliuvc.live.data.StreamConfig
import com.biliuvc.live.rtmp.AacConfig
import com.biliuvc.live.rtmp.H264AnnexB
import java.io.File
import java.nio.ByteBuffer
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** Called only by the output worker. Publish the MediaStore row after the MP4 trailer is written. */
internal class MovieRecorder(context: Context, private val config: StreamConfig) {
    private val resolver = context.contentResolver
    private val name = "BiliUVC_" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS")) + ".mp4"
    private val values = ContentValues().apply {
        put(MediaStore.Video.Media.DISPLAY_NAME, name)
        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
        if (Build.VERSION.SDK_INT >= 29) {
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/BiliUVC")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "BiliUVC")
            check(dir.isDirectory || dir.mkdirs()) { "无法创建录像目录" }
            @Suppress("DEPRECATION")
            put(MediaStore.Video.Media.DATA, File(dir, name).absolutePath)
        }
    }
    private val uri = checkNotNull(resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)) {
        "无法创建录像文件"
    }
    private var muxer: MediaMuxer? = null
    private var videoTrack = -1
    private var audioTrack = -1
    private var wroteVideo = false

    fun start(keyFrame: List<H264AnnexB.NalUnit>) {
        val video = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, config.width, config.height)
        fun parameter(type: Int) = ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1) + keyFrame.first { it.type == type }.data)
        video.setByteBuffer("csd-0", parameter(H264AnnexB.NAL_TYPE_SPS))
        video.setByteBuffer("csd-1", parameter(H264AnnexB.NAL_TYPE_PPS))
        val output = checkNotNull(resolver.openFileDescriptor(uri, "rw")).use {
            MediaMuxer(it.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        }
        muxer = output
        videoTrack = output.addTrack(video)
        if (config.audioEnabled) {
            val rate = config.audioSampleRate
            val channels = config.audioChannels
            val audio = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels)
            audio.setByteBuffer("csd-0", ByteBuffer.wrap(AacConfig.buildAudioSpecificConfig(rate, channels)))
            audioTrack = output.addTrack(audio)
        }
        output.start()
    }

    fun write(data: ByteArray, timeUs: Long, video: Boolean, key: Boolean) {
        val flags = if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
        // H264Encoder prepends codec configuration for streaming. The MP4 track already
        // carries it in csd-0/1, so begin a sync sample at its first IDR slice.
        val offset = if (key) idrOffset(data) else 0
        val info = MediaCodec.BufferInfo().apply { set(offset, data.size - offset, timeUs, flags) }
        val track = if (video) videoTrack else audioTrack
        checkNotNull(muxer).writeSampleData(track, ByteBuffer.wrap(data), info)
        if (video) wroteVideo = true
    }

    private fun idrOffset(frame: ByteArray): Int {
        for (i in 0 until frame.size - 4) {
            if (frame[i].toInt() == 0 && frame[i + 1].toInt() == 0 &&
                frame[i + 2].toInt() == 0 && frame[i + 3].toInt() == 1 &&
                frame[i + 4].toInt() and 31 == H264AnnexB.NAL_TYPE_IDR) return i
        }
        return 0
    }

    fun finish(): String {
        var saved = false
        try {
            val output = muxer
            try {
                check(wroteVideo && output != null) { "未收到可保存的视频帧" }
                output.stop()
            } finally {
                output?.release()
            }
            if (Build.VERSION.SDK_INT >= 29) {
                val published = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                check(resolver.update(uri, published, null, null) == 1) { "无法发布录像文件" }
            }
            saved = true
            return "Movies/BiliUVC/$name"
        } finally {
            if (!saved) runCatching { resolver.delete(uri, null, null) }
        }
    }
}
