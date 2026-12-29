#!/usr/bin/env python
"""Reference vocals/instrumental separation with the exported Open-Unmix ONNX
model, using a *pure numpy* STFT/ISTFT that reproduces openunmix's
torch.stft/torch.istft settings bit-for-bit (up to float rounding).

    .venv/bin/python reference_separate.py INPUT.wav [--model umx_vocals_int8.onnx]
                                                     [--out-dir DIR] [--check-torch]

Writes <stem>_inst.wav and <stem>_voc.wav (32-bit float WAV, 44.1 kHz stereo).

STFT parameters (identical to openunmix.transforms.make_filterbanks + Separator):
    n_fft = 4096, n_hop = 1024, window = torch.hann_window(4096) (periodic),
    center = True, pad_mode = "reflect", onesided = True, normalized = False
    -> 2049 complex bins per frame, magnitude = |X|

Masking (ratio mask on the mixture STFT, mixture phase is kept):
    V     = model(|X|)                       # estimated vocals magnitude
    m     = clip((|X| - V) / |X|, 0, 1)      # instrumental ratio mask
    inst  = X * m
    voc   = X - inst
    then ISTFT(inst), ISTFT(voc) with length = original sample count.
"""
import argparse
import sys
from pathlib import Path

import numpy as np
import soundfile as sf

N_FFT = 4096
N_HOP = 1024
N_BINS = N_FFT // 2 + 1  # 2049
SAMPLE_RATE = 44100
EPS = 1e-10


def hann_periodic(n: int) -> np.ndarray:
    """torch.hann_window(n) with periodic=True (default):
    w[i] = 0.5 - 0.5*cos(2*pi*i/n), i = 0..n-1   (note: divides by n, not n-1)."""
    i = np.arange(n, dtype=np.float64)
    return 0.5 - 0.5 * np.cos(2.0 * np.pi * i / n)


def stft(x: np.ndarray, window: np.ndarray) -> np.ndarray:
    """x: (channels, samples) float -> (channels, 2049, frames) complex128.

    Equals torch.stft(x, n_fft=4096, hop_length=1024, window=hann, center=True,
    pad_mode="reflect", normalized=False, onesided=True, return_complex=True).
    """
    pad = N_FFT // 2  # 2048
    # reflect padding WITHOUT repeating the edge sample (numpy 'reflect' == torch 'reflect'):
    # [x3 x2 x1 | x0 x1 x2 x3 ... xN-1 | xN-2 xN-3 ...]
    xp = np.pad(x, ((0, 0), (pad, pad)), mode="reflect")
    n_frames = 1 + (xp.shape[1] - N_FFT) // N_HOP
    out = np.empty((x.shape[0], N_BINS, n_frames), dtype=np.complex128)
    for t in range(n_frames):
        frame = xp[:, t * N_HOP: t * N_HOP + N_FFT] * window  # (channels, 4096)
        out[:, :, t] = np.fft.rfft(frame, n=N_FFT, axis=1)      # no 1/N scaling on forward
    return out


def istft(X: np.ndarray, window: np.ndarray, length: int) -> np.ndarray:
    """X: (channels, 2049, frames) complex -> (channels, length) float64.

    Equals torch.istft(X, n_fft=4096, hop_length=1024, window=hann, center=True,
    normalized=False, onesided=True, length=length).
    """
    n_ch, n_bins, n_frames = X.shape
    assert n_bins == N_BINS
    expected_len = N_FFT + N_HOP * (n_frames - 1)
    y = np.zeros((n_ch, expected_len), dtype=np.float64)
    win_sumsq = np.zeros(expected_len, dtype=np.float64)
    wsq = window * window
    for t in range(n_frames):
        # inverse real FFT: irfft includes the 1/N (N = 4096) scaling ("backward" norm)
        frame = np.fft.irfft(X[:, :, t], n=N_FFT, axis=1) * window  # synthesis window = analysis window
        s = t * N_HOP
        y[:, s: s + N_FFT] += frame
        win_sumsq[s: s + N_FFT] += wsq
    # center=True: drop n_fft//2 samples at the start, keep `length` samples
    start = N_FFT // 2
    end = start + length
    y = y[:, start:end]
    env = win_sumsq[start:end]
    # torch raises if min(|env|) < 1e-11 (NOLA violated); with hann/hop=N/4 it is never 0
    if env.size and np.min(np.abs(env)) < 1e-11:
        raise ValueError("window overlap-add envelope too small (NOLA)")
    y = y / env  # divide by the window-square overlap-add envelope (NOT a constant)
    if y.shape[1] < length:  # requested length beyond the frames -> zero pad
        y = np.pad(y, ((0, 0), (0, length - y.shape[1])))
    return y


def separate(mix: np.ndarray, sess, window: np.ndarray):
    """mix: (2, samples) float -> (inst, voc) each (2, samples)."""
    X = stft(mix, window)                                   # (2, 2049, F)
    mag = np.abs(X)                                         # (2, 2049, F)
    # model wants (frames, 1, 2, 2049) float32
    mag_in = np.ascontiguousarray(mag.transpose(2, 0, 1)[:, None, :, :].astype(np.float32))
    v_out = sess.run(["vocals_mag"], {"mag": mag_in})[0]     # (F, 1, 2, 2049)
    V = v_out[:, 0, :, :].transpose(1, 2, 0).astype(np.float64)  # (2, 2049, F)
    mask_inst = np.where(mag > EPS, np.clip((mag - V) / np.maximum(mag, EPS), 0.0, 1.0), 0.0)
    inst_X = X * mask_inst
    voc_X = X - inst_X
    n = mix.shape[1]
    return istft(inst_X, window, n), istft(voc_X, window, n)


def check_against_torch(mix: np.ndarray, window: np.ndarray):
    """Self-test: numpy STFT/ISTFT vs torch.stft/istft (float64) on the same data."""
    import torch

    xt = torch.from_numpy(mix)  # float64
    wt = torch.hann_window(N_FFT, dtype=torch.float64)
    print(f"window max diff vs torch.hann_window: {np.max(np.abs(window - wt.numpy())):.3e}")
    Xt = torch.stft(xt, n_fft=N_FFT, hop_length=N_HOP, window=wt, center=True,
                    normalized=False, onesided=True, pad_mode="reflect", return_complex=True)
    Xn = stft(mix, window)
    print(f"stft shape numpy={Xn.shape} torch={tuple(Xt.shape)} "
          f"max |diff|={np.max(np.abs(Xn - Xt.numpy())):.3e} (max |X|={np.max(np.abs(Xn)):.3e})")
    yt = torch.istft(Xt, n_fft=N_FFT, hop_length=N_HOP, window=wt, center=True,
                     normalized=False, onesided=True, length=mix.shape[1])
    yn = istft(Xn, window, mix.shape[1])
    print(f"istft max |numpy - torch|={np.max(np.abs(yn - yt.numpy())):.3e}; "
          f"round-trip max |istft(stft(x)) - x|={np.max(np.abs(yn - mix)):.3e}")


def make_test_signal(path: Path, seconds: float = 10.0, seed: int = 0):
    """Two sines (different per channel) + noise, 44.1 kHz stereo float WAV."""
    rng = np.random.default_rng(seed)
    n = int(seconds * SAMPLE_RATE)
    t = np.arange(n) / SAMPLE_RATE
    left = 0.4 * np.sin(2 * np.pi * 220.0 * t) + 0.2 * np.sin(2 * np.pi * 1760.0 * t)
    right = 0.4 * np.sin(2 * np.pi * 330.0 * t) + 0.2 * np.sin(2 * np.pi * 2640.0 * t)
    noise = 0.05 * rng.standard_normal((2, n))
    sig = np.stack([left, right]) + noise
    sf.write(str(path), sig.T.astype(np.float32), SAMPLE_RATE, subtype="FLOAT")
    return path


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("wav", nargs="?", help="input WAV (44.1 kHz; mono is duplicated to stereo)")
    ap.add_argument("--model", default=str(Path(__file__).resolve().parent / "umx_vocals_int8.onnx"))
    ap.add_argument("--out-dir", default=None)
    ap.add_argument("--check-torch", action="store_true", help="compare numpy STFT/ISTFT with torch")
    ap.add_argument("--make-test", default=None, help="write a 10 s synthetic test WAV to this path and use it")
    args = ap.parse_args()

    if args.make_test:
        args.wav = str(make_test_signal(Path(args.make_test)))
        print(f"wrote test signal {args.wav}")
    if not args.wav:
        ap.error("need a WAV path or --make-test PATH")

    audio, sr = sf.read(args.wav, dtype="float64", always_2d=True)  # (samples, channels)
    if sr != SAMPLE_RATE:
        sys.exit(f"sample rate {sr} != {SAMPLE_RATE}: resample first (model is 44.1 kHz only)")
    if audio.shape[1] == 1:
        audio = np.repeat(audio, 2, axis=1)
    elif audio.shape[1] > 2:
        audio = audio[:, :2]
    mix = np.ascontiguousarray(audio.T)  # (2, samples)
    window = hann_periodic(N_FFT)

    if args.check_torch:
        check_against_torch(mix, window)

    import onnxruntime as ort
    sess = ort.InferenceSession(args.model, providers=["CPUExecutionProvider"])
    inst, voc = separate(mix, sess, window)

    out_dir = Path(args.out_dir) if args.out_dir else Path(args.wav).resolve().parent
    stem = Path(args.wav).stem
    inst_path = out_dir / f"{stem}_inst.wav"
    voc_path = out_dir / f"{stem}_voc.wav"
    sf.write(str(inst_path), inst.T.astype(np.float32), SAMPLE_RATE, subtype="FLOAT")
    sf.write(str(voc_path), voc.T.astype(np.float32), SAMPLE_RATE, subtype="FLOAT")
    frames = 1 + (mix.shape[1] + 2 * (N_FFT // 2) - N_FFT) // N_HOP
    print(f"frames={frames} samples={mix.shape[1]} "
          f"inst rms={np.sqrt(np.mean(inst**2)):.4f} voc rms={np.sqrt(np.mean(voc**2)):.4f} "
          f"mix rms={np.sqrt(np.mean(mix**2)):.4f} "
          f"max |inst+voc-mix|={np.max(np.abs(inst + voc - mix)):.3e}")
    print(f"wrote {inst_path}\nwrote {voc_path}")


if __name__ == "__main__":
    main()
