# Open-Unmix (umxhq) vocals -> ONNX / int8 导出说明

目录：`android-native/tools/umx-export/`。产物 `umx_vocals_int8.onnx` 已放在 `android-native/app/src/main/assets/models/`，由 `VocalSeparator.kt` 加载；fp32/对照模型、测试 wav、`.venv`、`torch_home` 不入库，按下方命令可在本目录重新生成。

| 文件 | 说明 |
| --- | --- |
| `umx_vocals_fp32.onnx` | OpenUnmix vocals 幅度谱模型，float32 |
| `umx_vocals_int8.onnx` | 同一模型经 onnxruntime `quantize_dynamic(weight_type=QInt8)` 动态量化 |
| `export_umx.py` | 下载权重、导出、校验、量化、计时（一次性跑完，数字写入 `export_summary.json`） |
| `reference_separate.py` | numpy 版 STFT/ISTFT + ONNX 推理 + ratio mask 的参考分离实现（Kotlin 对照用） |
| `export_summary.json` | `export_umx.py` 产生的全部数字 |
| `umx_vocals_int8_pertensor.onnx` | 仅供对照：教科书式 `quantize_dynamic(weight_type=QInt8)`（per-tensor），误差大 4~6 倍，不建议使用 |
| `quant_experiments.py` / `quant_experiments.json` | 8 种动态量化变体的误差/体积/耗时对比（选 per_channel 的依据） |
| `torch_home/hub/checkpoints/vocals-b62c91ce.pth` | 从 Zenodo 下载的原始权重（34 MB） |
| `test_10s.wav`, `test_10s_inst.wav`, `test_10s_voc.wav` | 10 s 合成测试信号及分离结果 |
| `.venv/` | uv 创建的 Python 3.11 环境（torch 2.14.1 CPU、openunmix 1.3.0、onnx 1.23.2、onnxruntime 1.31.1） |

## 模型与权重来源

- 模型：Open-Unmix **UMX-HQ** `vocals` 目标（`openunmix.umxhq(targets=["vocals"])` → `sep.target_models["vocals"]`，
  `openunmix.model.OpenUnmix`：fc1 → BN → tanh → 3 层 BiLSTM(hidden 256×2) → skip-concat → fc2 → BN → ReLU → fc3 → BN → 输出缩放 → ReLU × 输入幅度）。
  参数量 8.89 M。网络内部只用前 `max_bin = 1487` 个 bin（≈16 kHz 带宽），但输出全部 2049 个 bin。
- 权重：`https://zenodo.org/records/3370489/files/vocals-b62c91ce.pth`，35,637,796 bytes，
  md5 `d918985fad0fedf6d9ce89e279aa7218`（与 Zenodo API 公布的校验值一致）。
  Zenodo 记录 "Open-Unmix-Pytorch UMX-HQ" v1.0.1，DOI `10.5281/zenodo.3370489`，作者 Fabian-Robert Stöter、Antoine Liutkus，
  **许可 MIT**（Zenodo metadata `license: mit-license`）；openunmix 代码同为 MIT。训练数据 MUSDB18-HQ。
  首次 `torch.hub` 直连下载在 ~30 kB/s 下被服务器中途断开（文件截断），改用 `curl -C -` 断点续传三次后完成并校验 md5；
  未使用 umxl 兜底（umxl 下载同样被截断且体积 108 MB）。
- 环境：uv 受管 CPython 3.11.14，torch 2.14.1 (CPU wheel)，openunmix 1.3.0，onnx 1.23.2，onnxruntime 1.31.1，numpy 2.4.6。

## ONNX 接口

| 项 | 值 |
| --- | --- |
| 输入 | `mag`，float32，`(frames, 1, 2, 2049)`；`frames` 为动态维，其余固定（batch 固定 1，双声道，2049 bin） |
| 输出 | `vocals_mag`，float32，`(frames, 1, 2, 2049)`，同布局的 vocals 幅度估计（非负） |
| opset | ai.onnx 17（TorchScript 导出器 `dynamo=False`） |
| fp32 算子 | Add, BatchNormalization, Concat, Constant, ConstantOfShape, Gather, LSTM, MatMul, Mul, Relu, Reshape, Shape, Slice, Tanh, Transpose, Unsqueeze |
| int8 算子 | 上述 + DynamicQuantizeLSTM, DynamicQuantizeLinear, MatMulInteger, Cast（MatMul/LSTM 被替换） |

- **模型外不需要任何缩放/归一化**：`input_mean`（存的是 −mean）、`input_scale`（存的是 1/std）、`output_scale`、`output_mean`
  都是模块内 Parameter，已随权重导出；输入就是原始线性幅度 `|X|`（正变换无归一化，见下），输出直接是 vocals 幅度。
- 采样率必须 44100 Hz；声道必须 2（单声道请复制成两路再送入，输出两路相同）。
- 扁平索引：`mag[(t * 2 + ch) * 2049 + k]`（t 帧，ch 声道，k bin）。
- 导出细节：`torch.onnx.export` 默认 `dynamo=True` 因缺 `onnxscript` 失败，回退 `dynamo=False, opset 17` 成功。
  原模块 `OpenUnmix.forward` 用 `x.data.shape` 取帧数，TorchScript 追踪时会把帧数固化为常量（导出后 300 帧推理 Reshape 报错），
  因此 `export_umx.py` 里的 `FrameMajor` 包装用同一组层/参数、同一顺序重写了 forward，所有 reshape 用 `-1` 表示帧轴；
  与原模块在 torch 内逐元素对比最大差 **0.0**。原模块自身的接口是 `(nb_samples, nb_channels, nb_bins, nb_frames)`，
  包装直接采用其内部的 `(nb_frames, nb_samples, nb_channels, nb_bins)` 布局，这正是任务要求的 `(frames, 1, 2, 2049)`。
- 原 `Separator` 在 `niter=0` 时的用法等价于 `V·exp(j·angle(X))`；默认 `niter=1` 的 Wiener/EM 需要 ≥2 个目标（或 residual），单 vocals 模型时不可用。

## 数值与性能（Apple M4，10 核，onnxruntime 1.31.1 CPU EP）

| 指标 | 值 |
| --- | --- |
| fp32 ONNX vs torch（300 帧随机输入） | 最大绝对误差 **2.31e-6**，相对 RMS 误差 3.9e-6（输出 RMS 0.036） |
| int8 (`per_channel=True`) vs fp32，300 帧均匀随机输入 | 相对 RMS 误差 **5.2e-2**，最大绝对误差 4.7e-2 |
| int8 (`per_channel=True`) vs fp32，300 帧"类频谱"输入（指数分布、随频率衰减） | 相对 RMS 误差 9.2e-2 |
| int8 (`per_channel=True`) vs fp32，真实 STFT 幅度（`test_10s.wav` 431 帧 / 合成"类音乐"信号 431 帧） | 相对 RMS 误差 **1.5e-2 / 1.4e-2**（`quant_experiments.json`） |
| int8 vs fp32 分离后波形（`test_10s.wav`） | vocals 相对 RMS 差 1.49e-2，inst 相对 RMS 差 1.26e-2 |
| 对照：per-tensor int8（`umx_vocals_int8_pertensor.onnx`） | 均匀随机 3.0e-1，类频谱 3.1e-1，test_wav 3.5e-2，类音乐 6.6e-2 |
| 1700 帧（≈39.5 s 音频）推理，fp32 | 单线程 **0.061 s**（min；中位 0.074 s，CPU 时间 0.074 s）；默认线程 0.060 s（CPU 时间 0.318 s，≈5 线程） |
| 1700 帧推理，int8 | 单线程 **0.099 s**（中位 0.100 s）；默认线程 0.079 s（CPU 时间 0.388 s） |
| `umx_vocals_fp32.onnx` | **35,623,308 bytes = 33.97 MiB** |
| `umx_vocals_int8.onnx` | **9,126,162 bytes = 8.70 MiB**（per-tensor 版 9,039,095 bytes = 8.62 MiB） |

说明：
- 量化参数：`quantize_dynamic(fp32, int8, weight_type=QuantType.QInt8, per_channel=True)`。
  任务原文的纯 `weight_type=QInt8`（per-tensor）在 fc1（输入维 2974）/fc3 上误差很大（均匀随机输入 30%，真实谱 3.5%~6.6%）；
  加 `per_channel=True` 体积仅 +87 KB、耗时相同，误差降到 5%/1.4%~1.5%，故主文件采用 per_channel。
  8 个变体（含 reduce_range、QUInt8、只量化 MatMul、只量化 LSTM 等）的完整对比见 `quant_experiments.json`：
  只量化 MatMul 保 LSTM fp32 会使体积回到 22 MiB，收益不大；reduce_range 更差。
- int8 在 M4 上反而比 fp32 慢（MatMulInteger/DynamicQuantizeLSTM 的 x86/ARM 内核在高端桌面芯片上不占优），
  Android 上 int8 的收益主要是体积（8.7 MB vs 34 MB）和在 ARMv8.2 dot-product CPU 上的吞吐；真机耗时未测，以上仅为 macOS 数据。
  粗估中端手机单核比 M4 慢 5~10 倍，40 s 音频的分离推理约 0.5~1 s 量级（不含 STFT/ISTFT）。
- LSTM 是双向的，所以每次推理需要整段窗口（不能逐帧流式）；接缝窗口建议整段（例如 30~40 s，1300~1700 帧）一次送入。
  帧间有上下文依赖，窗口边缘几帧的估计质量略低，可在接缝两侧多取 1~2 s 作为 padding 再裁掉。

## STFT / ISTFT 精确定义（Kotlin 逐行照抄）

与 `openunmix.transforms.TorchSTFT/TorchISTFT`（`Separator` 里 `center=True`）完全一致，
`reference_separate.py` 的 numpy 实现已对照 `torch.stft/istft`（float64）验证：
STFT 最大差 1.1e-13（|X| 最大 385），ISTFT 最大差 4.4e-16，`istft(stft(x))` 与 x 最大差 5.6e-16。
Kotlin 用 float32 时与 float64 参考的差约 5.5e-5（相对 1.4e-7），属正常舍入。

### 常量

```
N_FFT   = 4096
N_HOP   = 1024
N_BINS  = N_FFT/2 + 1 = 2049        // onesided，bin k 对应频率 k * 44100 / 4096 Hz
SR      = 44100                      // 模型只认 44.1 kHz
CH      = 2                          // 立体声；单声道先复制成两路
```

### 窗（periodic Hann，注意分母是 N 不是 N-1）

```
w[i] = 0.5 - 0.5 * cos(2π * i / N_FFT),  i = 0 .. N_FFT-1
```
即 `torch.hann_window(4096)`（默认 `periodic=True`），`w[0] = 0`，`w[2048] = 1`。分析窗和合成窗都用它。
hop = N/4 时 `Σ w²` 在稳态恒为 1.5，但边缘不是，ISTFT 必须按下面的逐样本包络相除，不能除常数。

### 正变换 STFT（每个声道独立）

1. 反射填充（`pad_mode="reflect"`，两端各 `N_FFT/2 = 2048` 个样本，**不重复边界样本**）：
   `xp = [x[2048], x[2047], ..., x[1], x[0], x[1], ..., x[L-1], x[L-2], ..., x[L-2049]]`
   即 `xp[p] = x[2048 - p]`（p < 2048），`xp[2048 + i] = x[i]`，右侧 `xp[2048 + L + j] = x[L - 2 - j]`（j = 0..2047）。
   要求 `L > 2048`（否则 torch 也会报错）。
2. 帧数：`F = 1 + (L + 2*2048 - 4096) / 1024 = 1 + floor(L / 1024)`（整数除法）。
   例：L = 441000（10 s）→ F = 431；L = 1,740,800 ≈ 39.5 s → F = 1701；F = 1700 ↔ L ∈ [1,739,776, 1,740,799]。
3. 第 t 帧（t = 0..F-1）：`frame[i] = xp[t*1024 + i] * w[i]`，i = 0..4095。
4. `X[t][k] = Σ_i frame[i] * exp(-j 2π i k / 4096)`，k = 0..2048（实数 FFT 取前 2049 个 bin，**正变换不除 N，没有任何归一化**）。
5. 幅度 `mag[t][k] = sqrt(re² + im²)`，送模型；相位（或原始复数）保留用于掩膜。

### 掩膜（参考实现用 ratio mask，保留混合相位）

```
V        = model(mag)                              // 估计的 vocals 幅度，同形状
m_inst   = clip((mag - V) / mag, 0, 1)             // mag == 0 时取 0
INST     = X * m_inst                              // 复数乘实数
VOC      = X - INST                                // 保证 inst + voc == mix 精确成立
```
（openunmix 自带的 `Separator` 在 niter=0 时等价于 `V * exp(j·angle(X))`，即直接用估计幅度配混合相位；
ratio mask 版本保证两路和等于原信号，对“接缝窗口”更合适。两者都是合法用法。）

### 逆变换 ISTFT（每个声道独立）

1. `expected_len = 4096 + 1024 * (F - 1)`；分配 `y[expected_len] = 0`，`env[expected_len] = 0`。
2. 对每帧 t：
   - `frame = irfft(X[t], n=4096)`：实数逆 FFT，**含 1/4096 缩放**（numpy/torch 的 "backward" 归一化），
     即 `frame[i] = (1/4096) * [ X[0] + X[2048]*(-1)^i + 2 * Σ_{k=1}^{2047} Re(X[k] * exp(j 2π i k / 4096)) ]`。
   - `frame[i] *= w[i]`（合成窗 = 同一个 Hann）。
   - overlap-add：`y[t*1024 + i] += frame[i]`；`env[t*1024 + i] += w[i] * w[i]`。
3. 去中心填充并裁到原长：`start = 2048`，`end = start + L`；`y = y[start:end]`，`env = env[start:end]`。
4. 校验 `min(|env|) >= 1e-11`（Hann/hop=N/4 下恒成立），然后 **逐样本** `y[n] /= env[n]`。
   （稳态 env = 1.5；前/后约 2048 个样本的 env 在 1.0 ~ 1.5 之间变化，所以必须逐样本相除。）
5. 若 `end > expected_len`（L 不是 1024 的整数倍时最后不足一帧的样本），超出部分补 0 —— 实际上
   `F = 1 + floor(L/1024)` 保证 `expected_len - 2048 >= L`，不会触发；补 0 分支只是和 torch 行为对齐。

### 复数布局提示

- 每帧 2049 个 bin：bin 0（DC）和 bin 2048（Nyquist）虚部恒为 0，可放心用一般复数 FFT 库取前 2049 个输出。
- 模型输入张量 `(frames, 1, 2, 2049)` 的扁平索引：`mag[(t * 2 + ch) * 2049 + k]`，即逐帧、帧内先左声道 2049 个 bin 再右声道。

## 复现命令

```bash
cd android-native/tools/umx-export
uv venv --python 3.11 .venv && uv pip install --python .venv/bin/python torch --index-url https://download.pytorch.org/whl/cpu && uv pip install --python .venv/bin/python openunmix onnx onnxruntime numpy
.venv/bin/python export_umx.py                        # 导出 + 量化 + 校验 + 计时
.venv/bin/python reference_separate.py --make-test test_10s.wav --check-torch   # 合成信号跑通 + STFT 对照
.venv/bin/python reference_separate.py some_44k_stereo.wav --model umx_vocals_int8.onnx
```

## 4 轨：drums / bass / other（2026-10-28）

`export_layers.py` 用与 vocals 完全相同的 `FrameMajor` 包装、opset 17（`dynamo=False`）、`quantize_dynamic(QInt8, per_channel=True)` 导出 UMX-HQ 另外三个目标，校验后把 `umx_{drums,bass,other}_int8.onnx` 拷进 `app/src/main/assets/models/`，数字写入 `export_layers_summary.json`。接口相同：输入 `mag (frames,1,2,2049)`，输出 `<target>_mag` 同形状。
权重同属 Zenodo 3370489（MIT）：`drums-9619578f.pth`、`bass-8d85a5bd.pth`、`other-b52fbbf7.pth`（各 35,637,796 字节；直连同样很慢，用 `curl -C -` 断点续传放进 `torch_home/hub/checkpoints/`）。
Kotlin 侧 `VocalSeparator.separateLayers` 用四个目标幅度的平方占比做软掩码（四层相加 = 原混音），输出伴奏层与和声层。
重新导出时先建环境（`.venv` 不入库，导出完已删除）：`uv venv --python 3.11 .venv && uv pip install --python .venv/bin/python torch openunmix onnx onnxruntime numpy`，再 `.venv/bin/python export_layers.py`（权重已在 `torch_home` 时不会再下载）。2026-10-28 导出结果：fp32 ONNX 与 torch 最大误差约 2e-6，int8 与 fp32 相对 RMS 误差 drums 1.4% / bass 2.4% / other 1.0%（类频谱输入），IR 8、opset 17 + com.microsoft 1，与 vocals 模型一致（onnxruntime-android 1.20 可加载）。
