//! 对单条已分离音轨做等长编辑，保留原来的 stem 时间坐标。

use anyhow::{bail, ensure, Context, Result};
use serde::Deserialize;
use serde_json::{json, Value};
use std::f64::consts::{PI, SQRT_2};
use std::fs::{self, File, Metadata};
use std::io::{BufWriter, Read, Write};
use std::path::PathBuf;

use super::{render::Reverb, stretch, AnalysisControl};

const CHANNELS: usize = 2;
const MAX_INPUT_SECONDS: u64 = 45;
const MAX_EDIT_MS: f64 = 20_000.0;
const CONTEXT_MS: usize = 100;
const FADE_MS: usize = 25;
const IO_BLOCK: usize = 32 * 1024;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct EditArgs {
    input_path: PathBuf,
    output_path: PathBuf,
    sample_rate: u32,
    start_ms: f64,
    end_ms: f64,
    transpose_semitones: i32,
    warp_rate: f64,
    phase_offset_ms: f64,
    #[serde(default)]
    gain_db: f64,
    high_pass_hz: Option<f64>,
    low_pass_hz: Option<f64>,
    #[serde(default)]
    pan: f64,
    eq_frequency_hz: Option<f64>,
    eq_gain_db: Option<f64>,
    eq_q: Option<f64>,
    compressor_threshold_db: Option<f64>,
    compressor_ratio: Option<f64>,
    reverb_mix: Option<f64>,
    reverb_decay_seconds: Option<f64>,
}

pub fn edit_stem_json(raw: Value, control: &AnalysisControl) -> Result<Value> {
    let args: EditArgs = serde_json::from_value(raw).context("parse stem edit args")?;
    ensure!(
        matches!(args.sample_rate, 44_100 | 48_000),
        "unsupported stem sample rate"
    );
    ensure!(
        (-3..=3).contains(&args.transpose_semitones),
        "stem transpose outside ±3 semitones"
    );
    ensure!(
        (0.90..=1.10).contains(&args.warp_rate),
        "stem warp rate outside 0.90–1.10"
    );
    ensure!(
        (-125.0..=125.0).contains(&args.phase_offset_ms),
        "stem phase offset outside ±125 ms"
    );
    ensure!(
        (-6.0..=6.0).contains(&args.gain_db),
        "stem gain outside ±6 dB"
    );
    ensure!(
        args.high_pass_hz
            .is_none_or(|hz| (60.0..=400.0).contains(&hz)),
        "stem high-pass outside 60–400 Hz"
    );
    ensure!(
        args.low_pass_hz
            .is_none_or(|hz| (1_200.0..=12_000.0).contains(&hz)),
        "stem low-pass outside 1200–12000 Hz"
    );
    ensure!(
        args.start_ms.is_finite()
            && args.end_ms.is_finite()
            && args.start_ms >= 0.0
            && args.end_ms > args.start_ms
            && args.end_ms - args.start_ms <= MAX_EDIT_MS,
        "invalid stem edit window (maximum 20 s)"
    );
    ensure!(
        args.output_path.extension().and_then(|e| e.to_str()) == Some("f32"),
        "stem output must be .f32"
    );
    let sample_bytes = match args.input_path.extension().and_then(|e| e.to_str()) {
        Some("f32") => 4,
        Some("pcm16") => 2,
        _ => bail!("stem input must be .f32 or .pcm16"),
    };

    control.check("stem edit start")?;
    ensure!(
        fs::metadata(&args.input_path)?.is_file(),
        "stem input must be a file"
    );
    let input = File::open(&args.input_path).context("open stem input")?;
    let metadata = input.metadata()?;
    ensure!(metadata.is_file(), "stem input must be a file");
    ensure_distinct(&args, &metadata)?;
    let frame_bytes = (CHANNELS * sample_bytes) as u64;
    let length = metadata.len();
    ensure!(
        length > 0 && length % frame_bytes == 0,
        "invalid stereo stem PCM length"
    );
    let frames = length / frame_bytes;
    ensure!(
        frames <= args.sample_rate as u64 * MAX_INPUT_SECONDS,
        "stem input exceeds 45 s"
    );
    let sample_rate = args.sample_rate as f64;
    ensure!(
        args.end_ms <= frames as f64 * 1_000.0 / sample_rate,
        "stem edit window exceeds input duration"
    );
    // 首尾都向上取整，选中采样时间位于 [startMs, endMs) 的帧。
    let start = (args.start_ms * sample_rate / 1_000.0).ceil() as usize;
    let end = ((args.end_ms * sample_rate / 1_000.0).ceil() as usize).min(frames as usize);
    ensure!(start < end, "stem edit window has no frames");

    let mut effects = StemEffects::new(&args)?;
    let mut samples = read_pcm(input, length as usize, sample_bytes, control)?;
    let phase_frames = (args.phase_offset_ms * sample_rate / 1_000.0).round();
    if args.transpose_semitones != 0
        || args.warp_rate != 1.0
        || phase_frames != 0.0
        || effects.is_active()
    {
        apply_edit(
            &mut samples,
            start,
            end,
            phase_frames,
            &args,
            &mut effects,
            control,
        )?;
    }
    write_pcm(&samples, &args, &metadata, control)?;
    Ok(json!({
        "frames": frames,
        "editedFrames": end - start,
        "sampleRate": args.sample_rate,
        "transposeSemitones": args.transpose_semitones,
        "warpRate": args.warp_rate,
        "phaseOffsetMs": args.phase_offset_ms,
        "gainDb": args.gain_db,
        "highPassHz": args.high_pass_hz,
        "lowPassHz": args.low_pass_hz,
        "pan": args.pan,
        "eqFrequencyHz": args.eq_frequency_hz,
        "eqGainDb": args.eq_gain_db,
        "eqQ": args.eq_q,
        "compressorThresholdDb": args.compressor_threshold_db,
        "compressorRatio": args.compressor_ratio,
        "reverbMix": args.reverb_mix,
        "reverbDecaySeconds": args.reverb_decay_seconds,
    }))
}

fn ensure_distinct(args: &EditArgs, input: &Metadata) -> Result<()> {
    match fs::metadata(&args.output_path) {
        Ok(output) => {
            ensure!(output.is_file(), "stem output must be a file");
            ensure!(
                args.input_path.canonicalize()? != args.output_path.canonicalize()?,
                "stem paths must be distinct"
            );
            #[cfg(unix)]
            {
                use std::os::unix::fs::MetadataExt;
                ensure!(
                    input.dev() != output.dev() || input.ino() != output.ino(),
                    "stem paths must be distinct"
                );
            }
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(error) => return Err(error).context("inspect stem output"),
    }
    Ok(())
}

fn read_pcm(
    mut input: File,
    length: usize,
    sample_bytes: usize,
    control: &AnalysisControl,
) -> Result<Vec<f32>> {
    let mut samples = Vec::with_capacity(length / sample_bytes);
    let mut block = [0; IO_BLOCK];
    let mut remaining = length;
    while remaining > 0 {
        control.check("stem PCM read")?;
        let count = remaining.min(block.len());
        input
            .read_exact(&mut block[..count])
            .context("read stem PCM")?;
        if sample_bytes == 4 {
            for bytes in block[..count].chunks_exact(4) {
                let sample = f32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]);
                ensure!(sample.is_finite(), "non-finite stem PCM sample");
                samples.push(sample);
            }
        } else {
            samples.extend(
                block[..count]
                    .chunks_exact(2)
                    .map(|bytes| i16::from_le_bytes([bytes[0], bytes[1]]) as f32 / 32768.0),
            );
        }
        remaining -= count;
    }
    ensure!(
        input.read(&mut block[..1])? == 0,
        "stem input length changed during read"
    );
    Ok(samples)
}

fn apply_edit(
    samples: &mut [f32],
    start: usize,
    end: usize,
    phase_frames: f64,
    args: &EditArgs,
    effects: &mut StemEffects,
    control: &AnalysisControl,
) -> Result<()> {
    let active_frames = end - start;
    let context_frames = args.sample_rate as usize * CONTEXT_MS / 1_000;
    let render_frames = active_frames + context_frames * 2;
    let center = (active_frames - 1) as f64 * 0.5;
    let rate = args.warp_rate;
    // 未移动时固定窗口中心。正相位偏移使同一个源事件出现在更晚的输出帧。
    let source_start = (start as f64 + center
        - (center + phase_frames + context_frames as f64) * rate)
        .round() as isize;
    let source_frames = (render_frames as f64 * rate).ceil() as usize;
    let mut wet = source_window(samples, source_start, source_frames);
    if args.transpose_semitones != 0 || rate != 1.0 {
        let pitch = 2_f64.powf(args.transpose_semitones as f64 / 12.0);
        wet = stretch::stretch(
            &wet,
            render_frames,
            args.sample_rate,
            &|_| rate,
            &|_| pitch,
            control,
        )?
        .samples;
    }

    effects.process(&mut wet, control)?;
    let fade = (args.sample_rate as usize * FADE_MS / 1_000).min(((active_frames - 1) / 2).max(1));
    let wet = &wet[context_frames * CHANNELS..(context_frames + active_frames) * CHANNELS];
    let dry = &mut samples[start * CHANNELS..end * CHANNELS];
    for (index, (dry, wet)) in dry
        .chunks_exact_mut(CHANNELS)
        .zip(wet.chunks_exact(CHANNELS))
        .enumerate()
    {
        if index % IO_BLOCK == 0 {
            control.check("stem blend")?;
        }
        let distance = index.min(active_frames - 1 - index);
        if distance == 0 {
            continue;
        }
        let blend = if distance >= fade {
            1.0
        } else {
            (0.5 - 0.5 * (PI * distance as f64 / fade as f64).cos()) as f32
        };
        for (dry, &wet) in dry.iter_mut().zip(wet) {
            let value = *dry * (1.0 - blend) + wet * blend;
            ensure!(value.is_finite(), "non-finite edited stem sample");
            *dry = value;
        }
    }
    Ok(())
}

fn source_window(samples: &[f32], start: isize, frames: usize) -> Vec<f32> {
    let mut segment = vec![0.0; frames * CHANNELS];
    let first = start.max(0);
    let last = (start + frames as isize).min((samples.len() / CHANNELS) as isize);
    if first < last {
        let offset = (first - start) as usize * CHANNELS;
        let source = &samples[first as usize * CHANNELS..last as usize * CHANNELS];
        segment[offset..offset + source.len()].copy_from_slice(source);
    }
    segment
}

struct StemEffects {
    filters: [Option<Biquad>; 3],
    compressor: Option<Compressor>,
    reverb: Option<(Reverb, f32)>,
    channel_gains: [f32; CHANNELS],
}

impl StemEffects {
    fn new(args: &EditArgs) -> Result<Self> {
        let sample_rate = args.sample_rate;
        let eq = match (args.eq_frequency_hz, args.eq_gain_db, args.eq_q) {
            (None, None, None) => None,
            (Some(hz), Some(db), Some(q)) => {
                ensure!(
                    (150.0..=8_000.0).contains(&hz)
                        && (-6.0..=6.0).contains(&db)
                        && (0.4..=4.0).contains(&q),
                    "stem EQ frequency, gain or Q outside bounds"
                );
                (db != 0.0).then(|| Biquad::peaking(hz, db, q, sample_rate))
            }
            _ => bail!("stem EQ requires frequency, gain and Q together"),
        };
        let compressor = match (args.compressor_threshold_db, args.compressor_ratio) {
            (None, None) => None,
            (Some(db), Some(ratio)) => {
                ensure!(
                    (-30.0..=-8.0).contains(&db) && (1.2..=4.0).contains(&ratio),
                    "stem compressor threshold or ratio outside bounds"
                );
                Some(Compressor::new(db as f32, ratio as f32, sample_rate))
            }
            _ => bail!("stem compressor requires threshold and ratio together"),
        };
        let reverb = match (args.reverb_mix, args.reverb_decay_seconds) {
            (None, None) => None,
            (Some(mix), Some(decay)) => {
                ensure!(
                    (0.0..=0.22).contains(&mix) && (0.2..=1.2).contains(&decay),
                    "stem reverb mix or decay outside bounds"
                );
                (mix != 0.0).then(|| (Reverb::with_decay(sample_rate, decay as f32), mix as f32))
            }
            _ => bail!("stem reverb requires mix and decay together"),
        };
        ensure!((-0.65..=0.65).contains(&args.pan), "stem pan outside ±0.65");
        let gain = 10_f64.powf(args.gain_db / 20.0) as f32;
        let balance = (args.pan.abs() * std::f64::consts::FRAC_PI_2).cos() as f32;
        let channel_gains = if args.pan >= 0.0 {
            [gain * balance, gain]
        } else {
            [gain, gain * balance]
        };
        Ok(Self {
            filters: [
                args.high_pass_hz
                    .map(|hz| Biquad::butterworth(hz, sample_rate, true)),
                args.low_pass_hz
                    .map(|hz| Biquad::butterworth(hz, sample_rate, false)),
                eq,
            ],
            compressor,
            reverb,
            channel_gains,
        })
    }

    fn is_active(&self) -> bool {
        self.filters.iter().any(Option::is_some)
            || self.compressor.is_some()
            || self.reverb.is_some()
            || self.channel_gains != [1.0; CHANNELS]
    }

    fn process(&mut self, wet: &mut [f32], control: &AnalysisControl) -> Result<()> {
        if !self.is_active() {
            return Ok(());
        }
        for block in wet.chunks_mut(IO_BLOCK) {
            control.check("stem effects")?;
            for frame in block.chunks_exact_mut(CHANNELS) {
                for filter in self.filters.iter_mut().flatten() {
                    filter.process(frame);
                }
                if let Some(compressor) = &mut self.compressor {
                    compressor.process(frame);
                }
                if let Some((reverb, mix)) = &mut self.reverb {
                    let (left, right) = reverb.process(frame[0], frame[1]);
                    frame[0] = frame[0] * (1.0 - *mix) + left * *mix;
                    frame[1] = frame[1] * (1.0 - *mix) + right * *mix;
                }
                for (sample, gain) in frame.iter_mut().zip(self.channel_gains) {
                    *sample *= gain;
                }
            }
        }
        Ok(())
    }
}

// Direct Form II Transposed。左右声道各自保有独立滤波状态。
struct Biquad {
    b: [f64; 3],
    a: [f64; 2],
    state: [[f64; 2]; CHANNELS],
}

impl Biquad {
    fn butterworth(hz: f64, sample_rate: u32, high_pass: bool) -> Self {
        let k = (PI * hz / sample_rate as f64).tan();
        let k2 = k * k;
        let norm = 1.0 / (1.0 + SQRT_2 * k + k2);
        let b = if high_pass {
            [1.0, -2.0, 1.0]
        } else {
            [k2, 2.0 * k2, k2]
        };
        Self {
            b: b.map(|coefficient| coefficient * norm),
            a: [2.0 * (k2 - 1.0) * norm, (1.0 - SQRT_2 * k + k2) * norm],
            state: [[0.0; 2]; CHANNELS],
        }
    }

    fn peaking(hz: f64, gain_db: f64, q: f64, sample_rate: u32) -> Self {
        let frequency = 2.0 * PI * hz / sample_rate as f64;
        let amplitude = 10_f64.powf(gain_db / 40.0);
        let alpha = frequency.sin() / (2.0 * q);
        let norm = 1.0 / (1.0 + alpha / amplitude);
        let first = -2.0 * frequency.cos() * norm;
        Self {
            b: [
                (1.0 + alpha * amplitude) * norm,
                first,
                (1.0 - alpha * amplitude) * norm,
            ],
            a: [first, (1.0 - alpha / amplitude) * norm],
            state: [[0.0; 2]; CHANNELS],
        }
    }

    fn process(&mut self, frame: &mut [f32]) {
        for (sample, [z1, z2]) in frame.iter_mut().zip(self.state.iter_mut()) {
            let input = *sample as f64;
            let output = self.b[0] * input + *z1;
            *z1 = self.b[1] * input - self.a[0] * output + *z2;
            *z2 = self.b[2] * input - self.a[1] * output;
            *sample = output as f32;
        }
    }
}

struct Compressor {
    threshold: f32,
    exponent: f32,
    attack: f32,
    release: f32,
    gain: f32,
}

impl Compressor {
    fn new(threshold_db: f32, ratio: f32, sample_rate: u32) -> Self {
        let sample_rate = sample_rate as f32;
        Self {
            threshold: 10_f32.powf(threshold_db / 20.0),
            exponent: ratio.recip() - 1.0,
            attack: (-1.0 / (0.010 * sample_rate)).exp(),
            release: (-1.0 / (0.100 * sample_rate)).exp(),
            gain: 1.0,
        }
    }

    fn process(&mut self, frame: &mut [f32]) {
        // 用同一个峰值检测和增益控制两个声道，保持声像。
        let peak = frame[0].abs().max(frame[1].abs());
        let target = (peak / self.threshold).max(1.0).powf(self.exponent);
        let coefficient = if target < self.gain {
            self.attack
        } else {
            self.release
        };
        self.gain = target + (self.gain - target) * coefficient;
        for sample in frame {
            *sample *= self.gain;
        }
    }
}

struct PendingPcm(PathBuf);

impl Drop for PendingPcm {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.0);
    }
}

fn write_pcm(
    samples: &[f32],
    args: &EditArgs,
    input: &Metadata,
    control: &AnalysisControl,
) -> Result<()> {
    control.check("stem output start")?;
    let temp_path = args
        .output_path
        .with_extension(format!("{:016x}.tmp", rand::random::<u64>()));
    let file = File::options()
        .write(true)
        .create_new(true)
        .open(&temp_path)
        .context("create temporary stem PCM")?;
    let pending = PendingPcm(temp_path);
    let mut writer = BufWriter::with_capacity(IO_BLOCK, file);
    for block in samples.chunks(IO_BLOCK / size_of::<f32>()) {
        control.check("stem PCM write")?;
        for sample in block {
            writer
                .write_all(&sample.to_le_bytes())
                .context("write stem PCM")?;
        }
    }
    writer.flush().context("flush stem PCM")?;
    drop(writer);
    ensure_distinct(args, input)?;
    control.check("stem output publish")?;
    fs::rename(&pending.0, &args.output_path).context("publish stem PCM")?;
    Ok(())
}
