package com.garaj.sinema

import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.extractor.stream.VideoStream
import java.util.concurrent.TimeUnit

/** YouTube araması ve oynatılabilir akış adresleri — tarayıcı (WebView) kullanmadan. */
object YouTube {

    data class Video(
        val url: String,
        val title: String,
        val channel: String,
        val seconds: Long,
        val thumb: String?,
        val live: Boolean,
    )

    /** ExoPlayer'a verilecek kaynak: ya tek bir HLS adresi ya da ayrı görüntü + ses. */
    data class Source(
        val title: String,
        val hls: String? = null,
        val video: String? = null,
        val audio: String? = null,
        val muxed: String? = null,
    )

    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    @Volatile private var ready = false

    private fun init() {
        if (ready) return
        synchronized(this) {
            if (ready) return
            NewPipe.init(OkDownloader(http), Localization("tr", "TR"), ContentCountry("TR"))
            ready = true
        }
    }

    fun isYoutubeLink(s: String): Boolean =
        Regex("""^https?://(www\.|m\.|music\.)?(youtube\.com|youtu\.be)/""", RegexOption.IGNORE_CASE)
            .containsMatchIn(s.trim())

    /** Ağ isteği yapar; ana iş parçacığında çağırmayın. */
    fun search(query: String): List<Video> {
        init()
        val yt = ServiceList.YouTube
        val handler = yt.searchQHFactory.fromQuery(query, listOf("videos"), "")
        val info = SearchInfo.getInfo(yt, handler)
        return info.relatedItems.filterIsInstance<StreamInfoItem>()
            .filter { !it.isShortFormContent }
            .map { it.toVideo() }
    }

    /** Ağ isteği yapar; ana iş parçacığında çağırmayın. */
    fun resolve(url: String): Source {
        init()
        val info = StreamInfo.getInfo(ServiceList.YouTube, url)
        val title = info.name.orEmpty()
        val live = info.streamType == StreamType.LIVE_STREAM ||
            info.streamType == StreamType.AUDIO_LIVE_STREAM
        // HLS küçük parçalarla iner; YouTube'un uzun tek parça indirmelere uyguladığı
        // yavaşlatmaya takılmaz ve ses + görüntü birlikte gelir. Varsa her zaman onu kullan.
        val hls = info.hlsUrl?.takeIf { it.isNotBlank() }
        if (hls != null) return Source(title, hls = hls)
        if (live) error("Canlı yayın akışı bulunamadı")

        // Ayrı görüntü (en fazla 1080p, H.264 tercih) + en iyi AAC ses.
        val video = info.videoOnlyStreams
            .filter { it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.height in 1..1080 }
            .sortedWith(compareByDescending<VideoStream> { it.height }
                .thenByDescending { it.codec.orEmpty().startsWith("avc") }
                .thenByDescending { it.fps })
            .firstOrNull()
        val audio = info.audioStreams
            .filter { it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
            .sortedWith(compareByDescending<AudioStream> { it.codec.orEmpty().startsWith("mp4a") }
                .thenByDescending { it.averageBitrate })
            .firstOrNull()
        if (video != null && audio != null) return Source(title, video = video.content, audio = audio.content)

        val muxed = info.videoStreams
            .filter { it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
            .maxByOrNull { it.height }
        if (muxed != null) return Source(title, muxed = muxed.content)
        if (hls != null) return Source(title, hls = hls)
        error("Oynatılabilir akış bulunamadı")
    }

    private fun StreamInfoItem.toVideo() = Video(
        url = url,
        title = name.orEmpty(),
        channel = uploaderName.orEmpty(),
        seconds = duration,
        live = streamType == StreamType.LIVE_STREAM,
        // Liste için ~320 px genişliğe en yakın küçük resim yeter.
        thumb = thumbnails.minByOrNull { kotlin.math.abs((if (it.width > 0) it.width else 480) - 320) }?.url,
    )

    fun duration(seconds: Long): String {
        if (seconds <= 0) return ""
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    private class OkDownloader(private val client: OkHttpClient) : Downloader() {
        override fun execute(request: Request): Response {
            val data = request.dataToSend()
            val method = request.httpMethod()
            val body = data?.toRequestBody() ?: if (method == "POST") ByteArray(0).toRequestBody() else null
            val b = okhttp3.Request.Builder().method(method, body).url(request.url())
                .header("User-Agent", UA)
            for ((name, values) in request.headers()) {
                b.removeHeader(name)
                values.forEach { b.addHeader(name, it) }
            }
            client.newCall(b.build()).execute().use { r ->
                if (r.code == 429) throw ReCaptchaException("reCaptcha", request.url())
                return Response(r.code, r.message, r.headers.toMultimap(), r.body?.string(), r.request.url.toString())
            }
        }
    }

    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"
}
