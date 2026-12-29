//! DJ 变调与唱机式变速：WSOLA 变速 + 变步长重采样。
//!
//! 输出帧 n 读取中间信号（WSOLA 输出）的位置 Y(n) = Σ_{k<n} p(k)，p 是音高倍数；WSOLA 在中间信号上
//! 以 r/p 的速率消耗原始输入。两步合起来：每个输出帧消耗 r 个源帧、音高乘 p。
//! - 和声混音移调：p = 2^(半音/12)，r 是对拍速度；
//! - 唱机式（不锁调）变速：p = r，WSOLA 速率恒为 1（只重采样，音高跟着速度走）。
//! p ≡ 1 时调用方不经过这里，直接用 WSOLA（速度 1 时与原声逐样本一致）。

use anyhow::Result;

use super::analysis::AnalysisControl;
use super::render;

const HALF_TAPS: usize = 16;
const PHASES: usize = 256;
/// p 最多偏离约 ±15%：1/p ≥ 0.87，截止频率留一点余量防混叠。
const CUTOFF: f64 = 0.86;
const KAISER_BETA: f64 = 7.0;
/// 输出帧 → 中间位置的映射每这么多帧记一个点（之间线性，p 变化很慢）。
pub(super) const TABLE_HOP: usize = 256;

pub(super) struct Pitched {
    /// 输出立体声交错采样。
    pub(super) samples: Vec<f32>,
    /// 每 TABLE_HOP 个输出帧对应的源输入帧（相对输入缓冲 0 点，含小数）。
    positions: Vec<f64>,
}

impl Pitched {
    /// 其它变速器（Signalsmith）按同一位置表约定构造。
    pub(super) fn new(samples: Vec<f32>, positions: Vec<f64>) -> Self {
        Pitched { samples, positions }
    }

    /// 输出帧 `o` 对应的源输入帧位置（含小数）。
    pub(super) fn input_position(&self, o: usize) -> f64 {
        let j = o as f64 / TABLE_HOP as f64;
        let i = (j.floor() as usize).min(self.positions.len().saturating_sub(2));
        let f = j - i as f64;
        let a = self.positions.get(i).copied().unwrap_or(0.0);
        let b = self.positions.get(i + 1).copied().unwrap_or(a);
        a + (b - a) * f
    }
}

/// `rate(o)`：输出帧 o 处每帧消耗的源帧数；`pitch(o)`：音高倍数。两者都应缓慢变化。
/// 2026-10-29 音色不变裁决后拼接不再调用它（移调一律走 Signalsmith 保留共振峰），保留实现备用。
#[allow(dead_code)]
pub(super) fn tempo_pitch(
    input: &[f32],
    out_frames: usize,
    rate: &dyn Fn(usize) -> f64,
    pitch: &dyn Fn(usize) -> f64,
    sr: f64,
    control: &AnalysisControl,
) -> Result<Pitched> {
    // 1) 输出帧 → 中间信号位置（按块中点的 p 预估），用于给 WSOLA 定速率。
    let points = out_frames / TABLE_HOP + 2;
    let mut estimate = Vec::with_capacity(points);
    let mut y = 0.0f64;
    for j in 0..points {
        estimate.push(y);
        y += pitch(j * TABLE_HOP + TABLE_HOP / 2).max(0.25) * TABLE_HOP as f64;
    }
    // 中间帧 m → 输出帧 n（estimate 单调递增）。
    let output_frame_at = |m: f64| -> usize {
        let i = estimate.partition_point(|v| *v <= m).saturating_sub(1).min(points - 2);
        let span = (estimate[i + 1] - estimate[i]).max(1e-9);
        let n = i as f64 * TABLE_HOP as f64 + (m - estimate[i]) / span * TABLE_HOP as f64;
        (n.max(0.0) as usize).min(out_frames.saturating_sub(1))
    };
    let mid_frames = estimate[points - 1].ceil() as usize + HALF_TAPS + TABLE_HOP;
    let wsola_rate = |m: usize| -> f64 {
        let n = output_frame_at(m as f64);
        rate(n) / pitch(n).max(0.25)
    };
    let stretched = render::wsola(input, mid_frames, &wsola_rate, sr, control)?;

    // 2) 变步长带限重采样：输出帧 n 读中间信号的 x(n)，x 按实际 p 逐帧累加。
    let table = sinc_table();
    let mid = &stretched.samples;
    let mid_len = (mid.len() / 2) as i64;
    let taps = HALF_TAPS * 2;
    let half = HALF_TAPS as i64;
    let mut out = vec![0f32; out_frames * 2];
    let mut positions = Vec::with_capacity(points);
    let mut x = 0.0f64;
    for n in 0..out_frames {
        if n % 65_536 == 0 {
            control.check("dj pitch resample")?;
        }
        if n % TABLE_HOP == 0 {
            positions.push(stretched_position(&stretched, x));
        }
        let i0 = x.floor() as i64;
        let phase = (x - i0 as f64) * PHASES as f64;
        let p = (phase.floor() as usize).min(PHASES - 1);
        let w = (phase - p as f64) as f32;
        let row0 = &table[p * taps..(p + 1) * taps];
        let row1 = &table[(p + 1) * taps..(p + 2) * taps];
        let (mut left, mut right) = (0f32, 0f32);
        for k in 0..taps {
            let idx = i0 - half + 1 + k as i64;
            if idx < 0 || idx >= mid_len {
                continue;
            }
            let coef = row0[k] + (row1[k] - row0[k]) * w;
            let j = idx as usize * 2;
            left += mid[j] * coef;
            right += mid[j + 1] * coef;
        }
        out[n * 2] = left;
        out[n * 2 + 1] = right;
        x += pitch(n).max(0.25);
    }
    while positions.len() < points {
        positions.push(stretched_position(&stretched, x));
        x += TABLE_HOP as f64;
    }
    Ok(Pitched { samples: out, positions })
}

fn stretched_position(stretched: &render::Stretched, y: f64) -> f64 {
    let base = y.floor().max(0.0);
    stretched.input_position(base as usize) + (y - base)
}

/// Kaiser 窗 sinc 多相表（与 splice 的定比重采样同一构造，截止频率固定）。
fn sinc_table() -> Vec<f32> {
    let taps = HALF_TAPS * 2;
    let mut table = vec![0f32; (PHASES + 1) * taps];
    let i0_beta = super::splice::bessel_i0(KAISER_BETA);
    for p in 0..=PHASES {
        let frac = p as f64 / PHASES as f64;
        for k in 0..taps {
            let t = (k as f64 - (HALF_TAPS as f64 - 1.0)) - frac;
            let ratio = t / HALF_TAPS as f64;
            let window = if ratio.abs() >= 1.0 {
                0.0
            } else {
                super::splice::bessel_i0(KAISER_BETA * (1.0 - ratio * ratio).sqrt()) / i0_beta
            };
            let x = std::f64::consts::PI * CUTOFF * t;
            let sinc = if x.abs() < 1e-12 { 1.0 } else { x.sin() / x };
            table[p * taps + k] = (CUTOFF * sinc * window) as f32;
        }
    }
    table
}
