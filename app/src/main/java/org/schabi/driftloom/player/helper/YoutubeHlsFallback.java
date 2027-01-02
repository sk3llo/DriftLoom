package org.schabi.driftloom.player.helper;

import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.exoplayer2.Format;
import com.google.android.exoplayer2.PlaybackException;
import com.google.android.exoplayer2.offline.StreamKey;
import com.google.android.exoplayer2.source.MediaSource;
import com.google.android.exoplayer2.source.hls.HlsMediaSource;
import com.google.android.exoplayer2.source.hls.playlist.DefaultHlsPlaylistParserFactory;
import com.google.android.exoplayer2.source.hls.playlist.HlsMediaPlaylist;
import com.google.android.exoplayer2.source.hls.playlist.HlsMultivariantPlaylist;
import com.google.android.exoplayer2.source.hls.playlist.HlsPlaylist;
import com.google.android.exoplayer2.source.hls.playlist.HlsPlaylistParserFactory;
import com.google.android.exoplayer2.upstream.HttpDataSource;
import com.google.android.exoplayer2.upstream.ParsingLoadable;

import org.schabi.newpipe.extractor.ServiceList;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.StreamType;
import org.schabi.newpipe.extractor.stream.VideoStream;
import org.schabi.driftloom.player.mediaitem.MediaItemTag;
import org.schabi.driftloom.player.mediaitem.StreamInfoTag;
import org.schabi.driftloom.player.playqueue.PlayQueueItem;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Recovers YouTube playback after a media HTTP 403.
 *
 * <p>YouTube puts some extractions in an experiment in which it refuses the regular streams: those
 * of a video beyond about the first minute, and those of a live stream which has just ended
 * altogether, soon after issuing their URLs. The HLS stream of the same extraction keeps working,
 * so each queue entry gets one switch to HLS.</p>
 *
 * <p>An entry which HLS can't play, or whose HLS source is rejected too, is retried with freshly
 * extracted stream info. The fresh URLs may be in the experiment again, so this is repeated a few
 * times before the error is treated as a source error.</p>
 *
 * <p>The HLS source plays at the quality selected for the regular streams and carries the same
 * quality information, so the quality shown and chosen in the player keeps its meaning after the
 * switch.</p>
 */
public final class YoutubeHlsFallback {
    /** How often an entry is retried with fresh stream info. */
    static final int MAX_REFRESHES = 4;
    /**
     * How much of a live stream which has just ended its HLS stream holds, in seconds back from
     * the end. In a longer one, every position would be off by the part which is missing.
     */
    static final long ENDED_LIVE_HLS_SECONDS = 4 * 60 * 60;
    /** Frame rates above this many frames per second count as high, e.g. 50 and 60. */
    private static final int HIGH_FRAME_RATE_ABOVE = 40;
    /** The height and the optional frame rate at the start of a resolution such as 720p60. */
    private static final Pattern RESOLUTION = Pattern.compile("^(\\d+)p(\\d+)?");

    public enum Recovery {
        /** Not a recoverable YouTube 403: handle the error as before. */
        NONE,
        /** Switch this queue entry to its HLS stream. */
        USE_HLS,
        /** Extract the stream info again and retry with what it offers. */
        REFRESH
    }

    private final PlayerDataSource dataSource;
    // Keep the selection when the player changes between foreground and background, without
    // retaining entries which have been removed from the queue.
    private final Set<PlayQueueItem> enabledItems =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private final Map<PlayQueueItem, Integer> refreshes =
            Collections.synchronizedMap(new WeakHashMap<>());

    public YoutubeHlsFallback(final PlayerDataSource dataSource) {
        this.dataSource = dataSource;
    }

    @NonNull
    public Recovery onHttpError(final PlayQueueItem item, final StreamInfo info,
                                final PlaybackException error) {
        if (info.getServiceId() != ServiceList.YouTube.getServiceId() || !isForbidden(error)) {
            return Recovery.NONE;
        }
        if (canPlayWithHls(info) && enabledItems.add(item)) {
            return Recovery.USE_HLS;
        }
        return refresh(item);
    }

    /**
     * Building the source of a live stream which has just ended already requests the stream, so
     * a refusal can show here instead of as an HTTP error of the player.
     *
     * @param item the queue entry whose regular source can't be built
     * @param info its stream info
     * @return how to play the entry instead
     */
    @NonNull
    public Recovery onSourceUnavailable(final PlayQueueItem item, final StreamInfo info) {
        if (info.getServiceId() != ServiceList.YouTube.getServiceId()) {
            return Recovery.NONE;
        }
        if (canPlayWithHls(info)) {
            enabledItems.add(item);
            return Recovery.USE_HLS;
        }
        return info.getStreamType() == StreamType.POST_LIVE_STREAM ? refresh(item) : Recovery.NONE;
    }

    @NonNull
    private Recovery refresh(final PlayQueueItem item) {
        @Nullable final Integer done = refreshes.get(item);
        final int refreshed = done == null ? 0 : done;
        if (refreshed >= MAX_REFRESHES) {
            return Recovery.NONE;
        }
        refreshes.put(item, refreshed + 1);
        return Recovery.REFRESH;
    }

    // Whether the info has an HLS stream with the same timeline as its regular streams
    private static boolean canPlayWithHls(final StreamInfo info) {
        if (info.getHlsUrl() == null || info.getHlsUrl().isEmpty()) {
            return false;
        }
        return info.getStreamType() == StreamType.VIDEO_STREAM
                || info.getStreamType() == StreamType.POST_LIVE_STREAM
                && info.getDuration() <= ENDED_LIVE_HLS_SECONDS;
    }

    public boolean isEnabled(@Nullable final PlayQueueItem item) {
        return item != null && enabledItems.contains(item);
    }

    /**
     * @param item     the queue entry being resolved
     * @param info     its stream info
     * @param videoTag the tag of the entry's regular video source, whose selected video stream
     *                 sets the quality to play; {@code null} if only the audio is played. The
     *                 lowest video variant is then selected, since disabling the video renderer
     *                 doesn't stop HLS from downloading the variant's video segments
     * @return the HLS source if this entry uses the fallback, otherwise {@code null}
     */
    @Nullable
    public MediaSource resolve(final PlayQueueItem item, final StreamInfo info,
                               @Nullable final StreamInfoTag videoTag) {
        if (!enabledItems.contains(item) || info.getHlsUrl() == null
                || info.getHlsUrl().isEmpty()) {
            return null;
        }
        final HlsMediaSource.Factory factory = dataSource.getYoutubeHlsMediaSourceFactory();
        @Nullable final VideoStream selected = videoTag == null ? null : videoTag.getMaybeQuality()
                .map(MediaItemTag.Quality::getSelectedVideoStream).orElse(null);
        final StreamInfoTag tag;
        if (videoTag == null) {
            tag = StreamInfoTag.of(info);
            factory.setPlaylistParserFactory(
                    new FilteringParserFactory(YoutubeHlsFallback::keepLowestVariant));
        } else if (selected == null) {
            // No regular video stream to take the quality from: let the player adapt it
            tag = StreamInfoTag.of(info);
        } else {
            // The audio comes from the playlist's renditions, not from the info's audio streams
            tag = videoTag.withoutAudioTrack();
            final int height = heightOf(selected);
            final int frameRate = frameRateOf(selected);
            factory.setPlaylistParserFactory(new FilteringParserFactory(
                    playlist -> keepVariantsOfQuality(playlist, height, frameRate)));
        }
        return factory.createMediaSource(tag.asMediaItem().buildUpon()
                .setUri(info.getHlsUrl()).build());
    }

    private static boolean isForbidden(final PlaybackException error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof HttpDataSource.InvalidResponseCodeException) {
                return ((HttpDataSource.InvalidResponseCodeException) cause).responseCode == 403;
            }
        }
        return false;
    }

    /**
     * Keeps only the lowest-bitrate variant of a multivariant playlist, together with all of its
     * alternative audio renditions.
     *
     * @param playlist the parsed multivariant playlist
     * @return the filtered playlist, or the same one if there is nothing to choose from
     */
    @NonNull
    static HlsMultivariantPlaylist keepLowestVariant(
            @NonNull final HlsMultivariantPlaylist playlist) {
        if (playlist.variants.size() <= 1) {
            return playlist;
        }
        int lowest = 0;
        for (int i = 1; i < playlist.variants.size(); i++) {
            if (playlist.variants.get(i).format.bitrate
                    < playlist.variants.get(lowest).format.bitrate) {
                lowest = i;
            }
        }
        final List<StreamKey> keys = new ArrayList<>();
        keys.add(new StreamKey(HlsMultivariantPlaylist.GROUP_INDEX_VARIANT, lowest));
        addAllKeys(keys, HlsMultivariantPlaylist.GROUP_INDEX_AUDIO, playlist.audios.size());
        return playlist.copy(keys);
    }

    /**
     * Keeps the variants of a multivariant playlist which have the wanted quality, together with
     * all of its alternative audio and subtitle renditions.
     *
     * <p>The wanted height is used if the playlist has it. Otherwise the next lower one is used,
     * or the lowest one if all are higher. Among the variants of that height, those with the
     * wanted kind of frame rate (high as in 60 fps, or standard) are kept if there are any.</p>
     *
     * @param playlist  the parsed multivariant playlist
     * @param height    the wanted video height in pixels, or 0 if unknown
     * @param frameRate the wanted frame rate, or 0 if unknown
     * @return the filtered playlist, or the same one if there is nothing to choose from or the
     * heights are unknown
     */
    @NonNull
    static HlsMultivariantPlaylist keepVariantsOfQuality(
            @NonNull final HlsMultivariantPlaylist playlist, final int height,
            final int frameRate) {
        if (height <= 0 || playlist.variants.size() <= 1) {
            return playlist;
        }
        int closest = Format.NO_VALUE;
        for (final HlsMultivariantPlaylist.Variant variant : playlist.variants) {
            final int candidate = variant.format.height;
            if (candidate <= 0) {
                continue;
            }
            final boolean better = candidate <= height
                    ? closest > height || candidate > closest
                    : closest > height && candidate < closest;
            if (closest == Format.NO_VALUE || better) {
                closest = candidate;
            }
        }
        if (closest == Format.NO_VALUE) {
            return playlist;
        }

        final boolean highFrameRate = frameRate > HIGH_FRAME_RATE_ABOVE;
        final List<Integer> ofHeight = new ArrayList<>();
        final List<Integer> ofHeightAndFrameRate = new ArrayList<>();
        for (int i = 0; i < playlist.variants.size(); i++) {
            final Format format = playlist.variants.get(i).format;
            if (format.height == closest) {
                ofHeight.add(i);
                if ((format.frameRate > HIGH_FRAME_RATE_ABOVE) == highFrameRate) {
                    ofHeightAndFrameRate.add(i);
                }
            }
        }

        final List<StreamKey> keys = new ArrayList<>();
        for (final int i : ofHeightAndFrameRate.isEmpty() ? ofHeight : ofHeightAndFrameRate) {
            keys.add(new StreamKey(HlsMultivariantPlaylist.GROUP_INDEX_VARIANT, i));
        }
        addAllKeys(keys, HlsMultivariantPlaylist.GROUP_INDEX_AUDIO, playlist.audios.size());
        addAllKeys(keys, HlsMultivariantPlaylist.GROUP_INDEX_SUBTITLE, playlist.subtitles.size());
        return playlist.copy(keys);
    }

    /**
     * @param stream a video stream
     * @return its height in pixels, taken from its resolution (e.g. 720p60) if the stream doesn't
     * state it, or 0 if unknown
     */
    static int heightOf(@NonNull final VideoStream stream) {
        return stream.getHeight() > 0 ? stream.getHeight() : fromResolution(stream, 1);
    }

    /**
     * @param stream a video stream
     * @return its frame rate, taken from its resolution (e.g. 720p60) if the stream doesn't state
     * it, or 0 if unknown
     */
    static int frameRateOf(@NonNull final VideoStream stream) {
        return stream.getFps() > 0 ? stream.getFps() : fromResolution(stream, 2);
    }

    private static int fromResolution(@NonNull final VideoStream stream, final int group) {
        final Matcher matcher = RESOLUTION.matcher(stream.getResolution());
        if (!matcher.find() || matcher.group(group) == null) {
            return 0;
        }
        try {
            return Integer.parseInt(matcher.group(group));
        } catch (final NumberFormatException e) {
            return 0;
        }
    }

    private static void addAllKeys(final List<StreamKey> keys, final int groupIndex,
                                   final int count) {
        for (int i = 0; i < count; i++) {
            keys.add(new StreamKey(groupIndex, i));
        }
    }

    /** Parses playlists as usual and passes the multivariant playlist through a filter. */
    private static final class FilteringParserFactory implements HlsPlaylistParserFactory {
        private final HlsPlaylistParserFactory base = new DefaultHlsPlaylistParserFactory();
        private final UnaryOperator<HlsMultivariantPlaylist> filter;

        FilteringParserFactory(final UnaryOperator<HlsMultivariantPlaylist> filter) {
            this.filter = filter;
        }

        @NonNull
        @Override
        public ParsingLoadable.Parser<HlsPlaylist> createPlaylistParser() {
            final ParsingLoadable.Parser<HlsPlaylist> parser = base.createPlaylistParser();
            return (final Uri uri, final InputStream inputStream) -> {
                final HlsPlaylist playlist = parser.parse(uri, inputStream);
                return playlist instanceof HlsMultivariantPlaylist
                        ? filter.apply((HlsMultivariantPlaylist) playlist) : playlist;
            };
        }

        @NonNull
        @Override
        public ParsingLoadable.Parser<HlsPlaylist> createPlaylistParser(
                @NonNull final HlsMultivariantPlaylist multivariantPlaylist,
                @Nullable final HlsMediaPlaylist previousMediaPlaylist) {
            return base.createPlaylistParser(multivariantPlaylist, previousMediaPlaylist);
        }
    }
}
