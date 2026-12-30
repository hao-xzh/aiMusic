package com.ryanheise.just_audio;

import android.os.Handler;
import android.os.SystemClock;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.common.Timeline;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.ForwardingTimeline;
import androidx.media3.exoplayer.source.MediaPeriod;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.WrappingMediaSource;
import androidx.media3.exoplayer.upstream.Allocator;

import java.util.ArrayList;
import java.util.Map;

import io.flutter.plugin.common.MethodCall;
import io.flutter.plugin.common.MethodChannel.Result;

/** One optional, reversible end on top of just_audio's existing source and static clip. */
@UnstableApi
final class PipoClippingMediaSource extends WrappingMediaSource {
    private static final long MIN_LEAD_US = 2_000_000;

    private final MediaItem item;
    private final long startUs;
    // The following state belongs to ExoPlayer's playback looper.
    private final ArrayList<PipoReadAheadPeriod> periods = new ArrayList<>();
    private Timeline childTimeline;
    private long endUs = C.TIME_END_OF_SOURCE;

    static MediaSource wrap(Map<String, MediaSource> sources, Map<?, ?> entry, MediaSource source) {
        Object type = entry.get("type");
        if (source instanceof PipoClippingMediaSource ||
                !("progressive".equals(type) || "clipping".equals(type))) {
            return source;
        }
        String id = (String) entry.get("id");
        Object start = entry.get("start");
        long startUs = start instanceof Number ? ((Number) start).longValue() : 0;
        PipoClippingMediaSource wrapped = new PipoClippingMediaSource(source, id, startUs);
        sources.put(id, wrapped);
        return wrapped;
    }

    private PipoClippingMediaSource(MediaSource child, String id, long startUs) {
        super(child);
        this.startUs = startUs;
        // A clipped child retains its own tag. Only the outer ID identifies a queue slot.
        item = child.getMediaItem().buildUpon().setMediaId(id).build();
    }

    static void setEnd(ExoPlayer player, Map<String, MediaSource> sources, MethodCall call, Result result) {
        boolean checkOnly = "pipoCanSetEnd".equals(call.method);
        Object id = call.argument("source");
        MediaSource source = sources.get(id);
        int index = player.getCurrentMediaItemIndex();
        if (!(source instanceof PipoClippingMediaSource) || index < 0 ||
                index >= player.getMediaItemCount() || !id.equals(player.getMediaItemAt(index).mediaId)) {
            result.success(false);
            return;
        }
        PipoClippingMediaSource current = (PipoClippingMediaSource) source;
        long targetUs = C.TIME_END_OF_SOURCE;
        long leadUs = 0;
        if (checkOnly || call.hasArgument("cutUs")) {
            Object cut = call.argument("cutUs");
            Object next = call.argument(checkOnly ? "next" : "bridge");
            Object tail = call.argument("tail");
            if (!(cut instanceof Long || cut instanceof Integer) ||
                    !(next instanceof String) || id.equals(next) ||
                    index + 1 >= player.getMediaItemCount() || !player.isPlaying() ||
                    player.getRepeatMode() == Player.REPEAT_MODE_ONE ||
                    player.getShuffleModeEnabled() || player.isPlayingAd() ||
                    player.getPlaybackParameters().speed != 1f ||
                    player.getNextMediaItemIndex() != index + 1 ||
                    !next.equals(player.getMediaItemAt(index + 1).mediaId)) {
                result.success(false);
                return;
            }
            if (!checkOnly && (!(tail instanceof String) || id.equals(tail) || next.equals(tail) ||
                    index + 2 >= player.getMediaItemCount() ||
                    !tail.equals(player.getMediaItemAt(index + 2).mediaId))) {
                result.success(false);
                return;
            }
            long absoluteUs = ((Number) cut).longValue();
            if (absoluteUs <= current.startUs || current.startUs < 0) {
                result.success(false);
                return;
            }
            targetUs = absoluteUs - current.startUs;
            leadUs = targetUs - player.getCurrentPosition() * 1000;
            if (leadUs < MIN_LEAD_US) {
                result.success(false);
                return;
            }
        }
        final long endUs = targetUs;
        final long remainingUs = leadUs;
        final long requestedAt = SystemClock.elapsedRealtime();
        // Player's public playlist is read only on its application thread. The
        // playback looper orders this edit after the preceding addMediaSources.
        if (!new Handler(player.getPlaybackLooper()).post(() -> {
            long waitedUs = (SystemClock.elapsedRealtime() - requestedAt) * 1000;
            result.success(current.changeEnd(endUs, remainingUs - waitedUs, checkOnly));
        })) {
            result.success(false);
        }
    }

    private boolean changeEnd(long targetUs, long remainingUs, boolean checkOnly) {
        if (targetUs != C.TIME_END_OF_SOURCE) {
            if (remainingUs < MIN_LEAD_US || periods.isEmpty() || childTimeline == null ||
                    childTimeline.getWindowCount() != 1 || childTimeline.getPeriodCount() != 1) {
                return false;
            }
            Timeline.Window window = childTimeline.getWindow(0, new Timeline.Window());
            if (window.isDynamic || window.durationUs == C.TIME_UNSET ||
                    targetUs <= 0 || targetUs >= window.durationUs) {
                return false;
            }
            // Check twice on the playback looper: before touching B, then
            // again after insertion, immediately before changing A's timeline.
            long boundaryUs = targetUs + window.positionInFirstPeriodUs;
            for (PipoReadAheadPeriod period : periods) {
                if (!period.canEndAt(boundaryUs, MIN_LEAD_US)) return false;
            }
            if (checkOnly) return endUs == C.TIME_END_OF_SOURCE;
        } else if (endUs != C.TIME_END_OF_SOURCE) {
            // Clearing the time limit cannot undo an EOS already delivered.
            // Let the owner reconcile the real playhead instead of losing B.
            if (periods.isEmpty()) return false;
            for (PipoReadAheadPeriod period : periods) {
                if (period.readToEnd()) return false;
            }
        }
        if (targetUs != endUs) {
            endUs = targetUs;
            if (childTimeline != null) publishTimeline();
        }
        return true;
    }

    @Override
    public MediaItem getMediaItem() {
        return item;
    }

    @Override
    public Timeline getInitialTimeline() {
        Timeline initial = mediaSource.getInitialTimeline();
        return initial == null ? null : new EndTimeline(initial, item, C.TIME_END_OF_SOURCE);
    }

    @Override
    protected void onChildSourceInfoRefreshed(Timeline timeline) {
        childTimeline = timeline;
        publishTimeline();
    }

    // ClippingMediaPeriod reads sample timestamps in period coordinates. The
    // stock ClippingMediaSource has already moved the window by its static start.
    private long periodEndUs() {
        if (endUs == C.TIME_END_OF_SOURCE) return endUs;
        return endUs + childTimeline.getWindow(0, new Timeline.Window()).positionInFirstPeriodUs;
    }

    private void publishTimeline() {
        long limit = periodEndUs();
        for (PipoReadAheadPeriod period : periods) period.clip.updateClipping(0, limit);
        refreshSourceInfo(new EndTimeline(childTimeline, item, endUs));
    }

    @Override
    public MediaPeriod createPeriod(MediaSource.MediaPeriodId id, Allocator allocator, long startPositionUs) {
        MediaPeriod child = mediaSource.createPeriod(id, allocator, startPositionUs);
        PipoReadAheadPeriod period = new PipoReadAheadPeriod(child, periodEndUs());
        periods.add(period);
        return period;
    }

    @Override
    public void releasePeriod(MediaPeriod period) {
        PipoReadAheadPeriod clipping = (PipoReadAheadPeriod) period;
        periods.remove(clipping);
        mediaSource.releasePeriod(clipping.clip.mediaPeriod);
    }

    @Override
    protected void releaseSourceInternal() {
        super.releaseSourceInternal();
        childTimeline = null;
        endUs = C.TIME_END_OF_SOURCE;
    }

    private static final class EndTimeline extends ForwardingTimeline {
        private final MediaItem item;
        private final long endUs;

        EndTimeline(Timeline timeline, MediaItem item, long endUs) {
            super(timeline);
            this.item = item;
            this.endUs = endUs;
        }

        @Override
        public Window getWindow(int index, Window window, long projectionUs) {
            super.getWindow(index, window, projectionUs);
            window.mediaItem = item;
            if (endUs != C.TIME_END_OF_SOURCE) {
                window.durationUs = endUs;
                if (window.defaultPositionUs > endUs) window.defaultPositionUs = endUs;
            }
            return window;
        }

        @Override
        public Period getPeriod(int index, Period period, boolean setIds) {
            super.getPeriod(index, period, setIds);
            if (endUs != C.TIME_END_OF_SOURCE) period.durationUs = endUs - period.positionInWindowUs;
            return period;
        }
    }
}
