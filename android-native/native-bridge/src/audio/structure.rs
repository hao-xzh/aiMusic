//! 结构分析（Android 智能切歌专用）：节拍网格、强拍/小节、乐句与段落边界、
//! 每小节 chroma/响度/低频/人声代理、全曲调性（大小调）、首声/末声与淡入淡出点。
//!
//! 只复用共享解码（`analysis::decode_to_mono`，22050Hz 单声道），不改变 `analysis.rs`
//! 的特征结果。算法：
//!   - 起音包络：1024 点 STFT / hop 256 的对数谱通量，局部均值去趋势后半波整流。
//!   - 速度：起音包络自相关 + 以 120BPM 为中心的对数高斯先验 + 倍周期增强。
//!   - 节拍：Ellis (2007) 动态规划节拍跟踪，峰值抛物线细化到亚帧。
//!   - 强拍：4 个相位里比较“拍点低频起音 + 拍间和声变化”，和弦多在强拍换。
//!   - 段落：小节同步 chroma + 频带能量的自相似矩阵，Foote 棋盘核 novelty 取峰。
//!   - 调性：全曲 chroma 与 Krumhansl-Kessler 大/小调模板的相关。

use anyhow::{anyhow, Result};
use rustfft::{num_complex::Complex32, FftPlanner};
use serde::{Deserialize, Serialize};
use std::path::Path;

use super::analysis::{self, AnalysisControl};

pub const STRUCTURE_VERSION: u32 = 2;

const SR: f32 = analysis::TARGET_SR as f32;
const ONSET_FRAME: usize = 1024;
const ONSET_HOP: usize = 256;
const CHROMA_FRAME: usize = 4096;
const CHROMA_HOP: usize = 1024;
const BEATS_PER_BAR: usize = 4;
const MIN_DURATION_S: f32 = 20.0;
const SOUND_THRESHOLD_DB: f32 = -55.0;
const FADE_DROP_DB: f32 = 6.0;
const MIN_FADE_S: f32 = 1.5;
const NOVELTY_HALF_BARS: usize = 4;
const MIN_SECTION_BARS: usize = 4;
const PHRASE_BARS: usize = 8;
// 人声起音（歌词对齐打分用）：基频与主要共振峰所在频段。
const VOCAL_LO_HZ: f32 = 250.0;
const VOCAL_HI_HZ: f32 = 3500.0;
// 非谱峰处的能量上升多来自鼓/噪声，按比例压低。
const VOCAL_NON_PEAK_WEIGHT: f32 = 0.3;
// u8 量化：z 分数 × 32，覆盖 0..8σ。
const VOCAL_ONSET_SCALE: f32 = 32.0;
const BAND_EDGES_HZ: [f32; 7] = [0.0, 150.0, 400.0, 1000.0, 2500.0, 6000.0, 11025.0];
const KK_MAJOR: [f32; 12] = [6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88];
const KK_MINOR: [f32; 12] = [6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17];

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TrackStructure {
    pub version: u32,
    pub track_id: i64,
    pub duration_s: f32,
    pub bpm: Option<f32>,
    /// 0..1，自相关主峰相对零延迟能量。
    pub bpm_confidence: f32,
    /// 0..1，1 = 拍间隔完全稳定（电子/鼓机），低值 = 自由速度或检测漂移。
    pub tempo_stability: f32,
    /// 拍点时间（秒，源音频坐标）。
    pub beats: Vec<f32>,
    pub beats_per_bar: u32,
    /// 第一个强拍在 `beats` 中的下标（0..beats_per_bar）。
    pub downbeat_phase: u32,
    pub downbeat_confidence: f32,
    /// 小节起点（秒），从第一个强拍开始。
    pub bars: Vec<f32>,
    pub bar_loudness_db: Vec<f32>,
    /// 150Hz 以下能量占比 0..1。
    pub bar_low_energy: Vec<f32>,
    /// 人声频段代理 0..1（歌词时间轴可覆盖）。
    pub bar_vocal: Vec<f32>,
    /// 每小节 12 维音级分布（L2 归一化）。
    pub bar_chroma: Vec<[f32; 12]>,
    pub sections: Vec<Section>,
    /// 乐句起点所在小节下标（段落起点 + 段内每 8 小节）。
    pub phrase_start_bars: Vec<u32>,
    /// 主音 0=C … 11=B。
    pub key: Option<i32>,
    /// "major" | "minor"
    pub key_mode: Option<String>,
    pub key_confidence: f32,
    pub first_sound_s: f32,
    pub last_sound_s: f32,
    pub fade_in_end_s: f32,
    pub fade_out_start_s: Option<f32>,
    /// 人声频段谐波起音强度（每帧 z 分数 × 32 量化为 u8，base64），帧率 [vocal_onset_fps]。
    /// 用来给不同平台的逐字歌词打“和演唱对得多准”的分。
    #[serde(default)]
    pub vocal_onset_fps: f32,
    #[serde(default)]
    pub vocal_onset: String,
    /// 每小节打击感 0..1：拍点位置占低频起音能量的比例 × 拍点起音强度。DJ 用它判断接缝处有没有鼓
    /// （有鼓才允许长融合）。旧缓存没有这个字段 = 未知，不门控。
    #[serde(default)]
    pub bar_percussive: Vec<f32>,
    /// 拍号判定（附加字段，不改小节网格）：3 = 三拍/复合拍（3/4、6/8），4 = 四拍；旧缓存缺省 4。
    #[serde(default = "default_meter")]
    pub meter: u32,
    #[serde(default)]
    pub meter_confidence: f32,
}

fn default_meter() -> u32 {
    4
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Section {
    pub start_bar: u32,
    pub end_bar: u32,
    pub start_s: f32,
    pub end_s: f32,
    pub loudness_db: f32,
    pub vocal: f32,
}

pub fn analyze_structure(
    track_id: i64,
    path: &Path,
    control: &AnalysisControl,
) -> Result<TrackStructure> {
    control.check("structure decode")?;
    let samples = analysis::decode_to_mono(path, control)?;
    let duration_s = samples.len() as f32 / SR;
    if duration_s < MIN_DURATION_S {
        return Err(anyhow!("audio too short for structure analysis: {duration_s:.1}s"));
    }
    let sound = sound_boundaries(&samples, control)?;
    let onset = onset_envelope(&samples, control)?;
    let fps = SR / ONSET_HOP as f32;

    let tempo = estimate_tempo(&onset.full, control)?;
    let mut beats = match tempo {
        Some((period, _)) => track_beats(&onset.full, period, control)?
            .into_iter()
            .map(|frame| frame / fps)
            .filter(|t| *t >= sound.first_sound_s - 0.05 && *t <= sound.last_sound_s)
            .collect::<Vec<f32>>(),
        None => Vec::new(),
    };
    beats.dedup_by(|a, b| (*a - *b).abs() < 0.05);
    let (bpm, tempo_stability) = beat_tempo(&beats);
    let bpm_confidence = tempo.map(|(_, conf)| conf).unwrap_or(0.0);

    let spectra = chroma_frames(&samples, control)?;
    let key = estimate_key(&spectra, sound.first_sound_s, sound.last_sound_s);

    let beat_chroma = interval_chroma(&spectra, &beats, sound.last_sound_s);
    let (downbeat_phase, downbeat_confidence) =
        downbeat_phase(&beats, &beat_chroma, &onset.low, &onset.full, fps);
    let bar_starts: Vec<f32> = beats
        .iter()
        .enumerate()
        .filter(|(i, _)| *i >= downbeat_phase && (*i - downbeat_phase) % BEATS_PER_BAR == 0)
        .map(|(_, t)| *t)
        .collect();
    control.check("structure bars")?;
    let bars = bar_features(&samples, &spectra, &bar_starts, sound.last_sound_s, &onset.low, fps, &beats);
    let (sections, phrase_start_bars) = sections_and_phrases(&bars, &bar_starts, sound.last_sound_s);
    let (meter, meter_confidence) = estimate_meter(&beats, &onset.low, &onset.full, fps);

    Ok(TrackStructure {
        version: STRUCTURE_VERSION,
        track_id,
        duration_s: r3(duration_s),
        bpm: bpm.map(r3),
        bpm_confidence: r3(bpm_confidence),
        tempo_stability: r3(tempo_stability),
        beats: beats.iter().copied().map(r3).collect(),
        beats_per_bar: BEATS_PER_BAR as u32,
        downbeat_phase: downbeat_phase as u32,
        downbeat_confidence: r3(downbeat_confidence),
        bars: bar_starts.iter().copied().map(r3).collect(),
        bar_loudness_db: bars.iter().map(|b| r3(b.loudness_db)).collect(),
        bar_low_energy: bars.iter().map(|b| r3(b.low)).collect(),
        bar_vocal: bars.iter().map(|b| r3(b.vocal)).collect(),
        bar_chroma: bars.iter().map(|b| b.chroma.map(r3)).collect(),
        sections,
        phrase_start_bars,
        key: key.map(|(tonic, _, _)| tonic),
        key_mode: key.map(|(_, minor, _)| if minor { "minor" } else { "major" }.to_string()),
        key_confidence: key.map(|(_, _, conf)| r3(conf)).unwrap_or(0.0),
        first_sound_s: r3(sound.first_sound_s),
        last_sound_s: r3(sound.last_sound_s),
        fade_in_end_s: r3(sound.fade_in_end_s),
        fade_out_start_s: sound.fade_out_start_s.map(r3),
        vocal_onset_fps: fps,
        vocal_onset: encode_vocal_onset(&onset.vocal),
        bar_percussive: bars.iter().map(|b| r3(b.percussive)).collect(),
        meter,
        meter_confidence: r3(meter_confidence),
    })
}

// ---------- 首声 / 末声 / 淡入淡出 ----------

struct SoundBoundaries {
    first_sound_s: f32,
    last_sound_s: f32,
    fade_in_end_s: f32,
    fade_out_start_s: Option<f32>,
}

fn sound_boundaries(samples: &[f32], control: &AnalysisControl) -> Result<SoundBoundaries> {
    let frame = (SR * 0.05) as usize;
    let frames = samples.len() / frame;
    let mut db = Vec::with_capacity(frames);
    for i in 0..frames {
        if i % 512 == 0 {
            control.check("structure sound boundaries")?;
        }
        db.push(rms_db(&samples[i * frame..(i + 1) * frame]));
    }
    let frame_s = frame as f32 / SR;
    let first = db.iter().position(|v| *v > SOUND_THRESHOLD_DB).unwrap_or(0);
    let last = db.iter().rposition(|v| *v > SOUND_THRESHOLD_DB).unwrap_or(frames.saturating_sub(1));
    let first_sound_s = first as f32 * frame_s;
    let last_sound_s = ((last + 1) as f32 * frame_s).max(first_sound_s);

    // 0.5s 窗口响度，与中段 60% 的中位数比较，判断淡入结束与淡出开始。
    let window = 10usize;
    let windows: Vec<f32> = db
        .chunks(window)
        .map(|chunk| {
            let power: f32 = chunk.iter().map(|d| 10f32.powf(d / 10.0)).sum::<f32>() / chunk.len() as f32;
            10.0 * power.max(1e-12).log10()
        })
        .collect();
    let window_s = frame_s * window as f32;
    let first_w = (first_sound_s / window_s) as usize;
    let last_w = ((last_sound_s / window_s) as usize).min(windows.len().saturating_sub(1));
    let span = last_w.saturating_sub(first_w);
    let mid: Vec<f32> = if span >= 10 {
        windows[first_w + span / 5..last_w - span / 5].to_vec()
    } else {
        windows.clone()
    };
    let reference = median(&mid);
    let floor = reference - FADE_DROP_DB;
    let fade_in_end_s = (first_w..=last_w)
        .find(|i| windows[*i] >= floor)
        .map(|i| i as f32 * window_s)
        .unwrap_or(first_sound_s)
        .max(first_sound_s);
    let fade_out_start_s = (first_w..=last_w)
        .rev()
        .find(|i| windows[*i] >= floor)
        .map(|i| (i + 1) as f32 * window_s)
        .filter(|t| last_sound_s - *t >= MIN_FADE_S);
    Ok(SoundBoundaries {
        first_sound_s,
        last_sound_s,
        fade_in_end_s,
        fade_out_start_s,
    })
}

// ---------- 起音包络 ----------

struct OnsetEnvelope {
    full: Vec<f32>,
    low: Vec<f32>,
    vocal: Vec<f32>,
}

fn onset_envelope(samples: &[f32], control: &AnalysisControl) -> Result<OnsetEnvelope> {
    let frames = samples.len() / ONSET_HOP;
    let window = hann(ONSET_FRAME);
    let mut planner = FftPlanner::<f32>::new();
    let fft = planner.plan_fft_forward(ONSET_FRAME);
    let mut buf = vec![Complex32::new(0.0, 0.0); ONSET_FRAME];
    let mut scratch = vec![Complex32::new(0.0, 0.0); fft.get_inplace_scratch_len()];
    let bins = ONSET_FRAME / 2 + 1;
    let bin_hz = SR / ONSET_FRAME as f32;
    let low_bins = (150.0 / bin_hz).ceil() as usize;
    let vocal_lo = ((VOCAL_LO_HZ / bin_hz).floor() as usize).max(1);
    let vocal_hi = ((VOCAL_HI_HZ / bin_hz).ceil() as usize).min(bins - 2);
    let mut prev = vec![0f32; bins];
    let mut cur = vec![0f32; bins];
    let mut full = Vec::with_capacity(frames);
    let mut low = Vec::with_capacity(frames);
    let mut vocal = Vec::with_capacity(frames);
    for t in 0..frames {
        if t % 256 == 0 {
            control.check("structure onset")?;
        }
        fill_centered(&mut buf, samples, t * ONSET_HOP, &window);
        fft.process_with_scratch(&mut buf, &mut scratch);
        let mut flux = 0f32;
        let mut low_flux = 0f32;
        for k in 1..bins {
            let v = (1.0 + 100.0 * buf[k].norm()).ln();
            cur[k] = v;
            let d = v - prev[k];
            if d > 0.0 {
                flux += d;
                if k <= low_bins {
                    low_flux += d;
                }
            }
        }
        // 人声起音：与上一帧相邻三个频点的最大值比较（抗颤音），新出现的谐波峰权重更高。
        let mut vocal_flux = 0f32;
        for k in vocal_lo..=vocal_hi {
            let reference = prev[k - 1].max(prev[k]).max(prev[k + 1]);
            let d = cur[k] - reference;
            if d > 0.0 {
                let peak = cur[k] >= cur[k - 1] && cur[k] >= cur[k + 1];
                vocal_flux += if peak { d } else { d * VOCAL_NON_PEAK_WEIGHT };
            }
        }
        std::mem::swap(&mut prev, &mut cur);
        if t == 0 {
            flux = 0.0;
            low_flux = 0.0;
            vocal_flux = 0.0;
        }
        full.push(flux);
        low.push(low_flux);
        vocal.push(vocal_flux);
    }
    let fps = SR / ONSET_HOP as f32;
    Ok(OnsetEnvelope {
        full: detrend_onset(&full, fps),
        low: detrend_onset(&low, fps),
        vocal: detrend_onset(&vocal, fps),
    })
}

fn encode_vocal_onset(values: &[f32]) -> String {
    use base64::Engine as _;
    let bytes: Vec<u8> = values
        .iter()
        .map(|v| (v * VOCAL_ONSET_SCALE).round().clamp(0.0, 255.0) as u8)
        .collect();
    base64::engine::general_purpose::STANDARD.encode(bytes)
}

/// 减去 ~0.5s 局部均值、半波整流后按标准差归一。
fn detrend_onset(raw: &[f32], fps: f32) -> Vec<f32> {
    let half = ((fps * 0.25) as usize).max(1);
    let mut prefix = vec![0f64; raw.len() + 1];
    for (i, v) in raw.iter().enumerate() {
        prefix[i + 1] = prefix[i] + *v as f64;
    }
    let mut out: Vec<f32> = (0..raw.len())
        .map(|i| {
            let a = i.saturating_sub(half);
            let b = (i + half + 1).min(raw.len());
            let mean = ((prefix[b] - prefix[a]) / (b - a) as f64) as f32;
            (raw[i] - mean).max(0.0)
        })
        .collect();
    let n = out.len().max(1) as f32;
    let mean = out.iter().sum::<f32>() / n;
    let var = out.iter().map(|v| (v - mean) * (v - mean)).sum::<f32>() / n;
    let std = var.sqrt();
    if std > 1e-9 {
        for v in out.iter_mut() {
            *v /= std;
        }
    }
    out
}

// ---------- 速度与节拍 ----------

/// 返回 (拍周期帧数, 置信度)。
fn estimate_tempo(onset: &[f32], control: &AnalysisControl) -> Result<Option<(f32, f32)>> {
    let fps = SR / ONSET_HOP as f32;
    let min_lag = (fps * 60.0 / 200.0).floor() as usize;
    let max_lag = (fps * 60.0 / 55.0).ceil() as usize;
    let n = onset.len();
    if n < max_lag * 4 {
        return Ok(None);
    }
    let r0 = onset.iter().map(|v| v * v).sum::<f32>() / n as f32;
    if r0 <= 1e-9 {
        return Ok(None);
    }
    let longest = (max_lag * 2).min(n / 2);
    let mut r = vec![0f32; longest + 1];
    for lag in min_lag..=longest {
        if lag % 16 == 0 {
            control.check("structure tempo")?;
        }
        let mut sum = 0f32;
        for t in 0..(n - lag) {
            sum += onset[t] * onset[t + lag];
        }
        r[lag] = sum / (n - lag) as f32;
    }
    let score = |lag: usize| -> f32 {
        let bpm = 60.0 * fps / lag as f32;
        let prior = (-0.5 * ((bpm / 120.0).log2() / 1.0).powi(2)).exp();
        let doubled = if lag * 2 <= longest { 0.5 * r[lag * 2] } else { 0.0 };
        (r[lag] + doubled) * prior
    };
    let best = (min_lag..=max_lag)
        .max_by(|a, b| score(*a).partial_cmp(&score(*b)).unwrap_or(std::cmp::Ordering::Equal))
        .ok_or_else(|| anyhow!("no tempo lag"))?;
    let refined = if best > min_lag && best < max_lag {
        let (a, b, c) = (score(best - 1), score(best), score(best + 1));
        let denom = a - 2.0 * b + c;
        if denom.abs() > 1e-12 {
            best as f32 + (0.5 * (a - c) / denom).clamp(-0.5, 0.5)
        } else {
            best as f32
        }
    } else {
        best as f32
    };
    let confidence = (r[best] / r0).clamp(0.0, 1.0);
    Ok(Some((refined, confidence)))
}

/// Ellis 动态规划节拍跟踪，返回亚帧精度的拍点帧号。
fn track_beats(onset: &[f32], period: f32, control: &AnalysisControl) -> Result<Vec<f32>> {
    const TIGHTNESS: f32 = 100.0;
    let n = onset.len();
    let lo = ((period * 0.5).round() as usize).max(1);
    let hi = ((period * 2.0).round() as usize).max(lo + 1);
    let penalty: Vec<f32> = (lo..=hi)
        .map(|d| -TIGHTNESS * (d as f32 / period).ln().powi(2))
        .collect();
    let mut cumulative = vec![0f32; n];
    let mut backlink = vec![usize::MAX; n];
    for t in 0..n {
        if t % 2048 == 0 {
            control.check("structure beat tracking")?;
        }
        let mut best = f32::NEG_INFINITY;
        let mut arg = usize::MAX;
        for (i, d) in (lo..=hi).enumerate() {
            if d > t {
                break;
            }
            let v = cumulative[t - d] + penalty[i];
            if v > best {
                best = v;
                arg = t - d;
            }
        }
        if arg != usize::MAX && best > 0.0 {
            cumulative[t] = onset[t] + best;
            backlink[t] = arg;
        } else {
            cumulative[t] = onset[t];
        }
    }
    let tail_start = n.saturating_sub(hi);
    let Some(mut t) = (tail_start..n)
        .max_by(|a, b| cumulative[*a].partial_cmp(&cumulative[*b]).unwrap_or(std::cmp::Ordering::Equal))
    else {
        return Ok(Vec::new());
    };
    let mut frames = vec![t];
    while backlink[t] != usize::MAX {
        t = backlink[t];
        frames.push(t);
    }
    frames.reverse();
    Ok(frames.into_iter().map(|f| refine_peak(onset, f)).collect())
}

/// 在 ±2 帧内找起音峰并做抛物线插值，拍点精度从 11.6ms 提升到亚帧。
fn refine_peak(onset: &[f32], frame: usize) -> f32 {
    let a = frame.saturating_sub(2);
    let b = (frame + 2).min(onset.len().saturating_sub(1));
    let peak = (a..=b)
        .max_by(|x, y| onset[*x].partial_cmp(&onset[*y]).unwrap_or(std::cmp::Ordering::Equal))
        .unwrap_or(frame);
    if peak == 0 || peak + 1 >= onset.len() || onset[peak] <= 0.0 {
        return frame as f32;
    }
    let (l, c, r) = (onset[peak - 1], onset[peak], onset[peak + 1]);
    let denom = l - 2.0 * c + r;
    let offset = if denom.abs() > 1e-9 { (0.5 * (l - r) / denom).clamp(-0.5, 0.5) } else { 0.0 };
    peak as f32 + offset
}

/// 由拍点间隔求 BPM（中位数）与稳定度。
fn beat_tempo(beats: &[f32]) -> (Option<f32>, f32) {
    if beats.len() < 8 {
        return (None, 0.0);
    }
    let intervals: Vec<f32> = beats.windows(2).map(|w| w[1] - w[0]).collect();
    let med = median(&intervals);
    if med <= 0.0 {
        return (None, 0.0);
    }
    let mad = median(&intervals.iter().map(|v| (v - med).abs()).collect::<Vec<_>>());
    let stability = (1.0 - mad / med * 8.0).clamp(0.0, 1.0);
    (Some(60.0 / med), stability)
}

// ---------- 频谱帧：chroma 与频带能量 ----------

struct SpectralFrames {
    chroma: Vec<[f32; 12]>,
    bands: Vec<[f32; 6]>,
    total: Vec<f32>,
    low: Vec<f32>,
    vocal: Vec<f32>,
}

fn chroma_frames(samples: &[f32], control: &AnalysisControl) -> Result<SpectralFrames> {
    let frames = samples.len() / CHROMA_HOP;
    let window = hann(CHROMA_FRAME);
    let mut planner = FftPlanner::<f32>::new();
    let fft = planner.plan_fft_forward(CHROMA_FRAME);
    let mut buf = vec![Complex32::new(0.0, 0.0); CHROMA_FRAME];
    let mut scratch = vec![Complex32::new(0.0, 0.0); fft.get_inplace_scratch_len()];
    let bins = CHROMA_FRAME / 2 + 1;
    let bin_hz = SR / CHROMA_FRAME as f32;
    // 预计算：每个频点的音级与权重（低频基音更可信）、所属频带。
    let pitch: Vec<Option<(usize, f32)>> = (0..bins)
        .map(|k| {
            let hz = k as f32 * bin_hz;
            if !(55.0..=5000.0).contains(&hz) {
                return None;
            }
            let midi = 69.0 + 12.0 * (hz / 440.0).log2();
            let pc = (midi.round() as i32).rem_euclid(12) as usize;
            Some((pc, 1.0 / (1.0 + hz / 1600.0)))
        })
        .collect();
    let band_of: Vec<usize> = (0..bins)
        .map(|k| {
            let hz = k as f32 * bin_hz;
            BAND_EDGES_HZ.windows(2).position(|w| hz >= w[0] && hz < w[1]).unwrap_or(5)
        })
        .collect();
    let mut out = SpectralFrames {
        chroma: Vec::with_capacity(frames),
        bands: Vec::with_capacity(frames),
        total: Vec::with_capacity(frames),
        low: Vec::with_capacity(frames),
        vocal: Vec::with_capacity(frames),
    };
    for t in 0..frames {
        if t % 64 == 0 {
            control.check("structure chroma")?;
        }
        fill_centered(&mut buf, samples, t * CHROMA_HOP, &window);
        fft.process_with_scratch(&mut buf, &mut scratch);
        let mut chroma = [0f32; 12];
        let mut bands = [0f32; 6];
        let (mut total, mut low, mut vocal) = (0f32, 0f32, 0f32);
        for k in 1..bins {
            let mag = buf[k].norm();
            let power = mag * mag;
            let hz = k as f32 * bin_hz;
            total += power;
            if hz < 150.0 {
                low += power;
            }
            if (300.0..3400.0).contains(&hz) {
                vocal += power;
            }
            bands[band_of[k]] += power;
            if let Some((pc, weight)) = pitch[k] {
                chroma[pc] += mag * weight;
            }
        }
        out.chroma.push(chroma);
        out.bands.push(bands);
        out.total.push(total);
        out.low.push(low);
        out.vocal.push(vocal);
    }
    Ok(out)
}

fn frame_range(start_s: f32, end_s: f32, frames: usize) -> std::ops::Range<usize> {
    let fps = SR / CHROMA_HOP as f32;
    let a = ((start_s * fps).floor().max(0.0) as usize).min(frames);
    let b = ((end_s * fps).ceil().max(0.0) as usize).clamp(a, frames);
    a..b
}

/// 拍间平均 chroma（L2 归一），用于强拍判断。
fn interval_chroma(spectra: &SpectralFrames, beats: &[f32], end_s: f32) -> Vec<[f32; 12]> {
    beats
        .iter()
        .enumerate()
        .map(|(i, start)| {
            let end = beats.get(i + 1).copied().unwrap_or(end_s);
            let mut acc = [0f32; 12];
            for f in frame_range(*start, end, spectra.chroma.len()) {
                for (pc, v) in spectra.chroma[f].iter().enumerate() {
                    acc[pc] += v;
                }
            }
            l2_normalize(acc)
        })
        .collect()
}

/// 4 个相位里，强拍上应同时有更强的低频起音、更大的和声变化和更重的全频重音。
///
/// 流行歌 1、3 拍常常一样响，全曲只比一次时“第 1 拍 vs 第 3 拍”的差距很小，置信度会塌到接近 0。
/// 改为每 8 小节一窗投票（窗口重叠一半），再与全曲打分合并；置信度取“各窗与最终相位一致的比例”
/// 与全曲领先幅度的较大者——拍子本身可靠、只是半小节有歧义时，不再把整首判成不可对拍。
fn downbeat_phase(
    beats: &[f32],
    beat_chroma: &[[f32; 12]],
    low_onset: &[f32],
    full_onset: &[f32],
    fps: f32,
) -> (usize, f32) {
    if beats.len() < BEATS_PER_BAR * 4 {
        return (0, 0.0);
    }
    let peak_at = |envelope: &[f32], t: f32| -> f32 {
        let f = (t * fps).round() as isize;
        (f - 2..=f + 2)
            .filter(|i| *i >= 0 && (*i as usize) < envelope.len())
            .map(|i| envelope[i as usize])
            .fold(0.0, f32::max)
    };
    let low: Vec<f32> = beats.iter().map(|t| peak_at(low_onset, *t)).collect();
    let accent: Vec<f32> = beats.iter().map(|t| peak_at(full_onset, *t)).collect();
    let harm: Vec<f32> = (0..beats.len())
        .map(|i| if i == 0 { 0.0 } else { 1.0 - dot(&beat_chroma[i - 1], &beat_chroma[i]) })
        .collect();
    let scores = |from: usize, to: usize| -> Vec<f32> {
        let mut low_scores = [0f32; BEATS_PER_BAR];
        let mut harm_scores = [0f32; BEATS_PER_BAR];
        let mut accent_scores = [0f32; BEATS_PER_BAR];
        let mut counts = [0f32; BEATS_PER_BAR];
        for i in from.max(1)..to.min(beats.len()) {
            let phase = i % BEATS_PER_BAR;
            low_scores[phase] += low[i];
            harm_scores[phase] += harm[i];
            accent_scores[phase] += accent[i];
            counts[phase] += 1.0;
        }
        for p in 0..BEATS_PER_BAR {
            let c = counts[p].max(1.0);
            low_scores[p] /= c;
            harm_scores[p] /= c;
            accent_scores[p] /= c;
        }
        let (low_z, harm_z, accent_z) = (zscore(&low_scores), zscore(&harm_scores), zscore(&accent_scores));
        (0..BEATS_PER_BAR).map(|p| low_z[p] + harm_z[p] + 0.5 * accent_z[p]).collect()
    };
    let argmax = |values: &[f32]| -> usize {
        (0..values.len())
            .max_by(|a, b| values[*a].partial_cmp(&values[*b]).unwrap_or(std::cmp::Ordering::Equal))
            .unwrap_or(0)
    };
    let global = scores(1, beats.len());
    let window = BEATS_PER_BAR * 8;
    let mut votes = [0f32; BEATS_PER_BAR];
    let mut window_bests = Vec::new();
    let mut start = 0;
    while start + window <= beats.len() {
        let local = scores(start, start + window);
        let best = argmax(&local);
        let mut sorted = local.clone();
        sorted.sort_by(|a, b| b.partial_cmp(a).unwrap_or(std::cmp::Ordering::Equal));
        votes[best] += 1.0 + (sorted[0] - sorted[1]).clamp(0.0, 2.0);
        window_bests.push(best);
        start += window / 2;
    }
    let windows = window_bests.len();
    let combined: Vec<f32> = (0..BEATS_PER_BAR)
        .map(|p| global[p] + if windows >= 2 { 2.0 * votes[p] / windows as f32 } else { 0.0 })
        .collect();
    let best = argmax(&combined);
    let mut order: Vec<usize> = (0..BEATS_PER_BAR).collect();
    order.sort_by(|a, b| combined[*b].partial_cmp(&combined[*a]).unwrap_or(std::cmp::Ordering::Equal));
    let margin = combined[best] - combined[order[1]];
    let spread = combined.iter().fold(f32::NEG_INFINITY, |m, v| m.max(*v))
        - combined.iter().fold(f32::INFINITY, |m, v| m.min(*v));
    let margin_confidence = if spread > 1e-6 { (margin / spread).clamp(0.0, 1.0) } else { 0.0 };
    let agreement = if windows >= 2 {
        window_bests.iter().filter(|p| **p == best).count() as f32 / windows as f32
    } else {
        0.0
    };
    (best, margin_confidence.max(agreement))
}

/// 拍号判定（只作附加字段，小节网格仍按 4 拍）：按 3 拍和 4 拍（含 2 拍）分组比较“强拍对比度”，
/// 三拍分组明显更强才判为 3。置信度 = 两种分组对比度的相对差。
fn estimate_meter(beats: &[f32], low_onset: &[f32], full_onset: &[f32], fps: f32) -> (u32, f32) {
    if beats.len() < 24 {
        return (4, 0.0);
    }
    let peak_at = |envelope: &[f32], t: f32| -> f32 {
        let f = (t * fps).round() as isize;
        (f - 2..=f + 2)
            .filter(|i| *i >= 0 && (*i as usize) < envelope.len())
            .map(|i| envelope[i as usize])
            .fold(0.0, f32::max)
    };
    let strength: Vec<f32> = beats.iter().map(|t| peak_at(low_onset, *t) + 0.5 * peak_at(full_onset, *t)).collect();
    let contrast = |period: usize| -> f32 {
        let mut sums = vec![0f32; period];
        let mut counts = vec![0f32; period];
        for (i, v) in strength.iter().enumerate() {
            sums[i % period] += v;
            counts[i % period] += 1.0;
        }
        let means: Vec<f32> = (0..period).map(|p| sums[p] / counts[p].max(1.0)).collect();
        let mean = means.iter().sum::<f32>() / period as f32;
        let max = means.iter().copied().fold(f32::MIN, f32::max);
        if mean.abs() < 1e-6 {
            0.0
        } else {
            (max - mean) / mean.abs()
        }
    };
    let c3 = contrast(3);
    let c4 = contrast(4).max(contrast(2));
    let meter = if c3 > 1.3 * c4 && c3 > 0.15 { 3 } else { 4 };
    let confidence = ((c3 - c4).abs() / (c3 + c4).max(1e-6)).clamp(0.0, 1.0);
    (meter, confidence)
}

// ---------- 小节特征、段落、乐句 ----------

struct BarFeatures {
    loudness_db: f32,
    low: f32,
    vocal: f32,
    chroma: [f32; 12],
    timbre: [f32; 6],
    percussive: f32,
}

/// 一小节的打击感 0..1：拍点 ±2 帧内的低频起音占整小节低频起音能量的比例（随机分布约 0.12–0.15，
/// 鼓点锁拍时 0.5 以上）× 拍点起音的平均峰值强度（σ 单位，1.5σ 以上算结实）。
fn bar_percussive(low_onset: &[f32], fps: f32, start: f32, end: f32, beats: &[f32]) -> f32 {
    let a = ((start * fps) as usize).min(low_onset.len());
    let b = ((end * fps) as usize).clamp(a, low_onset.len());
    if b <= a + 8 {
        return 0.0;
    }
    let total: f32 = low_onset[a..b].iter().sum();
    if total <= 1e-6 {
        return 0.0;
    }
    let (mut peak_sum, mut peak_max_sum, mut n) = (0f32, 0f32, 0usize);
    for t in beats.iter().filter(|t| **t >= start && **t < end) {
        let f = (t * fps).round() as isize;
        let lo = (f - 2).max(a as isize) as usize;
        let hi = ((f + 2).max(0) as usize).min(b - 1);
        if lo > hi {
            continue;
        }
        peak_sum += low_onset[lo..=hi].iter().sum::<f32>();
        peak_max_sum += low_onset[lo..=hi].iter().copied().fold(0.0, f32::max);
        n += 1;
    }
    if n == 0 {
        return 0.0;
    }
    let regular = ((peak_sum / total - 0.15) / 0.45).clamp(0.0, 1.0);
    let strong = (peak_max_sum / n as f32 / 1.5).clamp(0.0, 1.0);
    regular * strong
}

fn bar_features(
    samples: &[f32],
    spectra: &SpectralFrames,
    bars: &[f32],
    end_s: f32,
    low_onset: &[f32],
    fps: f32,
    beats: &[f32],
) -> Vec<BarFeatures> {
    let mut out: Vec<BarFeatures> = bars
        .iter()
        .enumerate()
        .map(|(i, start)| {
            let end = bars.get(i + 1).copied().unwrap_or(end_s).max(*start + 0.05);
            let a = ((start * SR) as usize).min(samples.len());
            let b = ((end * SR) as usize).clamp(a, samples.len());
            let loudness_db = rms_db(&samples[a..b]);
            let percussive = bar_percussive(low_onset, fps, *start, end, beats);
            let mut chroma = [0f32; 12];
            let mut timbre = [0f32; 6];
            let (mut total, mut low, mut vocal) = (0f32, 0f32, 0f32);
            for f in frame_range(*start, end, spectra.chroma.len()) {
                for pc in 0..12 {
                    chroma[pc] += spectra.chroma[f][pc];
                }
                for band in 0..6 {
                    timbre[band] += spectra.bands[f][band];
                }
                total += spectra.total[f];
                low += spectra.low[f];
                vocal += spectra.vocal[f];
            }
            let total = total.max(1e-12);
            let low_ratio = (low / total).sqrt();
            let vocal_ratio = (vocal / total).sqrt();
            BarFeatures {
                loudness_db,
                low: (low / total).clamp(0.0, 1.0),
                vocal: (vocal_ratio * 1.4 - low_ratio * 0.6 - 0.12).clamp(0.0, 1.0),
                chroma: l2_normalize(chroma),
                timbre: timbre.map(|v| (v.max(1e-12)).ln()),
                percussive,
            }
        })
        .collect();
    // 人声代理逐小节中值平滑，压掉单小节误检。
    let vocal: Vec<f32> = out.iter().map(|b| b.vocal).collect();
    for (i, bar) in out.iter_mut().enumerate() {
        let a = i.saturating_sub(1);
        let b = (i + 2).min(vocal.len());
        bar.vocal = median(&vocal[a..b]);
    }
    out
}

fn sections_and_phrases(bars: &[BarFeatures], bar_starts: &[f32], end_s: f32) -> (Vec<Section>, Vec<u32>) {
    let n = bars.len();
    if n == 0 {
        return (Vec::new(), Vec::new());
    }
    // 小节向量 = chroma(12) + z 归一的频带能量(6)×0.5，再 L2 归一；自相似 = 余弦。
    let mut timbre_mean = [0f32; 6];
    let mut timbre_std = [0f32; 6];
    for band in 0..6 {
        let values: Vec<f32> = bars.iter().map(|b| b.timbre[band]).collect();
        let mean = values.iter().sum::<f32>() / n as f32;
        let var = values.iter().map(|v| (v - mean) * (v - mean)).sum::<f32>() / n as f32;
        timbre_mean[band] = mean;
        timbre_std[band] = var.sqrt().max(1e-6);
    }
    let vectors: Vec<Vec<f32>> = bars
        .iter()
        .map(|b| {
            let mut v: Vec<f32> = b.chroma.to_vec();
            for band in 0..6 {
                v.push(0.5 * (b.timbre[band] - timbre_mean[band]) / timbre_std[band]);
            }
            let norm = v.iter().map(|x| x * x).sum::<f32>().sqrt().max(1e-9);
            v.iter().map(|x| x / norm).collect()
        })
        .collect();
    let sim = |i: usize, j: usize| -> f32 { vectors[i].iter().zip(&vectors[j]).map(|(a, b)| a * b).sum() };

    let k = NOVELTY_HALF_BARS;
    let mut novelty = vec![0f32; n];
    if n > 2 * k {
        for i in k..(n - k) {
            let mut score = 0f32;
            for di in 0..(2 * k) {
                for dj in 0..(2 * k) {
                    let a = i - k + di;
                    let b = i - k + dj;
                    let same_side = (di < k) == (dj < k);
                    let taper = gauss(di as f32 - k as f32 + 0.5, k as f32 / 2.0)
                        * gauss(dj as f32 - k as f32 + 0.5, k as f32 / 2.0);
                    score += if same_side { sim(a, b) } else { -sim(a, b) } * taper;
                }
            }
            novelty[i] = score.max(0.0);
        }
    }
    let mean = novelty.iter().sum::<f32>() / n as f32;
    let std = (novelty.iter().map(|v| (v - mean) * (v - mean)).sum::<f32>() / n as f32).sqrt();
    let threshold = mean + 0.6 * std;
    let mut peaks: Vec<usize> = Vec::new();
    for i in 1..n.saturating_sub(1) {
        let local_max = (i.saturating_sub(2)..=(i + 2).min(n - 1)).all(|j| novelty[j] <= novelty[i]);
        if !local_max || novelty[i] <= threshold || novelty[i] <= 0.0 {
            continue;
        }
        // 段落起点吸附到 4 小节网格（流行歌乐句以 4/8 小节为单位）。
        let snapped = if i % 4 == 1 { i - 1 } else if i % 4 == 3 { i + 1 } else { i };
        if snapped < MIN_SECTION_BARS || snapped + MIN_SECTION_BARS > n {
            continue;
        }
        if peaks.last().map_or(true, |last| snapped >= last + MIN_SECTION_BARS) {
            peaks.push(snapped);
        }
    }
    let mut boundaries = vec![0usize];
    boundaries.extend(peaks);
    boundaries.push(n);
    let bar_end = |bar: usize| -> f32 { bar_starts.get(bar).copied().unwrap_or(end_s) };
    let mut sections = Vec::new();
    let mut phrases: Vec<u32> = Vec::new();
    for w in boundaries.windows(2) {
        let (start, end) = (w[0], w[1]);
        if end <= start {
            continue;
        }
        let slice = &bars[start..end];
        let power = slice.iter().map(|b| 10f32.powf(b.loudness_db / 10.0)).sum::<f32>() / slice.len() as f32;
        sections.push(Section {
            start_bar: start as u32,
            end_bar: end as u32,
            start_s: r3(bar_starts[start]),
            end_s: r3(bar_end(end)),
            loudness_db: r3(10.0 * power.max(1e-12).log10()),
            vocal: r3(slice.iter().map(|b| b.vocal).sum::<f32>() / slice.len() as f32),
        });
        let mut bar = start;
        while bar + 2 < end || bar == start {
            phrases.push(bar as u32);
            bar += PHRASE_BARS;
            if bar >= end {
                break;
            }
        }
    }
    (sections, phrases)
}

// ---------- 调性 ----------

/// 返回 (主音, 是否小调, 置信度)。
fn estimate_key(spectra: &SpectralFrames, start_s: f32, end_s: f32) -> Option<(i32, bool, f32)> {
    let mut chroma = [0f32; 12];
    for f in frame_range(start_s, end_s, spectra.chroma.len()) {
        let weight = spectra.total[f].sqrt();
        let frame = l2_normalize(spectra.chroma[f]);
        for pc in 0..12 {
            chroma[pc] += frame[pc] * weight;
        }
    }
    if chroma.iter().sum::<f32>() <= 1e-9 {
        return None;
    }
    let mut scores: Vec<(i32, bool, f32)> = Vec::with_capacity(24);
    for tonic in 0..12 {
        for minor in [false, true] {
            let profile = if minor { &KK_MINOR } else { &KK_MAJOR };
            let rotated: [f32; 12] = std::array::from_fn(|pc| profile[(pc + 12 - tonic) % 12]);
            scores.push((tonic as i32, minor, pearson(&chroma, &rotated)));
        }
    }
    scores.sort_by(|a, b| b.2.partial_cmp(&a.2).unwrap_or(std::cmp::Ordering::Equal));
    let (tonic, minor, best) = scores[0];
    let confidence = (best - scores[1].2).max(0.0);
    (best > 0.2).then_some((tonic, minor, confidence))
}

// ---------- 小工具 ----------

fn fill_centered(buf: &mut [Complex32], samples: &[f32], center: usize, window: &[f32]) {
    let size = buf.len();
    let start = center as isize - (size / 2) as isize;
    for (i, slot) in buf.iter_mut().enumerate() {
        let idx = start + i as isize;
        let s = if idx >= 0 && (idx as usize) < samples.len() {
            samples[idx as usize]
        } else {
            0.0
        };
        *slot = Complex32::new(s * window[i], 0.0);
    }
}

fn hann(size: usize) -> Vec<f32> {
    (0..size)
        .map(|i| 0.5 - 0.5 * (std::f32::consts::TAU * i as f32 / size as f32).cos())
        .collect()
}

fn rms_db(samples: &[f32]) -> f32 {
    if samples.is_empty() {
        return -120.0;
    }
    let power = samples.iter().map(|s| (*s as f64) * (*s as f64)).sum::<f64>() / samples.len() as f64;
    (10.0 * power.max(1e-12).log10()) as f32
}

fn l2_normalize(v: [f32; 12]) -> [f32; 12] {
    let norm = v.iter().map(|x| x * x).sum::<f32>().sqrt();
    if norm <= 1e-9 {
        return [0.0; 12];
    }
    v.map(|x| x / norm)
}

fn dot(a: &[f32; 12], b: &[f32; 12]) -> f32 {
    a.iter().zip(b).map(|(x, y)| x * y).sum()
}

fn pearson(a: &[f32; 12], b: &[f32; 12]) -> f32 {
    let ma = a.iter().sum::<f32>() / 12.0;
    let mb = b.iter().sum::<f32>() / 12.0;
    let (mut num, mut da, mut db) = (0f32, 0f32, 0f32);
    for i in 0..12 {
        num += (a[i] - ma) * (b[i] - mb);
        da += (a[i] - ma) * (a[i] - ma);
        db += (b[i] - mb) * (b[i] - mb);
    }
    if da <= 1e-12 || db <= 1e-12 {
        0.0
    } else {
        num / (da.sqrt() * db.sqrt())
    }
}

fn zscore(values: &[f32]) -> Vec<f32> {
    let n = values.len().max(1) as f32;
    let mean = values.iter().sum::<f32>() / n;
    let std = (values.iter().map(|v| (v - mean) * (v - mean)).sum::<f32>() / n).sqrt();
    values
        .iter()
        .map(|v| if std > 1e-9 { (v - mean) / std } else { 0.0 })
        .collect()
}

fn gauss(x: f32, sigma: f32) -> f32 {
    (-0.5 * (x / sigma).powi(2)).exp()
}

fn median(values: &[f32]) -> f32 {
    if values.is_empty() {
        return 0.0;
    }
    let mut sorted = values.to_vec();
    sorted.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
    sorted[sorted.len() / 2]
}

fn r3(v: f32) -> f32 {
    (v * 1000.0).round() / 1000.0
}
