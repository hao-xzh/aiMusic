"""Find a locally supported pulse in a short mono PCM intro or outro."""

import math
import sys
from array import array
from dataclasses import dataclass


@dataclass(frozen=True)
class BeatWindow:
    bpm: float
    confidence: float
    beat_offsets_ms: tuple


def analyze_beats(pcm_s16le: bytes, sample_rate: int):
    if not 1000 <= sample_rate <= 48000 or len(pcm_s16le) % 2:
        return None
    samples = array("h")
    samples.frombytes(pcm_s16le[:sample_rate * 2 * 16])
    if sys.byteorder != "little":
        samples.byteswap()
    hop = round(sample_rate * 0.01)
    if len(samples) < 5 * sample_rate:
        return None

    # Positive changes in low-frequency energy emphasize drum attacks, as in splice.rs.
    low = previous = 0.0
    alpha = 1.0 - math.exp(-2 * math.pi * 180 / sample_rate)
    flux = []
    for start in range(0, len(samples) - hop + 1, hop):
        energy = 0.0
        for sample in samples[start:start + hop]:
            low += alpha * (sample - low)
            energy += low * low
        level = math.log1p(math.sqrt(energy / hop))
        flux.append(max(0.0, level - previous) if start else 0.0)
        previous = level
    prefix = [0.0]
    for value in flux:
        prefix.append(prefix[-1] + value)
    onset = []
    for i, value in enumerate(flux):
        left, right = max(0, i - 25), min(len(flux), i + 26)
        onset.append(max(0.0, value - (prefix[right] - prefix[left]) / (right - left)))
    energy = sum(v * v for v in onset)
    if energy < 0.12:
        return None

    # Same tempo range and octave weighting as the Android structure analyser.
    fps = sample_rate / hop
    lo, hi = math.floor(fps * 60 / 200), math.ceil(fps * 60 / 55)
    correlation = [0.0] * (2 * hi + 1)
    for lag in range(lo, len(correlation)):
        correlation[lag] = sum(a * b for a, b in zip(onset, onset[lag:])) / energy

    def score(lag):
        tempo_prior = math.exp(-0.5 * math.log2(60 * fps / lag / 120) ** 2)
        return (correlation[lag] + 0.5 * correlation[2 * lag]) * tempo_prior

    lag = max(range(lo, hi + 1), key=score)
    strength = correlation[lag]
    if strength < 0.30:
        return None
    period = float(lag)
    if lo < lag < hi:
        before, peak, after = score(lag - 1), score(lag), score(lag + 1)
        curvature = before - 2 * peak + after
        if curvature < -1e-9:
            period += max(-0.5, min(0.5, (before - after) / (2 * curvature)))

    # Require observed peaks around the grid. Returning extrapolated silent beats
    # would line up an arbitrary intro with the previous song.
    floor = math.sqrt(energy / len(onset)) * 0.65
    peaks = [i for i in range(2, len(onset) - 2)
             if onset[i] >= floor and onset[i] > onset[i - 1]
             and onset[i] == max(onset[i - 2:i + 3])]
    if len(peaks) < 6:
        return None
    tolerance = max(2, round(0.045 * fps))
    slots = [0.0] * lag
    for i in peaks:
        phase = round((i % period) / period * lag) % lag
        for offset in range(-tolerance, tolerance + 1):
            slots[(phase + offset) % lag] += onset[i] * (1 - abs(offset) / (tolerance + 1))
    origin = slots.index(max(slots)) * period / lag
    beats = {}
    for i in peaks:
        n = round((i - origin) / period)
        if abs(i - origin - n * period) <= tolerance:
            if n not in beats or onset[i] > onset[beats[n]]:
                beats[n] = i
    if len(beats) < 6:
        return None
    coverage = len(beats) / (max(beats) - min(beats) + 1)
    if coverage < 0.65:
        return None
    return BeatWindow(60 * fps / period, min(1.0, strength ** 0.5 * coverage),
                      tuple(round(i * 1000 / fps) for i in sorted(beats.values())))
