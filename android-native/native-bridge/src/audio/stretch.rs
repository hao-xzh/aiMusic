//! DJ 分支的变速/变调：Signalsmith Stretch（MIT，相位声码器类算法）。
//!
//! 鼓点双影和人声颤音比自研 WSOLA 少，所以 DJ 风格里下一首的对拍变速和和声移调走这里；
//! 但它在速度 1 时也不是逐样本直通，因此只用于重叠段 + 回归段，之后由 splice 交叉回 B 原声
//! （与变调路径同一套 `IncomingDeck::Pitched` 处理）。默认无缝切歌仍走 WSOLA，不受影响。
//!
//! 延迟处理与库自带的 `exact()` 一致：先用前 inputLatency 帧 `seek` 预滚，使流位置对准输入 0 点；
//! 输出前 outputLatency 帧丢掉；输入喂完后 `flush` outputLatency 帧补齐尾部。速度/音高按块更新
//! （每块 [OUT_BLOCK] 个输出帧），满足规划器给的缓慢变化曲线。

use anyhow::Result;
use signalsmith_stretch::Stretch;

use super::analysis::AnalysisControl;
use super::pitch::{Pitched, TABLE_HOP};

const OUT_BLOCK: usize = 512;
/// 调性上限（Hz）：高于它的成分按固定频偏而不是倍乘移动，保留齿音/气声质感（库文档推荐 8kHz）。
const TONALITY_LIMIT_HZ: f32 = 8_000.0;

/// `rate(o)`：输出帧 o 处每帧消耗的源帧数；`pitch(o)`：音高倍数。输入为立体声交错采样。
pub(super) fn stretch(
    input: &[f32],
    out_frames: usize,
    sample_rate: u32,
    rate: &dyn Fn(usize) -> f64,
    pitch: &dyn Fn(usize) -> f64,
    control: &AnalysisControl,
) -> Result<Pitched> {
    let in_frames = input.len() / 2;
    let mut engine = Stretch::preset_default(2, sample_rate);
    // 音色不变（2026-10-29 用户裁决：旋律可以为融合而变，音色不能变）：移调时保留共振峰——频谱包络留在原位，
    // 只有音高移动，歌手听起来还是同一个人。multiplier 1 + compensatePitch 只在频率映射非恒等（真有移调）时参与计算，
    // 回归段滑回原调后自动停用。不调 set_formant_base：这版 Rust 封装把它接到了 setFormantSemitones 上，
    // 调了反而清掉补偿标志；基频留 0 由算法自估。
    engine.set_formant_factor(1.0, true);
    let tonality = Some((TONALITY_LIMIT_HZ / sample_rate as f32).min(0.5));
    let in_latency = engine.input_latency();
    let out_latency = engine.output_latency();

    // 预滚：前 inputLatency 帧只分析不输出，之后的流位置就是输入第 0 帧（不够长补零）。
    let mut preroll = vec![0f32; in_latency * 2];
    let preroll_frames = in_latency.min(in_frames);
    preroll[..preroll_frames * 2].copy_from_slice(&input[..preroll_frames * 2]);
    engine.set_transpose_factor(pitch(0).max(0.25) as f32, tonality);
    engine.seek(&preroll, rate(0).max(0.05));

    let mut raw = vec![0f32; (out_frames + out_latency) * 2];
    let mut block_input: Vec<f32> = Vec::with_capacity(OUT_BLOCK * 4);
    let mut consumed = 0f64;
    let mut cursor = in_latency;
    let mut o = 0usize;
    while o < out_frames {
        if o % (OUT_BLOCK * 32) == 0 {
            control.check("dj stretch")?;
        }
        let block = OUT_BLOCK.min(out_frames - o);
        let mid = o + block / 2;
        let target = consumed + rate(mid).max(0.05) * block as f64;
        let count = (target.round() - consumed.round()).max(0.0) as usize;
        engine.set_transpose_factor(pitch(mid).max(0.25) as f32, tonality);
        block_input.clear();
        block_input.resize(count * 2, 0.0);
        for i in 0..count {
            let src = cursor + i;
            if src < in_frames {
                block_input[i * 2] = input[src * 2];
                block_input[i * 2 + 1] = input[src * 2 + 1];
            }
        }
        engine.process(&block_input, &mut raw[o * 2..(o + block) * 2]);
        cursor += count;
        consumed = target;
        o += block;
    }
    // 尾部：输入喂完后把算法内部还压着的 outputLatency 帧放出来。
    engine.flush(&mut raw[out_frames * 2..]);
    let samples = raw[out_latency * 2..].to_vec();

    // 输出帧 → 源帧位置表（每 TABLE_HOP 帧一个点），与 WSOLA/变调路径同一约定，供时间映射与余段续接。
    let mut positions: Vec<f64> = Vec::with_capacity(out_frames / TABLE_HOP + 3);
    let mut acc = 0f64;
    for frame in 0..out_frames {
        if frame % TABLE_HOP == 0 {
            positions.push(acc);
        }
        acc += rate(frame).max(0.05);
    }
    positions.push(acc);
    positions.push(acc + rate(out_frames.saturating_sub(1)).max(0.05) * TABLE_HOP as f64);
    Ok(Pitched::new(samples, positions))
}
