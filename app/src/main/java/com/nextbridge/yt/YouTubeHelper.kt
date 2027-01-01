package com.nextbridge.yt

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request as NpRequest
import org.schabi.newpipe.extractor.downloader.Response as NpResponse
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.util.concurrent.TimeUnit

data class VideoItem(
    val title: String,
    val url: String,
    val uploader: String,
    val durationSec: Long
)

data class ResolvedStream(
    val title: String,
    val videoUrl: String,
    val audioUrl: String?,
    val isSplit: Boolean,
    val height: Int,
    val durationSec: Long
)

object YouTubeHelper {
    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Volatile
    private var initialized = false

    fun ensureInit() {
        if (!initialized) {
            synchronized(this) {
                if (!initialized) {
                    NewPipe.init(OkHttpNpDownloader(httpClient))
                    initialized = true
                }
            }
        }
    }

    fun search(query: String): List<VideoItem> {
        ensureInit()
        val q = query.trim()
        if (q.startsWith("http://") || q.startsWith("https://")) {
            val info = StreamInfo.getInfo(ServiceList.YouTube, q)
            return listOf(
                VideoItem(
                    title = info.name ?: "YouTube Video",
                    url = info.url ?: q,
                    uploader = info.uploaderName ?: "",
                    durationSec = info.duration.coerceAtLeast(0L)
                )
            )
        }
        val extractor = ServiceList.YouTube.getSearchExtractor(q)
        extractor.fetchPage()
        return extractor.initialPage.items
            .filterIsInstance<StreamInfoItem>()
            .take(10)
            .map {
                VideoItem(
                    title = it.name ?: "Video",
                    url = it.url,
                    uploader = it.uploaderName ?: "",
                    durationSec = it.duration.coerceAtLeast(0L)
                )
            }
    }

    fun resolve(videoUrl: String, maxHeight: Int): ResolvedStream {
        ensureInit()
        val info = StreamInfo.getInfo(ServiceList.YouTube, videoUrl)

        // Öncelik: H.264 (avc1) video + AAC (m4a) ses (Remux ile %0 CPU)
        val bestAvcVideo = info.videoOnlyStreams
            .filter { s ->
                val codec = (s.codec ?: "").lowercase()
                val h = parseHeight(s.resolution)
                (codec.startsWith("avc1") || codec.contains("h264")) && h in 1..maxHeight
            }
            .maxByOrNull { parseHeight(it.resolution) }

        val bestAacAudio = info.audioStreams
            .filter { s ->
                val fmt = (s.format?.suffix ?: "").lowercase()
                fmt == "m4a" || (s.codec ?: "").lowercase().startsWith("mp4a")
            }
            .maxByOrNull { it.averageBitrate }
            ?: info.audioStreams.maxByOrNull { it.averageBitrate }

        if (bestAvcVideo?.content != null && bestAacAudio?.content != null) {
            return ResolvedStream(
                title = info.name ?: "YouTube",
                videoUrl = bestAvcVideo.content,
                audioUrl = bestAacAudio.content,
                isSplit = true,
                height = parseHeight(bestAvcVideo.resolution),
                durationSec = info.duration.coerceAtLeast(0L)
            )
        }

        // Yedek: Tek parça MP4
        val muxed = info.videoStreams
            .filter { parseHeight(it.resolution) in 1..maxHeight }
            .maxByOrNull { parseHeight(it.resolution) }
            ?: info.videoStreams.firstOrNull()
            ?: throw IllegalStateException("Uygun video akışı bulunamadı.")

        return ResolvedStream(
            title = info.name ?: "YouTube",
            videoUrl = muxed.content,
            audioUrl = null,
            isSplit = false,
            height = parseHeight(muxed.resolution),
            durationSec = info.duration.coerceAtLeast(0L)
        )
    }

    private fun parseHeight(res: String?): Int {
        if (res == null) return 0
        val digits = Regex("(\d+)").find(res)?.groupValues?.get(1)
        return digits?.toIntOrNull() ?: 0
    }
}

private class OkHttpNpDownloader(private val client: OkHttpClient) : Downloader() {
    override fun execute(request: NpRequest): NpResponse {
        val builder = Request.Builder().url(request.url())
        request.headers().forEach { (k, vals) ->
            vals.forEach { v -> builder.addHeader(k, v) }
        }
        builder.header(
            "User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"
        )
        val bodyBytes = request.dataToSend()
        if (request.httpMethod().equals("POST", ignoreCase = true)) {
            builder.post((bodyBytes ?: ByteArray(0)).toRequestBody(null))
        } else {
            builder.method(request.httpMethod(), null)
        }
        client.newCall(builder.build()).execute().use { resp ->
            if (resp.code == 429) {
                throw ReCaptchaException("reCaptcha Challenge requested", request.url())
            }
            return NpResponse(
                resp.code,
                resp.message,
                resp.headers.toMultimap(),
                resp.body?.string(),
                resp.request.url.toString()
            )
        }
    }
}
