package org.schabi.driftloom.player

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.exoplayer2.ExoPlaybackException
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.upstream.HttpDataSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.schabi.driftloom.MainActivity
import org.schabi.driftloom.player.mediaitem.MediaItemTag
import org.schabi.driftloom.player.playqueue.SinglePlayQueue
import org.schabi.driftloom.player.ui.VideoPlayerUi
import org.schabi.driftloom.util.InfoCache
import org.schabi.driftloom.util.NavigationHelper
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.StreamInfo

/**
 * Opt-in live regression: pass -e youtubePlaybackUrl URL when invoking the test runner.
 * The fallback's decision logic is covered by the JVM test YoutubeHlsFallbackTest.
 */
@RunWith(AndroidJUnit4::class)
class YoutubePlaybackRegressionTest {
    @Test
    fun videoRecoversFrom403() = checkPlayback(audioOnly = false)

    @Test
    fun backgroundAudioRecoversFrom403() = checkPlayback(audioOnly = true)

    private fun httpError(code: Int) = ExoPlaybackException.createForSource(
        HttpDataSource.InvalidResponseCodeException(
            code,
            "HTTP error",
            null,
            emptyMap(),
            DataSpec(Uri.parse("https://example.invalid/videoplayback")),
            byteArrayOf()
        ),
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
    )

    private fun checkPlayback(audioOnly: Boolean) {
        val url = InstrumentationRegistry.getArguments().getString("youtubePlaybackUrl")
        assumeTrue("Live YouTube test requires an explicit URL", url != null)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val info = StreamInfo.getInfo(ServiceList.YouTube, url!!)
        assertTrue("This test needs an HLS alternative", info.hlsUrl.isNotEmpty())
        InfoCache.getInstance().putInfo(info.serviceId, info.url, info, InfoCache.Type.STREAM)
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
            val queue = SinglePlayQueue(info, 10_000)
            val intent = NavigationHelper.getPlayerIntent(
                context,
                PlayerService::class.java,
                queue,
                PlayerIntentType.AllOthers
            ).putExtra(Player.PLAYER_TYPE, PlayerType.AUDIO)
            if (audioOnly) {
                context.startForegroundService(intent)
            } else {
                // The picture is only played while the video's page shows the player
                scenario.onActivity { NavigationHelper.playOnMainPlayer(it, queue) }
            }
            bound = context.bindService(bindIntent, connection, Context.BIND_AUTO_CREATE)
            assertTrue("Could not bind playback service", bound)
            assertTrue("Playback service did not connect", connected.await(20, TimeUnit.SECONDS))
            var injected = false
            var reachedTarget = false
            var shownQuality = ""
            var lastPosition = 0L
            val deadline = SystemClock.elapsedRealtime() + 150_000
            while (SystemClock.elapsedRealtime() < deadline) {
                instrumentation.runOnMainSync {
                    val player = service?.player ?: return@runOnMainSync
                    val exo = player.exoPlayer ?: return@runOnMainSync
                    exo.volume = 0f
                    lastPosition = exo.currentPosition
                    if (!injected && player.isPlaying && lastPosition >= 15_000) {
                        // Inject the same HTTP exception as the device report. This exercises the
                        // real Player callback, queue reload, position recovery and HLS source.
                        // It is injected well before the one-minute mark, where YouTube refuses
                        // some regular streams by itself: a real error at the same moment would
                        // use up the second recovery too.
                        exo.seekTo(20_000)
                        injected = true
                        player.onPlayerError(httpError(403))
                    }
                    if (injected && lastPosition >= 75_000 && player.isPlaying) {
                        assertEquals("Recovery skipped the queue item", 0, checkNotNull(player.playQueue).index)
                        assertEquals(info.url, player.currentStreamInfo.orElseThrow().url)
                        val mediaItem = checkNotNull(exo.currentMediaItem)
                        // The player may have been refused a later part by YouTube already; the HLS
                        // source then comes from fresh stream info and has another address
                        val source = mediaItem.localConfiguration?.uri.toString()
                        assertTrue("Expected the HLS source after recovery: $source", "/manifest/hls_" in source)
                        val tag = MediaItemTag.from(mediaItem).orElseThrow()
                        if (audioOnly) {
                            assertTrue("Audio-only playback has no video quality", tag.maybeQuality.isEmpty)
                        } else {
                            // What the user sees: the quality selector and the total length stay,
                            // and the picture has the quality shown
                            val selected = checkNotNull(tag.maybeQuality.orElseThrow().selectedVideoStream)
                            val binding = player.UIs().get(VideoPlayerUi::class.java).orElseThrow().binding
                            assertEquals(View.VISIBLE, binding.qualityTextView.visibility)
                            assertEquals(selected.resolution, binding.qualityTextView.text.toString())
                            assertEquals(View.VISIBLE, binding.playbackEndTime.visibility)
                            assertEquals(
                                "The HLS variant must match the quality shown",
                                selected.resolution.substringBefore('p').toInt(),
                                exo.videoFormat?.height
                            )
                            shownQuality = "${selected.resolution} at ${exo.videoFormat?.height}p " +
                                "${exo.videoFormat?.frameRate}fps ${exo.videoFormat?.codecs}"
                        }
                        reachedTarget = true
                    }
                }
                Log.i(
                    "YoutubePlaybackRegression",
                    "audioOnly=$audioOnly injected=$injected positionMs=$lastPosition $shownQuality"
                )
                if (reachedTarget) break
                SystemClock.sleep(2000)
            }
            assertTrue("Playback never reached the injection point: $lastPosition", injected)
            assertTrue("Playback did not recover past 75 seconds: $lastPosition", reachedTarget)
        } finally {
            instrumentation.runOnMainSync { service?.destroyPlayerAndStopService() }
            if (bound) context.unbindService(connection)
            context.stopService(Intent(context, PlayerService::class.java))
            scenario.close()
        }
    }
}
