use anyhow::{bail, Context, Result};
use serde::Deserialize;
use serde_json::Value;
use std::io::{self, Read, Write};
use std::path::Path;
use std::sync::{atomic::AtomicBool, Arc};
use std::time::Duration;
use symphonia::core::codecs::CODEC_TYPE_PCM_S16LE;

#[path = "../../../android-native/native-bridge/src/audio/analysis.rs"]
#[allow(dead_code)]
mod analysis;
#[path = "../../../android-native/native-bridge/src/audio/pitch.rs"]
#[allow(dead_code)]
mod pitch;
#[path = "../../../android-native/native-bridge/src/audio/render.rs"]
#[allow(dead_code)]
mod render;
#[path = "../../../android-native/native-bridge/src/audio/splice.rs"]
mod splice;

// The shared render module also serves Android's cache/download layer. The CLI only opens checked files.
#[allow(dead_code)]
struct AudioSource {
    path: Option<std::path::PathBuf>,
    url: String,
    cache_only: bool,
}

// The vanilla splice path never enters Signalsmith. An unexpected route fails loudly.
mod stretch {
    use super::{analysis::AnalysisControl, pitch::Pitched};
    use anyhow::{bail, Result};

    pub(super) fn stretch(
        _input: &[f32],
        _out_frames: usize,
        _sample_rate: u32,
        _rate: &dyn Fn(usize) -> f64,
        _pitch: &dyn Fn(usize) -> f64,
        _control: &AnalysisControl,
    ) -> Result<Pitched> {
        bail!("DJ/Signalsmith rendering is unavailable in the room splice tool");
    }
}

const STYLE_ID: &str = "blend-bass-swap";
const PRESETS: &str = include_str!("../../../android-native/app/src/main/assets/transition_styles.json");
const SOURCE_RATE: u32 = 48_000;
const MAX_INPUT_BYTES: u64 = 64 * 1024;
const MAX_WAV_BYTES: u64 = 32 * 1024 * 1024;
const MAX_OVERLAP_MS: f64 = 25_000.0;
const MAX_VOCAL_MARK_MS: f64 = 30.0 * 60.0 * 1000.0;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct BeatGrid {
    outgoing_beats_sec: Option<Vec<f32>>,
    incoming_beats_sec: Option<Vec<f32>>,
}

fn preset() -> Result<Value> {
    let catalogue: Value = serde_json::from_str(PRESETS).context("load Android transition styles")?;
    catalogue
        .get("styles")
        .and_then(Value::as_array)
        .and_then(|styles| styles.iter().find(|style| style["id"] == STYLE_ID))
        .cloned()
        .context("Android transition style missing")
}

fn checked_wav(deck: &render::DeckArgs) -> Result<(&Path, f64)> {
    if !deck.url.is_empty() {
        bail!("use an on-disk PCM WAV and an empty deck URL");
    }
    if deck.stem.is_some() || deck.stem_gain != 1.0 {
        bail!("DJ/stem processing is unavailable in the room splice tool");
    }
    if !deck.start_ms.is_finite() || deck.start_ms < 0.0 || !(0.0..=4.0).contains(&deck.gain) {
        bail!("invalid deck position or gain");
    }

    let path = Path::new(deck.path.as_deref().context("missing local deck WAV path")?);
    if !path.is_absolute() || path.extension().and_then(|s| s.to_str()) != Some("wav") {
        bail!("deck path must be an absolute .wav path");
    }
    let metadata = path.metadata().context("read deck WAV metadata")?;
    if !metadata.is_file() || metadata.len() > MAX_WAV_BYTES {
        bail!("deck WAV must be a regular file up to 32 MiB");
    }
    let format = render::open(path, false)?;
    let codec = &format.default_track().context("deck WAV has no audio")?.codec_params;
    if codec.codec != CODEC_TYPE_PCM_S16LE
        || codec.sample_rate != Some(SOURCE_RATE)
        || codec.channels.is_none_or(|channels| channels.count() != 2)
    {
        bail!("deck WAV must be 48 kHz, stereo, signed 16-bit little-endian PCM");
    }
    let frames = codec.n_frames.context("deck WAV must declare its sample count")?;
    let length_ms = frames as f64 * 1000.0 / f64::from(SOURCE_RATE);
    if deck.start_ms >= length_ms {
        bail!("deck starts outside the WAV");
    }
    Ok((path, length_ms))
}

fn check_beats(beats: Option<&[f32]>, length_ms: f64) -> Result<()> {
    if let Some(beats) = beats {
        let duration = (length_ms / 1000.0) as f32;
        if beats.len() > 768 || beats.iter().any(|beat| !(0.0..=duration).contains(beat))
            || beats.windows(2).any(|pair| pair[0] >= pair[1])
        {
            bail!("beat grid must contain ascending local timestamps in seconds");
        }
    }
    Ok(())
}

fn run() -> Result<()> {
    if std::env::args_os().len() != 1 {
        bail!("read one SpliceArgs JSON request on stdin, with no command-line arguments");
    }
    let mut input = Vec::new();
    io::stdin().lock().take(MAX_INPUT_BYTES + 1).read_to_end(&mut input)?;
    if input.len() as u64 > MAX_INPUT_BYTES {
        bail!("SpliceArgs exceeds 64 KiB");
    }
    let mut raw: serde_json::Map<String, Value> = serde_json::from_slice(&input).context("parse SpliceArgs JSON")?;
    let style = preset()?;
    if let Some(requested) = raw.get("style") {
        if requested.as_str() != Some(STYLE_ID) && requested != &style {
            bail!("only the Android blend-bass-swap preset is supported");
        }
    }
    raw.insert("style".into(), style);
    let request = Value::Object(raw);
    let beats: BeatGrid = serde_json::from_value(request.clone()).context("parse local beat grid")?;
    let args: splice::SpliceArgs = serde_json::from_value(request).context("parse native SpliceArgs")?;
    if args.incoming_recovery_ms.is_some()
        || args.incoming_pitch_semitones.is_some()
        || args.event_anchor_t.is_some()
    {
        bail!("DJ recovery, pitch and event anchors are not enabled");
    }
    // The renderer clips these boundaries to the processed spans. A vocal entry after a trimmed
    // B WAV is valid and must not be moved earlier into its audible transition window.
    for marker in [args.outgoing_vocal_until_ms, args.incoming_vocal_from_ms].into_iter().flatten() {
        if !(0.0..=MAX_VOCAL_MARK_MS).contains(&marker) {
            bail!("vocal boundaries must be finite local times between zero and 30 minutes");
        }
    }
    if args.dry_run || args.outgoing_padding_frames != 0 || args.outgoing_decoder_delay_frames != 0 {
        bail!("use a full render on sample-aligned WAVs without decoder-delay compensation");
    }
    if !(500.0 < args.duration_ms && args.duration_ms <= MAX_OVERLAP_MS) {
        bail!("overlap must be longer than 500 ms and at most 25 seconds");
    }
    if args.tempo_ratio.is_some_and(|ratio| !(0.92..=1.08).contains(&ratio)) {
        bail!("tempo ratio is outside ordinary splice limits");
    }

    let (outgoing_path, outgoing_len) = checked_wav(&args.outgoing)?;
    let (incoming_path, incoming_len) = checked_wav(&args.incoming)?;
    let output_path = Path::new(&args.output_path);
    if !output_path.is_absolute() || output_path.extension().and_then(|s| s.to_str()) != Some("wav")
        || output_path.exists()
    {
        bail!("outputPath must be an unused absolute .wav path");
    }
    if args.incoming_end_ms.is_some_and(|end| !(args.incoming.start_ms < end && end <= incoming_len + 1.0)) {
        bail!("incomingEndMs must be after the entry point and inside the incoming WAV");
    }
    if args.outgoing.start_ms + args.duration_ms > outgoing_len + 1.0
        || args.incoming.start_ms + args.duration_ms > args.incoming_end_ms.unwrap_or(incoming_len) + 1.0
    {
        bail!("deck window is shorter than the overlap");
    }
    check_beats(beats.outgoing_beats_sec.as_deref(), outgoing_len)?;
    check_beats(beats.incoming_beats_sec.as_deref(), incoming_len)?;

    let control = analysis::AnalysisControl::new(Arc::new(AtomicBool::new(false)), Duration::from_secs(20));
    let output = splice::render_splice(
        outgoing_path,
        incoming_path,
        &args,
        render::LocalBeats {
            outgoing: beats.outgoing_beats_sec.as_deref(),
            incoming: beats.incoming_beats_sec.as_deref(),
        },
        &control,
    );
    let output = output.inspect_err(|_| {
        let _ = std::fs::remove_file(output_path);
    })?;

    let mut stdout = io::stdout().lock();
    serde_json::to_writer(&mut stdout, &output).context("write splice metadata")?;
    writeln!(stdout)?;
    Ok(())
}

fn main() {
    if let Err(error) = run() {
        eprintln!("{error:#}");
        std::process::exit(1);
    }
}
