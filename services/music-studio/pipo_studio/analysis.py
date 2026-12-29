"""Bounded PCM measurements and reviewable musical-structure estimates."""

from __future__ import annotations

from copy import deepcopy
import math
import re

from .errors import StudioError, unavailable
from .media import _asset, _frame_range, _open_pcm, _pcm_dependencies, _read_block, _registered_info, asset_path
from .settings import Settings


_MAX_SECONDS = 1_200
_MAX_SAMPLE_VALUES = 200_000_000
_HOP_SECONDS = 0.02
_BATCH_HOPS = 24
_SILENCE_DBFS = -55.0
_SILENCE_MIN_SECONDS = 0.25
_PITCH_NAMES = ("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
_ALIASES = {"DB": "C#", "EB": "D#", "GB": "F#", "AB": "G#", "BB": "A#",
            "CB": "B", "FB": "E", "E#": "F", "B#": "C"}
_LIMITS = {"energy_bins": 256, "onsets": 256, "beats": 512, "chords": 96, "sections": 48, "silence": 128}


def _db(power: float) -> float | None:
    return round(10 * math.log10(power), 4) if power > 0 else None


def _estimate(value, confidence: float, method: str, **extra) -> dict:
    return {"value": value, "confidence": round(max(0.0, min(1.0, confidence)), 3),
            "method": method, "needs_review": True, **extra}


def _point(frame: int, rate: int) -> dict:
    return {"source_frame": frame, "seconds": round(frame / rate, 9)}


def _interval(start: int, end: int, rate: int) -> dict:
    return {**_point(start, rate), "end_source_frame": end, "end_seconds": round(end / rate, 9)}


def _sample_items(items: list, limit: int) -> list:
    if len(items) <= limit:
        return items
    return [items[index * (len(items) - 1) // (limit - 1)] for index in range(limit)]


def _scan(audio, start: int, count: int, progress, np):
    """Keep only low-rate feature arrays; FFT windows overlap within the requested range."""
    rate = audio.samplerate
    hop = max(1, round(rate * _HOP_SECONDS))
    width = hop * 4
    n_fft = 1 << (width * 2 - 1).bit_length()
    total_hops = (count + hop - 1) // hop
    frequencies = np.fft.rfftfreq(n_fft, 1 / rate)
    pitch_bins = np.flatnonzero((frequencies >= 65) & (frequencies <= 3_500))
    pitch_bins = pitch_bins[(pitch_bins > 0) & (pitch_bins < frequencies.size - 1)]
    pitch_classes = np.rint(69 + 12 * np.log2(frequencies[pitch_bins] / 440)).astype(int) % 12
    chroma_weights = np.eye(12)[pitch_classes] / np.sqrt(frequencies[pitch_bins, None])
    flux_bins = (frequencies >= 35) & (frequencies <= 10_000)
    window = np.hanning(width).astype(np.float32)
    peak = np.zeros(audio.channels, dtype=np.float64)
    dc_sum = np.zeros(audio.channels, dtype=np.float64)
    square_sum = np.zeros(audio.channels, dtype=np.float64)
    energies = np.empty(total_hops, dtype=np.float64)
    durations = np.empty(total_hops, dtype=np.int64)
    flux = np.empty(total_hops, dtype=np.float64)
    chroma = np.zeros((total_hops, 12), dtype=np.float32)
    previous_log = None

    for first in range(0, total_hops, _BATCH_HOPS):
        steps = min(_BATCH_HOPS, total_hops - first)
        offset = first * hop
        core_frames = min(steps * hop, count - offset)
        window_frames = (steps - 1) * hop + width
        audio.seek(start + offset)
        block = _read_block(audio, min(window_frames, count - offset))
        core = block[:core_frames]
        np.maximum(peak, np.max(np.abs(core), axis=0), out=peak)
        dc_sum += core.sum(axis=0, dtype=np.float64)
        square_sum += np.einsum("ij,ij->j", core, core, dtype=np.float64)
        per_frame = np.einsum("ij,ij->i", core, core, dtype=np.float64) / audio.channels
        local_starts = np.arange(steps) * hop
        lengths = np.minimum(hop, core_frames - local_starts)
        span = slice(first, first + steps)
        durations[span] = lengths
        energies[span] = np.add.reduceat(per_frame, local_starts) / lengths

        if len(block) < window_frames:
            block = np.pad(block, ((0, window_frames - len(block)), (0, 0)))
        spectrum = np.zeros((steps, len(frequencies)), dtype=np.float64)
        for channel in range(audio.channels):
            windows = np.lib.stride_tricks.sliding_window_view(block[:, channel], width)[::hop]
            spectrum += np.abs(np.fft.rfft(windows * window, n=n_fft, axis=1))
        spectrum /= audio.channels * max(1.0, float(window.sum()))
        logged = np.log1p(40 * spectrum[:, flux_bins])
        before = logged[:1] if previous_log is None else previous_log[None, :]
        flux[span] = np.maximum(np.diff(logged, axis=0, prepend=before), 0).mean(axis=1) if logged.shape[1] else 0
        previous_log = logged[-1]
        if pitch_bins.size:
            magnitudes = spectrum[:, pitch_bins]
            peaks = (magnitudes > spectrum[:, pitch_bins - 1]) & (magnitudes >= spectrum[:, pitch_bins + 1])
            chroma[span] = (magnitudes * peaks) @ chroma_weights
        progress(0.05 + 0.72 * (offset + core_frames) / count, "分块读取与频谱分析")

    measures = {
        "sample_peak_linear": [float(value) for value in peak],
        "sample_peak_dbfs": [_db(float(value * value)) for value in peak],
        "rms_dbfs": _db(float(square_sum.sum() / (count * audio.channels))),
        "channel_rms_dbfs": [_db(float(value / count)) for value in square_sum],
        "dc_offset_linear": [float(value / count) for value in dc_sum],
    }
    return measures, hop, width, energies, durations, flux, chroma


def _energy_and_silence(energy, lengths, hop: int, start: int, count: int, rate: int, np):
    bins = min(_LIMITS["energy_bins"], len(energy))
    curve = []
    for index in range(bins):
        left = index * len(energy) // bins
        right = (index + 1) * len(energy) // bins
        average = np.average(energy[left:right], weights=lengths[left:right])
        curve.append({**_interval(start + left * hop, start + min(count, right * hop), rate),
                      "rms_dbfs": _db(float(average))})
    quiet = energy <= 10 ** (_SILENCE_DBFS / 10)
    edges = np.flatnonzero(np.diff(np.r_[False, quiet, False]))
    ranges = []
    for left, right in zip(edges[::2], edges[1::2]):
        begin = int(left) * hop
        end = min(count, int(right) * hop)
        if (end - begin) / rate >= _SILENCE_MIN_SECONDS:
            ranges.append(_interval(start + begin, start + end, rate))
    return curve, {
        "method": "threshold_on_short_time_rms", "threshold_dbfs": _SILENCE_DBFS,
        "minimum_seconds": _SILENCE_MIN_SECONDS, "intervals": _sample_items(ranges, _LIMITS["silence"]),
        "total_intervals": len(ranges), "sampled": len(ranges) > _LIMITS["silence"],
    }


def _onsets_and_tempo(flux, hop: int, width: int, start: int, count: int, rate: int, np, signal):
    method = "spectral_flux_autocorrelation"
    hop_rate = rate / hop
    no_bpm = _estimate(None, 0, method, reason="insufficient_periodic_onsets")
    empty_beats = {"items": [], "total_candidates": 0, "sampled": False}
    if len(flux) < 3 or float(flux.max()) < 1e-8:
        return {"items": [], "total_candidates": 0, "sampled": False}, no_bpm, empty_beats

    width_hops = min(len(flux), max(3, round(hop_rate * 0.20)))
    baseline = np.convolve(flux, np.ones(width_hops) / width_hops, mode="same")
    activation = np.maximum(flux - baseline, 0)
    reference = float(np.percentile(activation, 90))
    indices, properties = signal.find_peaks(
        activation, height=max(reference * 0.8, float(activation.max()) * 0.075, 1e-8),
        prominence=max(reference * 0.4, 1e-8), distance=max(1, round(hop_rate * 0.065)),
    )
    peak_height = max(float(activation.max()), 1e-8)

    def source_frame(index: float) -> int:
        return start + min(count - 1, round(index * hop + width / 2))

    strengths = properties["peak_heights"]
    best = np.argsort(strengths)[-_LIMITS["onsets"]:]
    onset_items = [
        {**_point(source_frame(int(indices[index])), rate),
         **_estimate("onset", 0.2 + 0.6 * float(strengths[index] / peak_height), "adaptive_positive_spectral_flux")}
        for index in sorted(best)
    ]
    onsets = {"items": onset_items, "total_candidates": int(indices.size), "sampled": len(best) < len(indices)}
    min_lag, max_lag = math.ceil(hop_rate * 60 / 200), math.floor(hop_rate * 60 / 55)
    if indices.size < 4 or len(activation) <= max_lag * 2:
        return onsets, no_bpm, empty_beats

    # FFT correlation supplies all lags in one bounded transform.
    centered = activation - activation.mean()
    n_fft = 1 << (2 * len(centered) - 1).bit_length()
    autocorr = np.fft.irfft(np.abs(np.fft.rfft(centered, n=n_fft)) ** 2, n=n_fft)
    if autocorr[0] <= 0:
        return onsets, no_bpm, empty_beats
    autocorr /= autocorr[0]
    region = autocorr[min_lag:max_lag + 1]
    lag = int(np.argmax(region)) + min_lag
    best_score = float(autocorr[lag])
    if best_score < 0.12:
        return onsets, no_bpm, empty_beats
    exclusion = max(2, round(lag * 0.08))
    alternative = max((float(autocorr[i]) for i in range(min_lag, max_lag + 1)
                       if abs(i - lag) > exclusion), default=0.0)
    left, center, right = map(float, autocorr[lag - 1:lag + 2])
    curvature = left - 2 * center + right
    adjustment = max(-0.5, min(0.5, 0.5 * (left - right) / curvature)) if curvature < 0 else 0.0
    period = min(max_lag, max(min_lag, lag + adjustment))
    confidence = min(0.85, 0.72 * best_score + 0.24 * max(0, best_score - alternative))
    bpm = _estimate(round(60 * hop_rate / period, 2), confidence, method, search_range_bpm=[55, 200])

    phase_vector = np.sum(strengths * np.exp((2j * np.pi / period) * indices))
    if abs(phase_vector) < 0.1 * float(strengths.sum()):
        return onsets, bpm, empty_beats
    phase = float(np.angle(phase_vector) / (2 * np.pi) * period) % period
    phase_support = min(1.0, abs(phase_vector) / float(strengths.sum()))
    positions = np.arange(phase, len(flux) - width / (2 * hop), period)
    beats = [
        {**_point(source_frame(float(position)), rate),
         **_estimate("beat", confidence * phase_support, "periodic_grid_aligned_to_onsets")}
        for position in positions
    ]
    return onsets, bpm, {
        "items": _sample_items(beats, _LIMITS["beats"]), "total_candidates": len(beats),
        "sampled": len(beats) > _LIMITS["beats"],
    }


def _templates(np):
    scale = {"major": (0, 2, 4, 5, 7, 9, 11), "minor": (0, 2, 3, 5, 7, 8, 10)}
    names, keys, triads = [], [], []
    for root, note in enumerate(_PITCH_NAMES):
        for mode, intervals in scale.items():
            names.append(f"{note} {mode}")
            key = np.zeros(12)
            key[np.array(intervals)] = 1
            key[[0, 7]] = [2.0, 1.6]
            keys.append(np.roll(key, root))
            chord = np.zeros(12)
            chord[[0, intervals[2], 7]] = [1, 0.85, 0.9]
            triads.append(np.roll(chord, root))
    return names, np.array(keys), np.array(triads)


def _label(chroma, names: list[str], templates, method: str, np):
    norm = float(np.linalg.norm(chroma))
    if norm <= 1e-8:
        return _estimate(None, 0, method, reason="insufficient_tonal_energy")
    scores = (templates @ chroma) / (np.linalg.norm(templates, axis=1) * norm)
    ranking = np.argsort(scores)
    best, second = int(ranking[-1]), int(ranking[-2])
    margin = float(scores[best] - scores[second])
    concentration = float((chroma.max() - chroma.mean()) / max(chroma.max(), 1e-8))
    if margin < 0.006 or concentration < 0.18:
        return _estimate(None, 0, method, reason="ambiguous_chroma")
    return _estimate(names[best], min(0.82, margin * 3.8 + 0.18 * concentration), method,
                     alternative=names[second])


def _harmony(chroma, energy, hop: int, start: int, count: int, rate: int, np):
    audible = chroma[energy > 10 ** (_SILENCE_DBFS / 10)]
    names, keys, triads = _templates(np)
    key = _label(audible.sum(axis=0), names, keys, "weighted_diatonic_chroma_template", np)
    step = max(1, round(2 * rate / hop))
    chords = []
    for left in range(0, len(chroma), step):
        right = min(len(chroma), left + step)
        active = chroma[left:right][energy[left:right] > 10 ** (_SILENCE_DBFS / 10)]
        guess = _label(active.sum(axis=0), names, triads, "two_second_major_minor_triad_chroma", np)
        if guess["value"] is not None:
            chords.append({**_interval(start + left * hop, start + min(count, right * hop), rate), **guess})
    return key, {"items": _sample_items(chords, _LIMITS["chords"]), "total_candidates": len(chords),
                 "sampled": len(chords) > _LIMITS["chords"]}


def _sections(energy, hop: int, start: int, rate: int, np, signal):
    half = max(1, round(4 * rate / hop))
    if len(energy) < 2 * half + 3:
        return {"items": [], "total_candidates": 0, "sampled": False}
    cumulative = np.r_[0.0, np.cumsum(energy)]
    centers = np.arange(half, len(energy) - half)
    before = (cumulative[centers] - cumulative[centers - half]) / half
    after = (cumulative[centers + half] - cumulative[centers]) / half
    delta = 10 * np.log10(np.maximum(after, 1e-8) / np.maximum(before, 1e-8))
    indices, _ = signal.find_peaks(np.abs(delta), height=4.0, prominence=1.5, distance=half)
    items = [
        {**_point(start + int(centers[index]) * hop, rate),
         **_estimate("energy_rise" if delta[index] > 0 else "energy_drop",
                     min(0.8, abs(float(delta[index])) / 20), "adjacent_four_second_rms_change",
                     delta_db=round(float(delta[index]), 3))}
        for index in indices
    ]
    return {"items": _sample_items(items, _LIMITS["sections"]), "total_candidates": len(items),
            "sampled": len(items) > _LIMITS["sections"]}


def _source(asset: dict, start: int, count: int) -> dict:
    return {"asset_id": asset["id"], "sample_rate": asset["sample_rate"], "channels": asset["channels"],
            "start_frame": start, "frame_count": count,
            "whole_asset": start == 0 and count == asset["frames"]}


def _result(asset: dict, analysis: dict) -> dict:
    metadata = dict(asset["metadata"], analysis=analysis)
    return {"source": analysis["source"], "units": analysis["units"], "analysis": analysis,
            "proposed_operations": [{"type": "update_asset", "asset_id": asset["id"],
                                     "changes": {"metadata": metadata}}]}


def _preserve_corrections(previous, analysis: dict) -> None:
    if not isinstance(previous, dict) or previous.get("source") != analysis["source"]:
        return
    for field in ("bpm", "key", "sections", "beats"):
        value = previous.get(field)
        if isinstance(value, dict) and value.get("method") == "user_corrected":
            analysis[field] = value


def analyze_audio(project: dict, args: dict, settings: Settings, progress) -> dict:
    """Analyze complete selected PCM, return estimates and a revision-scoped metadata proposal."""
    asset = _asset(args.get("asset_id"), project)
    path = asset_path(asset["id"], project, settings)
    np, _ = _pcm_dependencies()
    try:
        from scipy import signal
    except ImportError as exc:
        raise unavailable("scipy", "音乐结构分析需要 SciPy。", action="install_studio_dependencies") from exc

    with _open_pcm(path) as audio:
        _registered_info(asset, audio)
        start, count = _frame_range(audio.frames, args.get("start_frame", 0), args.get("frame_count"))
        rate = audio.samplerate
        if count > _MAX_SECONDS * rate or count * audio.channels > _MAX_SAMPLE_VALUES or rate > 384_000:
            raise StudioError("analysis_budget", "选中音频超过完整分析的时长、采样率或采样数预算。",
                              details={"maximum_seconds": _MAX_SECONDS, "maximum_sample_values": _MAX_SAMPLE_VALUES,
                                       "maximum_sample_rate": 384_000},
                              repair_actions=[{"action": "select_shorter_frame_range_or_reimport_at_lower_rate"}])
        measured, hop, width, energy, lengths, flux, chroma = _scan(audio, start, count, progress, np)
    asset_path(asset["id"], project, settings)
    progress(0.81, "估计节奏、和声和能量变化")
    curve, silence = _energy_and_silence(energy, lengths, hop, start, count, rate, np)
    onsets, bpm, beats = _onsets_and_tempo(flux, hop, width, start, count, rate, np, signal)
    key, chords = _harmony(chroma, energy, hop, start, count, rate, np)
    analysis = {
        "schema_version": 1, "source": _source(asset, start, count),
        "units": {"level": "dBFS_sample_amplitude", "dc_offset": "linear_full_scale",
                  "frame": "absolute_source_pcm_frame", "interval_end": "exclusive", "seconds": "absolute_source_seconds"},
        "estimate_resolution": {"hop_frames": hop, "spectral_window_frames": width, "confidence": "heuristic"},
        "measurements": measured, "energy": curve, "silence": silence, "onsets": onsets,
        "bpm": bpm, "beats": beats, "key": key, "chords": chords,
        "sections": _sections(energy, hop, start, rate, np, signal),
        "vocals": {"available": False, "reason": "未配置人声检测器；当前能量和段落候选只描述声学变化。",
                   "repair_actions": [{"action": "configure_vocal_detector"}]},
    }
    _preserve_corrections(asset["metadata"].get("analysis"), analysis)
    progress(1, "分析完成，候选待人工确认")
    return _result(asset, analysis)


def _invalid_correction(reason: str, field: str):
    raise StudioError("invalid_analysis_correction", reason, details={"field": field},
                      repair_actions=[{"action": "correct_analysis_parameters"}])


def _correct_key(value) -> str:
    match = re.fullmatch(r"([A-G])([#b]?)[ ]+(major|minor)", value.strip(), flags=re.IGNORECASE) if isinstance(value, str) else None
    if match is None:
        _invalid_correction("调性格式为 C major、F# minor 或同类大小调名称。", "key")
    root = (match[1] + match[2]).upper()
    return f"{_ALIASES.get(root, root)} {match[3].lower()}"


def _correct_points(value, field: str, source: dict) -> list[dict]:
    limit = _LIMITS[field]
    if not isinstance(value, list) or len(value) > limit:
        _invalid_correction(f"{field} 必须为最多 {limit} 项的数组。", field)
    start = source["start_frame"]
    end = start + source["frame_count"]
    previous = start - 1
    result = []
    for item in value:
        label = None
        if field == "sections":
            if not isinstance(item, dict):
                _invalid_correction("段落项需要 source_frame 和 label。", field)
            label = item.get("label")
            if not isinstance(label, str) or not label.strip() or len(label) > 100:
                _invalid_correction("段落名称需要 1 到 100 个字符。", field)
            item = item.get("source_frame")
        if type(item) is not int or not start <= item < end or item <= previous:
            _invalid_correction("位置必须使用分析范围内严格递增的绝对源帧。", field)
        previous = item
        point = _point(item, source["sample_rate"])
        if label is not None:
            point["label"] = label
        result.append(point)
    return result


def correct_analysis(project: dict, args: dict, settings: Settings, progress) -> dict:
    """Replace selected estimates with user-confirmed metadata, preserving the original estimates."""
    asset = _asset(args.get("asset_id"), project)
    asset_path(asset["id"], project, settings)
    existing = asset["metadata"].get("analysis")
    if not isinstance(existing, dict) or existing.get("schema_version") != 1 or not isinstance(existing.get("units"), dict):
        raise StudioError("analysis_not_found", "素材暂无已应用的分析结果。",
                          repair_actions=[{"action": "analyze_and_apply_asset_metadata"}])
    analysis = deepcopy(existing)
    source = analysis.get("source", {})
    if not isinstance(source, dict) or source.get("asset_id") != asset["id"]:
        _invalid_correction("分析记录与当前素材不匹配。", "source")
    start, count = _frame_range(asset["frames"], source.get("start_frame"), source.get("frame_count"))
    if source != _source(asset, start, count):
        _invalid_correction("分析记录的源格式与当前素材不匹配。", "source")
    corrections = args.get("corrections")
    if not isinstance(corrections, dict) or not corrections or set(corrections) - {"bpm", "key", "sections", "beats"}:
        _invalid_correction("请选择至少一项人工修正。支持 bpm、key、sections 和 beats。", "corrections")

    for field, value in corrections.items():
        if field == "bpm":
            if type(value) not in (float, int) or not 20 <= value <= 400:
                _invalid_correction("人工 BPM 必须是 20 到 400 的有限数值。", field)
        elif field == "key":
            value = _correct_key(value)
        else:
            value = _correct_points(value, field, source)
        prior = analysis.get(field)
        original = prior.get("original_estimate") if isinstance(prior, dict) and prior.get("method") == "user_corrected" else prior
        correction = {"value": value, "confidence": None, "method": "user_corrected", "needs_review": False,
                      "original_estimate": original}
        if field in {"beats", "sections"}:
            correction.update(items=value, total_candidates=len(value), sampled=False)
        analysis[field] = correction
    progress(1, "人工修正已准备，等待应用工程操作")
    return _result(asset, analysis)
