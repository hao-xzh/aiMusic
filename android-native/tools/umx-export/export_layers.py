#!/usr/bin/env python
"""Export the Open-Unmix (umxhq) *drums / bass / other* spectrogram models to ONNX and
dynamically quantize them to int8 -- the same procedure export_umx.py uses for vocals,
so the four models form one consistent 4-stem separator (VocalSeparator.separateLayers).

Run with the venv interpreter from this directory:

    .venv/bin/python export_layers.py

Outputs (next to this script):
    umx_{drums,bass,other}_fp32.onnx
    umx_{drums,bass,other}_int8.onnx      (copy these into app/src/main/assets/models/)
    export_layers_summary.json

ONNX interface (identical to the vocals model):
    input  "mag"            float32 (frames, 1, 2, 2049)   |STFT| of the stereo mix
    output "<target>_mag"   float32 (frames, 1, 2, 2049)   estimated |STFT| of that target
"""
import json
import os
import shutil
import sys
import warnings
from pathlib import Path

HERE = Path(__file__).resolve().parent
# keep the Zenodo weights inside this directory, not ~/.cache
os.environ.setdefault("TORCH_HOME", str(HERE / "torch_home"))

import numpy as np  # noqa: E402
import onnx  # noqa: E402
import onnxruntime as ort  # noqa: E402
import torch  # noqa: E402
from onnxruntime.quantization import QuantType, quantize_dynamic  # noqa: E402

import openunmix  # noqa: E402

TARGETS = ["drums", "bass", "other"]
ASSETS = HERE.parent.parent / "app" / "src" / "main" / "assets" / "models"
SUMMARY_PATH = HERE / "export_layers_summary.json"
NB_BINS = 4096 // 2 + 1  # 2049
NB_CHANNELS = 2


def log(msg):
    print(msg, flush=True)


class FrameMajor(torch.nn.Module):
    """Same trace-friendly re-statement of OpenUnmix.forward as export_umx.py (see there)."""

    def __init__(self, core):
        super().__init__()
        self.core = core

    def forward(self, mag):
        c = self.core
        mix = mag
        x = mag[..., : c.nb_bins]
        x = x + c.input_mean
        x = x * c.input_scale
        x = c.fc1(x.reshape(-1, NB_CHANNELS * c.nb_bins))
        x = c.bn1(x)
        x = x.reshape(-1, 1, c.hidden_size)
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


def spectrum_like(frames, seed):
    """Exponential magnitudes decaying with frequency (closer to real STFTs than uniform noise)."""
    rng = np.random.default_rng(seed)
    decay = np.exp(-np.arange(NB_BINS) / 400.0).astype(np.float32)
    return (rng.exponential(1.0, (frames, 1, NB_CHANNELS, NB_BINS)).astype(np.float32) * decay)


def rel_rms(a, b):
    return float(np.sqrt(np.mean((a - b) ** 2)) / (np.sqrt(np.mean(b ** 2)) + 1e-12))


summary = {
    "model_variant": "umxhq",
    "weights": {t: f"https://zenodo.org/records/3370489 ({t})" for t in TARGETS},
    "torch_version": torch.__version__,
    "onnx_version": onnx.__version__,
    "onnxruntime_version": ort.__version__,
    "targets": {},
}

for target in TARGETS:
    log(f"== {target}")
    sep = openunmix.umxhq(targets=[target], device="cpu", pretrained=True)
    model = sep.target_models[target]
    model.eval()
    model.freeze()
    wrapped = FrameMajor(model).eval()
    with torch.no_grad():
        torch.manual_seed(123)
        chk = torch.rand(97, 1, NB_CHANNELS, NB_BINS)
        stock = model(chk.permute(1, 2, 3, 0)).permute(3, 0, 1, 2)
        mine = wrapped(chk)
    wrapper_err = float((stock - mine).abs().max())
    log(f"wrapper vs stock: {wrapper_err:.3e}")
    assert wrapper_err < 1e-5

    fp32 = HERE / f"umx_{target}_fp32.onnx"
    int8 = HERE / f"umx_{target}_int8.onnx"
    out_name = f"{target}_mag"
    with warnings.catch_warnings():
        warnings.simplefilter("ignore")
        torch.onnx.export(
            wrapped, (torch.rand(64, 1, NB_CHANNELS, NB_BINS),), str(fp32),
            input_names=["mag"], output_names=[out_name],
            dynamic_axes={"mag": {0: "frames"}, out_name: {0: "frames"}},
            opset_version=17, dynamo=False,
        )
    graph = onnx.load(str(fp32))
    dims = graph.graph.output[0].type.tensor_type.shape.dim
    for i, v in enumerate((None, 1, NB_CHANNELS, NB_BINS)):
        if v is None:
            dims[i].dim_param = "frames"
        else:
            dims[i].dim_value = v
    onnx.checker.check_model(graph)
    onnx.save(graph, str(fp32))
    quantize_dynamic(str(fp32), str(int8), weight_type=QuantType.QInt8, per_channel=True)

    x300 = torch.rand(300, 1, NB_CHANNELS, NB_BINS)
    with torch.no_grad():
        ref = wrapped(x300).numpy()
    s32 = ort.InferenceSession(str(fp32), providers=["CPUExecutionProvider"])
    s8 = ort.InferenceSession(str(int8), providers=["CPUExecutionProvider"])
    o32 = s32.run([out_name], {"mag": x300.numpy()})[0]
    o8 = s8.run([out_name], {"mag": x300.numpy()})[0]
    spec = spectrum_like(431, 7)
    sl32 = s32.run([out_name], {"mag": spec})[0]
    sl8 = s8.run([out_name], {"mag": spec})[0]
    entry = {
        "params_M": round(sum(p.numel() for p in model.parameters()) / 1e6, 3),
        "wrapper_vs_stock_max_abs_err": wrapper_err,
        "fp32_onnx_vs_torch_max_abs_err": float(np.abs(o32 - ref).max()),
        "int8_vs_fp32_rel_rms_uniform": rel_rms(o8, o32),
        "int8_vs_fp32_rel_rms_spectrum_like": rel_rms(sl8, sl32),
        "fp32_bytes": fp32.stat().st_size,
        "int8_bytes": int8.stat().st_size,
    }
    log(json.dumps(entry))
    assert entry["fp32_onnx_vs_torch_max_abs_err"] < 1e-3, "fp32 export does not match torch"
    assert entry["int8_vs_fp32_rel_rms_spectrum_like"] < 0.2, "int8 quantization error too large"
    summary["targets"][target] = entry

ASSETS.mkdir(parents=True, exist_ok=True)
for target in TARGETS:
    shutil.copyfile(HERE / f"umx_{target}_int8.onnx", ASSETS / f"umx_{target}_int8.onnx")
SUMMARY_PATH.write_text(json.dumps(summary, indent=2, ensure_ascii=False))
log(f"copied int8 models to {ASSETS}")
sys.exit(0)
