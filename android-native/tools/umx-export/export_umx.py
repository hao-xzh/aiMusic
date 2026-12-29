#!/usr/bin/env python
"""Export the Open-Unmix (umxhq) *vocals* spectrogram model to ONNX and
dynamically quantize it to int8.

Run with the venv interpreter from this directory:

    .venv/bin/python export_umx.py

Outputs (next to this script):
    umx_vocals_fp32.onnx
    umx_vocals_int8.onnx
    export_summary.json      (all numbers printed below, machine readable)

ONNX interface (frame-major, chosen so a Kotlin STFT can append frames):
    input  "mag"        float32 (frames, 1, 2, 2049)   |STFT| of the stereo mix
    output "vocals_mag" float32 (frames, 1, 2, 2049)   estimated |STFT| of vocals

openunmix>=1.2 OpenUnmix.forward itself takes (nb_samples, nb_channels, nb_bins,
nb_frames); the thin wrapper below only permutes to/from that layout.
"""
import json
import os
import sys
import time
import warnings
from pathlib import Path

HERE = Path(__file__).resolve().parent
# keep the downloaded Zenodo weights inside this directory, not ~/.cache
os.environ.setdefault("TORCH_HOME", str(HERE / "torch_home"))

import numpy as np  # noqa: E402
import onnx  # noqa: E402
import onnxruntime as ort  # noqa: E402
import torch  # noqa: E402
from onnxruntime.quantization import QuantType, quantize_dynamic  # noqa: E402

FP32_PATH = HERE / "umx_vocals_fp32.onnx"
INT8_PATH = HERE / "umx_vocals_int8.onnx"
SUMMARY_PATH = HERE / "export_summary.json"

NB_BINS = 4096 // 2 + 1  # 2049
NB_CHANNELS = 2

summary = {}


def log(msg):
    print(msg, flush=True)


# --------------------------------------------------------------------------
# 1. load pretrained model (umxhq vocals, Zenodo 3370489; fallback umxl)
# --------------------------------------------------------------------------
import openunmix  # noqa: E402

model_variant = "umxhq"
weights_source = "https://zenodo.org/records/3370489/files/vocals-b62c91ce.pth"
try:
    sep = openunmix.umxhq(targets=["vocals"], device="cpu", pretrained=True)
except Exception as exc:  # download / load failure -> try umxl
    log(f"[warn] umxhq download failed ({exc!r}); falling back to umxl")
    model_variant = "umxl"
    weights_source = "https://zenodo.org/records/5069601/files/vocals-bccbd9aa.pth"
    sep = openunmix.umxl(targets=["vocals"], device="cpu", pretrained=True)

model = sep.target_models["vocals"]
model.eval()
model.freeze()
summary["model_variant"] = model_variant
summary["weights_source"] = weights_source
summary["openunmix_version"] = getattr(openunmix, "__version__", "unknown")
summary["torch_version"] = torch.__version__
summary["onnx_version"] = onnx.__version__
summary["onnxruntime_version"] = ort.__version__

n_params = sum(p.numel() for p in model.parameters())
summary["n_params"] = int(n_params)
summary["nb_bins_used_by_network(max_bin)"] = int(model.nb_bins)
summary["nb_output_bins"] = int(model.nb_output_bins)
log(f"loaded {model_variant} vocals: {n_params/1e6:.2f} M params, "
    f"max_bin={model.nb_bins}, output_bins={model.nb_output_bins}")
log(f"input_mean[:4]={model.input_mean.detach().numpy()[:4]} "
    f"input_scale[:4]={model.input_scale.detach().numpy()[:4]} (inside the module)")


class FrameMajor(torch.nn.Module):
    """Trace-friendly re-statement of OpenUnmix.forward for input (frames, 1, 2, 2049).

    OpenUnmix.forward reads `nb_frames` from `x.data.shape`, which the TorchScript
    tracer records as a constant (64) -> the exported Reshape breaks for other frame
    counts. This wrapper runs exactly the same layers/parameters in the same order,
    but every reshape uses -1 for the frame axis, so "frames" stays dynamic. The
    batch (nb_samples) axis is fixed to 1. (frames, 1, 2, 2049) is precisely the
    layout OpenUnmix uses internally after its first permute.
    """

    def __init__(self, core):
        super().__init__()
        self.core = core

    def forward(self, mag):
        c = self.core
        mix = mag
        x = mag[..., : c.nb_bins]                       # crop to max_bin (1487) bins
        x = x + c.input_mean                            # input_mean already stores -mean
        x = x * c.input_scale                           # input_scale already stores 1/std
        x = c.fc1(x.reshape(-1, NB_CHANNELS * c.nb_bins))
        x = c.bn1(x)
        x = x.reshape(-1, 1, c.hidden_size)             # (frames, nb_samples=1, hidden)
        x = torch.tanh(x)
        lstm_out = c.lstm(x)
        x = torch.cat([x, lstm_out[0]], -1)
        x = c.fc2(x.reshape(-1, 2 * c.hidden_size))
        x = c.bn2(x)
        x = torch.relu(x)
        x = c.fc3(x)
        x = c.bn3(x)
        x = x.reshape(-1, 1, NB_CHANNELS, c.nb_output_bins)
        x = x * c.output_scale
        x = x + c.output_mean
        return torch.relu(x) * mix


wrapped = FrameMajor(model).eval()

# prove the wrapper is numerically identical to the stock module
with torch.no_grad():
    torch.manual_seed(123)
    chk = torch.rand(97, 1, NB_CHANNELS, NB_BINS)
    stock = model(chk.permute(1, 2, 3, 0)).permute(3, 0, 1, 2)
    mine = wrapped(chk)
wrapper_vs_stock = float((stock - mine).abs().max())
summary["wrapper_vs_stock_module_max_abs_err"] = wrapper_vs_stock
log(f"wrapper vs stock OpenUnmix.forward (torch, 97 frames): max_abs_err={wrapper_vs_stock:.3e}")
assert wrapper_vs_stock < 1e-5

# --------------------------------------------------------------------------
# 2. export to ONNX (try default exporter, fall back to TorchScript exporter)
# --------------------------------------------------------------------------
dummy = torch.rand(64, 1, NB_CHANNELS, NB_BINS)
export_kwargs_common = dict(
    input_names=["mag"],
    output_names=["vocals_mag"],
    dynamic_axes={"mag": {0: "frames"}, "vocals_mag": {0: "frames"}},
)
attempts = [
    {"opset_version": 17},  # torch>=2.9 default: dynamo=True
    {"opset_version": 17, "dynamo": False},
    {"opset_version": 16, "dynamo": False},
    {"opset_version": 14, "dynamo": False},
]
export_log = []
exported = False
for kw in attempts:
    try:
        if FP32_PATH.exists():
            FP32_PATH.unlink()
        with warnings.catch_warnings():
            warnings.simplefilter("ignore")
            torch.onnx.export(wrapped, (dummy,), str(FP32_PATH), **export_kwargs_common, **kw)
        onnx_model = onnx.load(str(FP32_PATH))
        onnx.checker.check_model(onnx_model)
        export_log.append({"kwargs": kw, "ok": True})
        exported = True
        log(f"export ok with {kw}")
        break
    except Exception as exc:
        msg = f"{type(exc).__name__}: {str(exc)[:400]}"
        export_log.append({"kwargs": kw, "ok": False, "error": msg})
        log(f"export failed with {kw}: {msg}")
summary["export_attempts"] = export_log
if not exported:
    summary["fatal"] = "all ONNX export attempts failed"
    SUMMARY_PATH.write_text(json.dumps(summary, indent=2, ensure_ascii=False))
    sys.exit(1)

onnx_model = onnx.load(str(FP32_PATH))
# the exporter leaves output dims 1..3 symbolic ("Mulvocals_mag_dim_1"...); declare the
# real static dims so tools / the Kotlin side see (frames, 1, 2, 2049)
out_dims = onnx_model.graph.output[0].type.tensor_type.shape.dim
for i, v in enumerate((None, 1, NB_CHANNELS, NB_BINS)):
    if v is None:
        out_dims[i].dim_param = "frames"
    else:
        out_dims[i].dim_value = v
onnx.checker.check_model(onnx_model)
onnx.save(onnx_model, str(FP32_PATH))
summary["onnx_opset"] = [{"domain": o.domain or "ai.onnx", "version": o.version}
                         for o in onnx_model.opset_import]


def tensor_shape(vi):
    return [d.dim_param or d.dim_value for d in vi.type.tensor_type.shape.dim]


summary["onnx_inputs"] = [{"name": i.name, "shape": tensor_shape(i)} for i in onnx_model.graph.input]
summary["onnx_outputs"] = [{"name": o.name, "shape": tensor_shape(o)} for o in onnx_model.graph.output]
op_types = sorted({n.op_type for n in onnx_model.graph.node})
summary["onnx_op_types"] = op_types
log(f"inputs={summary['onnx_inputs']} outputs={summary['onnx_outputs']}")
log(f"op types: {op_types}")

# --------------------------------------------------------------------------
# 3. numerical check fp32 ONNX vs torch (frames=300, != export frames=64)
# --------------------------------------------------------------------------
torch.manual_seed(0)
x300 = torch.rand(300, 1, NB_CHANNELS, NB_BINS)
with torch.no_grad():
    ref300 = wrapped(x300).numpy()

sess_fp32 = ort.InferenceSession(str(FP32_PATH), providers=["CPUExecutionProvider"])
out300 = sess_fp32.run(["vocals_mag"], {"mag": x300.numpy()})[0]
assert out300.shape == ref300.shape, (out300.shape, ref300.shape)
max_abs = float(np.max(np.abs(out300 - ref300)))
ref_rms = float(np.sqrt(np.mean(ref300 ** 2)))
rel_rms_fp32 = float(np.sqrt(np.mean((out300 - ref300) ** 2)) / (ref_rms + 1e-12))
summary["fp32_vs_torch_frames300"] = {
    "output_shape": list(out300.shape),
    "max_abs_err": max_abs,
    "ref_rms": ref_rms,
    "rel_rms_err": rel_rms_fp32,
}
log(f"fp32 onnx vs torch @300 frames: shape={out300.shape} max_abs_err={max_abs:.3e} "
    f"rel_rms_err={rel_rms_fp32:.3e} (ref rms {ref_rms:.4f})")

# --------------------------------------------------------------------------
# 4. int8 dynamic quantization
# --------------------------------------------------------------------------
if INT8_PATH.exists():
    INT8_PATH.unlink()
# per_channel=True: same size/latency as per-tensor QInt8 but 4-6x lower error
# (per-tensor numbers for comparison are measured below / in quant_experiments.py)
INT8_QUANT_ARGS = dict(weight_type=QuantType.QInt8, per_channel=True)
quantize_dynamic(str(FP32_PATH), str(INT8_PATH), **INT8_QUANT_ARGS)
summary["int8_quantize_dynamic_args"] = {k: (v.name if isinstance(v, QuantType) else v)
                                         for k, v in INT8_QUANT_ARGS.items()}
int8_model = onnx.load(str(INT8_PATH))
onnx.checker.check_model(int8_model)
summary["int8_op_types"] = sorted({n.op_type for n in int8_model.graph.node})
log(f"int8 op types: {summary['int8_op_types']}")

sess_int8 = ort.InferenceSession(str(INT8_PATH), providers=["CPUExecutionProvider"])
q300 = sess_int8.run(["vocals_mag"], {"mag": x300.numpy()})[0]
diff = q300 - out300
rel_rms_int8 = float(np.sqrt(np.mean(diff ** 2)) / (np.sqrt(np.mean(out300 ** 2)) + 1e-12))
summary["int8_vs_fp32_frames300_uniform_input"] = {
    "max_abs_err": float(np.max(np.abs(diff))),
    "rel_rms_err": rel_rms_int8,
}
log(f"int8 vs fp32 @300 frames (uniform random input): max_abs_err={np.max(np.abs(diff)):.3e} "
    f"rel_rms_err={rel_rms_int8:.3e}")

# a second, more spectrogram-like input (heavy-tailed, decaying with frequency)
rng = np.random.default_rng(1)
k = np.arange(NB_BINS, dtype=np.float32)
spec_like = (rng.exponential(1.0, size=(300, 1, NB_CHANNELS, NB_BINS)).astype(np.float32)
             * (1.0 / (1.0 + k / 64.0))[None, None, None, :] * 20.0)
f_sl = sess_fp32.run(["vocals_mag"], {"mag": spec_like})[0]
q_sl = sess_int8.run(["vocals_mag"], {"mag": spec_like})[0]
rel_rms_int8_sl = float(np.sqrt(np.mean((q_sl - f_sl) ** 2)) / (np.sqrt(np.mean(f_sl ** 2)) + 1e-12))
summary["int8_vs_fp32_frames300_spectrogram_like_input"] = {
    "max_abs_err": float(np.max(np.abs(q_sl - f_sl))),
    "rel_rms_err": rel_rms_int8_sl,
}
log(f"int8 vs fp32 @300 frames (spectrogram-like input): rel_rms_err={rel_rms_int8_sl:.3e}")

# for the record: plain per-tensor QInt8 (the textbook quantize_dynamic call)
PT_PATH = HERE / "umx_vocals_int8_pertensor.onnx"
quantize_dynamic(str(FP32_PATH), str(PT_PATH), weight_type=QuantType.QInt8)
sess_pt = ort.InferenceSession(str(PT_PATH), providers=["CPUExecutionProvider"])
pt300 = sess_pt.run(["vocals_mag"], {"mag": x300.numpy()})[0]
pt_sl = sess_pt.run(["vocals_mag"], {"mag": spec_like})[0]
summary["int8_pertensor_vs_fp32_frames300"] = {
    "file": PT_PATH.name,
    "size_bytes": PT_PATH.stat().st_size,
    "rel_rms_err_uniform_input": float(np.sqrt(np.mean((pt300 - out300) ** 2)) / np.sqrt(np.mean(out300 ** 2))),
    "rel_rms_err_spectrogram_like_input": float(np.sqrt(np.mean((pt_sl - f_sl) ** 2)) / np.sqrt(np.mean(f_sl ** 2))),
}
log(f"per-tensor int8 (reference only) vs fp32: "
    f"uniform={summary['int8_pertensor_vs_fp32_frames300']['rel_rms_err_uniform_input']:.3e} "
    f"spectrogram-like={summary['int8_pertensor_vs_fp32_frames300']['rel_rms_err_spectrogram_like_input']:.3e}")

# --------------------------------------------------------------------------
# 5. timing at frames=1700 (~40 s of 44.1 kHz audio with hop 1024)
# --------------------------------------------------------------------------
x1700 = np.random.default_rng(2).random((1700, 1, NB_CHANNELS, NB_BINS), dtype=np.float32)


def bench(path, threads, n_runs=3):
    so = ort.SessionOptions()
    if threads is not None:
        so.intra_op_num_threads = threads
        so.inter_op_num_threads = 1
    s = ort.InferenceSession(str(path), so, providers=["CPUExecutionProvider"])
    s.run(None, {"mag": x1700[:64]})  # warm-up
    times, cpu = [], []
    for _ in range(n_runs):
        t0, c0 = time.perf_counter(), time.process_time()
        s.run(["vocals_mag"], {"mag": x1700})
        times.append(time.perf_counter() - t0)
        cpu.append(time.process_time() - c0)
    # cpu_s / wall_s ~ number of busy threads: confirms the 1-thread setting took effect
    return {"min_s": min(times), "median_s": float(np.median(times)), "runs": times,
            "cpu_s_median": float(np.median(cpu))}


timing = {}
for name, path in (("fp32", FP32_PATH), ("int8", INT8_PATH)):
    for label, threads in (("1_thread", 1), ("default_threads", None)):
        r = bench(path, threads)
        timing[f"{name}_{label}"] = r
        log(f"timing {name} {label} frames=1700: min={r['min_s']:.3f}s median={r['median_s']:.3f}s "
            f"cpu={r['cpu_s_median']:.3f}s")
summary["timing_frames1700"] = timing
summary["cpu_count"] = os.cpu_count()

# --------------------------------------------------------------------------
# 6. sizes
# --------------------------------------------------------------------------
sizes = {
    "umx_vocals_fp32.onnx_bytes": FP32_PATH.stat().st_size,
    "umx_vocals_int8.onnx_bytes": INT8_PATH.stat().st_size,
}
summary["file_sizes"] = sizes
for k_, v in sizes.items():
    log(f"{k_}: {v} bytes = {v/1024/1024:.2f} MiB")

SUMMARY_PATH.write_text(json.dumps(summary, indent=2, ensure_ascii=False))
log(f"summary written to {SUMMARY_PATH}")
