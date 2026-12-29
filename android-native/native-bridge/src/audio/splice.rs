//! 单播放器无缝拼接（splice）渲染。
//!
//! 产物 R_B = [重叠段：A 从帧对齐的切点起 × B 从入点 b0 起，变速/效果/响度都烘焙进去，
//!            末尾 2s 尾段把效果链平滑交回 B 原声] + [B 余下部分原声 × 响度增益，写到结尾]。
//! 前缀模式只写重叠、回归和尾段，返回接续 B 原曲所需的源时间。
//! 主播放器让 A 条目在切点结束、gapless 前进到这个本地 WAV 条目：全程只有一个播放器、一条
//! AudioTrack，没有“同一内容在两个播放器之间交接”。
//!
//! 坐标约定：
//! - A 用原始（不做 gapless 裁剪）包时间戳。ExoPlayer 尾裁剪保留所有 timeUs < endUs 的整帧，
//!   所以把 endUs 放在切点前一帧的中点，A 最后一个可闻样本正好是切点帧边界之前；渲染从同一
//!   帧边界接上，接缝样本级。
//! - B 用 gapless 时间（与主播放器正常播放 B、歌词/结构分析的坐标一致）。
//! - 输出采样率 = A 的采样率；B 不同则重采样，保证 AudioTrack 复用、接缝处不重建音轨。
//!   高解析度同样如此：A 是 88.2k 时 R_B 就是 88.2k（低采样率的 B 升上去），A 是 44.1k 时高解析度的 B 降下来；
//!   之后以 R_B 为上一首的拼接沿用它的采样率，整串接下去都不重建音轨。

use anyhow::{anyhow, Context, Result};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::fs::File;
use std::io::{BufWriter, Seek, SeekFrom, Write};
use std::path::Path;
use std::time::Instant;
use symphonia::core::audio::SampleBuffer;
use symphonia::core::codecs::{
    Decoder, DecoderOptions, CODEC_TYPE_AAC, CODEC_TYPE_ALAC, CODEC_TYPE_FLAC, CODEC_TYPE_MP3,
    CODEC_TYPE_NULL, CODEC_TYPE_PCM_S16LE, CODEC_TYPE_VORBIS,
};
use symphonia::core::formats::{FormatReader, SeekMode, SeekTo};
use symphonia::core::units::{Time, TimeBase};

use super::analysis::AnalysisControl;
use super::pitch;
use super::render::{self, DeckArgs, LocalBeats, Param, Style, PRE_ROLL_S};
use super::stretch;

/// 重叠结束后仍在内存里处理的尾段：A 的回声/混响拖尾、B 效果链 → 原声的交叉都在这里完成。
const TAIL_S: f64 = 2.0;
const RAW_CROSSFADE_S: f64 = 0.05;
/// 尾段最后这段时间里把 A 的拖尾淡到 0，之后只剩 B 原声。
const OUTGOING_TAIL_FADE_S: f64 = 0.5;
/// AudioTrack 的采样率上限，再高的文件本来也放不出来。
const MAX_SPLICE_SAMPLE_RATE: u32 = 192_000;
/// 普通音频的最高采样率；高于它才走下面这些高解析度分支，44.1k/48k 的渲染结果逐样本不变。
const STANDARD_MAX_SAMPLE_RATE: u32 = 48_000;
/// 高解析度下效果链的 20kHz 低通离奈奎斯特很远，从零状态起步有 2~3 个样本的可闻瞬态（≤48k 时低通贴着奈奎斯特，
/// 瞬态在 19kHz 以上）。接缝第一毫秒从干声交叉进效果链，第一个样本逐样本接上 A。
const HI_RES_SEAM_FADE_S: f64 = 0.001;
/// Kotlin 的人声分离器只认 44.1k（VocalSeparator.SAMPLE_RATE），伴奏文件固定这个采样率。
const STEM_SAMPLE_RATE: u32 = 44_100;
const TIME_MAP_STEP_S: f64 = 0.25;
const RESAMPLE_HALF_TAPS: usize = 24;
const RESAMPLE_PHASES: usize = 256;
const KAISER_BETA: f64 = 7.5;
/// 下一首余段超过这么长（助眠/混音长曲）就不拼接，避免写出几百 MB 的文件。
const MAX_REST_S: f64 = 15.0 * 60.0;
/// DJ 变速回归段与移调的上限（内存：重叠 + 回归段整段在内存里处理）。
const MAX_RECOVERY_S: f64 = 16.0;
const MAX_PITCH_SEMITONES: f64 = 2.0;
/// 音色保护权重 1→0 的过渡时长（秒）。
const VOCAL_GUARD_RAMP_S: f64 = 0.25;

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SpliceArgs {
    pub outgoing: DeckArgs,
    pub incoming: DeckArgs,
    /// B 的结束点（gapless 源坐标毫秒，条目尾裁剪）；None = 播到文件结束。
    #[serde(default)]
    pub incoming_end_ms: Option<f64>,
    pub duration_ms: f64,
    pub tempo_ratio: Option<f64>,
    pub outgoing_beat_ms: Option<f64>,
    pub style: Value,
    /// Kotlin 管理的输出文件（splice 目录由 Kotlin 按租约清理，Rust 不淘汰）。
    pub output_path: String,
    /// 只写重叠、回归和尾段，由播放器接续 B 原曲。
    #[serde(default)]
    pub bridge_only: bool,
    /// 写 IEEE 32-bit 浮点 WAV，默认写 16-bit 整数 WAV。
    #[serde(default)]
    pub float_output: bool,
    /// A 送到 sink 的流格式 encoderPadding（帧）：动态结束点下 sink 会在流尾裁掉这么多样本。
    #[serde(default)]
    pub outgoing_padding_frames: i64,
    /// A 的平台解码器输出相对原始样本的固定延迟（Android MP3 解码器开头吞 529、EOS 补 529 个零）。
    #[serde(default)]
    pub outgoing_decoder_delay_frames: i64,
    /// DJ：重叠结束后 B 用这么长时间从“对齐 A 的速度/移过的调”平滑回到自己的原速原调。
    #[serde(default)]
    pub incoming_recovery_ms: Option<f64>,
    /// DJ 和声混音：重叠段内 B 移调的半音数（回归段内回到 0）。
    #[serde(default)]
    pub incoming_pitch_semitones: Option<f64>,
    /// DJ 事件锚点：风格名义锚点（`anchorT`）实际应落在过渡进度的这个位置（B 的段落/乐句起点）。
    /// 有值且风格声明了 `anchor: "incoming-section"` 时，自动化进度按 [0,名义]↔[0,实际] 分段重映射。
    #[serde(default)]
    pub event_anchor_t: Option<f64>,
    /// 只测不写：算完对拍相位/响度等自检指标就返回，不写 WAV（电台构建时的接缝校验）。
    #[serde(default)]
    pub dry_run: bool,
    /// 音色保护：A 的人声在这个源时刻（ms，含余量）之前可闻——效果链在此之前不把滤波扫进人声频段、不送回声混响；
    /// None = 不保护（非 DJ 路径沿用旧行为）。
    #[serde(default)]
    pub outgoing_vocal_until_ms: Option<f64>,
    /// 音色保护：B 的人声从这个源时刻（ms，含余量）起可闻；None = 不保护。
    #[serde(default)]
    pub incoming_vocal_from_ms: Option<f64>,
}

/// 源时间偏移 [offset_s]（相对该轨在过渡起点的源位置）对应的输出帧：按变速曲线逐帧累计消耗的源帧。
/// 偏移 ≤ 0 → 0；在 [max_f] 帧内没消耗到 → max_f。
fn frames_until_source(rate: &dyn Fn(usize) -> f64, offset_s: f64, sr: f64, max_f: usize) -> usize {
    if !(offset_s > 0.0) {
        return 0;
    }
    let target = offset_s * sr;
    let mut consumed = 0.0f64;
    let mut o = 0usize;
    while o < max_f {
        consumed += rate(o);
        if consumed >= target {
            return o;
        }
        o += 1;
    }
    max_f
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SpliceOutput {
    pub path: String,
    pub sample_rate: u32,
    pub channels: u32,
    pub frames: u64,
    pub total_ms: f64,
    pub overlap_ms: f64,
    /// 分层交接中两路同时可闻的时长估计（ms）。None 表示该风格未测量。
    pub audible_overlap_ms: Option<f64>,
    /// A 在接缝开头 250 ms 的有效电平（dBFS）。
    pub outgoing_cut_level_db: Option<f32>,
    /// 分层风格实际应用了 A 的两层 stem 和 B 的入场 stem。
    pub mixtape_layers_applied: bool,
    /// A 条目的尾裁剪 endUs（A 原始时间戳坐标）。
    pub outgoing_clip_end_us: i64,
    /// 切点帧边界（A 原始坐标毫秒）与切点前一帧的时长。
    pub outgoing_cut_ms: f64,
    pub outgoing_frame_ms: f64,
    pub incoming_start_source_ms: f64,
    /// 条目内此位置之后是 B 原声（速度 1）：source = restStartSourceMs + (itemMs − restStartItemMs)。
    pub rest_start_item_ms: f64,
    pub rest_start_source_ms: f64,
    /// 条目时间 → B 源时间的映射点 [itemMs, sourceMs]（重叠段内 0.25s 一个点，之后线性）。
    pub time_map: Vec<[f64; 2]>,
    /// WAV 结束时 B 的接续源时间（ms）。前缀模式精确到 µs。
    pub incoming_end_source_ms: f64,
    pub tempo_ratio: Option<f64>,
    pub resampled: bool,
    pub incoming_sample_rate: u32,
    /// A 是带 Xing 头的 VBR MP3：ExoPlayer seek 后时间戳来自 TOC 插值、不精确，seek 过就不能按帧号裁剪。
    pub outgoing_vbr: bool,
    pub limiter_reduction_db: f32,
    pub recovery_ms: f64,
    pub pitch_semitones: f64,
    pub incoming_key_lock: bool,
    pub decode_ms: u64,
    pub stretch_ms: u64,
    pub write_ms: u64,
    /// DJ 对拍自检：校正前测得 B 相对 A 的低频起音滞后（ms，正 = B 晚）；None = 没测（不对拍或信号不足）。
    pub beat_phase_lag_ms: Option<f64>,
    /// 实际平移 B 源起点的量（ms）；0 = 没校正。
    pub beat_phase_shift_ms: f64,
    /// 校正后的残差（ms）；原速 Mixtape 对拍取整段与交接前后窗口中绝对值最大的残差。None = 未测得。
    pub beat_phase_residual_ms: Option<f64>,
    /// 低频起音互相关的归一化峰值（0..1）：越高越确定两边都有可对的鼓点。
    pub beat_phase_confidence: f32,
    /// 保留旧结果字段；整曲增益与风格曲线之外不再追平局部响度，固定为 0 dB。
    pub window_gain_db: f32,
}

pub fn render_splice(
    outgoing_path: &Path,
    incoming_path: &Path,
    args: &SpliceArgs,
    beats: LocalBeats<'_>,
    control: &AnalysisControl,
) -> Result<SpliceOutput> {
    let started = Instant::now();
    let style = Style::parse(&args.style)?;
    let style_id = args.style.get("id").and_then(Value::as_str);
    let vocal_blend = style_id == Some("mixtape-melody-vocal");
    let is_mixtape = style.dj_only
        && (vocal_blend || matches!(style_id, Some("dj-stem-swap" | "mixtape-harmony-handoff")));
    let dur_s = args.duration_ms / 1000.0;
    if dur_s <= 0.5 {
        return Err(anyhow!("transition too short: {dur_s:.2}s"));
    }
    let sample_rate = render::probe_sample_rate(outgoing_path)?;
    let incoming_rate = render::probe_sample_rate(incoming_path)?;
    if sample_rate > MAX_SPLICE_SAMPLE_RATE || incoming_rate > MAX_SPLICE_SAMPLE_RATE {
        return Err(anyhow!("sample rate above AudioTrack limit: {sample_rate} / {incoming_rate}"));
    }
    let sr = sample_rate as f64;

    control.check("splice cut")?;
    let cut = find_cut(outgoing_path, args.outgoing.start_ms / 1000.0, control)?;
    // 主播放器送到切点帧边界为止；平台解码器的输出相对原始样本延迟 delay（EOS 时补同样多的零），
    // sink 再从流尾裁掉 padding 个样本：A 最后可闻的原始样本是 cut + delay − padding − 1。
    let padding = args.outgoing_padding_frames.max(0);
    let delay = args.outgoing_decoder_delay_frames.max(0);
    let a_start_frame = cut.frame + delay - padding;
    let a_start_s = a_start_frame as f64 / sr;
    let plain_bridge = args.bridge_only && style_id == Some("plain-crossfade") && args.tempo_ratio.is_none();
    // 原速淡变没有变速对拍。A 的包边界可能晚几十毫秒，不能因此吃掉 B 的第一个音。
    // 对拍风格仍同步移动 B 的入点，保持规划的拍相位。
    let shift_s = if plain_bridge { 0.0 } else { a_start_s - args.outgoing.start_ms / 1000.0 };
    let mut b_start_s = args.incoming.start_ms / 1000.0 + shift_s;
    let ratio = render::refine_tempo_ratio(args.tempo_ratio, &beats, a_start_s, b_start_s, dur_s);
    let dur_f = (dur_s * sr).round() as usize;
    let tail_f = (TAIL_S * sr).round() as usize;
    let recovery_s = args.incoming_recovery_ms.unwrap_or(0.0).max(0.0).min(MAX_RECOVERY_S * 1000.0) / 1000.0;
    let rec_f = (recovery_s * sr).round() as usize;
    let semitones = args.incoming_pitch_semitones.unwrap_or(0.0).clamp(-MAX_PITCH_SEMITONES, MAX_PITCH_SEMITONES);
    // 音色不变裁决（2026-10-29）：不再做唱机式“音高跟速度走”的变速，B 永远锁调；风格里的 incomingKeyLock 不再生效。
    let key_lock = true;
    // 回归段结束后 B 回到原速原调，之后与 B 原声逐样本一致。
    let raw_join_f = dur_f + rec_f;
    let mem_f = raw_join_f + tail_f;

    // DJ 事件锚点：风格把低频交换/落拍写在名义进度 n，规划器要求它落在实际进度 a（B 的段落起点）。
    // 自动化进度按 [0,a]→[0,n]、[a,1]→[n,1] 分段线性重映射；没有锚点时恒等。
    let warp = match (style.event_anchor_t, args.event_anchor_t) {
        (Some(nominal), Some(actual)) if actual > 0.05 && actual < 0.95 => Some((nominal, actual as f32)),
        _ => None,
    };
    let progress_t = move |t: f32| -> f32 {
        match warp {
            Some((n, a)) => {
                if t <= a {
                    t / a * n
                } else {
                    n + (t - a) / (1.0 - a) * (1.0 - n)
                }
            }
            None => t,
        }
    };
    let rate_a = |o: usize| -> f64 {
        let t = progress_t((o as f64 / dur_f as f64).min(1.0) as f32);
        1.0 + style.outgoing.value(Param::Tempo, t) as f64 * (ratio.unwrap_or(1.0) - 1.0)
    };
    let overlap_rate_b = |o: usize| -> f64 {
        let t = progress_t((o as f64 / dur_f as f64).min(1.0) as f32);
        1.0 + style.incoming.value(Param::Tempo, t) as f64 * (1.0 / ratio.unwrap_or(1.0) - 1.0)
    };
    let end_rate_b = overlap_rate_b(dur_f);
    let ease = |u: f64| u * u * (3.0 - 2.0 * u);
    let rate_b = |o: usize| -> f64 {
        if o < dur_f {
            overlap_rate_b(o)
        } else if o < raw_join_f {
            let u = (o - dur_f) as f64 / rec_f as f64;
            end_rate_b + (1.0 - end_rate_b) * ease(u)
        } else {
            1.0
        }
    };
    let shift = 2f64.powf(semitones / 12.0);
    // B 的音高倍数：移调在重叠段内保持、回归段内滑回；始终锁调（音高不跟速度走）。
    let pitch_b = |o: usize| -> f64 {
        if o < dur_f {
            shift
        } else if o < raw_join_f {
            shift + (1.0 - shift) * ease((o - dur_f) as f64 / rec_f as f64)
        } else {
            1.0
        }
    };
    // DJ 风格里 B 需要变速、或任何风格要移调时用 Signalsmith Stretch（鼓点双影/人声颤音少，移调能保留共振峰）；
    // 它不是逐样本直通，所以按变调路径处理：回归段结束后交叉回原声。不变速不移调仍走 WSOLA。
    let use_signalsmith = (style.dj_only && ratio.map_or(false, |r| (r - 1.0).abs() > 1e-4)) || semitones.abs() > 1e-3;
    let pitched = use_signalsmith;
    let hop_s = render::hop_s(sr);
    let original_speed_rhythm = is_mixtape && style_id == Some("dj-stem-swap") && ratio.is_none();
    let hop_samples = (hop_s * sr).round() as usize * 2;

    control.check("splice decode outgoing")?;
    let a_input_s = render::consumed_seconds(&rate_a, dur_f, sr);
    let a_input = render::decode_segment(outgoing_path, a_start_s - hop_s, a_input_s + 2.0 * hop_s + 0.2, false, control)?;
    // 原速分层在交接前拿掉 B 的鼓，交接后拿掉 A 的鼓。用同一解码缓冲中分层前的信号测拍，
    // 跳过渲染器会去掉的前置 hop；两侧按输出采样率比较，源时间与原速渲染一致。
    let a_phase_onsets = if original_speed_rhythm {
        low_onset_envelope(a_input.get(hop_samples..).unwrap_or_default(), dur_f, sr)
    } else {
        Vec::new()
    };
    // 伴奏轨替代（Mixtape）：A 在过渡进度 [from_t,to_t] 内换成分离出的伴奏，去掉残留人声/和声。
    let (a_input, a_layers_applied) = match &args.outgoing.stem {
        Some(stem) => {
            let (input, applied) = apply_stem(a_input, a_start_s - hop_s, sr, stem, args.outgoing.stem_gain, a_start_s, a_input_s, is_mixtape);
            (input, applied && stem.next.is_some())
        }
        None => (a_input, false),
    };

    control.check("splice decode incoming")?;
    // B 的输入缓冲（输出采样率坐标）下标 0 = 源时间 b_stream_start_s。
    let mut b_stream_start_s = b_start_s - hop_s;
    let incoming_end_s = args.incoming_end_ms.map(|v| v / 1000.0);
    let b_needed_f = ((render::consumed_seconds(&rate_b, mem_f, sr) + 2.0 * hop_s + 0.4) * sr).ceil() as usize;
    let b_overlap_s = render::consumed_seconds(&overlap_rate_b, dur_f, sr);
    // Mixtape 的 44.1k/48k 混接先重采 B，再按相同源时间应用 stem。其它风格沿用原采样率门槛。
    let b_stem = args.incoming.stem.as_ref().filter(|_| {
        incoming_rate == sample_rate
            || sample_rate > STANDARD_MAX_SAMPLE_RATE
            || (is_mixtape && supports_stem_rate(incoming_rate) && supports_stem_rate(sample_rate))
    });
    let open_b = |start_s: f64, control: &AnalysisControl| -> Result<(IncomingStream, Vec<f32>, bool, Vec<f32>)> {
        let mut source = IncomingStream::open(
            incoming_path,
            start_s,
            incoming_end_s,
            incoming_rate,
            sample_rate,
            args.bridge_only && args.incoming.gapless,
            (!args.bridge_only).then_some(MAX_REST_S),
            args.bridge_only,
        )?;
        let mut input: Vec<f32> = Vec::with_capacity(b_needed_f * 2 + 16_384);
        while input.len() < b_needed_f * 2 {
            match source.next_chunk(control)? {
                Some(chunk) => input.extend_from_slice(&chunk),
                None => break,
            }
        }
        let phase_onsets = if original_speed_rhythm {
            low_onset_envelope(input.get(hop_samples..).unwrap_or_default(), dur_f, sr)
        } else {
            Vec::new()
        };
        // 下一首在换低音之前只出伴奏（人声到交接那一拍才进来），边界短交叉回原声。
        let (input, applied) = match b_stem {
            Some(stem) => apply_stem(input, start_s, sr, stem, args.incoming.stem_gain, start_s + hop_s, b_overlap_s, is_mixtape),
            None => (input, false),
        };
        Ok((source, input, applied, phase_onsets))
    };
    let (mut b_source, mut b_input, mut b_layers_applied, b_phase_onsets) = open_b(b_stream_start_s, control)?;
    let decode_ms = started.elapsed().as_millis() as u64;

    let beat_ms = args
        .outgoing_beat_ms
        .filter(|v| v.is_finite() && (250.0..=1500.0).contains(v))
        .unwrap_or(500.0);

    control.check("splice stretch")?;
    let stretch_started = Instant::now();
    let a_stretched = render::wsola(&a_input, dur_f, &rate_a, sr, control)?;
    drop(a_input);
    let stretch_b = |input: &[f32], control: &AnalysisControl| -> Result<IncomingDeck> {
        Ok(if pitched {
            IncomingDeck::Pitched(stretch::stretch(input, mem_f, sample_rate, &rate_b, &pitch_b, control)?)
        } else {
            IncomingDeck::Plain(render::wsola(input, mem_f, &rate_b, sr, control)?)
        })
    };
    let mut b_deck = stretch_b(&b_input, control)?;

    // 对拍自检比较重叠段 A/B 的低频起音。Mixtape 只测量并回传残差，交给 AI 决定新窗口；
    // 其它 DJ 过渡仍可平移 B 源起点并重新渲染。残差与置信度回传给 Kotlin 做提交门控。
    let mut phase = PhaseCheck::default();
    if ratio.is_some() || original_speed_rhythm {
        control.check("splice phase")?;
        let env_a = if original_speed_rhythm {
            a_phase_onsets
        } else {
            low_onset_envelope(&a_stretched.samples, dur_f, sr)
        };
        let mut env_b = if original_speed_rhythm {
            b_phase_onsets
        } else {
            low_onset_envelope(b_deck.samples(), dur_f, sr)
        };
        let max_lag_ms = (beat_ms * 0.45).min(PHASE_MAX_SEARCH_MS);
        let mut final_measurement = beat_phase(&env_a, &env_b, sr, max_lag_ms);
        if let Some(measured) = &final_measurement {
            phase.lag_ms = Some(measured.lag_ms);
            phase.confidence = measured.confidence;
            // 正滞后 = B 的起音比 A 晚：B 要早进，源起点后移；负滞后前移（不能早于文件开头）。
            let shift_src_s = measured.lag_ms / 1000.0 * overlap_rate_b(0);
            // 原速路径只约束实际入点，解码器允许前置 hop 跨过文件开头并补静音。
            let correction_start_s = if original_speed_rhythm { b_start_s } else { b_stream_start_s };
            let correctable = !is_mixtape && measured.confidence >= PHASE_MIN_CONFIDENCE
                && measured.lag_ms.abs() >= PHASE_MIN_SHIFT_MS
                && measured.lag_ms.abs() <= PHASE_MAX_CORRECT_MS
                && correction_start_s + shift_src_s >= 0.0;
            if correctable {
                control.check("splice phase correct")?;
                b_stream_start_s += shift_src_s;
                b_start_s += shift_src_s;
                let (source, input, applied, phase_onsets) = open_b(b_stream_start_s, control)?;
                b_source = source;
                b_input = input;
                b_layers_applied = applied;
                b_deck = stretch_b(&b_input, control)?;
                phase.shift_ms = measured.lag_ms;
                env_b = if original_speed_rhythm {
                    phase_onsets
                } else {
                    low_onset_envelope(b_deck.samples(), dur_f, sr)
                };
                final_measurement = beat_phase(&env_a, &env_b, sr, max_lag_ms);
            }
        }
        if original_speed_rhythm {
            let split = args.event_anchor_t.unwrap_or(0.5);
            final_measurement = final_measurement.and_then(|measured| {
                original_speed_phase_residual(measured, &env_a, &env_b, dur_f, sr, split, beat_ms, max_lag_ms)
            });
        }
        phase.residual_ms = final_measurement.as_ref().map(|measured| measured.lag_ms);
        if is_mixtape {
            phase.confidence = final_measurement.map_or(0.0, |measured| measured.confidence);
        }
    }
    // A 的输入在重叠结束后补零：回声/混响自然拖进尾段，不在接缝处被截断。
    let mut a_padded = a_stretched.samples;
    a_padded.resize(mem_f * 2, 0.0);
    let outgoing_cut_level_db = is_mixtape.then(|| {
        let level = rms_range(&a_padded, 0, (sr * 0.25).round() as usize) * args.outgoing.gain;
        20.0 * level.max(1e-6).log10()
    });
    let progress = |o: usize| progress_t((o as f32 / dur_f as f32).min(1.0));
    // 音色保护（2026-10-29 用户裁决）：人声可闻期间该轨的效果链不把滤波扫进人声频段、不送回声混响。
    // 边界按 Kotlin 给的源时刻折算成输出帧，权重在 VOCAL_GUARD_RAMP_S 内平滑过渡；None = 不保护（非 DJ 路径）。
    let ramp_f = (VOCAL_GUARD_RAMP_S * sr).round().max(1.0);
    let a_vocal_until_f = args.outgoing_vocal_until_ms.map(|ms| frames_until_source(&rate_a, ms / 1000.0 - a_start_s, sr, dur_f));
    let b_vocal_from_f = args.incoming_vocal_from_ms.map(|ms| frames_until_source(&rate_b, ms / 1000.0 - b_start_s, sr, mem_f));
    // until = 0：重叠段里没有人声；from ≥ mem_f：缓冲内人声还没进来——都不保护。
    let guard_a = |o: usize| -> f32 {
        match a_vocal_until_f {
            None | Some(0) => 0.0,
            Some(until) if o < until => 1.0,
            Some(until) => (1.0 - (o - until) as f64 / ramp_f).max(0.0) as f32,
        }
    };
    let guard_b = |o: usize| -> f32 {
        match b_vocal_from_f {
            None => 0.0,
            Some(from) if from >= mem_f => 0.0,
            Some(from) if o >= from => 1.0,
            Some(from) => (1.0 - (from - o) as f64 / ramp_f).max(0.0) as f32,
        }
    };
    // 同一条连续曲线驱动两轨。A 的末句还在唱就晚交接，B 提前开口就早交接。
    // 没有歌词覆盖时，比较两边在接缝中段相对各自首尾的衰减，避免自然淡出再叠一次深淡出。
    let plain_bias = if plain_bridge {
        let frames = dur_f.max(1) as f32;
        let vocal_a = a_vocal_until_f.unwrap_or(0) as f32 / frames;
        let vocal_b = 1.0 - b_vocal_from_f.unwrap_or(dur_f).min(dur_f) as f32 / frames;
        let quarter = dur_f / 4;
        let dip = |samples: &[f32], reference: f32| {
            let middle = rms_range(samples, quarter, dur_f - quarter);
            (1.0 - middle / reference.max(0.001)).clamp(0.0, 1.0)
        };
        let fade_a = dip(&a_padded, rms_range(&a_padded, 0, quarter));
        let fade_b = dip(b_deck.samples(), rms_range(b_deck.samples(), dur_f - quarter, dur_f));
        let instrumental = 1.0 - vocal_a.max(vocal_b);
        0.85 * (vocal_b - vocal_a) + 0.6 * instrumental * (fade_a - fade_b)
    } else {
        0.0
    };
    let apply = |samples: &[f32], deck: &render::Deck, gain: f32, guard: &dyn Fn(usize) -> f32| {
        if !plain_bridge {
            return render::apply_deck(samples, deck, &style.fx, sample_rate, beat_ms, gain, progress, guard);
        }
        // 普通等功率接歌只逐帧更新音量。跳过效果链，避免滤波器启动瞬态和相位变化。
        let mut dry = samples.to_vec();
        for (o, frame) in dry.chunks_exact_mut(2).enumerate() {
            let t = plain_progress(o, dur_f, plain_bias);
            let level = deck.value(Param::Gain, t) * gain;
            frame[0] *= level;
            frame[1] *= level;
        }
        dry
    };
    let mut a_fx = apply(&a_padded, &style.outgoing, args.outgoing.gain, &guard_a);
    if !plain_bridge && sample_rate > STANDARD_MAX_SAMPLE_RATE {
        let fade_f = (HI_RES_SEAM_FADE_S * sr).round() as usize;
        for o in 0..fade_f.min(mem_f) {
            let w = o as f32 / fade_f as f32;
            for i in [o * 2, o * 2 + 1] {
                a_fx[i] = a_padded[i] * args.outgoing.gain * (1.0 - w) + a_fx[i] * w;
            }
        }
    }
    let b_samples = b_deck.samples();
    let b_fx = apply(b_samples, &style.incoming, args.incoming.gain, &guard_b);

    let gain_b = args.incoming.gain;
    let mixtape_layers_applied = is_mixtape && a_layers_applied && b_layers_applied;
    let audible_overlap_ms = (is_mixtape || plain_bridge).then(|| {
        if !vocal_blend {
            return measure_audible_overlap_ms(&a_fx, &b_fx, 0, dur_f, sr);
        }
        // 只在旋律和人声都完整接管原声的区间计数，不把原声或淡入淡出的泄漏算成接唱。
        let melody = args.outgoing.stem.as_ref().and_then(|stem| stem.next.as_deref());
        let voice = args.incoming.stem.as_ref();
        if let (true, Some(melody), Some(voice)) = (mixtape_layers_applied, melody, voice) {
            let from_frame = |stem: &render::StemArgs| stem.from_t * dur_f as f64 + stem.fade_ms * sr / 2000.0;
            let to_frame = |stem: &render::StemArgs| stem.to_t * dur_f as f64 - stem.fade_ms * sr / 2000.0;
            let from = from_frame(melody).max(from_frame(voice)).ceil() as usize;
            let to = to_frame(melody).min(to_frame(voice)).floor() as usize;
            measure_audible_overlap_ms(&a_fx, &b_fx, from, to.min(dur_f), sr)
        } else {
            0.0
        }
    });
    let xf_f = ((RAW_CROSSFADE_S * sr) as usize).max(1);
    let a_fade_f = ((OUTGOING_TAIL_FADE_S * sr) as usize).max(1);
    // A 的回声/混响拖尾只留到重叠后 2s（与有没有回归段无关）。
    let a_end = (dur_f + tail_f).min(mem_f);
    let mut mix = vec![0f32; mem_f * 2];
    for o in 0..mem_f {
        let a_weight = if o >= a_end {
            0.0
        } else if o + a_fade_f >= a_end {
            (a_end - o) as f32 / a_fade_f as f32
        } else {
            1.0
        };
        // 变调时回归段之后再交叉到真正的原声（重采样链与原声差不到一个样本，短交叉听不出）。
        let raw_frame = if pitched && o >= raw_join_f { Some(b_deck.position(o).round().max(0.0) as usize) } else { None };
        for ch in 0..2 {
            let i = o * 2 + ch;
            let b = if plain_bridge || o < dur_f {
                b_fx[i]
            } else {
                // 重叠结束：效果链输出 → 变速后的原声×增益 的短交叉；不变调时之后与余段逐样本一致。
                let processed = b_samples[i] * gain_b;
                let w = ((o - dur_f) as f32 / xf_f as f32).min(1.0);
                let mut v = b_fx[i] * (1.0 - w) + processed * w;
                if let Some(frame) = raw_frame {
                    let raw = b_input.get(frame * 2 + ch).copied().unwrap_or(0.0) * gain_b;
                    let w2 = ((o - raw_join_f) as f32 / xf_f as f32).min(1.0);
                    v = v * (1.0 - w2) + raw * w2;
                }
                v
            };
            mix[i] = a_fx[i] * a_weight + b;
        }
    }
    let limiter_reduction_db = if plain_bridge {
        limit_plain_overlap(&mut mix[..dur_f * 2], sample_rate, plain_bias)
    } else {
        render::limit(&mut mix, 0, mem_f, sample_rate)
    };
    let stretch_ms = stretch_started.elapsed().as_millis() as u64;
    let window_gain_db = 0.0;
    if args.dry_run {
        return Ok(SpliceOutput {
            path: String::new(),
            sample_rate,
            channels: 2,
            frames: 0,
            total_ms: 0.0,
            overlap_ms: dur_f as f64 * 1000.0 / sr,
            audible_overlap_ms,
            outgoing_cut_level_db,
            mixtape_layers_applied,
            outgoing_clip_end_us: 0,
            outgoing_cut_ms: a_start_s * 1000.0,
            outgoing_frame_ms: 0.0,
            incoming_start_source_ms: b_start_s * 1000.0,
            rest_start_item_ms: 0.0,
            rest_start_source_ms: 0.0,
            time_map: Vec::new(),
            incoming_end_source_ms: 0.0,
            tempo_ratio: ratio,
            resampled: incoming_rate != sample_rate,
            incoming_sample_rate: incoming_rate,
            outgoing_vbr: false,
            limiter_reduction_db,
            recovery_ms: rec_f as f64 * 1000.0 / sr,
            pitch_semitones: semitones,
            incoming_key_lock: key_lock,
            decode_ms,
            stretch_ms,
            write_ms: 0,
            beat_phase_lag_ms: phase.lag_ms,
            beat_phase_shift_ms: phase.shift_ms,
            beat_phase_residual_ms: phase.residual_ms,
            beat_phase_confidence: phase.confidence,
            window_gain_db,
        });
    }

    // 尾段最后一个输出样本的实际输入位置 + 1：跨过重叠终点的 WSOLA 块可能偏离自然续接。
    let last_input_frame = b_deck.position(mem_f - 1);
    let rest_input_frame = (last_input_frame.round() + 1.0).max(0.0) as usize;
    if args.bridge_only {
        // WSOLA 需要完整的最后一块。重采样在 EOS 还能用补零产出若干帧，故同时确认原采样率下有真实续接样本。
        let lookahead = if pitched { 1 } else { hop_samples / 2 };
        let rest_native_frame = (rest_input_frame as u64 * u64::from(incoming_rate))
            .div_ceil(u64::from(sample_rate)) as i64;
        if !last_input_frame.is_finite()
            || last_input_frame < 0.0
            || b_input.len() / 2 < rest_input_frame.saturating_add(lookahead)
            || rest_native_frame <= b_source.last_gap_end
            || rest_native_frame >= b_source.emitted
        {
            return Err(anyhow!("incoming track has no continuous audio at the bridge end"));
        }
        // 解码起点吸附到了 B 的原生采样帧，重采样不改变时间零点。
        b_stream_start_s = b_source.start_frame as f64 / f64::from(incoming_rate);
    }

    control.check("splice write")?;
    let write_started = Instant::now();
    let output_path = Path::new(&args.output_path);
    if let Some(parent) = output_path.parent() {
        std::fs::create_dir_all(parent).with_context(|| format!("create {}", parent.display()))?;
    }
    let mut writer = WavStreamWriter::create(output_path, sample_rate, args.float_output)?;
    writer.write(&mix, 1.0)?;

    let mut written_b_f = rest_input_frame;
    if !args.bridge_only {
        // 完整拼接从同一位置继续写 B 原声×增益，直到结尾。
        let mut skip_f = 0usize;
        if rest_input_frame * 2 < b_input.len() {
            writer.write(&b_input[rest_input_frame * 2..], gain_b)?;
            written_b_f = b_input.len() / 2;
        } else {
            skip_f = rest_input_frame - b_input.len() / 2;
        }
        drop(b_input);
        while let Some(chunk) = b_source.next_chunk(control)? {
            let frames = chunk.len() / 2;
            if skip_f >= frames {
                skip_f -= frames;
                written_b_f += frames;
                continue;
            }
            writer.write(&chunk[skip_f * 2..], gain_b)?;
            written_b_f += frames;
            skip_f = 0;
        }
    }
    control.check("splice finish")?;
    let frames = writer.finish()?;
    // finish（flush + sync + 改名）期间被取消：Kotlin 那边已经放弃这个文件，别留下孤儿。
    if let Err(e) = control.check("splice finished") {
        let _ = std::fs::remove_file(output_path);
        return Err(e);
    }
    let write_ms = write_started.elapsed().as_millis() as u64;

    let source_ms = |input_frame: f64| (b_stream_start_s + input_frame / sr) * 1000.0;
    let step_f = ((TIME_MAP_STEP_S * sr) as usize).max(1);
    // 重叠段和回归段内 B 的速度在变：0.25s 一个映射点；回归段结束后线性（余段原声）。
    let mut time_map: Vec<[f64; 2]> = (0..=raw_join_f)
        .step_by(step_f)
        .map(|o| [o as f64 * 1000.0 / sr, source_ms(b_deck.position(o))])
        .collect();
    let rest_start_item_ms = raw_join_f as f64 * 1000.0 / sr;
    let rest_start_source_ms = source_ms(b_deck.position(raw_join_f));
    time_map.push([rest_start_item_ms, rest_start_source_ms]);
    let end_source_ms = source_ms(written_b_f as f64);
    let incoming_end_source_ms = if args.bridge_only {
        (end_source_ms * 1000.0).round() / 1000.0
    } else {
        end_source_ms
    };

    Ok(SpliceOutput {
        path: output_path.to_string_lossy().to_string(),
        sample_rate,
        channels: 2,
        frames,
        total_ms: frames as f64 * 1000.0 / sr,
        overlap_ms: dur_f as f64 * 1000.0 / sr,
        audible_overlap_ms,
        outgoing_cut_level_db,
        mixtape_layers_applied,
        outgoing_clip_end_us: ((cut.frame as f64 - cut.previous_frames as f64 / 2.0) / sr * 1_000_000.0).round() as i64,
        outgoing_cut_ms: a_start_s * 1000.0,
        outgoing_frame_ms: cut.previous_frames as f64 * 1000.0 / sr,
        incoming_start_source_ms: args.incoming.start_ms,
        rest_start_item_ms,
        rest_start_source_ms,
        time_map,
        incoming_end_source_ms,
        tempo_ratio: ratio,
        resampled: incoming_rate != sample_rate,
        incoming_sample_rate: incoming_rate,
        outgoing_vbr: is_xing_vbr(outgoing_path),
        limiter_reduction_db,
        recovery_ms: rec_f as f64 * 1000.0 / sr,
        pitch_semitones: semitones,
        incoming_key_lock: key_lock,
        decode_ms,
        stretch_ms,
        write_ms,
        beat_phase_lag_ms: phase.lag_ms,
        beat_phase_shift_ms: phase.shift_ms,
        beat_phase_residual_ms: phase.residual_ms,
        beat_phase_confidence: phase.confidence,
        window_gain_db,
    })
}

/// 把分离出的伴奏轨按源时间逐样本对齐，混进解码缓冲：过渡进度 [from_t,to_t]（按本轨在重叠里消耗的源时间折算）内
/// 用伴奏替代原声，两端各用 fade_ms 的平滑交叉；伴奏文件覆盖不到的位置保留原声。
/// 有 `next` 时再依次叠加下一层（分层交接：后一层在自己的区间内替代前一层的结果）。
fn apply_stem(
    input: Vec<f32>,
    input_start_s: f64,
    sr: f64,
    stem: &render::StemArgs,
    stem_gain: f32,
    overlap_start_s: f64,
    overlap_len_s: f64,
    strict: bool,
) -> (Vec<f32>, bool) {
    let (mut output, mut applied) = apply_stem_layer(input, input_start_s, sr, stem, stem_gain, overlap_start_s, overlap_len_s, strict);
    let mut layer = stem.next.as_deref();
    while let Some(next) = layer {
        let (next_output, next_applied) = apply_stem_layer(output, input_start_s, sr, next, stem_gain, overlap_start_s, overlap_len_s, strict);
        output = next_output;
        applied &= next_applied;
        layer = next.next.as_deref();
    }
    (output, applied)
}

fn apply_stem_layer(
    mut input: Vec<f32>,
    input_start_s: f64,
    sr: f64,
    stem: &render::StemArgs,
    stem_gain: f32,
    overlap_start_s: f64,
    overlap_len_s: f64,
    strict: bool,
) -> (Vec<f32>, bool) {
    // 伴奏文件没了（被清理/换了设备目录）就按原声渲染，不让整次拼接失败。
    let bytes = match std::fs::read(&stem.path) {
        Ok(bytes) if bytes.len() >= 8 => bytes,
        _ => return (input, false),
    };
    // 新分轨保留浮点峰值（.f32）；已有电台的 .pcm16 仍按 16 位 PCM 读取。
    let is_f32 = stem.path.ends_with(".f32");
    if strict && bytes.len() % if is_f32 { 8 } else { 4 } != 0 {
        return (input, false);
    }
    let stem_samples: Vec<f32> = if is_f32 {
        bytes
            .chunks_exact(4)
            .map(|b| f32::from_le_bytes([b[0], b[1], b[2], b[3]]))
            .collect()
    } else {
        bytes
            .chunks_exact(2)
            .map(|b| i16::from_le_bytes([b[0], b[1]]) as f32 / 32768.0)
            .collect()
    };
    if strict && is_f32 && stem_samples.iter().any(|sample| !sample.is_finite()) {
        return (input, false);
    }
    // 这一轨不是 44.1k（上一首是重采样过的拼接条目、高解析度链路）：先对齐到本轨采样率，否则按帧号读出来是错速的。
    let stem_samples = if sr as u32 == STEM_SAMPLE_RATE {
        stem_samples
    } else {
        let mut resampler = Resampler::new(STEM_SAMPLE_RATE, sr as u32);
        resampler.push(&stem_samples);
        let mut resampled = Vec::new();
        resampler.drain(true, &mut resampled);
        resampled
    };
    let stem_frames = stem_samples.len() / 2;
    let stem_start_s = stem.start_ms / 1000.0;
    let from_s = overlap_start_s + stem.from_t.clamp(0.0, 1.0) * overlap_len_s;
    let to_s = overlap_start_s + stem.to_t.clamp(0.0, 1.0) * overlap_len_s;
    if to_s <= from_s {
        return (input, false);
    }
    let frames = input.len() / 2;
    let stem_frame_at = |i: usize| ((input_start_s + i as f64 / sr - stem_start_s) * sr).round();
    let fade_s = (stem.fade_ms / 1000.0).max(0.01);
    let fade_in_s = from_s - fade_s / 2.0;
    let fade_out_s = to_s - fade_s / 2.0;
    let smooth = |u: f64| {
        let u = u.clamp(0.0, 1.0);
        u * u * (3.0 - 2.0 * u)
    };
    let source_time = |i: usize| input_start_s + i as f64 / sr;
    let weight = |t: f64| {
        // 进入权重：from_s 前 fade/2 到后 fade/2 之间 0→1；离开权重：to_s 前 fade/2 到后 fade/2 之间 1→0。
        let w_in = smooth((t - fade_in_s) / fade_s);
        let w_out = 1.0 - smooth((t - fade_out_s) / fade_s);
        w_in.min(w_out) as f32
    };
    let mix_range = if strict {
        // 淡变两端用实际非零权重判定。解码器为源时间 0 之前补的静音不参与 stem 混合。
        let start = ((fade_in_s.max(0.0) - input_start_s) * sr).floor() as usize;
        let end = (((fade_out_s + fade_s - input_start_s) * sr).ceil() as usize)
            .saturating_add(1)
            .min(frames);
        let active = |i: usize| {
            let t = source_time(i);
            t >= 0.0 && weight(t) > 0.0
        };
        let mut candidates = start..end;
        let Some(first) = candidates.find(|&i| active(i)) else {
            return (input, false);
        };
        let last = candidates.rfind(|&i| active(i)).unwrap_or(first);
        let first_stem = stem_frame_at(first);
        let last_stem = stem_frame_at(last);
        if !(first_stem >= 0.0 && first_stem <= last_stem && last_stem < stem_frames as f64) {
            return (input, false);
        }
        if !stem_samples[first_stem as usize * 2..(last_stem as usize + 1) * 2].iter().any(|&sample| sample != 0.0) {
            return (input, false);
        }
        first..last + 1
    } else {
        0..frames
    };
    for i in mix_range {
        let w = weight(source_time(i));
        if w <= 0.0 {
            continue;
        }
        let j = stem_frame_at(i);
        if j < 0.0 || j as usize >= stem_frames {
            continue;
        }
        let j = j as usize;
        for ch in 0..2 {
            let idx = i * 2 + ch;
            input[idx] = input[idx] * (1.0 - w) + stem_samples[j * 2 + ch] * stem_gain * w;
        }
    }
    (input, true)
}

// ---------- DJ：对拍自检与可闻重叠 ----------

/// 低频起音包络的块长（帧）：44.1k 下约 5.8ms 一格，高解析度按 [render::rate_scale] 放大；滞后用抛物线细化到亚格。
const PHASE_HOP: usize = 256;
const PHASE_LOWPASS_HZ: f64 = 160.0;
/// 互相关搜索范围与可自动校正的最大滞后；更大的错位说明拍点网格本身错了，交给 Kotlin 门控换接法。
const PHASE_MAX_SEARCH_MS: f64 = 120.0;
const PHASE_MAX_CORRECT_MS: f64 = 80.0;
const PHASE_MIN_SHIFT_MS: f64 = 3.0;
/// 归一化相关峰值低于此值 = 至少一边在重叠段没有稳定鼓点，不校正（没有可对的东西）。
const PHASE_MIN_CONFIDENCE: f32 = 0.15;

#[derive(Default)]
struct PhaseCheck {
    lag_ms: Option<f64>,
    shift_ms: f64,
    residual_ms: Option<f64>,
    confidence: f32,
}

struct BeatPhase {
    lag_ms: f64,
    confidence: f32,
}

/// 立体声交错采样在帧区间 [from_f, to_f) 内的 RMS；越界部分不算，区间为空返回 0。
fn rms_range(samples: &[f32], from_f: usize, to_f: usize) -> f32 {
    let start = (from_f * 2).min(samples.len());
    let end = (to_f * 2).min(samples.len());
    if end <= start {
        return 0.0;
    }
    (samples[start..end].iter().map(|v| v * v).sum::<f32>() / (end - start) as f32).sqrt()
}

fn measure_audible_overlap_ms(a: &[f32], b: &[f32], from: usize, to: usize, sr: f64) -> f64 {
    const RMS_FLOOR: f32 = 0.007943282; // -42 dBFS
    const MIN_LEVEL_RATIO: f32 = 0.12589254; // -18 dB
    let window_f = (sr * 0.1).round().max(1.0) as usize;
    let mut audible_f = 0;
    for start in (from..to).step_by(window_f) {
        let end = (start + window_f).min(to);
        let a_level = rms_range(a, start, end);
        let b_level = rms_range(b, start, end);
        if a_level >= RMS_FLOOR
            && b_level >= RMS_FLOOR
            && a_level.min(b_level) / a_level.max(b_level) >= MIN_LEVEL_RATIO
        {
            audible_f += end - start;
        }
    }
    audible_f as f64 * 1000.0 / sr
}

/// 低频起音包络：单声道 → 两级一阶低通（约 160Hz）→ 每块 RMS → 半波整流的一阶差分 → 减 0.5s 局部均值。
/// 鼓点（底鼓/贝斯起音）在这里是尖峰，持续的低音垫和人声几乎不出现。
fn low_onset_envelope(samples: &[f32], frames: usize, sr: f64) -> Vec<f32> {
    let frames = frames.min(samples.len() / 2);
    let hop = PHASE_HOP * render::rate_scale(sr);
    let blocks = frames / hop;
    if blocks < 4 {
        return Vec::new();
    }
    let coef = (1.0 - (-2.0 * std::f64::consts::PI * PHASE_LOWPASS_HZ / sr).exp()) as f32;
    let (mut s1, mut s2) = (0f32, 0f32);
    let mut energy = vec![0f32; blocks];
    for k in 0..blocks {
        let mut acc = 0f32;
        for i in k * hop..(k + 1) * hop {
            let x = 0.5 * (samples[i * 2] + samples[i * 2 + 1]);
            s1 += (x - s1) * coef;
            s2 += (s1 - s2) * coef;
            acc += s2 * s2;
        }
        energy[k] = (acc / hop as f32).sqrt();
    }
    let mut onset = vec![0f32; blocks];
    for k in 1..blocks {
        onset[k] = (energy[k] - energy[k - 1]).max(0.0);
    }
    let win = ((0.5 * sr / hop as f64).round() as usize).max(1);
    let mut out = vec![0f32; blocks];
    for k in 0..blocks {
        let lo = k.saturating_sub(win);
        let hi = (k + win).min(blocks - 1);
        let mean = onset[lo..=hi].iter().sum::<f32>() / (hi - lo + 1) as f32;
        out[k] = (onset[k] - mean).max(0.0);
    }
    out
}

/// 在 ±max_lag 内互相关两条起音包络，返回 B 相对 A 的滞后（ms，正 = B 的起音晚）与归一化相关峰值。
fn beat_phase(a: &[f32], b: &[f32], sr: f64, max_lag_ms: f64) -> Option<BeatPhase> {
    let n = a.len().min(b.len());
    if n < 8 {
        return None;
    }
    let block_ms = (PHASE_HOP * render::rate_scale(sr)) as f64 * 1000.0 / sr;
    let max_lag = ((max_lag_ms / block_ms).ceil() as isize).max(1);
    let mut corr = vec![0f32; (2 * max_lag + 1) as usize];
    let mut best = (0isize, f32::MIN);
    for (idx, lag) in (-max_lag..=max_lag).enumerate() {
        let (mut num, mut da, mut db) = (0f32, 0f32, 0f32);
        for i in 0..n {
            let j = i as isize + lag;
            if j < 0 || j >= n as isize {
                continue;
            }
            let (x, y) = (a[i], b[j as usize]);
            num += x * y;
            da += x * x;
            db += y * y;
        }
        let c = if da > 0.0 && db > 0.0 { num / (da * db).sqrt() } else { 0.0 };
        corr[idx] = c;
        if c > best.1 {
            best = (lag, c);
        }
    }
    if best.1 <= 0.0 {
        return None;
    }
    let idx = (best.0 + max_lag) as usize;
    let refined = if idx > 0 && idx + 1 < corr.len() {
        let (l, c, r) = (corr[idx - 1], corr[idx], corr[idx + 1]);
        let denom = l - 2.0 * c + r;
        best.0 as f64 + if denom.abs() > 1e-6 { (0.5 * (l - r) / denom).clamp(-0.5, 0.5) as f64 } else { 0.0 }
    } else {
        best.0 as f64
    };
    Some(BeatPhase { lag_ms: refined * block_ms, confidence: best.1 })
}

fn original_speed_phase_residual(
    mut full: BeatPhase,
    a: &[f32],
    b: &[f32],
    frames: usize,
    sr: f64,
    split: f64,
    beat_ms: f64,
    max_lag_ms: f64,
) -> Option<BeatPhase> {
    let hop = PHASE_HOP * render::rate_scale(sr);
    let blocks = frames / hop;
    let mid = (blocks as f64 * split).round() as usize;
    let min_blocks = (beat_ms * sr / (1000.0 * hop as f64)).ceil() as usize;
    if a.len() != blocks || b.len() != blocks || mid < min_blocks || blocks.saturating_sub(mid) < min_blocks {
        return None;
    }
    // 各自测量交接前后，避免整段的相关峰掩盖随时间累积的原速节拍漂移。
    let before = beat_phase(&a[..mid], &b[..mid], sr, max_lag_ms)?;
    let after = beat_phase(&a[mid..], &b[mid..], sr, max_lag_ms)?;
    for measured in [before, after] {
        if measured.lag_ms.abs() > full.lag_ms.abs() {
            full.lag_ms = measured.lag_ms;
        }
        full.confidence = full.confidence.min(measured.confidence);
    }
    Some(full)
}

/// |bias| < 1 时严格单调，首尾仍是 0、1，不移动任何源采样。
fn plain_progress(frame: usize, frames: usize, bias: f32) -> f32 {
    let t = (frame as f32 / frames.saturating_sub(1).max(1) as f32).min(1.0);
    t + bias * t * (1.0 - t)
}

/// 离线预看叠加峰值。两声道共用包络，仅在超出满幅时衰减，完整保留后面的 B 原声。
fn limit_plain_overlap(samples: &mut [f32], sample_rate: u32, bias: f32) -> f32 {
    let frames = samples.len() / 2;
    if frames < 2 || samples.iter().all(|s| s.abs() <= 1.0) {
        return 0.0;
    }
    let mut envelope = vec![1.0f32; frames];
    // 等功率相加最多需要约 0.293 的衰减。反向预留约 5ms，正向用约 80ms 释放。
    let attack_step = 0.30 / (0.005 * sample_rate as f32);
    let release_step = 0.30 / (0.080 * sample_rate as f32);
    let mut gain = 1.0f32;
    for (target, pair) in envelope.iter_mut().zip(samples.chunks_exact(2)).rev() {
        let peak = pair[0].abs().max(pair[1].abs());
        gain = (gain + attack_step).min(1.0 / peak.max(1.0));
        *target = gain;
    }
    let mut min_gain = 1.0f32;
    gain = 1.0;
    for (i, (target, pair)) in envelope.iter().zip(samples.chunks_exact_mut(2)).enumerate() {
        gain = (gain + release_step).min(*target);
        // 首尾衰减不超过两轨等功率叠加可能带来的增幅，防止预看或释放跨过接缝。
        let t = plain_progress(i, frames, bias);
        let edge = t.min(1.0 - t);
        let applied = gain.max(1.0 / (1.0 + std::f32::consts::FRAC_PI_2 * edge));
        pair[0] *= applied;
        pair[1] *= applied;
        min_gain = min_gain.min(applied);
    }
    20.0 * min_gain.log10()
}

/// B 的变速输出：只变速走 WSOLA（速度 1 处逐样本直通）；变调/唱机式走 WSOLA + 变步长重采样。
enum IncomingDeck {
    Plain(render::Stretched),
    Pitched(pitch::Pitched),
}

impl IncomingDeck {
    fn samples(&self) -> &[f32] {
        match self {
            IncomingDeck::Plain(s) => &s.samples,
            IncomingDeck::Pitched(p) => &p.samples,
        }
    }

    /// 输出帧 o 对应 B 输入缓冲里的帧位置（含小数）。
    fn position(&self, o: usize) -> f64 {
        match self {
            IncomingDeck::Plain(s) => s.input_position(o),
            IncomingDeck::Pitched(p) => p.input_position(o),
        }
    }
}

// ---------- A 的切点 ----------

struct Cut {
    /// 切点帧边界（A 采样率下的原始帧序号）。
    frame: i64,
    /// 切点前一帧（最后一个保留帧）的长度。
    previous_frames: i64,
}

/// 首个 MP3 帧里是否有 "Xing"（VBR）标签；"Info" 是 CBR，seek 精确。
fn is_xing_vbr(path: &Path) -> bool {
    use std::io::Read;
    // 缓存临时文件可能没有扩展名，直接看文件头：“Xing” 标签只会出现在 MP3 首帧里。
    let mut head = vec![0u8; 64 * 1024];
    let Ok(mut file) = File::open(path) else { return false };
    let Ok(read) = file.read(&mut head) else { return false };
    head[..read].windows(4).any(|w| w == b"Xing")
}

fn ts_frames(time_base: Option<TimeBase>, ts: u64, sr: f64) -> i64 {
    match time_base {
        Some(tb) => {
            let t = tb.calc_time(ts);
            ((t.seconds as f64 + t.frac) * sr).round() as i64
        }
        None => ts as i64,
    }
}

/// ExoPlayer WavExtractor 把 PCM 按 0.1s 一块送出（TARGET_SAMPLES_PER_SECOND = 10）。
const EXO_WAV_CHUNKS_PER_SECOND: i64 = 10;

/// A 在 `target_s` 处或之后的第一个“ExoPlayer 帧”边界，原始时间戳坐标。
///
/// 只支持时间戳与 ExoPlayer 一致的格式：MP3/FLAC 按编码帧（包）；本地拼接产物 WAV 按
/// ExoPlayer 的 0.1s 块网格。AAC/M4A 的编辑列表会让 ExoPlayer 时间戳整体偏移（约 48ms），
/// 真机标定前不拼接，交给实时过渡。
fn find_cut(path: &Path, target_s: f64, control: &AnalysisControl) -> Result<Cut> {
    let mut format = render::open(path, false)?;
    let track = format
        .tracks()
        .iter()
        .find(|t| t.codec_params.codec != CODEC_TYPE_NULL)
        .ok_or_else(|| anyhow!("no audio track"))?;
    let track_id = track.id;
    let sr = track.codec_params.sample_rate.ok_or_else(|| anyhow!("missing sample rate"))? as f64;
    let time_base = track.codec_params.time_base;
    let codec = track.codec_params.codec;
    let is_wav = path
        .extension()
        .and_then(|e| e.to_str())
        .is_some_and(|e| e.eq_ignore_ascii_case("wav"));
    if is_wav {
        if codec != CODEC_TYPE_PCM_S16LE {
            return Err(anyhow!("unsupported wav encoding for splice"));
        }
        let chunk = ((sr as i64) / EXO_WAV_CHUNKS_PER_SECOND).max(1);
        let target = (target_s * sr).round() as i64;
        let frame = ((target + chunk - 1) / chunk) * chunk;
        return Ok(Cut { frame, previous_frames: chunk });
    }
    if codec != CODEC_TYPE_MP3 && codec != CODEC_TYPE_FLAC {
        return Err(anyhow!("outgoing codec not spliceable yet (timestamps differ from ExoPlayer)"));
    }
    let seek_s = target_s - 2.0;
    if seek_s > 0.0 {
        let _ = format.seek(
            SeekMode::Accurate,
            SeekTo::Time {
                time: Time::from(seek_s),
                track_id: Some(track_id),
            },
        );
    }
    let target = (target_s * sr).round() as i64;
    let mut previous_frames: Option<i64> = None;
    loop {
        control.check("splice find cut")?;
        let packet = match format.next_packet() {
            Ok(p) => p,
            Err(symphonia::core::errors::Error::IoError(ref e))
                if e.kind() == std::io::ErrorKind::UnexpectedEof =>
            {
                break;
            }
            Err(symphonia::core::errors::Error::ResetRequired) => break,
            Err(e) => return Err(anyhow!("symphonia next_packet: {e}")),
        };
        if packet.track_id() != track_id {
            continue;
        }
        let frame = ts_frames(time_base, packet.ts, sr);
        let duration = ts_frames(time_base, packet.dur, sr).max(1);
        if frame >= target {
            return Ok(Cut {
                frame,
                previous_frames: previous_frames.unwrap_or(duration),
            });
        }
        previous_frames = Some(duration);
    }
    Err(anyhow!("cut point {target_s:.3}s is beyond the end of the outgoing track"))
}

// ---------- B 的连续解码 + 重采样 ----------

fn supports_stem_rate(rate: u32) -> bool {
    matches!(rate, STEM_SAMPLE_RATE | 48_000)
}

pub(super) fn decode_stem_window(
    path: &Path,
    start_s: f64,
    end_s: f64,
    gapless: bool,
    native_rate: u32,
    target_rate: u32,
    control: &AnalysisControl,
) -> Result<Vec<f32>> {
    if target_rate != STEM_SAMPLE_RATE || !supports_stem_rate(native_rate) {
        return Err(anyhow!("unsupported stem sample rate {native_rate} -> {target_rate}"));
    }
    let mut stream = IncomingStream::open(path, start_s, Some(end_s), native_rate, target_rate, gapless, None, false)?;
    let mut samples = Vec::new();
    while let Some(chunk) = stream.next_chunk(control)? {
        samples.extend_from_slice(&chunk);
    }
    Ok(samples)
}

/// 从 `start_s` 起连续输出 B 的立体声交错采样（已重采样到输出采样率）；
/// 包之间的重叠丢弃、缺口补零，保证输出逐帧连续。
struct IncomingStream {
    format: Box<dyn FormatReader>,
    decoder: Box<dyn Decoder>,
    track_id: u32,
    native_rate: f64,
    trim_manually: bool,
    time_base: Option<TimeBase>,
    start_frame: i64,
    end_frame: Option<i64>,
    emitted: i64,
    /// 最近一次补零缺口之后，第一个真实原生帧的相对位置。
    last_gap_end: i64,
    done: bool,
    resampler: Option<Resampler>,
    flushed: bool,
}

impl IncomingStream {
    fn open(
        path: &Path,
        start_s: f64,
        end_s: Option<f64>,
        native_rate: u32,
        output_rate: u32,
        gapless: bool,
        max_rest_s: Option<f64>,
        bridge_only: bool,
    ) -> Result<Self> {
        let mut format = render::open(path, gapless)?;
        let track = format
            .tracks()
            .iter()
            .find(|t| t.codec_params.codec != CODEC_TYPE_NULL)
            .ok_or_else(|| anyhow!("no audio track"))?;
        let track_id = track.id;
        let time_base = track.codec_params.time_base;
        let codec = track.codec_params.codec;
        // Symphonia 0.5 不应用 ISO MP4 编辑列表，AAC/ALAC 的解码时间无法可靠映射到播放器源时间。
        if bridge_only && matches!(codec, CODEC_TYPE_AAC | CODEC_TYPE_ALAC) {
            return Err(anyhow!("incoming codec has no reliable bridge resume timestamp"));
        }
        // 前缀使用 gapless 包时间，而 Symphonia 的 MP3 和 Vorbis 解码器已按包裁剪样本。
        let decoder_trims = bridge_only && matches!(codec, CODEC_TYPE_MP3 | CODEC_TYPE_VORBIS);
        if let (Some(frames), Some(rate), Some(max_rest_s)) = (track.codec_params.n_frames, track.codec_params.sample_rate, max_rest_s) {
            let rest_s = frames as f64 / rate as f64 - start_s;
            if rest_s > max_rest_s {
                return Err(anyhow!("incoming rest too long to splice: {rest_s:.0}s"));
            }
        }
        let mut decoder = symphonia::default::get_codecs()
            .make(&track.codec_params, &DecoderOptions::default())
            .map_err(|e| anyhow!("symphonia decoder: {e}"))?;
        let seek_s = start_s - PRE_ROLL_S;
        if seek_s > 0.0 {
            let seeked = format.seek(
                SeekMode::Accurate,
                SeekTo::Time {
                    time: Time::from(seek_s),
                    track_id: Some(track_id),
                },
            );
            if seeked.is_ok() {
                decoder.reset();
            }
        }
        let rate = native_rate as f64;
        Ok(IncomingStream {
            format,
            decoder,
            track_id,
            native_rate: rate,
            trim_manually: gapless && !decoder_trims,
            time_base,
            start_frame: (start_s * rate).round() as i64,
            end_frame: end_s.map(|e| (e * rate).round() as i64),
            emitted: 0,
            last_gap_end: 0,
            done: false,
            resampler: (native_rate != output_rate).then(|| Resampler::new(native_rate, output_rate)),
            flushed: false,
        })
    }

    /// 下一批输出采样率下的立体声交错采样；None = 结束。
    fn next_chunk(&mut self, control: &AnalysisControl) -> Result<Option<Vec<f32>>> {
        loop {
            let native = self.next_native(control)?;
            let Some(resampler) = self.resampler.as_mut() else {
                return Ok(native);
            };
            let mut out = Vec::new();
            match native {
                Some(chunk) => {
                    resampler.push(&chunk);
                    resampler.drain(false, &mut out);
                }
                None => {
                    if self.flushed {
                        return Ok(None);
                    }
                    self.flushed = true;
                    resampler.drain(true, &mut out);
                }
            }
            if !out.is_empty() {
                return Ok(Some(out));
            }
        }
    }

    fn next_native(&mut self, control: &AnalysisControl) -> Result<Option<Vec<f32>>> {
        loop {
            if self.done {
                return Ok(None);
            }
            control.check("splice decode incoming packets")?;
            let packet = match self.format.next_packet() {
                Ok(p) => p,
                Err(symphonia::core::errors::Error::IoError(ref e))
                    if e.kind() == std::io::ErrorKind::UnexpectedEof =>
                {
                    self.done = true;
                    return Ok(None);
                }
                Err(symphonia::core::errors::Error::ResetRequired) => {
                    self.done = true;
                    return Ok(None);
                }
                Err(e) => return Err(anyhow!("symphonia next_packet: {e}")),
            };
            if packet.track_id() != self.track_id {
                continue;
            }
            let packet_frame = ts_frames(self.time_base, packet.ts, self.native_rate);
            let decoded = match self.decoder.decode(&packet) {
                Ok(d) => d,
                Err(symphonia::core::errors::Error::DecodeError(_)) => continue,
                Err(e) => return Err(anyhow!("symphonia decode: {e}")),
            };
            let spec = *decoded.spec();
            // HE-AAC：symphonia 只解出半速率的 LC 核心（不支持 SBR），按容器速率摆放会变成断续加速的音频。
            if (spec.rate as f64 - self.native_rate).abs() > 0.5 {
                return Err(anyhow!(
                    "decoded rate {} differs from container rate {} (HE-AAC/SBR not supported)",
                    spec.rate,
                    self.native_rate
                ));
            }
            let mut buffer = SampleBuffer::<f32>::new(decoded.capacity() as u64, spec);
            buffer.copy_interleaved_ref(decoded);
            let channels = spec.channels.count().max(1);
            let samples = buffer.samples();
            let frames = samples.len() / channels;
            let usable_end = if self.trim_manually { frames.saturating_sub(packet.trim_end as usize) } else { frames };
            let usable_start = if self.trim_manually { (packet.trim_start as usize).min(usable_end) } else { 0 };
            let limit = self.end_frame.map(|end| end - self.start_frame);
            let mut out = Vec::with_capacity(frames * 2);
            for (i, f) in (usable_start..usable_end).enumerate() {
                let idx = packet_frame + i as i64 - self.start_frame;
                if idx < self.emitted {
                    continue;
                }
                if limit.is_some_and(|l| idx >= l) {
                    self.done = true;
                    break;
                }
                if self.emitted < idx {
                    self.last_gap_end = idx;
                }
                while self.emitted < idx {
                    out.push(0.0);
                    out.push(0.0);
                    self.emitted += 1;
                }
                let left = samples[f * channels];
                let right = if channels > 1 { samples[f * channels + 1] } else { left };
                out.push(left);
                out.push(right);
                self.emitted += 1;
            }
            if !out.is_empty() {
                return Ok(Some(out));
            }
        }
    }
}

/// 固定比率带限重采样（Kaiser 窗 sinc，多相表 + 相位线性插值）。输出帧 n 对应输入位置 n·step，
/// 两边起点对齐、无群延迟，时间坐标在重采样前后保持一致。
struct Resampler {
    step: f64,
    half_taps: usize,
    table: Vec<f32>,
    input: Vec<f32>,
    base: i64,
    produced: u64,
}

impl Resampler {
    fn new(input_rate: u32, output_rate: u32) -> Self {
        let step = input_rate as f64 / output_rate as f64;
        let cutoff = (output_rate as f64 / input_rate as f64).min(1.0) * 0.95;
        // 2 倍以上降采样时 sinc 按比率展宽，抽头数跟着放大，过渡带才不至于吃进 20kHz 以下；48k/44.1k 互转比率不足 2，不变。
        let half_taps = RESAMPLE_HALF_TAPS * (step.floor() as usize).max(1);
        let taps = half_taps * 2;
        let mut table = vec![0f32; (RESAMPLE_PHASES + 1) * taps];
        let i0_beta = bessel_i0(KAISER_BETA);
        for p in 0..=RESAMPLE_PHASES {
            let frac = p as f64 / RESAMPLE_PHASES as f64;
            for k in 0..taps {
                // 抽头 k 对应输入 floor(x) − half + 1 + k，与 x 的距离：
                let t = (k as f64 - (half_taps as f64 - 1.0)) - frac;
                let ratio = t / half_taps as f64;
                let window = if ratio.abs() >= 1.0 {
                    0.0
                } else {
                    bessel_i0(KAISER_BETA * (1.0 - ratio * ratio).sqrt()) / i0_beta
                };
                let x = std::f64::consts::PI * cutoff * t;
                let sinc = if x.abs() < 1e-12 { 1.0 } else { x.sin() / x };
                table[p * taps + k] = (cutoff * sinc * window) as f32;
            }
        }
        Resampler { step, half_taps, table, input: Vec::new(), base: 0, produced: 0 }
    }

    fn push(&mut self, chunk: &[f32]) {
        self.input.extend_from_slice(chunk);
    }

    fn drain(&mut self, flush: bool, out: &mut Vec<f32>) {
        let taps = self.half_taps * 2;
        let half = self.half_taps as i64;
        let available_end = self.base + (self.input.len() / 2) as i64;
        loop {
            let x = self.produced as f64 * self.step;
            let i0 = x.floor() as i64;
            if (!flush && i0 + half >= available_end) || (flush && i0 >= available_end) {
                break;
            }
            let phase = (x - i0 as f64) * RESAMPLE_PHASES as f64;
            let p = (phase.floor() as usize).min(RESAMPLE_PHASES - 1);
            let w = (phase - p as f64) as f32;
            let row0 = &self.table[p * taps..(p + 1) * taps];
            let row1 = &self.table[(p + 1) * taps..(p + 2) * taps];
            let (mut left, mut right) = (0f32, 0f32);
            for k in 0..taps {
                let idx = i0 - half + 1 + k as i64;
                if idx < self.base || idx >= available_end {
                    continue;
                }
                let coef = row0[k] + (row1[k] - row0[k]) * w;
                let j = (idx - self.base) as usize * 2;
                left += self.input[j] * coef;
                right += self.input[j + 1] * coef;
            }
            out.push(left);
            out.push(right);
            self.produced += 1;
        }
        let keep_from = ((self.produced as f64 * self.step).floor() as i64 - half).max(self.base);
        let drop = (keep_from - self.base) as usize;
        if drop > 0 {
            self.input.drain(..(drop * 2).min(self.input.len()));
            self.base = keep_from;
        }
    }
}

pub(super) fn bessel_i0(x: f64) -> f64 {
    let mut sum = 1.0;
    let mut term = 1.0;
    let half = x / 2.0;
    for k in 1..50 {
        term *= (half / k as f64) * (half / k as f64);
        sum += term;
        if term < 1e-12 * sum {
            break;
        }
    }
    sum
}

// ---------- 流式 WAV ----------

/// 边算边写立体声 WAV，结束时回填长度、原子改名。
struct WavStreamWriter {
    writer: Option<BufWriter<File>>,
    tmp: std::path::PathBuf,
    target: std::path::PathBuf,
    frames: u64,
    float_output: bool,
}

impl WavStreamWriter {
    fn create(path: &Path, sample_rate: u32, float_output: bool) -> Result<Self> {
        let tmp = path.with_extension("wav.tmp");
        let file = File::create(&tmp).with_context(|| format!("create {}", tmp.display()))?;
        let mut writer = BufWriter::with_capacity(1 << 16, file);
        let (format_tag, fmt_size, bits_per_sample): (u16, u32, u16) = if float_output {
            (3, 18, 32)
        } else {
            (1, 16, 16)
        };
        let block_align = 2 * (bits_per_sample / 8);
        writer.write_all(b"RIFF")?;
        writer.write_all(&0u32.to_le_bytes())?;
        writer.write_all(b"WAVEfmt ")?;
        writer.write_all(&fmt_size.to_le_bytes())?;
        writer.write_all(&format_tag.to_le_bytes())?;
        writer.write_all(&2u16.to_le_bytes())?;
        writer.write_all(&sample_rate.to_le_bytes())?;
        writer.write_all(&(sample_rate * u32::from(block_align)).to_le_bytes())?;
        writer.write_all(&block_align.to_le_bytes())?;
        writer.write_all(&bits_per_sample.to_le_bytes())?;
        if float_output {
            writer.write_all(&0u16.to_le_bytes())?; // WAVEFORMATEX cbSize
            writer.write_all(b"fact")?;
            writer.write_all(&4u32.to_le_bytes())?;
            writer.write_all(&0u32.to_le_bytes())?; // dwSampleLength
        }
        writer.write_all(b"data")?;
        writer.write_all(&0u32.to_le_bytes())?;
        Ok(WavStreamWriter { writer: Some(writer), tmp, target: path.to_path_buf(), frames: 0, float_output })
    }

    fn write(&mut self, samples: &[f32], gain: f32) -> Result<()> {
        let writer = self.writer.as_mut().ok_or_else(|| anyhow!("wav writer finished"))?;
        if self.float_output {
            for s in samples {
                writer.write_all(&(s * gain).to_le_bytes())?;
            }
        } else {
            for s in samples {
                let v = ((s * gain).clamp(-1.0, 1.0) * 32767.0).round() as i16;
                writer.write_all(&v.to_le_bytes())?;
            }
        }
        self.frames += (samples.len() / 2) as u64;
        Ok(())
    }

    fn finish(mut self) -> Result<u64> {
        let (bytes_per_frame, data_size_offset) = if self.float_output { (8, 54) } else { (4, 40) };
        let data_len = self.frames * bytes_per_frame;
        let riff_size = data_size_offset - 4 + data_len;
        if riff_size > u32::MAX as u64 {
            return Err(anyhow!("splice output too large"));
        }
        let mut writer = self.writer.take().ok_or_else(|| anyhow!("wav writer finished"))?;
        writer.flush()?;
        let mut file = writer.into_inner().map_err(|e| anyhow!("flush wav: {e}"))?;
        file.seek(SeekFrom::Start(4))?;
        file.write_all(&(riff_size as u32).to_le_bytes())?;
        if self.float_output {
            file.seek(SeekFrom::Start(46))?;
            file.write_all(&(self.frames as u32).to_le_bytes())?;
        }
        file.seek(SeekFrom::Start(data_size_offset))?;
        file.write_all(&(data_len as u32).to_le_bytes())?;
        file.sync_all()?;
        drop(file);
        std::fs::rename(&self.tmp, &self.target).with_context(|| format!("rename {}", self.target.display()))?;
        Ok(self.frames)
    }
}

impl Drop for WavStreamWriter {
    fn drop(&mut self) {
        // finish() 成功后 tmp 已改名；失败/取消时清掉半成品。
        let _ = std::fs::remove_file(&self.tmp);
    }
}
