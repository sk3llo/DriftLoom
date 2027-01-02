package org.schabi.driftloom.player.helper

import android.net.Uri
import com.google.android.exoplayer2.Format
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.source.hls.HlsMediaSource
import com.google.android.exoplayer2.source.hls.playlist.HlsMultivariantPlaylist
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.upstream.HttpDataSource
import java.io.IOException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.MockedStatic
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.schabi.driftloom.player.helper.YoutubeHlsFallback.Recovery
import org.schabi.driftloom.player.mediaitem.MediaItemTag
import org.schabi.driftloom.player.mediaitem.StreamInfoTag
import org.schabi.driftloom.player.playqueue.PlayQueueItem
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.extractor.stream.VideoStream

class YoutubeHlsFallbackTest {
    private lateinit var uri: MockedStatic<Uri>
    private lateinit var dataSource: PlayerDataSource
    private lateinit var factory: HlsMediaSource.Factory
    private lateinit var fallback: YoutubeHlsFallback

    @Before
    fun setUp() {
        // android.jar only contains stubs in JVM tests
        uri = mockStatic(Uri::class.java)
        uri.`when`<Uri> { Uri.parse(anyString()) }.thenAnswer { mock(Uri::class.java) }
        dataSource = mock(PlayerDataSource::class.java)
        factory = mock(HlsMediaSource.Factory::class.java)
        `when`(dataSource.youtubeHlsMediaSourceFactory).thenReturn(factory)
        `when`(factory.createMediaSource(any(MediaItem::class.java)))
            .thenReturn(mock(HlsMediaSource::class.java))
        fallback = YoutubeHlsFallback(dataSource)
    }

    @After
    fun tearDown() {
        uri.close()
    }

    @Test
    fun `A 403 switches the queue entry to HLS once and then refreshes a few times`() {
        val info = youtubeInfo()
        val item = PlayQueueItem(info)
        assertEquals(Recovery.NONE, fallback.onHttpError(item, info, httpError(404)))
        assertFalse(fallback.isEnabled(item))

        assertEquals(Recovery.USE_HLS, fallback.onHttpError(item, info, httpError(403)))
        assertTrue(fallback.isEnabled(item))
        repeat(YoutubeHlsFallback.MAX_REFRESHES) {
            assertEquals(
                "A rejected HLS source is retried with fresh info",
                Recovery.REFRESH,
                fallback.onHttpError(item, info, httpError(403))
            )
        }
        assertEquals(
            "A failed refreshed HLS source must not loop",
            Recovery.NONE,
            fallback.onHttpError(item, info, httpError(403))
        )
    }

    @Test
    fun `Each queue entry gets its own attempt`() {
        val info = youtubeInfo()
        val first = PlayQueueItem(info)
        val second = PlayQueueItem(info)
        assertEquals(Recovery.USE_HLS, fallback.onHttpError(first, info, httpError(403)))
        assertFalse(fallback.isEnabled(second))
        assertEquals(Recovery.USE_HLS, fallback.onHttpError(second, info, httpError(403)))
    }

    @Test
    fun `An entry HLS cannot play is retried with fresh info a few times`() {
        val live = youtubeInfo().apply { streamType = StreamType.LIVE_STREAM }
        for (info in listOf(youtubeInfo().apply { hlsUrl = "" }, live)) {
            val item = PlayQueueItem(info)
            // Fresh URLs can be refused like the first ones were
            repeat(YoutubeHlsFallback.MAX_REFRESHES) {
                assertEquals(Recovery.REFRESH, fallback.onHttpError(item, info, httpError(403)))
            }
            assertFalse("Nothing to switch to", fallback.isEnabled(item))
            assertNull(fallback.resolve(item, info, videoTag(info, "720p")))
            assertEquals(Recovery.NONE, fallback.onHttpError(item, info, httpError(403)))
        }
    }

    @Test
    fun `A live stream which has just ended switches to HLS`() {
        val ended = endedLiveStream(seconds = 3504)
        val item = PlayQueueItem(ended)

        assertEquals(Recovery.USE_HLS, fallback.onHttpError(item, ended, httpError(403)))
        assertNotNull(fallback.resolve(item, ended, videoTag(ended, "720p")))
    }

    @Test
    fun `An ended live stream longer than its HLS stream keeps the regular streams`() {
        // YouTube's HLS stream holds only the last four hours, so positions would not match
        val whole = endedLiveStream(YoutubeHlsFallback.ENDED_LIVE_HLS_SECONDS)
        assertEquals(Recovery.USE_HLS, fallback.onHttpError(PlayQueueItem(whole), whole, httpError(403)))

        val longer = endedLiveStream(YoutubeHlsFallback.ENDED_LIVE_HLS_SECONDS + 1)
        val item = PlayQueueItem(longer)
        assertEquals(Recovery.REFRESH, fallback.onHttpError(item, longer, httpError(403)))
        assertFalse(fallback.isEnabled(item))
        assertNull(fallback.resolve(item, longer, videoTag(longer, "720p")))
    }

    @Test
    fun `An ended live stream whose source cannot be built plays from HLS, or from fresh info`() {
        val ended = endedLiveStream(seconds = 3504)
        val item = PlayQueueItem(ended)
        assertEquals(Recovery.USE_HLS, fallback.onSourceUnavailable(item, ended))
        assertNotNull(fallback.resolve(item, ended, videoTag(ended, "720p")))

        val longer = endedLiveStream(YoutubeHlsFallback.ENDED_LIVE_HLS_SECONDS + 1)
        val longerItem = PlayQueueItem(longer)
        repeat(YoutubeHlsFallback.MAX_REFRESHES) {
            assertEquals(Recovery.REFRESH, fallback.onSourceUnavailable(longerItem, longer))
        }
        assertEquals("It must not loop", Recovery.NONE, fallback.onSourceUnavailable(longerItem, longer))

        val withoutStreams = youtubeInfo().apply { hlsUrl = "" }
        assertEquals(Recovery.NONE, fallback.onSourceUnavailable(PlayQueueItem(withoutStreams), withoutStreams))
    }

    @Test
    fun `A refreshed entry can still switch to HLS once its fresh info has it`() {
        val stale = youtubeInfo().apply { hlsUrl = "" }
        val item = PlayQueueItem(stale)
        assertEquals(Recovery.REFRESH, fallback.onHttpError(item, stale, httpError(403)))

        val fresh = youtubeInfo()
        assertEquals(Recovery.USE_HLS, fallback.onHttpError(item, fresh, httpError(403)))
        assertNotNull(fallback.resolve(item, fresh, videoTag(fresh, "720p")))
        assertEquals("It switches only once", Recovery.REFRESH, fallback.onHttpError(item, fresh, httpError(403)))
    }

    @Test
    fun `Only YouTube 403s are handled`() {
        val youtube = youtubeInfo()
        assertEquals(Recovery.NONE, fallback.onHttpError(PlayQueueItem(youtube), youtube, httpError(404)))

        val other = StreamInfo(
            ServiceList.SoundCloud.serviceId,
            URL,
            URL,
            StreamType.VIDEO_STREAM,
            "fixture",
            "Regression fixture",
            0
        ).apply { hlsUrl = HLS_URL }
        assertEquals(Recovery.NONE, fallback.onHttpError(PlayQueueItem(other), other, httpError(403)))
    }

    @Test
    fun `Only enabled entries resolve to the HLS source`() {
        val info = youtubeInfo()
        val item = PlayQueueItem(info)
        assertNull(fallback.resolve(item, info, videoTag(info, "720p60")))
        assertNull(fallback.resolve(item, info, null))
        verify(factory, never()).createMediaSource(any(MediaItem::class.java))

        fallback.onHttpError(item, info, httpError(403))
        assertNotNull(fallback.resolve(item, info, videoTag(info, "720p60")))
        assertNotNull(fallback.resolve(item, info, null))
        verify(factory, times(2)).createMediaSource(any(MediaItem::class.java))
    }

    @Test
    fun `The video source keeps the selected quality for the player and plays at it`() {
        val info = youtubeInfo()
        val item = PlayQueueItem(info)
        fallback.onHttpError(item, info, httpError(403))

        fallback.resolve(item, info, videoTag(info, "1080p", "720p60", selected = 1))
        verify(factory).setPlaylistParserFactory(any())
        val quality = MediaItemTag.from(createdMediaItem()).orElseThrow().maybeQuality.orElseThrow()
        assertEquals("720p60", quality.selectedVideoStream?.resolution)
        assertEquals(2, quality.sortedVideoStreams.size)
        assertTrue(
            "The HLS audio is not one of the info's audio streams",
            MediaItemTag.from(createdMediaItem()).orElseThrow().maybeAudioTrack.isEmpty
        )
    }

    @Test
    fun `Without a selectable video stream the player adapts the quality itself`() {
        val info = youtubeInfo()
        val item = PlayQueueItem(info)
        fallback.onHttpError(item, info, httpError(403))

        fallback.resolve(item, info, videoTag(info, selected = -1))
        verify(factory, never()).setPlaylistParserFactory(any())
        assertTrue(MediaItemTag.from(createdMediaItem()).orElseThrow().maybeQuality.isEmpty)
    }

    @Test
    fun `The audio-only source has no quality and keeps one variant`() {
        val info = youtubeInfo()
        val item = PlayQueueItem(info)
        fallback.onHttpError(item, info, httpError(403))

        fallback.resolve(item, info, null)
        verify(factory).setPlaylistParserFactory(any())
        assertTrue(MediaItemTag.from(createdMediaItem()).orElseThrow().maybeQuality.isEmpty)
    }

    @Test
    fun `The wanted height and kind of frame rate select the variants`() {
        val playlist = playlist(
            variant(100_000, 144, 30f),
            variant(900_000, 360, 30f),
            variant(2_500_000, 720, 30f),
            variant(2_000_000, 720, 30f),
            variant(4_000_000, 720, 60f),
            variant(6_000_000, 1080, 60f)
        )

        assertEquals(listOf(4_000_000), bitrates(YoutubeHlsFallback.keepVariantsOfQuality(playlist, 720, 60)))
        assertEquals(
            "All variants of the quality stay, e.g. one per codec",
            listOf(2_500_000, 2_000_000),
            bitrates(YoutubeHlsFallback.keepVariantsOfQuality(playlist, 720, 30))
        )
        assertEquals(
            "An unknown frame rate counts as a standard one",
            listOf(2_500_000, 2_000_000),
            bitrates(YoutubeHlsFallback.keepVariantsOfQuality(playlist, 720, 0))
        )
        assertEquals(
            "The other kind of frame rate is used if the wanted one is missing",
            listOf(6_000_000),
            bitrates(YoutubeHlsFallback.keepVariantsOfQuality(playlist, 1080, 30))
        )
    }

    @Test
    fun `A missing height falls back to the next lower one, then to the lowest`() {
        val playlist = playlist(
            variant(900_000, 360, 30f),
            variant(100_000, 144, 30f),
            variant(6_000_000, 1080, 30f),
            variant(2_500_000, 720, 30f)
        )

        assertEquals(listOf(900_000), bitrates(YoutubeHlsFallback.keepVariantsOfQuality(playlist, 480, 30)))
        assertEquals(listOf(6_000_000), bitrates(YoutubeHlsFallback.keepVariantsOfQuality(playlist, 2160, 60)))
        assertEquals(listOf(100_000), bitrates(YoutubeHlsFallback.keepVariantsOfQuality(playlist, 100, 30)))
    }

    @Test
    fun `Filtering by quality keeps the audio and subtitle renditions`() {
        val filtered = YoutubeHlsFallback.keepVariantsOfQuality(
            playlist(variant(900_000, 360, 30f), variant(2_500_000, 720, 30f)),
            720,
            30
        )
        assertEquals(2, filtered.audios.size)
        assertEquals(1, filtered.subtitles.size)
    }

    @Test
    fun `A playlist without a choice or without heights is left as it is`() {
        val single = playlist(variant(2_500_000, 720, 30f))
        assertSame(single, YoutubeHlsFallback.keepVariantsOfQuality(single, 360, 30))

        val unknownHeights = playlist(variant(900_000), variant(2_500_000))
        assertSame(unknownHeights, YoutubeHlsFallback.keepVariantsOfQuality(unknownHeights, 720, 30))

        val known = playlist(variant(900_000, 360, 30f), variant(2_500_000, 720, 30f))
        assertSame(known, YoutubeHlsFallback.keepVariantsOfQuality(known, 0, 30))
    }

    @Test
    fun `The height and frame rate are read from the resolution when the stream lacks them`() {
        assertEquals(720, YoutubeHlsFallback.heightOf(videoStream("720p60")))
        assertEquals(60, YoutubeHlsFallback.frameRateOf(videoStream("720p60")))
        assertEquals(1080, YoutubeHlsFallback.heightOf(videoStream("1080p")))
        assertEquals(0, YoutubeHlsFallback.frameRateOf(videoStream("1080p")))
        assertEquals(2160, YoutubeHlsFallback.heightOf(videoStream("2160p60 HDR")))
        assertEquals(60, YoutubeHlsFallback.frameRateOf(videoStream("2160p60 HDR")))
        assertEquals(0, YoutubeHlsFallback.heightOf(videoStream("unknown")))
        assertEquals(0, YoutubeHlsFallback.frameRateOf(videoStream("unknown")))
    }

    @Test
    fun `Audio-only playback keeps the lowest variant and all audio renditions`() {
        val playlist = HlsMultivariantPlaylist(
            "https://example.invalid/master.m3u8",
            emptyList(),
            listOf(variant(2_000_000), variant(150_000), variant(800_000)),
            emptyList(),
            listOf(rendition("en"), rendition("de")),
            emptyList(),
            emptyList(),
            null,
            null,
            false,
            emptyMap(),
            emptyList()
        )

        val filtered = YoutubeHlsFallback.keepLowestVariant(playlist)
        assertEquals(1, filtered.variants.size)
        assertEquals(150_000, filtered.variants[0].format.bitrate)
        assertEquals(2, filtered.audios.size)

        val single = HlsMultivariantPlaylist(
            "https://example.invalid/master.m3u8",
            emptyList(),
            listOf(variant(800_000)),
            emptyList(),
            emptyList(),
            emptyList(),
            emptyList(),
            null,
            null,
            false,
            emptyMap(),
            emptyList()
        )
        assertSame(single, YoutubeHlsFallback.keepLowestVariant(single))
    }

    private fun youtubeInfo() = StreamInfo(
        ServiceList.YouTube.serviceId,
        URL,
        URL,
        StreamType.VIDEO_STREAM,
        "11-9ZaYiTPE",
        "Regression fixture",
        0
    ).apply { hlsUrl = HLS_URL }

    private fun variant(
        bitrate: Int,
        height: Int = Format.NO_VALUE,
        frameRate: Float = Format.NO_VALUE.toFloat()
    ) = HlsMultivariantPlaylist.Variant(
        mock(Uri::class.java),
        Format.Builder().setPeakBitrate(bitrate).setHeight(height).setFrameRate(frameRate).build(),
        null,
        "audio",
        null,
        null
    )

    private fun playlist(vararg variants: HlsMultivariantPlaylist.Variant) = HlsMultivariantPlaylist(
        "https://example.invalid/master.m3u8",
        emptyList(),
        variants.toList(),
        emptyList(),
        listOf(rendition("en"), rendition("de")),
        listOf(rendition("en")),
        emptyList(),
        null,
        null,
        false,
        emptyMap(),
        emptyList()
    )

    private fun bitrates(playlist: HlsMultivariantPlaylist) = playlist.variants.map { it.format.bitrate }

    private fun videoStream(resolution: String) = VideoStream.Builder()
        .setId(resolution)
        .setContent("https://example.invalid/$resolution", true)
        .setIsVideoOnly(true)
        .setMediaFormat(MediaFormat.MPEG_4)
        .setResolution(resolution)
        .build()

    private fun videoTag(info: StreamInfo, vararg resolutions: String, selected: Int = 0) = StreamInfoTag.of(info, resolutions.map { videoStream(it) }, selected, emptyList(), -1)

    private fun createdMediaItem(): MediaItem {
        val captor = ArgumentCaptor.forClass(MediaItem::class.java)
        verify(factory).createMediaSource(captor.capture())
        return captor.value
    }

    private fun rendition(language: String) = HlsMultivariantPlaylist.Rendition(
        mock(Uri::class.java),
        Format.Builder().setLabel(language).build(),
        "audio",
        language
    )

    private fun endedLiveStream(seconds: Long) = youtubeInfo().apply {
        streamType = StreamType.POST_LIVE_STREAM
        duration = seconds
    }

    private fun httpError(code: Int): PlaybackException {
        // Creating a real PlaybackException reads android.os.SystemClock
        val error = mock(PlaybackException::class.java)
        val cause: IOException = HttpDataSource.InvalidResponseCodeException(
            code,
            "HTTP error",
            null,
            emptyMap(),
            DataSpec(mock(Uri::class.java)),
            byteArrayOf()
        )
        `when`(error.cause).thenReturn(cause)
        return error
    }

    companion object {
        private const val URL = "https://www.youtube.com/watch?v=11-9ZaYiTPE"
        private const val HLS_URL = "https://example.invalid/master.m3u8"
    }
}
