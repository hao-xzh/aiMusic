package com.ryanheise.just_audio;

import androidx.media3.common.C;
import androidx.media3.common.StreamKey;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.exoplayer.FormatHolder;
import androidx.media3.exoplayer.LoadingInfo;
import androidx.media3.exoplayer.SeekParameters;
import androidx.media3.exoplayer.source.ClippingMediaPeriod;
import androidx.media3.exoplayer.source.MediaPeriod;
import androidx.media3.exoplayer.source.SampleStream;
import androidx.media3.exoplayer.source.TrackGroupArray;
import androidx.media3.exoplayer.trackselection.ExoTrackSelection;

import java.io.IOException;
import java.util.List;

/**
 * Tracks samples handed to the renderers on the playback looper. Downloaded
 * bytes and the player position are both poor proxies for that boundary.
 * All positions here, including those of a resumed tail, are period-relative.
 */
@UnstableApi
final class PipoReadAheadPeriod implements MediaPeriod, MediaPeriod.Callback {
    final ClippingMediaPeriod clip;
    private Callback callback;
    private Reader[] readers = new Reader[0];

    PipoReadAheadPeriod(MediaPeriod child, long endUs) {
        clip = new ClippingMediaPeriod(child, false, 0, endUs);
    }

    boolean canEndAt(long endUs, long marginUs) {
        boolean reading = false;
        for (Reader reader : readers) {
            if (reader == null) continue;
            if (reader.ended || reader.readUs >= endUs - marginUs) return false;
            reading = true;
        }
        return reading;
    }

    boolean readToEnd() {
        for (Reader reader : readers) {
            if (reader != null && reader.ended) return true;
        }
        return false;
    }

    private static final class Reader implements SampleStream {
        final SampleStream stream;
        long readUs;
        boolean ended;

        Reader(SampleStream stream, long positionUs) {
            this.stream = stream;
            reset(positionUs);
        }

        void reset(long positionUs) {
            readUs = positionUs;
            ended = false;
        }

        @Override
        public int readData(FormatHolder format, DecoderInputBuffer buffer, int flags) {
            int result = stream.readData(format, buffer, flags);
            if (result == C.RESULT_BUFFER_READ) {
                if (buffer.isEndOfStream()) ended = true;
                else readUs = Math.max(readUs, buffer.timeUs);
            }
            return result;
        }

        @Override
        public int skipData(long positionUs) {
            int skipped = stream.skipData(positionUs);
            if (skipped > 0) readUs = Math.max(readUs, positionUs);
            return skipped;
        }

        @Override public boolean isReady() { return stream.isReady(); }
        @Override public void maybeThrowError() throws IOException { stream.maybeThrowError(); }
    }

    @Override
    public long selectTracks(ExoTrackSelection[] selections, boolean[] retain, SampleStream[] streams,
                             boolean[] reset, long positionUs) {
        SampleStream[] children = new SampleStream[streams.length];
        for (int i = 0; i < streams.length; i++) {
            if (streams[i] != null) children[i] = ((Reader) streams[i]).stream;
        }
        long position = clip.selectTracks(selections, retain, children, reset, positionUs);
        readers = new Reader[streams.length];
        for (int i = 0; i < streams.length; i++) {
            Reader prior = (Reader) streams[i];
            if (children[i] != null) {
                // Media3 uses stream identity to decide whether to reset a
                // renderer. Preserve it whenever the child stream is retained.
                if (prior != null && children[i] == prior.stream) {
                    if (reset[i]) prior.reset(position);
                    readers[i] = prior;
                } else {
                    readers[i] = new Reader(children[i], position);
                }
            }
            streams[i] = readers[i];
        }
        return position;
    }

    private long resetReaders(long positionUs) {
        if (positionUs != C.TIME_UNSET) {
            for (Reader reader : readers) {
                if (reader != null) reader.reset(positionUs);
            }
        }
        return positionUs;
    }

    @Override public long seekToUs(long us) { return resetReaders(clip.seekToUs(us)); }
    @Override public long readDiscontinuity() { return resetReaders(clip.readDiscontinuity()); }

    @Override
    public void prepare(Callback callback, long positionUs) {
        this.callback = callback;
        clip.prepare(this, positionUs);
    }

    @Override public void onPrepared(MediaPeriod ignored) { callback.onPrepared(this); }
    @Override public void onContinueLoadingRequested(MediaPeriod ignored) {
        callback.onContinueLoadingRequested(this);
    }
    @Override public void maybeThrowPrepareError() throws IOException { clip.maybeThrowPrepareError(); }
    @Override public TrackGroupArray getTrackGroups() { return clip.getTrackGroups(); }
    @Override public List<StreamKey> getStreamKeys(List<ExoTrackSelection> tracks) {
        return clip.getStreamKeys(tracks);
    }
    @Override public void discardBuffer(long us, boolean toKeyframe) { clip.discardBuffer(us, toKeyframe); }
    @Override public long getAdjustedSeekPositionUs(long us, SeekParameters params) {
        return clip.getAdjustedSeekPositionUs(us, params);
    }
    @Override public long getBufferedPositionUs() { return clip.getBufferedPositionUs(); }
    @Override public long getNextLoadPositionUs() { return clip.getNextLoadPositionUs(); }
    @Override public boolean continueLoading(LoadingInfo info) { return clip.continueLoading(info); }
    @Override public boolean isLoading() { return clip.isLoading(); }
    @Override public void reevaluateBuffer(long us) { clip.reevaluateBuffer(us); }
}
