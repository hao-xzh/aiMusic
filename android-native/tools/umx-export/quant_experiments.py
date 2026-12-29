#!/usr/bin/env python
"""Compare onnxruntime dynamic-quantization variants of umx_vocals_fp32.onnx.

    .venv/bin/python quant_experiments.py

For every variant: relative RMS error of `vocals_mag` vs the fp32 model on
(a) uniform random input, (b) |STFT| of test_10s.wav, (c) |STFT| of a richer
synthetic "music-like" signal, plus file size and 1700-frame latency.
Results -> quant_experiments.json. Variant files are written to quant_variants/.
"""
import json
import sys
import time
from pathlib import Path

import numpy as np
import onnxruntime as ort
import soundfile as sf
from onnxruntime.quantization import QuantType, quantize_dynamic

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import reference_separate as rs  # noqa: E402

FP32 = HERE / "umx_vocals_fp32.onnx"
OUT_DIR = HERE / "quant_variants"
OUT_DIR.mkdir(exist_ok=True)


def mags_from_wav(path):
    a, sr = sf.read(str(path), dtype="float64", always_2d=True)
    assert sr == 44100
    X = rs.stft(np.ascontiguousarray(a.T), rs.hann_periodic(rs.N_FFT))
    return np.ascontiguousarray(np.abs(X).transpose(2, 0, 1)[:, None].astype(np.float32))


def music_like(seconds=10.0, seed=3):
    rng = np.random.default_rng(seed)
    n = int(seconds * 44100)
    t = np.arange(n) / 44100.0
    sig = np.zeros((2, n))
    for f0, pan in ((110.0, 0.3), (164.8, 0.6), (220.0, 0.5), (329.6, 0.7), (440.0, 0.4)):
        vib = 1.0 + 0.004 * np.sin(2 * np.pi * 5.5 * t)
        tone = sum((0.5 ** h) * np.sin(2 * np.pi * f0 * (h + 1) * vib * t) for h in range(8))
        env = 0.5 + 0.5 * np.sin(2 * np.pi * 0.25 * t + f0)
        sig[0] += 0.08 * (1 - pan) * tone * env
        sig[1] += 0.08 * pan * tone * env
    beat = np.zeros(n)
    for k in range(0, n, 44100 // 2):
        beat[k:k + 2000] += np.exp(-np.arange(2000) / 300.0) * rng.standard_normal(2000)
    sig += 0.1 * beat
    sig += 0.005 * rng.standard_normal((2, n))
    tmp = OUT_DIR / "music_like_10s.wav"
    sf.write(str(tmp), sig.T.astype(np.float32), 44100, subtype="FLOAT")
    return tmp


def run(path, mag, threads=None):
    so = ort.SessionOptions()
    if threads is not None:
        so.intra_op_num_threads = threads
    s = ort.InferenceSession(str(path), so, providers=["CPUExecutionProvider"])
    return s.run(["vocals_mag"], {"mag": mag})[0]


def rel_rms(a, b):
    return float(np.sqrt(np.mean((a - b) ** 2)) / (np.sqrt(np.mean(b ** 2)) + 1e-12))


def latency(path, frames=1700, runs=3):
    s = ort.InferenceSession(str(path), providers=["CPUExecutionProvider"])
    x = np.random.default_rng(2).random((frames, 1, 2, 2049), dtype=np.float32)
    s.run(None, {"mag": x[:64]})
    ts = []
    for _ in range(runs):
        t0 = time.perf_counter()
        s.run(None, {"mag": x})
        ts.append(time.perf_counter() - t0)
    return min(ts)


inputs = {
    "uniform_random_300": np.random.default_rng(0).random((300, 1, 2, 2049), dtype=np.float32),
    "test_10s_wav": mags_from_wav(HERE / "test_10s.wav"),
    "music_like_10s": mags_from_wav(music_like()),
}
ref = {k: run(FP32, v) for k, v in inputs.items()}

variants = {
    "qint8_default": dict(weight_type=QuantType.QInt8),
    "qint8_per_channel": dict(weight_type=QuantType.QInt8, per_channel=True),
    "qint8_reduce_range": dict(weight_type=QuantType.QInt8, reduce_range=True),
    "quint8_default": dict(weight_type=QuantType.QUInt8),
    "qint8_matmul_only(lstm_fp32)": dict(weight_type=QuantType.QInt8, op_types_to_quantize=["MatMul"]),
    "qint8_lstm_only(matmul_fp32)": dict(weight_type=QuantType.QInt8, op_types_to_quantize=["LSTM"]),
    "qint8_per_channel_matmul_only": dict(weight_type=QuantType.QInt8, per_channel=True,
                                          op_types_to_quantize=["MatMul"]),
    "quint8_matmul_only": dict(weight_type=QuantType.QUInt8, op_types_to_quantize=["MatMul"]),
}

results = {"fp32_size_bytes": FP32.stat().st_size, "fp32_latency_1700_s": latency(FP32), "variants": {}}
print(f"fp32: {results['fp32_size_bytes']/2**20:.2f} MiB, 1700 frames {results['fp32_latency_1700_s']:.3f}s")
for name, kw in variants.items():
    out = OUT_DIR / f"umx_vocals_{name.split('(')[0]}.onnx"
    try:
        quantize_dynamic(str(FP32), str(out), **kw)
        errs = {k: rel_rms(run(out, v), ref[k]) for k, v in inputs.items()}
        r = {"size_bytes": out.stat().st_size, "latency_1700_s": latency(out), "rel_rms_err": errs,
             "args": {k: (v.name if isinstance(v, QuantType) else v) for k, v in kw.items()}}
    except Exception as exc:
        r = {"error": f"{type(exc).__name__}: {exc}"}
    results["variants"][name] = r
    if "error" in r:
        print(f"{name}: {r['error']}")
    else:
        e = r["rel_rms_err"]
        print(f"{name:34s} {r['size_bytes']/2**20:6.2f} MiB  {r['latency_1700_s']:.3f}s  "
              f"err uniform={e['uniform_random_300']:.3f} test_wav={e['test_10s_wav']:.3f} "
              f"music={e['music_like_10s']:.3f}")

(HERE / "quant_experiments.json").write_text(json.dumps(results, indent=2))
