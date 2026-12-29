"""Bounded preparation of room playback assets. The room service owns authorization and clocks."""

import concurrent.futures
import json
import math
import os
import re
import shutil
import statistics
import subprocess
import sys
import tempfile
import threading
import time
import wave
from array import array
from dataclasses import dataclass, field
from pathlib import Path

from room_analysis import BeatWindow, analyze_beats
from server import allowed_media, open_media


MIB = 1024 * 1024
MAX_INPUT_BYTES = 96 * MIB
MAX_TRACK_SECONDS = 30 * 60
TRACK_RESERVE = 144 * MIB
TRANSITION_RESERVE = 12 * MIB
STORE_LIMIT = 384 * MIB
MAX_JOBS = 24
MAX_WORKERS = 2
SEGMENT_SECONDS = 2
MAX_SEGMENT_SECONDS = 3
SAMPLE_RATE = 48000
ANALYSIS_SAMPLE_RATE = 8000
ANALYSIS_WINDOW_MS = 12000
NORMAL_PLAIN_DURATION_MS = 1800
PLAIN_EDGE_WINDOW_MS = 2200
MIN_OVERLAP_MS = 500
UNKNOWN_VOCALS_OVERLAP_MS = 1000
SIGNAL_BLOCK_MS = 25
SILENCE_GUARD_MS = 125
MAX_SILENCE_TRIM_MS = 7500
NEAR_SILENCE_POWER = 32768 ** 2 * 10 ** (-60 / 10)
MIN_AUDIBLE_POWER = 32768 ** 2 * 10 ** (-50 / 10)
MAX_AUDIBLE_THRESHOLD = 32768 ** 2 * 10 ** (-42 / 10)
NATIVE_MIN_MS = 2800
NATIVE_MAX_MS = 5000
NATIVE_BARS_BEATS = 8
NATIVE_MIN_BEATS = 6
NATIVE_A_WINDOW_MS = 6500
NATIVE_B_WINDOW_MS = 8000
NATIVE_RENDER_PAD_MS = 250
NATIVE_RATIO_REFINEMENT = .03
NATIVE_MAX_INTRO_SKIP_MS = 500
NATIVE_MAX_TAIL_SKIP_MS = 2400
NATIVE_MIN_BODY_MS = 30000
NATIVE_SILENT_DB = -50
NATIVE_LOUDNESS_GAP_DB = 8
AUDIO_FRAME_TOLERANCE_MS = math.ceil(1024 * 1000 / SAMPLE_RATE) + 2
MAX_TEMPO_DELTA = .04
MIN_BEAT_CONFIDENCE = .55
MAX_PULSE_ERROR_MS = 60
VOCAL_TAIL_GUARD_MS = 600
VOCAL_HEAD_GUARD_MS = 750
EDGE_FADE_MS = 100
MIN_BODY_MS = 3000
INPUT_FORMATS = "aac,ape,flac,matroska,mp3,mov,ogg,wav"
SEGMENT_PATTERN = re.compile(r"seg-\d{4}\.ts")
WORKSPACE_PATTERN = re.compile(r"v2-audio-[a-z0-9_]{8}")
INSTRUMENTAL = re.compile(r"纯音乐|instrumental", re.IGNORECASE)
LYRIC_CREDIT = re.compile(r"^\s*(?:作词|作曲|编曲|词曲|词|曲|制作人|lyrics?|composer|producer)\s*[:：]", re.IGNORECASE)
CJK_UNIT = re.compile(r"[\u3040-\u30ff\u3400-\u9fff\uac00-\ud7af]")
LATIN_UNIT = re.compile(r"[A-Za-z0-9']+")


class AudioFailure(Exception):
    pass


class InputLimit(AudioFailure):
    pass


@dataclass(frozen=True)
class AudioSegment:
    path: Path
    duration_ms: int


@dataclass(frozen=True)
class _SignalWindow:
    start_ms: int
    duration_ms: int
    powers: tuple[float, ...]
    audible_power: float


@dataclass(frozen=True)
class AudioAsset:
    path: Path
    mime: str
    duration_ms: int
    segments: tuple[AudioSegment, ...]
    head_beats: BeatWindow | None = field(repr=False)
    tail_beats: BeatWindow | None = field(repr=False)
    tail_window_start_ms: int = field(repr=False)
    head_signal: _SignalWindow | None = field(default=None, repr=False)
    tail_signal: _SignalWindow | None = field(default=None, repr=False)


@dataclass(frozen=True)
class AudioTransition:
    segments: tuple[AudioSegment, ...]
    duration_ms: int
    outgoing_start_ms: int
    outgoing_end_ms: int
    incoming_resume_ms: int
    handoff_ms: int
    incoming_at_handoff_ms: int
    style: str
    overlap_ms: int = 0


@dataclass(frozen=True)
class _BeatPlan:
    outgoing_ms: int
    incoming_ms: int
    duration_ms: int
    tempo_ratio: float
    outgoing_beats: tuple[float, ...]
    incoming_beats: tuple[float, ...]


@dataclass
class _Job:
    identity: tuple = field(repr=False)
    allocated: int
    attempts: int
    canceled: threading.Event = field(default_factory=threading.Event)
    future: concurrent.futures.Future | None = None
    directory: Path | None = None
    result: AudioAsset | AudioTransition | None = None
    retry_at: float = 0
    error: str = ""


class AudioStore:
    def __init__(self, root: Path):
        self.root = Path(root).resolve()
        self.root.mkdir(parents=True, exist_ok=True, mode=0o700)
        # The room daemon holds the exclusive data-root lock before creating this store.
        for child in self.root.iterdir():
            if WORKSPACE_PATTERN.fullmatch(child.name) and child.is_dir() and not child.is_symlink():
                shutil.rmtree(child)
        self.workers = concurrent.futures.ThreadPoolExecutor(max_workers=MAX_WORKERS, thread_name_prefix="room-audio")
        self.ffmpeg = os.environ.get("PIPO_V2_FFMPEG", "ffmpeg")
        self.ffprobe = os.environ.get("PIPO_V2_FFPROBE", "ffprobe")
        self.splice = os.environ.get("PIPO_V2_SPLICE", "")
        self.guard = threading.Lock()
        self.entries = {}
        self.allocated = 0
        self.closed = False

    def submit(self, key: str, url: str):
        if isinstance(url, str) and allowed_media(url):
            return self._submit(key, ("track", url), TRACK_RESERVE, self._prepare_track, url)
        return False

    def submit_transition(self, key: str, outgoing_key: str, incoming_key: str, outgoing_meta: dict, incoming_meta: dict):
        outgoing, incoming = self.get(outgoing_key), self.get(incoming_key)
        if outgoing is None or incoming is None:
            return False
        outgoing_vocals = _vocal_boundaries(outgoing_meta, outgoing.duration_ms)
        incoming_vocals = _vocal_boundaries(incoming_meta, incoming.duration_ms)
        identity = ("transition", outgoing.path, incoming.path, outgoing_vocals, incoming_vocals)
        return self._submit(key, identity, TRANSITION_RESERVE, self._prepare_transition,
                            outgoing, incoming, outgoing_vocals, incoming_vocals)

    def get(self, key: str):
        with self.guard:
            job = self.entries.get(key)
            return job.result if job and isinstance(job.result, AudioAsset) else None

    def get_transition(self, key: str):
        with self.guard:
            job = self.entries.get(key)
            return job.result if job and isinstance(job.result, AudioTransition) else None

    def status(self, key: str):
        with self.guard:
            job = self.entries.get(key)
            if job is None:
                return "missing"
            if job.result is not None:
                return "ready"
            return "error" if job.retry_at else "pending"

    def error_message(self, key: str):
        with self.guard:
            job = self.entries.get(key)
            return job.error if job is not None else ""

    def drop(self, key: str):
        with self.guard:
            job = self.entries.pop(key, None)
            if job is not None:
                self._cancel_locked(job)

    def close(self):
        with self.guard:
            self.closed = True
            for job in self.entries.values():
                self._cancel_locked(job)
            self.entries.clear()
        self.workers.shutdown(wait=True, cancel_futures=True)

    def _submit(self, key, identity, reserve, prepare, *arguments):
        with self.guard:
            if self.closed:
                return False
            prior = self.entries.get(key)
            attempts = 0
            if prior is not None and prior.identity == identity:
                if prior.result is not None or not prior.retry_at:
                    return True
                if time.monotonic() < prior.retry_at:
                    return False
                attempts = prior.attempts
            if prior is not None:
                del self.entries[key]
                self._cancel_locked(prior)
            if len(self.entries) >= MAX_JOBS or self.allocated + reserve > STORE_LIMIT:
                return False
            job = _Job(identity, reserve, attempts + 1)
            self.entries[key] = job
            self.allocated += reserve
            job.future = self.workers.submit(self._run_job, key, job, prepare, arguments)
            return True

    def _cancel_locked(self, job):
        job.canceled.set()
        if job.result is not None or job.future.cancel() or job.future.done():
            _remove(job.directory)
            self.allocated -= job.allocated
            job.allocated = 0

    def _run_job(self, key, job, prepare, arguments):
        result = None
        actual_bytes = 0
        input_limit = ""
        try:
            _check_canceled(job)
            job.directory = Path(tempfile.mkdtemp(prefix="v2-audio-", dir=self.root))
            artifact = prepare(job, *arguments)
            actual_bytes = sum(child.stat().st_size for child in job.directory.iterdir() if child.is_file())
            if 0 < actual_bytes <= job.allocated:
                result = artifact
        except InputLimit as failure:
            input_limit = str(failure)
        except Exception:
            # Provider addresses and subprocess details stay outside the room and daemon logs.
            pass
        with self.guard:
            if self.entries.get(key) is job and not job.canceled.is_set() and result is not None:
                self.allocated -= job.allocated - actual_bytes
                job.allocated = actual_bytes
                job.result = result
                return
            _remove(job.directory)
            self.allocated -= job.allocated
            job.allocated = 0
            job.directory = None
            if self.entries.get(key) is job:
                job.error = input_limit
                job.retry_at = math.inf if input_limit else time.monotonic() + min(90, 5 * 2 ** min(job.attempts - 1, 5))

    def _prepare_track(self, job, url):
        source = job.directory / "source"
        track = job.directory / "audio.m4a"
        _download(job, url, source)
        self._ffmpeg(job, [*_source_input(source), "-map", "0:a:0", "-map_metadata", "-1", "-map_chapters", "-1",
                           "-vn", "-sn", "-dn", "-t", str(MAX_TRACK_SECONDS + 1), *_aac_options(),
                           "-movflags", "+faststart", "-f", "mp4", str(track)], timeout=100)
        source.unlink()
        duration = self._duration(job, track)
        if duration > MAX_TRACK_SECONDS * 1000:
            raise InputLimit("此音源超过房间的 30 分钟单曲时长上限。")
        if duration <= 0:
            raise AudioFailure("Unsupported track duration")
        segments = self._segment(job, track)
        timeline_duration = sum(segment.duration_ms for segment in segments)
        if abs(duration - timeline_duration) > 100:
            raise AudioFailure("Inconsistent encoded timeline")
        tail_start = max(0, duration - ANALYSIS_WINDOW_MS)
        head_beats, head_signal = self._analyze(job, track, 0)
        tail_beats, tail_signal = self._analyze(job, track, tail_start) if tail_start else (head_beats, head_signal)
        return AudioAsset(track, "audio/mp4", timeline_duration, segments, head_beats, tail_beats, tail_start,
                          head_signal, tail_signal)

    def _prepare_transition(self, job, outgoing, incoming, outgoing_vocals, incoming_vocals):
        if self.splice:
            outgoing_start = outgoing.duration_ms - _edge_length(reversed(outgoing.segments), NATIVE_A_WINDOW_MS)
            incoming_resume = _edge_length(incoming.segments, NATIVE_B_WINDOW_MS)
            plan = _plan_native(outgoing, incoming, outgoing_start, incoming_resume, outgoing_vocals, incoming_vocals)
            if plan is not None:
                try:
                    return self._render_native(job, outgoing, incoming, outgoing_start, incoming_resume,
                                               plan, outgoing_vocals, incoming_vocals)
                except (AudioFailure, OSError, TypeError, ValueError, wave.Error):
                    _check_canceled(job)
                    for child in job.directory.iterdir():
                        if child.is_file():
                            child.unlink()

        outgoing_start, outgoing_end = _plain_tail_window(outgoing, outgoing_vocals[0])
        incoming_start, incoming_resume = _plain_head_window(incoming, incoming_vocals[1])
        outgoing_tail = outgoing_end - outgoing_start
        incoming_head = incoming_resume - incoming_start
        if outgoing_tail <= 0 or incoming.duration_ms - incoming_resume < MIN_BODY_MS:
            raise AudioFailure("Track too short for a protected seam")
        overlap = _plain_overlap(outgoing, incoming, outgoing_end, incoming_start, outgoing_tail, incoming_head,
                                 outgoing_vocals, incoming_vocals)
        style = "plain-crossfade" if overlap else "protected-fade"
        target = job.directory / "transition.m4a"
        outgoing_filter = f"[0:a]atrim=duration={_seconds(outgoing_tail)},asetpts=PTS-STARTPTS"
        incoming_filter = f"[1:a]atrim=duration={_seconds(incoming_head)},asetpts=PTS-STARTPTS"
        if overlap:
            filters = (f"{outgoing_filter}[a];{incoming_filter}[b];[a][b]"
                       f"acrossfade=d={_seconds(overlap)}:c1=qsin:c2=qsin,alimiter=limit=.95:level=0:latency=1[mix]")
        else:
            fade = min(EDGE_FADE_MS, outgoing_tail // 4, incoming_head // 4)
            filters = (f"{outgoing_filter},afade=t=out:st={_seconds(outgoing_tail - fade)}:d={_seconds(fade)}:curve=qsin[a];"
                       f"{incoming_filter},afade=t=in:d={_seconds(fade)}:curve=qsin[b];[a][b]concat=n=2:v=0:a=1[mix]")
        self._ffmpeg(job, [*_source_input(outgoing.path, outgoing_start), *_source_input(incoming.path, incoming_start),
                           "-filter_complex_threads", "1", "-filter_complex", filters, "-map", "[mix]",
                           *_aac_options(), "-f", "mp4", str(target)], timeout=20)
        segments = self._segment(job, target)
        target.unlink()
        duration = sum(segment.duration_ms for segment in segments)
        if abs(duration - (outgoing_tail + incoming_head - overlap)) > 3 * AUDIO_FRAME_TOLERANCE_MS:
            raise AudioFailure("Inconsistent transition timeline")
        # B's source position advances at 1x from the overlap to the next
        # original segment, including when verified leading silence was skipped.
        handoff = duration - (incoming_head - overlap)
        if not 0 <= handoff <= duration:
            raise AudioFailure("Invalid transition handoff")
        incoming_at_handoff = incoming_start + overlap
        return AudioTransition(segments, duration, outgoing_start, outgoing_end, incoming_resume,
                               handoff, incoming_at_handoff, style, overlap)

    def _render_native(self, job, outgoing, incoming, outgoing_start, incoming_resume, plan, outgoing_vocals, incoming_vocals):
        left = job.directory / "outgoing.wav"
        right = job.directory / "incoming.wav"
        overlay = job.directory / "splice.wav"
        encoded = job.directory / "transition.m4a"
        left_ms = self._decode_window(job, outgoing.path, outgoing_start, outgoing.duration_ms - outgoing_start, left)
        right_ms = self._decode_window(job, incoming.path, 0, incoming_resume, right)
        if abs(right_ms - incoming_resume) > AUDIO_FRAME_TOLERANCE_MS:
            raise AudioFailure("Incoming splice window is incomplete")
        level_a = _wav_level(left, plan.outgoing_ms, plan.duration_ms)
        level_b = _wav_level(right, plan.incoming_ms, plan.duration_ms)
        level_after = _wav_level(right, plan.incoming_ms + plan.duration_ms, plan.duration_ms)
        if (min(level_a, level_b, level_after) <= NATIVE_SILENT_DB
                or max(abs(level_a - level_b), abs(level_a - level_after)) > NATIVE_LOUDNESS_GAP_DB):
            raise AudioFailure("Audio level changes exceed the stitch window")

        def deck(path, offset):
            return dict(trackId=0, url="", path=str(path), startMs=offset, gapless=False, gain=1)

        request = dict(outgoing=deck(left, plan.outgoing_ms), incoming=deck(right, plan.incoming_ms),
                       durationMs=plan.duration_ms, tempoRatio=plan.tempo_ratio,
                       outgoingBeatMs=60_000 / outgoing.tail_beats.bpm,
                       outgoingBeatsSec=[beat / 1000 for beat in plan.outgoing_beats if beat <= left_ms],
                       incomingBeatsSec=[beat / 1000 for beat in plan.incoming_beats if beat <= right_ms],
                       outgoingVocalUntilMs=max(0, outgoing_vocals[0] + VOCAL_TAIL_GUARD_MS - outgoing_start),
                       incomingVocalFromMs=max(0, incoming_vocals[1] - VOCAL_HEAD_GUARD_MS),
                       incomingEndMs=right_ms, outputPath=str(overlay))
        output = self._process(job, self.splice, [], timeout=30, capture=True, input_data=json.dumps(request).encode())
        result = json.loads(output)
        actual_ms = _wav_duration(overlay)
        frames = round(actual_ms * SAMPLE_RATE / 1000)
        _measurement(result, "sampleRate", SAMPLE_RATE, SAMPLE_RATE)
        _measurement(result, "channels", 2, 2)
        _measurement(result, "frames", frames, frames)
        pcm_ms = _measurement(result, "totalMs", 1, 2 * NATIVE_B_WINDOW_MS)
        outgoing_cut = _measurement(result, "outgoingCutMs", 0, left_ms)
        handover_item = _measurement(result, "restStartItemMs", NATIVE_MIN_MS, pcm_ms)
        handover_source = _measurement(result, "restStartSourceMs", 0, right_ms)
        incoming_end = _measurement(result, "incomingEndSourceMs", 0, right_ms + AUDIO_FRAME_TOLERANCE_MS)
        _measurement(result, "beatPhaseResidualMs", -MAX_PULSE_ERROR_MS, MAX_PULSE_ERROR_MS)
        if (abs(pcm_ms - actual_ms) > 1 or abs(incoming_end - incoming_resume) > AUDIO_FRAME_TOLERANCE_MS
                or abs(outgoing_cut - plan.outgoing_ms) > AUDIO_FRAME_TOLERANCE_MS
                or abs(handover_item - plan.duration_ms) > AUDIO_FRAME_TOLERANCE_MS):
            raise AudioFailure("Rendered splice differs from the selected seam")
        restored_source = incoming_end - (actual_ms - handover_item)
        if abs(restored_source - handover_source) > AUDIO_FRAME_TOLERANCE_MS:
            raise AudioFailure("Native splice rest point does not match the emitted PCM")

        # Append the unaltered A prefix before the native splice. B becomes the
        # current song at the confirmed 1x rest point, after its lyric-free overlap.
        if outgoing_cut:
            filters = (f"[0:a]atrim=end={_seconds(outgoing_cut)},asetpts=PTS-STARTPTS[left];"
                       "[left][1:a]concat=n=2:v=0:a=1[mix]")
            inputs = [*_source_input(left), *_source_input(overlay), "-filter_complex_threads", "1",
                      "-filter_complex", filters, "-map", "[mix]"]
        else:
            inputs = [*_source_input(overlay), "-map", "0:a:0"]
        self._ffmpeg(job, [*inputs, *_aac_options(), "-f", "mp4", str(encoded)], timeout=20)
        segments = self._segment(job, encoded)
        duration = sum(segment.duration_ms for segment in segments)
        aac_offset = duration - (outgoing_cut + actual_ms)
        # The rendered tail is already at 1x. Locate its start from the emitted
        # AAC timeline and preserve its exact join with the next source segment.
        handoff = round(outgoing_cut + handover_item + aac_offset)
        incoming_at_handoff = incoming_resume - (duration - handoff)
        if (abs(aac_offset) > AUDIO_FRAME_TOLERANCE_MS
                or not 0 <= handoff <= duration or not 0 <= incoming_at_handoff <= incoming_resume):
            raise AudioFailure("Rendered splice cannot be mapped to its source samples")
        for temporary in (left, right, overlay, encoded):
            temporary.unlink()
        return AudioTransition(segments, duration, outgoing_start, outgoing_start + handoff, incoming_resume,
                               handoff, incoming_at_handoff, "blend-bass-swap", round(handover_item))

    def _decode_window(self, job, source, start, duration, target):
        self._ffmpeg(job, [*_source_input(source, start), "-map", "0:a:0", "-vn", "-t", _seconds(duration),
                           "-ac", "2", "-ar", str(SAMPLE_RATE), "-c:a", "pcm_s16le", "-f", "wav", str(target)], timeout=15)
        return _wav_duration(target)

    def _segment(self, job, path):
        self._ffmpeg(job, [*_source_input(path), "-map", "0:a:0", "-c:a", "copy", "-f", "hls",
                           "-hls_time", str(SEGMENT_SECONDS), "-hls_segment_type", "mpegts", "-hls_playlist_type", "vod",
                           "-hls_segment_filename", "seg-%04d.ts", "segments.m3u8"], timeout=30)
        playlist = job.directory / "segments.m3u8"
        segments = _read_segments(playlist)
        playlist.unlink()
        return segments

    def _duration(self, job, path):
        result = self._process(job, self.ffprobe, ["-v", "error", "-protocol_whitelist", "file,pipe", "-show_entries",
                               "format=duration", "-of", "default=noprint_wrappers=1:nokey=1", str(path)], 10, True)
        return round(float(result.strip()) * 1000)

    def _analyze(self, job, path, start):
        try:
            result = self._ffmpeg(job, [*_source_input(path, start), "-map", "0:a:0", "-vn", "-t", _seconds(ANALYSIS_WINDOW_MS),
                                        "-ac", "2", "-ar", str(ANALYSIS_SAMPLE_RATE), "-f", "s16le", "pipe:1"], 15, True)
            return _analyze_pcm(result, start)
        except (AudioFailure, ValueError):
            return None, None

    def _ffmpeg(self, job, arguments, timeout, capture=False):
        options = ["-hide_banner", "-v", "error", "-nostdin", "-y", "-max_alloc", str(64 * MIB), "-filter_threads", "1"]
        return self._process(job, self.ffmpeg, options + arguments, timeout, capture)

    def _process(self, job, binary, arguments, timeout, capture, input_data=None):
        _check_canceled(job)
        deadline = time.monotonic() + timeout
        with subprocess.Popen([binary, *arguments], cwd=job.directory,
                              stdin=subprocess.PIPE if input_data is not None else subprocess.DEVNULL,
                              stdout=subprocess.PIPE if capture else subprocess.DEVNULL, stderr=subprocess.DEVNULL) as process:
            try:
                while True:
                    _check_canceled(job)
                    if time.monotonic() >= deadline:
                        raise AudioFailure("Audio processing timed out")
                    try:
                        output, _ = process.communicate(input=input_data, timeout=.25)
                    except subprocess.TimeoutExpired:
                        input_data = None
                        continue
                    if process.returncode:
                        raise AudioFailure("Audio processing failed")
                    return output
            finally:
                if process.poll() is None:
                    process.kill()
                    process.communicate()


def _remove(path):
    if path is not None:
        shutil.rmtree(path, ignore_errors=True)


def _check_canceled(job):
    if job.canceled.is_set():
        raise AudioFailure("Audio work canceled")


def _download(job, url, target):
    deadline = time.monotonic() + 120
    connection, response = open_media(url, "GET", "bytes=0-")
    try:
        if response.status not in (200, 206) or response.getheader("Content-Encoding", "identity").lower() != "identity":
            raise AudioFailure("Audio origin unavailable")
        length = response.getheader("Content-Length")
        expected = int(length) if length is not None else None
        if response.status == 206:
            span = re.fullmatch(r"bytes 0-(\d+)/(\d+)", response.getheader("Content-Range", ""))
            if not span or int(span[1]) + 1 != int(span[2]) or (expected is not None and expected != int(span[2])):
                raise AudioFailure("Audio origin supplied only a partial file")
            expected = int(span[2])
        if expected is not None and expected > MAX_INPUT_BYTES:
            raise InputLimit("此音源超过房间的 96 MiB 单曲大小上限。")
        if expected is not None and expected <= 0:
            raise AudioFailure("Invalid audio input length")
        received = 0
        with target.open("xb") as output:
            while True:
                _check_canceled(job)
                if time.monotonic() >= deadline:
                    raise AudioFailure("Audio origin timed out")
                block = response.read1(64 * 1024)
                if not block:
                    break
                received += len(block)
                if received > MAX_INPUT_BYTES:
                    raise InputLimit("此音源超过房间的 96 MiB 单曲大小上限。")
                output.write(block)
        if not received or (expected is not None and received != expected):
            raise AudioFailure("Incomplete audio input")
    finally:
        response.close()
        connection.close()


def _seconds(milliseconds):
    return f"{milliseconds / 1000:.3f}"


def _source_input(path, start=0):
    seek = ["-ss", _seconds(start)] if start else []
    return ["-protocol_whitelist", "file,pipe", "-format_whitelist", INPUT_FORMATS, "-threads", "1", *seek, "-i", str(path)]


def _aac_options():
    return ["-c:a", "aac", "-profile:a", "aac_low", "-ar", str(SAMPLE_RATE), "-ac", "2", "-b:a", "128k", "-threads", "1"]


def _read_segments(playlist):
    segments = []
    pending_seconds = 0.0
    total = 0.0
    for row in playlist.read_text(encoding="ascii").splitlines():
        if row.startswith("#EXTINF:"):
            pending_seconds = float(row.partition(":")[2].split(",", 1)[0])
        elif SEGMENT_PATTERN.fullmatch(row):
            segment_path = playlist.parent / row
            if not (0 < pending_seconds <= MAX_SEGMENT_SECONDS and segment_path.is_file()):
                raise AudioFailure("Invalid audio segment")
            start_ms = round(total * 1000)
            total += pending_seconds
            segments.append(AudioSegment(segment_path, max(1, round(total * 1000) - start_ms)))
            pending_seconds = 0.0
    if not segments:
        raise AudioFailure("Missing audio segments")
    return tuple(segments)


def _edge_length(segments, minimum):
    milliseconds = 0
    for segment in segments:
        milliseconds += segment.duration_ms
        if milliseconds >= minimum:
            break
    return milliseconds


def transition_tail_start(asset: AudioAsset, native: bool = True) -> int:
    """Earliest source segment that any available transition may replace."""
    plain_start, _ = _plain_tail_window(asset, None)
    beats = asset.tail_beats
    if (native and beats is not None and beats.confidence >= MIN_BEAT_CONFIDENCE and 45 <= beats.bpm <= 220
            and len(beats.beat_offsets_ms) > NATIVE_BARS_BEATS
            and asset.duration_ms >= NATIVE_MIN_BODY_MS + NATIVE_MIN_MS + NATIVE_RENDER_PAD_MS):
        native_start = asset.duration_ms - _edge_length(reversed(asset.segments), NATIVE_A_WINDOW_MS)
        return min(plain_start, native_start)
    return plain_start


def _analyze_pcm(pcm, start_ms):
    samples = array("h")
    samples.frombytes(pcm)
    if len(samples) < 2 or len(samples) % 2:
        return None, None
    if sys.byteorder != "little":
        samples.byteswap()
    # Measure both channels before downmixing so antiphase stereo does not
    # masquerade as silence. Use the same PCM extraction for the beat detector.
    block_size = ANALYSIS_SAMPLE_RATE * SIGNAL_BLOCK_MS // 1000 * 2
    powers = []
    for offset in range(0, len(samples), block_size):
        block = samples[offset:offset + block_size]
        powers.append(sum(sample * sample for sample in block) / len(block))
    audible_power = min(MAX_AUDIBLE_THRESHOLD, max(MIN_AUDIBLE_POWER, max(powers) / 1000))
    duration = len(samples) * 1000 // (2 * ANALYSIS_SAMPLE_RATE)
    signal = _SignalWindow(start_ms, duration, tuple(powers), audible_power)
    mono = array("h", ((left + right) // 2 for left, right in zip(samples[::2], samples[1::2])))
    if sys.byteorder != "little":
        mono.byteswap()
    return analyze_beats(mono.tobytes(), ANALYSIS_SAMPLE_RATE), signal


def _edge_silence(signal, duration, leading):
    if signal is None or sum(power >= signal.audible_power for power in signal.powers) < 4:
        return 0
    if leading:
        first_sound = next(index for index, power in enumerate(signal.powers) if power >= NEAR_SILENCE_POWER)
        silence = first_sound * SIGNAL_BLOCK_MS
    else:
        if abs(duration - signal.start_ms - signal.duration_ms) > 100:
            return 0
        last_sound = max(index for index, power in enumerate(signal.powers) if power >= NEAR_SILENCE_POWER)
        sound_end = signal.start_ms + min(signal.duration_ms, (last_sound + 1) * SIGNAL_BLOCK_MS)
        silence = duration - sound_end
    return max(0, min(MAX_SILENCE_TRIM_MS, silence - SILENCE_GUARD_MS))


def _plain_tail_window(asset, last_vocal):
    duration = asset.duration_ms
    first_boundary = _edge_length(asset.segments, MIN_BODY_MS)
    available = duration - first_boundary
    if available < PLAIN_EDGE_WINDOW_MS:
        return duration, duration
    trim = _edge_silence(asset.tail_signal, duration, leading=False)
    trim = min(trim, available - PLAIN_EDGE_WINDOW_MS)
    if last_vocal is not None:
        trim = min(trim, max(0, duration - last_vocal - VOCAL_TAIL_GUARD_MS))
    start = duration - _edge_length(reversed(asset.segments), trim + PLAIN_EDGE_WINDOW_MS)
    return start, duration - trim


def _plain_head_window(asset, first_vocal):
    last_boundary = asset.duration_ms - _edge_length(reversed(asset.segments), MIN_BODY_MS)
    skip = _edge_silence(asset.head_signal, asset.duration_ms, leading=True)
    skip = min(skip, max(0, last_boundary - NORMAL_PLAIN_DURATION_MS))
    if first_vocal is not None:
        skip = min(skip, max(0, first_vocal - VOCAL_HEAD_GUARD_MS))
    resume = _edge_length(asset.segments, skip + NORMAL_PLAIN_DURATION_MS)
    return skip, resume


def _audible_at(signal, absolute_ms):
    offset = absolute_ms - signal.start_ms
    if not 0 <= offset < signal.duration_ms:
        return False
    return signal.powers[offset // SIGNAL_BLOCK_MS] >= signal.audible_power


def _audible_overlap(outgoing, incoming, outgoing_end, incoming_start, overlap):
    # The center of an equal-power fade is where both sources should register.
    # Ignore the gain endpoints, where only one deck is intentionally prominent.
    simultaneous = sum(_audible_at(outgoing, outgoing_end - overlap + offset)
                       and _audible_at(incoming, incoming_start + offset)
                       for offset in range(overlap // 5, 4 * overlap // 5, SIGNAL_BLOCK_MS))
    return simultaneous * SIGNAL_BLOCK_MS >= overlap / 4


def _wav_duration(path):
    with wave.open(str(path), "rb") as audio:
        if (audio.getframerate(), audio.getnchannels(), audio.getsampwidth()) != (SAMPLE_RATE, 2, 2):
            raise AudioFailure("Unexpected PCM layout")
        return audio.getnframes() * 1000 / SAMPLE_RATE


def _wav_level(path, start_ms, span_ms):
    samples = array("h")
    with wave.open(str(path), "rb") as audio:
        start = min(audio.getnframes(), round(start_ms * SAMPLE_RATE / 1000))
        audio.setpos(start)
        samples.frombytes(audio.readframes(round(span_ms * SAMPLE_RATE / 1000)))
    if sys.byteorder != "little":
        samples.byteswap()
    if not samples:
        return -120
    mean_power = sum(sample * sample for sample in samples) / (len(samples) * 32768 * 32768)
    return 10 * math.log10(max(mean_power, 1e-12))


def _measurement(result, key, low, high):
    value = result.get(key) if isinstance(result, dict) else None
    if type(value) not in (int, float) or not low <= value <= high:
        raise AudioFailure("Unexpected native splice measurement")
    return value


def _safe_time(value, duration):
    return isinstance(value, (int, float)) and not isinstance(value, bool) and 0 <= value <= duration


def _vocal_boundaries(meta, duration):
    if not isinstance(meta, dict):
        return None, None
    if meta.get("instrumental") is True:
        return 0, duration
    first = meta.get("vocalStartMs")
    last = meta.get("vocalEndMs")
    first = int(first) if _safe_time(first, duration) else None
    last = int(last) if _safe_time(last, duration) and last > 0 else None
    if first is not None and last is not None and first >= last:
        first = last = None
    rows = meta.get("lyrics")
    timed = []
    if isinstance(rows, (list, tuple)):
        for row in rows[:1200]:
            if not isinstance(row, dict) or not isinstance(row.get("text"), str) or not row["text"].strip():
                continue
            start = row.get("ms")
            if _safe_time(start, duration):
                timed.append((int(start), _line_end(row, start, duration), row["text"]))
    timed.sort(key=lambda line: line[0])
    first_sung = next((index for index, (_, _, text) in enumerate(timed) if not LYRIC_CREDIT.match(text)), len(timed))
    timed = timed[first_sung:]
    if not timed:
        return last, first
    if len(timed) <= 2 and any(INSTRUMENTAL.search(text) for _, _, text in timed):
        return 0, duration
    if first is None:
        first = timed[0][0]
    if last is None:
        last = _estimated_vocal_end(timed, duration)
    return last, first


def _estimated_vocal_end(timed, duration):
    units = [len(CJK_UNIT.findall(text)) + len(LATIN_UNIT.findall(text)) for _, _, text in timed]
    pace_samples = []
    for index, ((start, end, _), (next_start, _, _)) in enumerate(zip(timed, timed[1:])):
        spacing = next_start - start
        if end is None and 1000 <= spacing <= 15000 and units[index] >= 3:
            pace_samples.append((spacing - 500) / units[index])
    pace = min(700, max(320, statistics.median(pace_samples))) if pace_samples else 320
    last_end = 0
    for index, (start, end, _) in enumerate(timed):
        if end is None:
            estimated_end = start + round(units[index] * pace) + 600
            limit = timed[index + 1][0] if index + 1 < len(timed) else duration
            end = min(estimated_end, limit)
        last_end = max(last_end, end)
    return min(last_end, duration)


def _line_end(row, start, duration):
    ends = []
    end = row.get("endMs")
    if _safe_time(end, duration) and end > start:
        ends.append(int(end))
    words = row.get("words")
    if isinstance(words, (list, tuple)):
        for word in words[:120]:
            if not isinstance(word, dict):
                continue
            word_start = word.get("startMs", word.get("ms"))
            word_end = word.get("endMs")
            if not _safe_time(word_end, duration) and _safe_time(word_start, duration):
                span = word.get("durationMs")
                if _safe_time(span, duration):
                    word_end = word_start + span
            if _safe_time(word_end, duration) and word_end > start:
                ends.append(int(word_end))
    return max(ends) if ends else None


def _plain_overlap(outgoing, incoming, outgoing_end, incoming_start, outgoing_tail, incoming_head,
                   outgoing_vocals, incoming_vocals):
    outgoing_last, _ = outgoing_vocals
    _, incoming_first = incoming_vocals
    unknown_vocals = outgoing_last is None or incoming_first is None
    desired = UNKNOWN_VOCALS_OVERLAP_MS if unknown_vocals else NORMAL_PLAIN_DURATION_MS
    safe = min(desired, outgoing_tail, incoming_head)
    if outgoing_last is not None:
        safe = min(safe, outgoing_end - outgoing_last - VOCAL_TAIL_GUARD_MS)
    if incoming_first is not None:
        safe = min(safe, incoming_first - incoming_start - VOCAL_HEAD_GUARD_MS)
    if safe < MIN_OVERLAP_MS:
        return 0
    if outgoing.tail_signal is None or incoming.head_signal is None:
        return 0 if unknown_vocals else safe
    for candidate in (*range(safe, MIN_OVERLAP_MS, -100), MIN_OVERLAP_MS):
        if _audible_overlap(outgoing.tail_signal, incoming.head_signal, outgoing_end, incoming_start, candidate):
            return candidate
    return 0


def _plan_native(outgoing, incoming, outgoing_start, incoming_resume, outgoing_vocals, incoming_vocals):
    outgoing_last, _ = outgoing_vocals
    _, incoming_first = incoming_vocals
    if outgoing_last is None or incoming_first is None:
        return None
    tail, head = outgoing.tail_beats, incoming.head_beats
    if not tail or not head or min(tail.confidence, head.confidence) < MIN_BEAT_CONFIDENCE:
        return None
    if not (45 <= tail.bpm <= 220 and 45 <= head.bpm <= 220):
        return None
    ratio = head.bpm / tail.bpm
    if abs(ratio - 1) > MAX_TEMPO_DELTA:
        return None
    left = tuple(outgoing.tail_window_start_ms + offset - outgoing_start for offset in tail.beat_offsets_ms
                 if outgoing_start <= outgoing.tail_window_start_ms + offset < outgoing.duration_ms)
    right = tuple(offset for offset in head.beat_offsets_ms if 0 <= offset < incoming_resume)
    best = None
    for index, beat in enumerate(left[:-NATIVE_BARS_BEATS]):
        duration = round(left[index + NATIVE_BARS_BEATS] - beat)
        if not NATIVE_MIN_MS <= duration <= NATIVE_MAX_MS:
            continue
        # WAV demuxing can snap the native cut to a 100 ms packet boundary.
        from_ms = round(beat / 100) * 100
        shift = from_ms - beat
        outgoing_blend_start = outgoing_start + from_ms
        safe_outgoing_end = outgoing_blend_start + duration * max(1, ratio + NATIVE_RATIO_REFINEMENT) + NATIVE_RENDER_PAD_MS
        tail_skip = outgoing.duration_ms - (outgoing_blend_start + duration)
        if (outgoing_blend_start < max(NATIVE_MIN_BODY_MS, outgoing_last + VOCAL_TAIL_GUARD_MS + NATIVE_RENDER_PAD_MS)
                or safe_outgoing_end > outgoing.duration_ms or not 0 <= tail_skip <= NATIVE_MAX_TAIL_SKIP_MS):
            continue
        for to_beat in right:
            to_ms = round(to_beat + shift)
            if to_ms > NATIVE_MAX_INTRO_SKIP_MS:
                break
            if to_ms < 0:
                continue
            safe_incoming_end = to_ms + duration * max(1, 1 / (ratio - NATIVE_RATIO_REFINEMENT)) + NATIVE_RENDER_PAD_MS
            if (safe_incoming_end > min(incoming_first - VOCAL_HEAD_GUARD_MS, incoming.duration_ms - NATIVE_MIN_BODY_MS)
                    or safe_incoming_end + 2000 > incoming_resume):
                continue
            a_beats = [offset - from_ms for offset in left if -60 <= offset - from_ms < duration - 60]
            b_beats = [(offset - to_ms) / ratio for offset in right if -60 <= (offset - to_ms) / ratio < duration - 60]
            if len(a_beats) < NATIVE_MIN_BEATS or len(a_beats) != len(b_beats):
                continue
            worst_error = max(abs(a - b) for a, b in zip(a_beats, b_beats))
            if worst_error > MAX_PULSE_ERROR_MS:
                continue
            key = (worst_error, tail_skip, to_ms)
            if best is None or key < best[0]:
                best = (key, _BeatPlan(from_ms, to_ms, duration, ratio, left, right))
    return best[1] if best is not None else None
