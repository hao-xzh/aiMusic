//! 智能切歌渲染桥接片段（阶段 3）：把“上一首出段 + 下一首入段”离线混成一段 WAV，
//! 由辅播放器播放；节拍匹配在这里做到采样级。
//!
//! 片段布局 T = [导入段 leadIn：上一首原声] + [过渡段 D：两轨变速对拍 + 效果自动化]
//!              + [尾段 tail：下一首原声]。导入段/尾段与主播放器播放的是同一内容（速度 1 时
//!              WSOLA 恒等），Kotlin 在这两处做“相同内容”交接。
//!
//! 对齐：每轨按主播放器的条目裁剪状态决定是否做 gapless 裁剪（ExoPlayer 在有头裁剪时
//! 不裁 encoder delay），保证片段与主播放器同一时间轴。

use anyhow::{anyhow, Context, Result};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::fs::File;
use std::io::{BufWriter, Seek, SeekFrom, Write};
use std::path::Path;
use symphonia::core::audio::SampleBuffer;
use symphonia::core::codecs::{DecoderOptions, CODEC_TYPE_NULL};
use symphonia::core::formats::{FormatOptions, SeekMode, SeekTo};
use symphonia::core::io::MediaSourceStream;
use symphonia::core::meta::MetadataOptions;
use symphonia::core::probe::Hint;
use symphonia::core::units::Time;

use super::analysis::AnalysisControl;

const WSOLA_FRAME: usize = 1024;
pub(super) const WSOLA_HOP: usize = WSOLA_FRAME / 2;
const WSOLA_SEARCH: usize = 256;
const DECIMATE: usize = 4;
pub(super) const PRE_ROLL_S: f64 = 1.0;
const FX_CHUNK: usize = 32;
/// 音色保护（2026-10-29 用户裁决：音色不能变）：人声可闻时高通最高掐到这里（只去低音，不碰人声基频/胸腔），低通回到直通。
const VOCAL_SAFE_HIGHPASS_HZ: f32 = 100.0;
const VOCAL_SAFE_LOWPASS_HZ: f32 = 20_000.0;

/// 高解析度音频的时基倍数：按帧数写的窗长/块长都是在 ≤48k 下标定的，2 倍、4 倍采样率时乘上它，时长不变。≤48k 恒为 1。
pub(super) fn rate_scale(sr: f64) -> usize {
    ((sr / 48_000.0).ceil() as usize).max(1)
}

/// 两个截止频率按对数刻度插值（w=0 取 from，w=1 取 to）。
fn blend_log_hz(from: f32, to: f32, w: f32) -> f32 {
    (from.ln() + (to.ln() - from.ln()) * w).exp()
}
const LIMIT_THRESHOLD: f32 = 0.97;
/// 速度比上限：普通规划只给 ±8%，DJ 拼接（下一首重叠后回到原速）放宽到 ±16%。
const MAX_RATE_DELTA: f64 = 0.17;

/// 分离出的伴奏轨（Kotlin 用 Open-Unmix 对接缝窗口做的人声/伴奏分离）：交错立体声裸文件，固定 44.1k（本轨不是这个采样率时渲染端重采样）。
/// 在过渡进度 [from_t, to_t] 内用它替代原声（上一首去掉残留人声/和声；下一首换低音前只出伴奏），边界做短交叉。
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StemArgs {
    pub path: String,
    /// 伴奏文件第 0 帧对应的源时间（毫秒）。
    pub start_ms: f64,
    pub from_t: f64,
    pub to_t: f64,
    #[serde(default = "default_stem_fade_ms")]
    pub fade_ms: f64,
    /// 下一层（Mixtape 分层交接）：在它自己的 [from_t, to_t] 内替代这一层的结果——比如上一首先换成伴奏，
    /// 换段之后再换成只剩和声/旋律的那层（鼓与贝斯交给下一首）。
    #[serde(default)]
    pub next: Option<Box<StemArgs>>,
}

fn default_stem_fade_ms() -> f64 {
    250.0
}

fn default_stem_gain() -> f32 {
    1.0
}

fn deserialize_stem_gain<'de, D: serde::Deserializer<'de>>(deserializer: D) -> std::result::Result<f32, D::Error> {
    let gain = f32::deserialize(deserializer)?;
    if !gain.is_finite() || !(0.0..=2.0).contains(&gain) {
        return Err(serde::de::Error::custom("stemGain must be finite and within 0..=2"));
    }
    Ok(gain)
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DeckArgs {
    pub track_id: i64,
    pub url: String,
    /// Kotlin 从 Media3 播放缓存读出的完整音频（临时文件，Kotlin 负责删除）；缺失时按 url 下载。
    #[serde(default)]
    pub path: Option<String>,
    /// 本轨在过渡中的起点（源坐标毫秒）：上一首 = t=0 时的位置；下一首 = 入点。
    pub start_ms: f64,
    /// 与主播放器一致：条目没有头裁剪时 ExoPlayer 会按 gapless 元数据裁掉 encoder delay。
    pub gapless: bool,
    /// 响度对齐线性增益，与主播放器对该曲的增益一致（烘焙进片段，辅播放器增益为 1）。
    pub gain: f32,
    /// 已烘焙条目只给原始分轨补上整曲增益，避免对条目原声再次衰减。
    #[serde(default = "default_stem_gain", deserialize_with = "deserialize_stem_gain")]
    pub stem_gain: f32,
    /// 可选的伴奏轨替代（见 [StemArgs]）。
    #[serde(default)]
    pub stem: Option<StemArgs>,
}

impl DeckArgs {
    pub fn source(&self) -> super::AudioSource {
        super::AudioSource {
            path: self.path.as_deref().filter(|p| !p.is_empty()).map(Into::into),
            url: self.url.clone(),
            cache_only: false,
        }
    }
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RenderArgs {
    pub outgoing: DeckArgs,
    pub incoming: DeckArgs,
    pub duration_ms: f64,
    pub lead_in_ms: f64,
    pub tail_ms: f64,
    /// 下一首 BPM / 上一首 BPM（已折算半拍/倍拍）；None = 不变速。
    pub tempo_ratio: Option<f64>,
    pub outgoing_beat_ms: Option<f64>,
    /// 风格目录里的一条风格（outgoing/incoming 自动化 + fx）。
    pub style: Value,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RenderOutput {
    pub path: String,
    pub sample_rate: u32,
    pub channels: u32,
    pub frames: u64,
    pub lead_in_ms: f64,
    pub transition_ms: f64,
    pub tail_start_ms: f64,
    pub total_ms: f64,
    /// 片段 0 点对应的上一首源位置。
    pub outgoing_segment_start_ms: f64,
    /// 尾段起点对应的下一首源位置（变速后实际走到的位置）。
    pub incoming_tail_start_source_ms: f64,
    pub tempo_ratio: Option<f64>,
    pub limiter_reduction_db: f32,
}

/// 局部拍网格（秒），用来校准速度比；没有就沿用规划器给的速度比。
pub struct LocalBeats<'a> {
    pub outgoing: Option<&'a [f32]>,
    pub incoming: Option<&'a [f32]>,
}

pub fn render(
    outgoing_path: &Path,
    incoming_path: &Path,
    args: &RenderArgs,
    beats: LocalBeats<'_>,
    output_path: &Path,
    control: &AnalysisControl,
) -> Result<RenderOutput> {
    let style = Style::parse(&args.style)?;
    let lead_s = args.lead_in_ms.max(0.0) / 1000.0;
    let dur_s = args.duration_ms / 1000.0;
    let tail_s = args.tail_ms.max(0.0) / 1000.0;
    if dur_s <= 0.5 {
        return Err(anyhow!("transition too short: {dur_s:.2}s"));
    }
    let a_start_s = args.outgoing.start_ms / 1000.0;
    let b_start_s = args.incoming.start_ms / 1000.0;
    let ratio = refine_tempo_ratio(args.tempo_ratio, &beats, a_start_s, b_start_s, dur_s);

    // 先探测采样率（两轨必须一致，片段与两条播放链共用时间尺度）。
    let sample_rate = probe_sample_rate(outgoing_path)?;
    if probe_sample_rate(incoming_path)? != sample_rate {
        return Err(anyhow!("sample rate mismatch"));
    }
    let sr = sample_rate as f64;
    let lead_f = (lead_s * sr).round() as usize;
    let dur_f = (dur_s * sr).round() as usize;
    let tail_f = (tail_s * sr).round() as usize;

    let rate_a = |o: usize| -> f64 {
        if o < lead_f {
            1.0
        } else {
            let t = ((o - lead_f) as f64 / dur_f as f64).min(1.0) as f32;
            1.0 + style.outgoing.value(Param::Tempo, t) as f64 * (ratio.unwrap_or(1.0) - 1.0)
        }
    };
    let rate_b = |o: usize| -> f64 {
        if o >= dur_f {
            1.0
        } else {
            let t = (o as f64 / dur_f as f64) as f32;
            1.0 + style.incoming.value(Param::Tempo, t) as f64 * (1.0 / ratio.unwrap_or(1.0) - 1.0)
        }
    };

    control.check("render decode outgoing")?;
    let a_out_frames = lead_f + dur_f;
    let a_input_s = consumed_seconds(&rate_a, a_out_frames, sr);
    let a_seg_start_s = a_start_s - lead_s;
    let a_input = decode_segment(outgoing_path, a_seg_start_s - hop_s(sr), a_input_s + 2.0 * hop_s(sr) + 0.2, args.outgoing.gapless, control)?;
    control.check("render decode incoming")?;
    let b_out_frames = dur_f + tail_f;
    let b_input_s = consumed_seconds(&rate_b, b_out_frames, sr);
    let b_input = decode_segment(incoming_path, b_start_s - hop_s(sr), b_input_s + 2.0 * hop_s(sr) + 0.2, args.incoming.gapless, control)?;

    control.check("render stretch")?;
    let a_stretched = wsola(&a_input, a_out_frames, &rate_a, sr, control)?;
    let b_stretched = wsola(&b_input, b_out_frames, &rate_b, sr, control)?;

    control.check("render fx")?;
    let beat_ms = args.outgoing_beat_ms.filter(|v| v.is_finite() && (250.0..=1500.0).contains(v)).unwrap_or(500.0);
    // 旧的双播放器渲染桥接：不走音色保护（DJ/Mixtape 只用拼接路径）。
    let a_fx = apply_deck(&a_stretched.samples, &style.outgoing, &style.fx, sample_rate, beat_ms, args.outgoing.gain, |o| {
        if o < lead_f { 0.0 } else { ((o - lead_f) as f32 / dur_f as f32).min(1.0) }
    }, |_| 0.0);
    let b_fx = apply_deck(&b_stretched.samples, &style.incoming, &style.fx, sample_rate, beat_ms, args.incoming.gain, |o| {
        (o as f32 / dur_f as f32).min(1.0)
    }, |_| 0.0);

    let total_f = lead_f + dur_f + tail_f;
    let mut mix = vec![0f32; total_f * 2];
    for o in 0..a_out_frames.min(total_f) {
        mix[o * 2] += a_fx[o * 2];
        mix[o * 2 + 1] += a_fx[o * 2 + 1];
    }
    for o in 0..b_out_frames {
        let at = lead_f + o;
        if at >= total_f {
            break;
        }
        mix[at * 2] += b_fx[o * 2];
        mix[at * 2 + 1] += b_fx[o * 2 + 1];
    }
    let reduction_db = limit(&mut mix, lead_f, lead_f + dur_f, sample_rate);
    write_wav(output_path, &mix, sample_rate)?;

    // 尾段起点（输出帧 lead_f + dur_f）对应下一首的实际源位置 = WSOLA 选中的输入帧位置。
    let b_tail_input_frame = b_stretched.input_position(dur_f) - b_stretched.hop as f64;
    Ok(RenderOutput {
        path: output_path.to_string_lossy().to_string(),
        sample_rate,
        channels: 2,
        frames: total_f as u64,
        lead_in_ms: lead_f as f64 * 1000.0 / sr,
        transition_ms: dur_f as f64 * 1000.0 / sr,
        tail_start_ms: (lead_f + dur_f) as f64 * 1000.0 / sr,
        total_ms: total_f as f64 * 1000.0 / sr,
        outgoing_segment_start_ms: a_seg_start_s * 1000.0,
        incoming_tail_start_source_ms: args.incoming.start_ms + b_tail_input_frame * 1000.0 / sr,
        tempo_ratio: ratio,
        limiter_reduction_db: reduction_db,
    })
}

pub(super) fn hop_s(sr: f64) -> f64 {
    (WSOLA_HOP * rate_scale(sr)) as f64 / sr
}

pub(super) fn consumed_seconds(rate: &dyn Fn(usize) -> f64, out_frames: usize, sr: f64) -> f64 {
    let scale = rate_scale(sr);
    let hop = WSOLA_HOP * scale;
    let mut total = 0.0;
    let mut o = 0;
    while o < out_frames {
        total += rate(o) * hop as f64;
        o += hop;
    }
    total / sr + ((WSOLA_FRAME + WSOLA_SEARCH) * scale) as f64 / sr
}

/// 用局部拍点回归出的拍长校准速度比；与规划值偏差过大（检测错位）时保留规划值。
pub(super) fn refine_tempo_ratio(planned: Option<f64>, beats: &LocalBeats<'_>, a_start_s: f64, b_start_s: f64, dur_s: f64) -> Option<f64> {
    let planned = planned?;
    let period_a = beats.outgoing.and_then(|b| local_period(b, a_start_s - 4.0, a_start_s + dur_s + 2.0));
    let period_b = beats.incoming.and_then(|b| local_period(b, b_start_s - 1.0, b_start_s + dur_s + 4.0));
    let refined = match (period_a, period_b) {
        (Some(pa), Some(pb)) if pb > 0.0 => {
            let mut r = pa / pb;
            while r > 1.5 {
                r /= 2.0;
            }
            while r < 0.67 {
                r *= 2.0;
            }
            r
        }
        _ => return Some(planned).filter(|r| (r - 1.0).abs() <= MAX_RATE_DELTA),
    };
    let chosen = if (refined - planned).abs() <= 0.03 { refined } else { planned };
    Some(chosen).filter(|r| (r - 1.0).abs() <= MAX_RATE_DELTA)
}

/// 窗口内拍点对序号做最小二乘直线拟合，斜率 = 拍长（秒）。
fn local_period(beats: &[f32], from_s: f64, to_s: f64) -> Option<f64> {
    let points: Vec<f64> = beats.iter().map(|b| *b as f64).filter(|b| *b >= from_s && *b <= to_s).collect();
    if points.len() < 8 {
        return None;
    }
    let n = points.len() as f64;
    let mean_i = (n - 1.0) / 2.0;
    let mean_t = points.iter().sum::<f64>() / n;
    let mut num = 0.0;
    let mut den = 0.0;
    for (i, t) in points.iter().enumerate() {
        let di = i as f64 - mean_i;
        num += di * (t - mean_t);
        den += di * di;
    }
    let period = num / den;
    (0.25..=1.5).contains(&period).then_some(period)
}

// ---------- 解码 ----------

pub(super) fn open(path: &Path, gapless: bool) -> Result<Box<dyn symphonia::core::formats::FormatReader>> {
    let file = File::open(path).with_context(|| format!("open {}", path.display()))?;
    let mss = MediaSourceStream::new(Box::new(file), Default::default());
    let mut hint = Hint::new();
    if let Some(ext) = path.extension().and_then(|s| s.to_str()) {
        hint.with_extension(ext);
    }
    let options = FormatOptions {
        enable_gapless: gapless,
        ..Default::default()
    };
    let probed = symphonia::default::get_probe()
        .format(&hint, mss, &options, &MetadataOptions::default())
        .map_err(|e| anyhow!("symphonia probe: {e}"))?;
    Ok(probed.format)
}

pub(super) fn probe_sample_rate(path: &Path) -> Result<u32> {
    let format = open(path, false)?;
    format
        .tracks()
        .iter()
        .find(|t| t.codec_params.codec != CODEC_TYPE_NULL)
        .and_then(|t| t.codec_params.sample_rate)
        .ok_or_else(|| anyhow!("missing sample rate"))
}

/// 解出从 `start_s` 开始、长 `dur_s` 的立体声交错采样；起点按包时间戳精确定位，
/// 起点之前（含负时间）补零。先回退 1s 预滚，丢掉 seek 后不稳定的首帧。
pub(super) fn decode_segment(path: &Path, start_s: f64, dur_s: f64, gapless: bool, control: &AnalysisControl) -> Result<Vec<f32>> {
    let mut samples = Vec::new();
    let frames = decode_window_packets(path, start_s, dur_s, gapless, false, control, |need, start, packet, channels| {
        if samples.is_empty() {
            samples.resize(need * 2, 0.0);
        }
        for (dst, frame) in samples[start * 2..].chunks_exact_mut(2).zip(stereo_frames(packet, channels)) {
            dst.copy_from_slice(&frame);
        }
        Ok(())
    })?;
    // Renderers expect a full padded window, including requests entirely past EOF.
    samples.resize(frames * 2, 0.0);
    Ok(samples)
}

/// Studio shortens only the final window. Gaps before later audio retain their timestamps.
pub(super) fn decode_pcm_window(
    path: &Path,
    start_s: f64,
    dur_s: f64,
    gapless: bool,
    control: &AnalysisControl,
    output: &mut File,
) -> Result<usize> {
    let mut writer = BufWriter::with_capacity(64 * 1024, output);
    let mut position = 0;
    let mut bytes = Vec::new();
    let frames = decode_window_packets(path, start_s, dur_s, gapless, true, control, |_, start, packet, channels| {
        // Preserve the renderer's timestamp gaps and last-packet-wins overlaps.
        if start != position {
            writer.seek(SeekFrom::Start(start as u64 * 8))?;
        }
        bytes.clear();
        for [left, right] in stereo_frames(packet, channels) {
            bytes.extend_from_slice(&left.to_le_bytes());
            bytes.extend_from_slice(&right.to_le_bytes());
        }
        writer.write_all(&bytes)?;
        position = start + packet.len() / channels;
        Ok(())
    })?;
    writer.flush()?;
    if position < frames {
        writer.get_mut().set_len(frames as u64 * 8)?;
    }
    Ok(frames)
}

fn stereo_frames(samples: &[f32], channels: usize) -> impl Iterator<Item = [f32; 2]> + '_ {
    samples.chunks_exact(channels).map(|frame| [frame[0], frame.get(1).copied().unwrap_or(frame[0])])
}

fn decode_window_packets(
    path: &Path,
    start_s: f64,
    dur_s: f64,
    gapless: bool,
    actual_frames_only: bool,
    control: &AnalysisControl,
    mut write_packet: impl FnMut(usize, usize, &[f32], usize) -> Result<()>,
) -> Result<usize> {
    let mut format = open(path, gapless)?;
    let track = format
        .tracks()
        .iter()
        .find(|t| t.codec_params.codec != CODEC_TYPE_NULL)
        .ok_or_else(|| anyhow!("no audio track"))?;
    let track_id = track.id;
    let sr = track.codec_params.sample_rate.ok_or_else(|| anyhow!("missing sample rate"))? as f64;
    let time_base = track.codec_params.time_base;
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
    let start_frame = (start_s * sr).round() as i64;
    let need = (dur_s * sr).ceil().max(0.0) as usize;
    let end_frame = start_frame + need as i64;
    let mut decoded_end = 0;
    let mut undecoded_tail = false;
    loop {
        control.check("render decode packets")?;
        let packet = match format.next_packet() {
            Ok(p) => p,
            Err(symphonia::core::errors::Error::IoError(ref e))
                if e.kind() == std::io::ErrorKind::UnexpectedEof =>
            {
                break;
            }
            Err(symphonia::core::errors::Error::ResetRequired) if !actual_frames_only => break,
            Err(e) => return Err(anyhow!("symphonia next_packet: {e}")),
        };
        if packet.track_id() != track_id {
            continue;
        }
        let packet_frame = match time_base {
            Some(tb) => {
                let t = tb.calc_time(packet.ts);
                ((t.seconds as f64 + t.frac) * sr).round() as i64
            }
            None => packet.ts as i64,
        };
        if !actual_frames_only && packet_frame > end_frame {
            break;
        }
        if actual_frames_only && packet_frame >= end_frame && decoded_end == need {
            return Ok(need);
        }
        let decoded = match decoder.decode(&packet) {
            Ok(d) => d,
            Err(symphonia::core::errors::Error::DecodeError(_)) => {
                undecoded_tail = true;
                continue;
            }
            Err(e) => return Err(anyhow!("symphonia decode: {e}")),
        };
        let spec = *decoded.spec();
        let mut buffer = SampleBuffer::<f32>::new(decoded.capacity() as u64, spec);
        buffer.copy_interleaved_ref(decoded);
        let channels = spec.channels.count().max(1);
        let samples = buffer.samples();
        let frames = samples.len() / channels;
        let usable_end = frames.saturating_sub(packet.trim_end as usize);
        let usable_start = (packet.trim_start as usize).min(usable_end);
        if usable_start == usable_end {
            continue;
        }
        if actual_frames_only {
            undecoded_tail = false;
            // A valid packet at or beyond the exclusive end proves the gap is internal.
            if packet_frame >= end_frame {
                return Ok(need);
            }
        }
        let offset = packet_frame - start_frame;
        let first = usable_start + offset.min(0).unsigned_abs() as usize;
        let start = offset.max(0) as usize;
        if first >= usable_end || start >= need {
            continue;
        }
        let count = (usable_end - first).min(need - start);
        let packet = &samples[first * channels..(first + count) * channels];
        write_packet(need, start, packet, channels)?;
        decoded_end = decoded_end.max(start + count);
    }
    if actual_frames_only && undecoded_tail {
        return Err(anyhow!("audio ended with an undecodable packet"));
    }
    Ok(if actual_frames_only { decoded_end } else { need })
}

// ---------- 变速（WSOLA）----------

pub(super) struct Stretched {
    pub(super) samples: Vec<f32>,
    /// 每个输出帧块（hop）选中的输入帧起点。
    chosen: Vec<f64>,
    hop: usize,
}

impl Stretched {
    /// 输出帧 `o` 对应的输入帧位置（按所在帧块的选中位置推算）。
    pub(super) fn input_position(&self, o: usize) -> f64 {
        let k = (o / self.hop).min(self.chosen.len().saturating_sub(1));
        self.chosen.get(k).copied().unwrap_or(0.0) + (o - k * self.hop) as f64
    }
}

/// 变速不变调（WSOLA，相关搜索用降采样单声道）。输入从 -HOP 帧开始（前置一个 hop
/// 让首个输出帧有完整的重叠），输出丢掉前 HOP 帧。速度为 1 时严格沿用自然续接位置，
/// 输出与输入逐样本一致——片段导入/尾段因此与主播放器内容相同。
pub(super) fn wsola(input: &[f32], out_frames: usize, rate: &dyn Fn(usize) -> f64, sr: f64, control: &AnalysisControl) -> Result<Stretched> {
    let scale = rate_scale(sr);
    let (frame_len, hop, decimate) = (WSOLA_FRAME * scale, WSOLA_HOP * scale, DECIMATE * scale);
    let in_frames = input.len() / 2;
    let window: Vec<f32> = (0..frame_len)
        .map(|i| 0.5 - 0.5 * (std::f32::consts::TAU * i as f32 / frame_len as f32).cos())
        .collect();
    let mono: Vec<f32> = (0..in_frames / decimate)
        .map(|i| {
            let mut s = 0.0;
            for j in 0..decimate {
                let f = i * decimate + j;
                s += input[f * 2] + input[f * 2 + 1];
            }
            s
        })
        .collect();
    let total_out = out_frames + hop;
    let mut out = vec![0f32; (total_out + frame_len) * 2];
    let mut chosen_positions: Vec<f64> = Vec::new();
    let mut nominal = 0.0f64;
    let mut previous: Option<usize> = None;
    let mut k = 0usize;
    while k * hop < total_out {
        if k % 256 == 0 {
            control.check("render wsola")?;
        }
        let out_frame = k * hop;
        let logical = out_frame.saturating_sub(hop);
        let r = rate(logical);
        let target = nominal.round().max(0.0) as usize;
        let chosen = match previous {
            None => target,
            Some(prev) => {
                let natural = prev + hop;
                if (r - 1.0).abs() < 1e-9 && (rate(logical.saturating_sub(hop)) - 1.0).abs() < 1e-9 {
                    natural
                } else {
                    best_offset(&mono, natural, target, in_frames, scale)
                }
            }
        };
        if chosen + frame_len > in_frames {
            break;
        }
        for i in 0..frame_len {
            let w = window[i];
            let src = (chosen + i) * 2;
            let dst = (out_frame + i) * 2;
            out[dst] += input[src] * w;
            out[dst + 1] += input[src + 1] * w;
        }
        chosen_positions.push(chosen as f64);
        previous = Some(chosen);
        nominal += hop as f64 * r;
        k += 1;
    }
    // 去掉前置的一个 hop；之后输出帧 o 对应帧块 k+1。
    let samples = out[hop * 2..(hop + out_frames) * 2].to_vec();
    Ok(Stretched {
        samples,
        chosen: chosen_positions.into_iter().skip(1).collect(),
        hop,
    })
}

/// 在 target±SEARCH 内找与“上一帧自然续接”最像的位置：先在 1/4 降采样上粗搜，再全速率细化。
fn best_offset(mono: &[f32], natural: usize, target: usize, in_frames: usize, scale: usize) -> usize {
    let (frame_len, decimate) = (WSOLA_FRAME * scale, DECIMATE * scale);
    let len_d = frame_len / decimate / 2;
    let natural_d = natural / decimate;
    let target_d = target / decimate;
    let search_d = WSOLA_SEARCH * scale / decimate;
    let max_start = (in_frames.saturating_sub(frame_len)) / decimate;
    if natural_d + len_d >= mono.len() {
        return target.min(in_frames.saturating_sub(frame_len));
    }
    let mut best = target_d.min(max_start);
    let mut best_score = f32::NEG_INFINITY;
    let lo = target_d.saturating_sub(search_d);
    let hi = (target_d + search_d).min(max_start);
    for cand in lo..=hi {
        if cand + len_d >= mono.len() {
            break;
        }
        let mut dot = 0.0f32;
        let mut energy = 1e-9f32;
        for i in 0..len_d {
            let a = mono[natural_d + i];
            let b = mono[cand + i];
            dot += a * b;
            energy += b * b;
        }
        let score = dot / energy.sqrt();
        if score > best_score {
            best_score = score;
            best = cand;
        }
    }
    (best * decimate).min(in_frames.saturating_sub(frame_len))
}

// ---------- 效果链与自动化 ----------

#[derive(Clone, Copy, PartialEq, Eq)]
pub(super) enum Param {
    Input,
    Lowpass,
    Highpass,
    Dry,
    Echo,
    Reverb,
    Gain,
    Tempo,
    /// 低通/高通的 Q（DJ 共振扫频）。
    Resonance,
    /// 三段 EQ 线性增益（低 < 250Hz、中、高 > 2.5kHz）；全为 1 时逐样本直通。
    EqLow,
    EqMid,
    EqHigh,
    /// 回声反馈；缺省用风格 fx.echoFeedback，接近 1 = echo freeze。
    Feedback,
    /// 循环滚动长度（拍）；0 = 关。循环起点吸附到该长度的网格（过渡 t=0 在拍上）。
    Roll,
    /// 唱机速度（1 = 正常，0 = 停住，负数 = 倒转）：刹车 / 倒带。
    Speed,
}

impl Param {
    fn key(self) -> &'static str {
        match self {
            Param::Input => "input",
            Param::Lowpass => "lowpass",
            Param::Highpass => "highpass",
            Param::Dry => "dry",
            Param::Echo => "echo",
            Param::Reverb => "reverb",
            Param::Gain => "gain",
            Param::Tempo => "tempo",
            Param::Resonance => "resonance",
            Param::EqLow => "eqLow",
            Param::EqMid => "eqMid",
            Param::EqHigh => "eqHigh",
            Param::Feedback => "feedback",
            Param::Roll => "roll",
            Param::Speed => "speed",
        }
    }

    fn neutral(self) -> f32 {
        match self {
            Param::Input | Param::Dry | Param::Gain => 1.0,
            Param::Lowpass => 20_000.0,
            Param::Highpass => 20.0,
            Param::Echo | Param::Reverb | Param::Tempo => 0.0,
            Param::Resonance => std::f32::consts::FRAC_1_SQRT_2,
            Param::EqLow | Param::EqMid | Param::EqHigh | Param::Speed => 1.0,
            Param::Feedback => 0.5,
            Param::Roll => 0.0,
        }
    }

    const ALL: [Param; 15] = [
        Param::Input,
        Param::Lowpass,
        Param::Highpass,
        Param::Dry,
        Param::Echo,
        Param::Reverb,
        Param::Gain,
        Param::Tempo,
        Param::Resonance,
        Param::EqLow,
        Param::EqMid,
        Param::EqHigh,
        Param::Feedback,
        Param::Roll,
        Param::Speed,
    ];
}

#[derive(Clone, Copy)]
enum Curve {
    Linear,
    Smooth,
    EqualPowerIn,
    EqualPowerOut,
    EaseIn(f32),
    EaseOut(f32),
    /// 保持上一个值，到达点才跳到新值（循环滚动的长度切换）。
    Step,
}

impl Curve {
    fn parse(name: Option<&str>) -> Curve {
        match name {
            None | Some("linear") => Curve::Linear,
            Some("smooth") => Curve::Smooth,
            Some("equal-power-in") => Curve::EqualPowerIn,
            Some("equal-power-out") => Curve::EqualPowerOut,
            Some("step") => Curve::Step,
            Some(n) if n.starts_with("ease-in-") => Curve::EaseIn(n[8..].parse().unwrap_or(2.0)),
            Some(n) if n.starts_with("ease-out-") => Curve::EaseOut(n[9..].parse().unwrap_or(2.0)),
            _ => Curve::Linear,
        }
    }

    fn shape(self, u: f32) -> f32 {
        match self {
            Curve::Linear => u,
            Curve::Smooth => u * u * (3.0 - 2.0 * u),
            Curve::EqualPowerIn => (u * std::f32::consts::FRAC_PI_2).sin(),
            Curve::EqualPowerOut => 1.0 - (u * std::f32::consts::FRAC_PI_2).cos(),
            Curve::EaseIn(p) => u.powf(p),
            Curve::EaseOut(p) => 1.0 - (1.0 - u).powf(p),
            Curve::Step => {
                if u >= 1.0 {
                    1.0
                } else {
                    0.0
                }
            }
        }
    }
}

struct Automation {
    times: Vec<f32>,
    values: Vec<f32>,
    curves: Vec<Curve>,
    log: bool,
}

impl Automation {
    fn value(&self, t: f32) -> f32 {
        if self.times.is_empty() {
            return 0.0;
        }
        if t <= self.times[0] {
            return self.values[0];
        }
        for i in 1..self.times.len() {
            if t <= self.times[i] {
                let span = self.times[i] - self.times[i - 1];
                let u = if span <= 0.0 { 1.0 } else { ((t - self.times[i - 1]) / span).clamp(0.0, 1.0) };
                let s = self.curves[i].shape(u);
                let (from, to) = (self.values[i - 1], self.values[i]);
                return if self.log && from > 0.0 && to > 0.0 {
                    (from.ln() + (to.ln() - from.ln()) * s).exp()
                } else {
                    from + (to - from) * s
                };
            }
        }
        *self.values.last().unwrap_or(&0.0)
    }
}

pub(super) struct Deck {
    automations: Vec<(Param, Automation)>,
}

impl Deck {
    fn parse(value: Option<&Value>) -> Deck {
        let mut automations = Vec::new();
        if let Some(obj) = value.and_then(Value::as_object) {
            for param in Param::ALL {
                let Some(a) = obj.get(param.key()) else { continue };
                let Some(points) = a.get("points").and_then(Value::as_array) else { continue };
                let mut times = Vec::new();
                let mut values = Vec::new();
                let mut curves = Vec::new();
                for p in points {
                    times.push(p.get("t").and_then(Value::as_f64).unwrap_or(0.0) as f32);
                    values.push(p.get("v").and_then(Value::as_f64).unwrap_or(param.neutral() as f64) as f32);
                    curves.push(Curve::parse(p.get("curve").and_then(Value::as_str)));
                }
                let log = a.get("log").and_then(Value::as_bool).unwrap_or(false);
                automations.push((param, Automation { times, values, curves, log }));
            }
        }
        Deck { automations }
    }

    pub(super) fn value(&self, param: Param, t: f32) -> f32 {
        self.automations
            .iter()
            .find(|(p, _)| *p == param)
            .map(|(_, a)| a.value(t))
            .unwrap_or_else(|| param.neutral())
    }

    fn has(&self, param: Param) -> bool {
        self.automations.iter().any(|(p, _)| *p == param)
    }
}

pub(super) struct Fx {
    echo_beats: f32,
    echo_feedback: f32,
    echo_lowpass_hz: f32,
    reverb_seconds: f32,
}

pub(super) struct Style {
    pub(super) outgoing: Deck,
    pub(super) incoming: Deck,
    pub(super) fx: Fx,
    /// DJ 事件锚点（`anchor: "incoming-section"`）的名义进度：风格里低频交换/落拍写在这里，
    /// 拼接渲染按规划器给的实际位置重映射进度。None = 没有事件锚点。
    pub(super) event_anchor_t: Option<f32>,
    /// DJ 专用风格：拼接渲染只对它们做过渡窗口响度匹配等 DJ 处理，普通风格保持原样。
    pub(super) dj_only: bool,
}

impl Style {
    pub(super) fn parse(value: &Value) -> Result<Style> {
        if !value.is_object() {
            return Err(anyhow!("style must be an object"));
        }
        let fx = value.get("fx");
        let num = |key: &str, default: f64| fx.and_then(|f| f.get(key)).and_then(Value::as_f64).unwrap_or(default) as f32;
        Ok(Style {
            outgoing: Deck::parse(value.get("outgoing")),
            incoming: Deck::parse(value.get("incoming")),
            fx: Fx {
                echo_beats: num("echoBeats", 0.75),
                echo_feedback: num("echoFeedback", 0.5).clamp(0.0, 0.85),
                echo_lowpass_hz: num("echoLowpassHz", 3500.0),
                reverb_seconds: num("reverbSeconds", 3.5),
            },
            // incomingKeyLock 不再读取：2026-10-29 音色不变裁决后 B 永远锁调（见 splice.rs）。
            event_anchor_t: value
                .get("anchor")
                .and_then(Value::as_str)
                .filter(|anchor| *anchor == "incoming-section")
                .and_then(|_| value.get("anchorT").and_then(Value::as_f64))
                .map(|v| v as f32)
                .filter(|v| *v > 0.0 && *v < 1.0),
            dj_only: value.get("djOnly").and_then(Value::as_bool).unwrap_or(false),
        })
    }
}

/// 一轨的效果链：唱机速度/循环滚动 → input → 低通 → 高通（可共振）→ 三段 EQ → dry + 回声 + 混响
/// → gain × 响度增益。没写进风格的参数都按中性值直通（与旧风格逐样本一致）。
/// `vocal_guard(o)` 0..1：这一轨人声可闻的权重——为 1 时滤波不进人声频段、不送回声混响、EQ 回中性（音色不变）。
pub(super) fn apply_deck(
    input: &[f32],
    deck: &Deck,
    fx: &Fx,
    sample_rate: u32,
    beat_ms: f64,
    loudness_gain: f32,
    progress: impl Fn(usize) -> f32,
    vocal_guard: impl Fn(usize) -> f32,
) -> Vec<f32> {
    let frames = input.len() / 2;
    let sr = sample_rate as f32;
    let mut out = vec![0f32; input.len()];
    let mut lp = [Biquad::default(), Biquad::default()];
    let mut hp = [Biquad::default(), Biquad::default()];
    let echo_delay = ((fx.echo_beats as f64 * beat_ms / 1000.0) * sample_rate as f64).round().max(1.0) as usize;
    let mut echo = [DelayLine::new(echo_delay), DelayLine::new(echo_delay)];
    let echo_damp_coef = 1.0 - (-2.0 * std::f32::consts::PI * fx.echo_lowpass_hz / sr).exp();
    let mut echo_damp = [0f32; 2];
    let uses_reverb = deck.has(Param::Reverb);
    let mut reverb = if uses_reverb { Some(Reverb::new(sample_rate, fx.reverb_seconds)) } else { None };
    let uses_eq = deck.has(Param::EqLow) || deck.has(Param::EqMid) || deck.has(Param::EqHigh);
    let mut eq = [ThreeBand::new(sr), ThreeBand::new(sr)];
    let uses_feedback = deck.has(Param::Feedback);
    let uses_speed = deck.has(Param::Speed);
    let uses_roll = deck.has(Param::Roll);
    let beat_frames = (beat_ms / 1000.0 * sample_rate as f64).max(64.0);
    let (mut input_gain, mut dry, mut echo_send, mut reverb_send, mut gain) = (1f32, 1f32, 0f32, 0f32, 1f32);
    let (mut eq_low, mut eq_mid, mut eq_high) = (1f32, 1f32, 1f32);
    let mut feedback = fx.echo_feedback;
    let mut speed = 1f64;
    let mut cursor = 0f64;
    let mut roll = Roll::default();
    for o in 0..frames {
        if o % FX_CHUNK == 0 {
            let t = progress(o);
            let w = vocal_guard(o).clamp(0.0, 1.0);
            input_gain = deck.value(Param::Input, t);
            dry = deck.value(Param::Dry, t);
            echo_send = deck.value(Param::Echo, t);
            reverb_send = deck.value(Param::Reverb, t);
            gain = deck.value(Param::Gain, t) * loudness_gain;
            let mut q = deck.value(Param::Resonance, t).clamp(0.3, 12.0);
            let mut lp_hz = deck.value(Param::Lowpass, t).clamp(20.0, sr * 0.45);
            let mut hp_hz = deck.value(Param::Highpass, t).clamp(10.0, sr * 0.45);
            if w > 0.0 {
                // 人声可闻：高通最多掐到 VOCAL_SAFE_HIGHPASS_HZ（只去低音），低通回直通，谐振回 Butterworth，
                // 干声回满、回声/混响不送——歌手的声音原样通过，只有伴奏层参与 DJ 效果。
                lp_hz = blend_log_hz(lp_hz, lp_hz.max(VOCAL_SAFE_LOWPASS_HZ.min(sr * 0.45)), w);
                hp_hz = blend_log_hz(hp_hz, hp_hz.min(VOCAL_SAFE_HIGHPASS_HZ), w);
                q += (q.min(std::f32::consts::FRAC_1_SQRT_2) - q) * w;
                dry += (1.0 - dry) * w;
                echo_send *= 1.0 - w;
                reverb_send *= 1.0 - w;
            }
            for ch in 0..2 {
                lp[ch].set_lowpass(lp_hz, sr, q);
                hp[ch].set_highpass(hp_hz, sr, q);
            }
            if uses_eq {
                eq_low = deck.value(Param::EqLow, t).max(0.0) * (1.0 - w) + w;
                eq_mid = deck.value(Param::EqMid, t).max(0.0) * (1.0 - w) + w;
                eq_high = deck.value(Param::EqHigh, t).max(0.0) * (1.0 - w) + w;
            }
            if uses_feedback {
                feedback = deck.value(Param::Feedback, t).clamp(0.0, 0.97);
            }
            if uses_speed {
                speed = deck.value(Param::Speed, t).clamp(-4.0, 2.0) as f64;
            }
            if uses_roll {
                roll.update(deck.value(Param::Roll, t) as f64 * beat_frames, if uses_speed { cursor } else { o as f64 });
            }
        }
        // 读取位置：唱机速度推动游标；循环滚动把游标折回循环段。都不用时就是 o 本身（逐样本直通）。
        let position = if uses_speed { cursor } else { o as f64 };
        let (read, envelope) = roll.map(position);
        let mut frame = [0f32; 2];
        let mut wet_in = [0f32; 2];
        for ch in 0..2 {
            let source = if uses_speed || roll.active() {
                sample_at(input, read, ch) * envelope
            } else {
                input[o * 2 + ch]
            };
            let x = source * input_gain;
            let mut filtered = hp[ch].process(lp[ch].process(x));
            if uses_eq {
                filtered = eq[ch].process(filtered, eq_low, eq_mid, eq_high);
            }
            let delayed = echo[ch].read();
            echo_damp[ch] += (delayed - echo_damp[ch]) * echo_damp_coef;
            echo[ch].write(filtered * echo_send + echo_damp[ch] * feedback);
            wet_in[ch] = filtered * reverb_send;
            frame[ch] = filtered * dry + delayed;
        }
        if uses_speed {
            cursor = (cursor + speed).clamp(0.0, (frames.saturating_sub(1)) as f64);
        }
        if let Some(r) = reverb.as_mut() {
            let (l, r_out) = r.process(wet_in[0], wet_in[1]);
            frame[0] += l;
            frame[1] += r_out;
        }
        out[o * 2] = frame[0] * gain;
        out[o * 2 + 1] = frame[1] * gain;
    }
    out
}

/// 线性插值读取（游标可以是小数；越界补零）。
fn sample_at(input: &[f32], position: f64, ch: usize) -> f32 {
    let frames = input.len() / 2;
    if position < 0.0 {
        return 0.0;
    }
    let i = position.floor() as usize;
    if i >= frames {
        return 0.0;
    }
    let f = (position - i as f64) as f32;
    let a = input[i * 2 + ch];
    let b = if i + 1 < frames { input[(i + 1) * 2 + ch] } else { a };
    a + (b - a) * f
}

/// 循环滚动：开启或改变长度时，从当前位置所在的网格格起循环；每圈首尾 1.5ms 淡入淡出防爆音。
#[derive(Default)]
struct Roll {
    length: f64,
    start: f64,
}

impl Roll {
    const DECLICK_FRAMES: f64 = 64.0;

    fn update(&mut self, length: f64, position: f64) {
        if length < 32.0 {
            self.length = 0.0;
            return;
        }
        if (length - self.length).abs() > 0.5 {
            self.length = length;
            self.start = (position / length).floor() * length;
        }
    }

    fn active(&self) -> bool {
        self.length > 0.0
    }

    /// 读取位置与淡变包络。
    fn map(&self, position: f64) -> (f64, f32) {
        if !self.active() {
            return (position, 1.0);
        }
        let offset = (position - self.start).rem_euclid(self.length);
        let edge = offset.min(self.length - offset);
        let envelope = (edge / Self::DECLICK_FRAMES).min(1.0) as f32;
        (self.start + offset, envelope)
    }
}

/// 三段 EQ：低 = 250Hz 两级低通（LR4），高 = 2.5kHz 两级高通，中 = 原信号减去两者；增益全为 1 时恒等。
#[derive(Clone, Copy)]
struct ThreeBand {
    low: [Biquad; 2],
    high: [Biquad; 2],
}

impl ThreeBand {
    fn new(sr: f32) -> Self {
        let mut low = [Biquad::default(); 2];
        let mut high = [Biquad::default(); 2];
        for b in low.iter_mut() {
            b.set_lowpass(250.0, sr, std::f32::consts::FRAC_1_SQRT_2);
        }
        for b in high.iter_mut() {
            b.set_highpass(2_500.0, sr, std::f32::consts::FRAC_1_SQRT_2);
        }
        ThreeBand { low, high }
    }

    fn process(&mut self, x: f32, low_gain: f32, mid_gain: f32, high_gain: f32) -> f32 {
        let low_stage = self.low[0].process(x);
        let low = self.low[1].process(low_stage);
        let high_stage = self.high[0].process(x);
        let high = self.high[1].process(high_stage);
        let mid = x - low - high;
        low * low_gain + mid * mid_gain + high * high_gain
    }
}

#[derive(Default, Clone, Copy)]
struct Biquad {
    b0: f32,
    b1: f32,
    b2: f32,
    a1: f32,
    a2: f32,
    z1: f32,
    z2: f32,
}

impl Biquad {
    fn set_lowpass(&mut self, hz: f32, sr: f32, q: f32) {
        let w0 = std::f32::consts::TAU * hz / sr;
        let (cos_w, alpha) = (w0.cos(), w0.sin() / (2.0 * q));
        let a0 = 1.0 + alpha;
        self.b0 = (1.0 - cos_w) / 2.0 / a0;
        self.b1 = (1.0 - cos_w) / a0;
        self.b2 = self.b0;
        self.a1 = -2.0 * cos_w / a0;
        self.a2 = (1.0 - alpha) / a0;
    }

    fn set_highpass(&mut self, hz: f32, sr: f32, q: f32) {
        let w0 = std::f32::consts::TAU * hz / sr;
        let (cos_w, alpha) = (w0.cos(), w0.sin() / (2.0 * q));
        let a0 = 1.0 + alpha;
        self.b0 = (1.0 + cos_w) / 2.0 / a0;
        self.b1 = -(1.0 + cos_w) / a0;
        self.b2 = self.b0;
        self.a1 = -2.0 * cos_w / a0;
        self.a2 = (1.0 - alpha) / a0;
    }

    fn process(&mut self, x: f32) -> f32 {
        let y = self.b0 * x + self.z1;
        self.z1 = self.b1 * x - self.a1 * y + self.z2;
        self.z2 = self.b2 * x - self.a2 * y;
        y
    }
}

struct DelayLine {
    buffer: Vec<f32>,
    index: usize,
}

impl DelayLine {
    fn new(length: usize) -> Self {
        DelayLine { buffer: vec![0.0; length.max(1)], index: 0 }
    }

    fn read(&self) -> f32 {
        self.buffer[self.index]
    }

    fn write(&mut self, value: f32) {
        self.buffer[self.index] = value;
        self.index = (self.index + 1) % self.buffer.len();
    }
}

/// Freeverb 式混响：8 路带阻尼的梳状滤波并联 + 4 路全通串联，右声道错开 23 样本做立体声。
pub(super) struct Reverb {
    combs: [Vec<Comb>; 2],
    allpasses: [Vec<Allpass>; 2],
}

struct Comb {
    line: DelayLine,
    feedback: f32,
    damp: f32,
    store: f32,
}

struct Allpass {
    line: DelayLine,
}

impl Reverb {
    fn new(sample_rate: u32, rt60: f32) -> Self {
        Self::with_decay(sample_rate, rt60.clamp(0.3, 10.0))
    }

    pub(super) fn with_decay(sample_rate: u32, rt60: f32) -> Self {
        const COMBS: [usize; 8] = [1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617];
        const ALLPASSES: [usize; 4] = [556, 441, 341, 225];
        let scale = sample_rate as f32 / 44_100.0;
        let make = |spread: usize| -> (Vec<Comb>, Vec<Allpass>) {
            let combs = COMBS
                .iter()
                .map(|d| {
                    let length = ((d + spread) as f32 * scale) as usize;
                    Comb {
                        line: DelayLine::new(length),
                        feedback: 10f32.powf(-3.0 * length as f32 / (rt60 * sample_rate as f32)),
                        damp: 0.3,
                        store: 0.0,
                    }
                })
                .collect();
            let allpasses = ALLPASSES
                .iter()
                .map(|d| Allpass { line: DelayLine::new(((d + spread) as f32 * scale) as usize) })
                .collect();
            (combs, allpasses)
        };
        let (left_combs, left_all) = make(0);
        let (right_combs, right_all) = make(23);
        Reverb { combs: [left_combs, right_combs], allpasses: [left_all, right_all] }
    }

    pub(super) fn process(&mut self, left: f32, right: f32) -> (f32, f32) {
        let inputs = [left, right];
        let mut out = [0f32; 2];
        for ch in 0..2 {
            let x = inputs[ch] * 0.015;
            let mut acc = 0f32;
            for comb in self.combs[ch].iter_mut() {
                let y = comb.line.read();
                comb.store = y * (1.0 - comb.damp) + comb.store * comb.damp;
                comb.line.write(x + comb.store * comb.feedback);
                acc += y;
            }
            for ap in self.allpasses[ch].iter_mut() {
                let buffered = ap.line.read();
                let y = -acc + buffered;
                ap.line.write(acc + buffered * 0.5);
                acc = y;
            }
            out[ch] = acc * 3.0;
        }
        (out[0], out[1])
    }
}

/// 只在过渡段内工作的峰值限制器（导入段/尾段保持原声，交接处与主播放器一致）。
pub(super) fn limit(mix: &mut [f32], from: usize, to: usize, sample_rate: u32) -> f32 {
    let attack = (-1.0 / (0.001 * sample_rate as f32)).exp();
    let release = (-1.0 / (0.15 * sample_rate as f32)).exp();
    let mut gain = 1f32;
    let mut min_gain = 1f32;
    let frames = mix.len() / 2;
    for o in from.min(frames)..to.min(frames) {
        let peak = mix[o * 2].abs().max(mix[o * 2 + 1].abs());
        let target = if peak > LIMIT_THRESHOLD { LIMIT_THRESHOLD / peak } else { 1.0 };
        let coef = if target < gain { attack } else { release };
        gain = target + (gain - target) * coef;
        // 回到过渡段末尾前必须完全释放，尾段与主播放器的下一首逐样本一致。
        let remaining = to.saturating_sub(o) as f32 / sample_rate as f32;
        if remaining < 0.15 {
            gain = gain + (1.0 - gain) * (1.0 - remaining / 0.15);
        }
        min_gain = min_gain.min(gain);
        mix[o * 2] *= gain;
        mix[o * 2 + 1] *= gain;
    }
    20.0 * min_gain.max(1e-6).log10()
}

fn write_wav(path: &Path, samples: &[f32], sample_rate: u32) -> Result<()> {
    let tmp = path.with_extension("wav.tmp");
    {
        let file = File::create(&tmp).with_context(|| format!("create {}", tmp.display()))?;
        let mut w = BufWriter::new(file);
        let data_len = (samples.len() * 2) as u32;
        w.write_all(b"RIFF")?;
        w.write_all(&(36 + data_len).to_le_bytes())?;
        w.write_all(b"WAVEfmt ")?;
        w.write_all(&16u32.to_le_bytes())?;
        w.write_all(&1u16.to_le_bytes())?;
        w.write_all(&2u16.to_le_bytes())?;
        w.write_all(&sample_rate.to_le_bytes())?;
        w.write_all(&(sample_rate * 4).to_le_bytes())?;
        w.write_all(&4u16.to_le_bytes())?;
        w.write_all(&16u16.to_le_bytes())?;
        w.write_all(b"data")?;
        w.write_all(&data_len.to_le_bytes())?;
        for s in samples {
            let v = (s.clamp(-1.0, 1.0) * 32767.0).round() as i16;
            w.write_all(&v.to_le_bytes())?;
        }
        w.flush()?;
    }
    std::fs::rename(&tmp, path).with_context(|| format!("rename {}", path.display()))?;
    Ok(())
}
