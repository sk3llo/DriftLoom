package org.schabi.driftloom.player

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.exoplayer2.ExoPlayer
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.Player as ExoPlayerApi
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.schabi.driftloom.MainActivity
import org.schabi.driftloom.player.playqueue.SinglePlayQueue
import org.schabi.driftloom.util.InfoCache
import org.schabi.driftloom.util.NavigationHelper
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.extractor.stream.VideoStream

/**
 * Opt-in live regression: pass -e youtubePlaybackUrl URL -e youtubeNextUrl URL when invoking the
 * test runner. The next queue entry is prepared long before it plays; by then YouTube can refuse
 * its stream URLs (seen as HTTP 403 on its first request, 27 minutes after it was queued).
 */
@RunWith(AndroidJUnit4::class)
class YoutubeQueueHandOverRegressionTest {
    @Test
    fun nextEntryWithRefusedStreamUrlsStillPlays() = checkHandOver(keepHls = true)

    @Test
    fun nextEntryWithRefusedStreamUrlsAndNoHlsStillPlays() = checkHandOver(keepHls = false)

    private fun refusedUrl(url: String): String {
        val broken = url.replace(Regex("([?&]sig=)[^&]{4}"), "$1AAAA")
        assertNotEquals("Could not make this stream URL unusable", url, broken)
        return broken
    }

    private fun refused(stream: VideoStream): VideoStream {
        val builder = VideoStream.Builder()
            .setId(stream.id)
            .setContent(refusedUrl(stream.content), true)
            .setIsVideoOnly(stream.isVideoOnly)
            .setMediaFormat(stream.format)
            .setResolution(stream.resolution)
            .setDeliveryMethod(stream.deliveryMethod)
        stream.itagItem?.let(builder::setItagItem)
        return builder.build()
    }

    private fun refused(stream: AudioStream): AudioStream {
        val builder = AudioStream.Builder()
            .setId(stream.id)
            .setContent(refusedUrl(stream.content), true)
            .setMediaFormat(stream.format)
            .setAverageBitrate(stream.averageBitrate)
            .setDeliveryMethod(stream.deliveryMethod)
            .setAudioTrackId(stream.audioTrackId)
            .setAudioTrackName(stream.audioTrackName)
            .setAudioTrackType(stream.audioTrackType)
            .setAudioLocale(stream.audioLocale)
        stream.itagItem?.let(builder::setItagItem)
        return builder.build()
    }

    private fun checkHandOver(keepHls: Boolean) {
        val arguments = InstrumentationRegistry.getArguments()
        val firstUrl = arguments.getString("youtubePlaybackUrl")
        val nextUrl = arguments.getString("youtubeNextUrl")
        assumeTrue("Live YouTube test requires two explicit URLs", firstUrl != null && nextUrl != null)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val first = StreamInfo.getInfo(ServiceList.YouTube, firstUrl!!)
        val next = StreamInfo.getInfo(ServiceList.YouTube, nextUrl!!)
        // What the queue holds for the next entry by the time it plays: details whose stream URLs
        // YouTube no longer serves, here made unusable by breaking their signature
        next.videoStreams = next.videoStreams.map(::refused)
        next.videoOnlyStreams = next.videoOnlyStreams.map(::refused)
        next.audioStreams = next.audioStreams.map(::refused)
        if (!keepHls) {
            next.hlsUrl = ""
        }
        InfoCache.getInstance().putInfo(first.serviceId, first.url, first, InfoCache.Type.STREAM)
        InfoCache.getInstance().putInfo(next.serviceId, next.url, next, InfoCache.Type.STREAM)
        val connected = CountDownLatch(1)
        var service: PlayerService? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                service = (binder as PlayerService.LocalBinder).service
                connected.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName) {
                service = null
            }
        }
        val bindIntent = Intent(context, PlayerService::class.java)
            .setAction(PlayerService.BIND_PLAYER_HOLDER_ACTION)
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var bound = false
        try {
            val items = listOf(first, next).map { StreamInfoItem(it.serviceId, it.url, it.name, it.streamType) }
            scenario.onActivity { NavigationHelper.playOnMainPlayer(it, SinglePlayQueue(items, 0)) }
            bound = context.bindService(bindIntent, connection, Context.BIND_AUTO_CREATE)
            assertTrue("Could not bind playback service", bound)
            assertTrue("Playback service did not connect", connected.await(20, TimeUnit.SECONDS))
            var skipped = false
            var nextPlays = false
            var last = ""
            // Errors while the player is on the next entry. The first entry can have one of its own,
            // since YouTube also refuses some regular streams when they are played from the middle.
            var errors = 0
            var listened: ExoPlayer? = null
            val listener = object : ExoPlayerApi.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    if (listened?.currentMediaItemIndex == 1) {
                        errors++
                    }
                }
            }
            val deadline = SystemClock.elapsedRealtime() + 120_000
            while (SystemClock.elapsedRealtime() < deadline && !nextPlays) {
                instrumentation.runOnMainSync {
                    val player = service?.player ?: return@runOnMainSync
                    val exo = player.exoPlayer ?: return@runOnMainSync
                    exo.volume = 0f
                    if (listened !== exo) {
                        exo.addListener(listener)
                        listened = exo
                    }
                    val url = player.currentStreamInfo.map { it.url }.orElse("")
                    last = "playing=${player.isPlaying} positionMs=${exo.currentPosition} " +
                        "queueIndex=${player.playQueue?.index} of ${player.playQueue?.size()} url=$url"
                    if (!skipped && url == first.url && player.isPlaying && exo.duration > 0) {
                        // Go to the end of the first entry, where the next one takes over
                        exo.seekTo(exo.duration - 8_000)
                        skipped = true
                    }
                    nextPlays = skipped && url == next.url && player.isPlaying && exo.currentPosition >= 6_000
                }
                Log.i("YoutubeQueueHandOver", "keepHls=$keepHls skipped=$skipped errors=$errors $last")
                SystemClock.sleep(1000)
            }
            assertTrue("The first entry never played: $last", skipped)
            assertTrue("The next entry did not play after its stream URLs were refused: $last", nextPlays)
            // The refusal belongs to the next entry alone: one error, one recovery. A live stream
            // which has just ended is requested while its source is built, before there is an error.
            val expected = if (next.streamType == StreamType.POST_LIVE_STREAM) 0 else 1
            assertEquals("Player errors on the next entry", expected, errors)
        } finally {
            instrumentation.runOnMainSync { service?.destroyPlayerAndStopService() }
            if (bound) context.unbindService(connection)
            context.stopService(Intent(context, PlayerService::class.java))
            scenario.close()
            InfoCache.getInstance().removeInfo(next.serviceId, next.url, InfoCache.Type.STREAM)
        }
    }
}
