# 服务端普通接歌

这个 Linux 工具直接编译 Android 正在使用的 `splice.rs`、`render.rs`、WSOLA 与资产目录里的 `blend-bass-swap`。调用方负责选歌、确定过渡窗口、解码音源和拼回服务端播放时间轴。

## 输入与输出

`pipo-room-splice` 不接收命令行参数，从标准输入读一份 UTF-8 JSON。两轨必须是已有的 48 kHz、双声道、16 位小端 PCM WAV，`outputPath` 指向同一调用者目录下尚未使用的绝对路径。每条 `startMs` 都是本轨 WAV 内的时间。

```json
{
  "outgoing": {"trackId":0,"url":"","path":"/tmp/job/outgoing.wav","startMs":2500,"gapless":false,"gain":1},
  "incoming": {"trackId":0,"url":"","path":"/tmp/job/incoming.wav","startMs":1200,"gapless":false,"gain":1},
  "durationMs":3200,
  "tempoRatio":1.03,
  "outgoingBeatMs":530,
  "outgoingVocalUntilMs":2300,
  "incomingVocalFromMs":4100,
  "incomingEndMs":8000,
  "outputPath":"/tmp/job/bridge.wav"
}
```

可选 `outgoingBeatsSec` 和 `incomingBeatsSec` 分别给出本轨 WAV 内的原生拍点秒数。`style` 可省略，也可以填写 `blend-bass-swap`。指定其他风格或 DJ 参数时进程返回非零状态。

`outgoingVocalUntilMs` 和 `incomingVocalFromMs` 是本轨 WAV 时间轴上的可选人声边界，允许 0 至 1,800,000 毫秒。B 的首句在截窗末尾之后也可传入，原生渲染器会按处理窗口计算保护范围。

成功时标准输出是一行原生 `SpliceOutput` JSON，输出文件为 WAV。`outgoingCutMs` 是 A 实际切点，按 WAV 的 100 毫秒网格对齐。`overlapMs` 是 WAV 内过渡结束的位置。`timeMap` 把 WAV 内位置映射到 B 源时间。`restStartItemMs` 与 `restStartSourceMs` 分别是恢复 B 原速后的 WAV 和 B 源位置，原生效果拖尾会在此后平滑衰减。`totalMs` 与 `incomingEndSourceMs` 对应整个输出的结束位置。失败原因写到标准错误。

## 构建

使用已安装 `x86_64-unknown-linux-musl` 目标的 Rust 工具链。从仓库根目录运行：

```sh
splice_sysroot="$(rustc --print sysroot)"
splice_host="$(rustc -vV | sed -n 's/^host: //p')"
CARGO_TARGET_X86_64_UNKNOWN_LINUX_MUSL_LINKER="$splice_sysroot/lib/rustlib/$splice_host/bin/rust-lld" \
  cargo build --offline --locked --release --target x86_64-unknown-linux-musl \
  --manifest-path tools/listen-room-splice/Cargo.toml
```
