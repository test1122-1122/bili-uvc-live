package com.biliuvc.live.cast

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.biliuvc.live.data.StreamConfig
import com.biliuvc.live.rtmp.H264AnnexB
import java.net.Inet4Address
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Serializes both encoder callbacks without doing storage or network I/O on a codec thread. */
internal class LocalOutput(
    private val context: Context,
    private val config: StreamConfig,
    private val recording: Boolean,
    private val casting: Boolean,
    private val onReady: (CastServer?) -> Unit,
    private val onFinish: (String?, String?) -> Unit
) {
    private data class Sample(val data: ByteArray, val pts: Long, val video: Boolean, val key: Boolean)
    private val queue = ArrayBlockingQueue<Sample>(160)
    @Volatile private var stopping = false
    @Volatile private var failure: String? = null

    fun start() {
        thread(name = "capture-output") {
            var recorder: MovieRecorder? = null
            var server: CastServer? = null
            var path: String? = null
            try {
                if (casting) server = CastServer(localAddress())
                if (recording) recorder = MovieRecorder(context, config)
                process(recorder, server)
            } catch (e: Exception) {
                failure = e.message ?: "输出失败"
            } finally {
                stopping = true
                runCatching { server?.close() }
                try {
                    path = recorder?.finish()
                } catch (e: Exception) {
                    if (failure == null) failure = e.message ?: "保存录像失败"
                }
                onFinish(path, failure)
            }
        }
    }

    private fun localAddress(): Inet4Address {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        for (network in manager.allNetworks) {
            val caps = manager.getNetworkCapabilities(network) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue
            val properties = manager.getLinkProperties(network) ?: continue
            properties.linkAddresses.map { it.address }.filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }?.let { return it }
        }
        error("请先连接与接收设备相同的 Wi-Fi 或有线局域网")
    }

    fun offer(data: ByteArray, pts: Long, video: Boolean, key: Boolean) {
        if (!stopping && !queue.offer(Sample(data, pts, video, key))) {
            stop("写入速度不足，请降低分辨率或码率")
        }
    }

    fun stop(error: String? = null) {
        if (error != null) failure = error
        stopping = true
    }

    private fun process(recorder: MovieRecorder?, server: CastServer?) {
        val transport = server?.let {
            TransportStream(config.audioSampleRate, config.audioChannels, config.audioEnabled)
        }
        var base = -1L
        var videoTime = -1L
        var audioTime = -1L
        var lastVideo = System.nanoTime()
        while (!stopping || queue.isNotEmpty()) {
            if (System.nanoTime() - lastVideo > 10_000_000_000L) error("长时间未收到有效视频，请检查采集信号")
            val sample = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
            val firstVideo = base < 0
            if (firstVideo) {
                if (!sample.key) continue
                val units = H264AnnexB.split(sample.data)
                if (!H264AnnexB.isKeyFrame(units) ||
                    units.none { it.type == H264AnnexB.NAL_TYPE_SPS } ||
                    units.none { it.type == H264AnnexB.NAL_TYPE_PPS }) continue
                recorder?.start(units)
                base = sample.pts
            }
            if (sample.pts < base) continue
            val previous = if (sample.video) videoTime else audioTime
            val time = maxOf(sample.pts - base, previous + 1)
            if (sample.video) {
                videoTime = time
                lastVideo = System.nanoTime()
            } else {
                audioTime = time
            }
            recorder?.write(sample.data, time, sample.video, sample.key)
            if (transport != null) {
                val bytes = if (sample.video) transport.video(sample.data, time, sample.key)
                    else transport.audio(sample.data, time)
                server.append(bytes, time, sample.key)
            }
            if (firstVideo && !stopping) onReady(server)
        }
    }
}
