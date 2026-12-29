use anyhow::{bail, ensure, Context, Result};
use serde_json::{json, Value};
use signalsmith_stretch::Stretch;
use std::fs::{File, OpenOptions};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};

struct Wave {
    file: File,
    data_offset: u64,
    frames: usize,
    rate: u32,
    channels: usize,
    bits: usize,
    encoding: u16,
}

fn u16le(bytes: &[u8]) -> u16 { u16::from_le_bytes([bytes[0], bytes[1]]) }
fn u32le(bytes: &[u8]) -> u32 { u32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]) }

impl Wave {
    fn open(path: &Path) -> Result<Self> {
        let mut file = File::open(path)?;
        let length = file.metadata()?.len();
        ensure!((44..=1024 * 1024 * 1024).contains(&length), "WAV size exceeds mobile limit");
        let mut head = [0u8; 12]; file.read_exact(&mut head)?;
        ensure!(&head[..4] == b"RIFF" && &head[8..] == b"WAVE" && u32le(&head[4..8]) as u64 + 8 == length, "invalid WAV header");
        let mut format = None;
        let mut data = None;
        for _ in 0..1024 {
            if file.stream_position()? + 8 > length { break; }
            let mut chunk = [0u8; 8]; file.read_exact(&mut chunk)?;
            let size = u32le(&chunk[4..]) as u64;
            let start = file.stream_position()?;
            ensure!(start + size + size % 2 <= length, "invalid WAV chunk");
            if &chunk[..4] == b"fmt " {
                ensure!((16..=4096).contains(&size), "invalid WAV format");
                let mut fmt = vec![0u8; size as usize]; file.read_exact(&mut fmt)?;
                let mut encoding = u16le(&fmt[..2]);
                let channels = u16le(&fmt[2..4]) as usize;
                let rate = u32le(&fmt[4..8]);
                let alignment = u16le(&fmt[12..14]) as usize;
                let bits = u16le(&fmt[14..16]) as usize;
                if encoding == 0xfffe {
                    ensure!(size >= 40 && u16le(&fmt[16..18]) >= 22 && u16le(&fmt[18..20]) as usize == bits, "unsupported extensible WAV");
                    ensure!(&fmt[26..40] == [0,0,0,0,16,0,128,0,0,170,0,56,155,113], "unsupported WAV subtype");
                    encoding = u16le(&fmt[24..26]);
                }
                ensure!((1..=2).contains(&channels) && (8000..=384000).contains(&rate), "unsupported WAV channels or rate");
                ensure!((encoding == 1 && [16,24,32].contains(&bits)) || (encoding == 3 && bits == 32), "unsupported WAV sample format");
                ensure!(alignment == channels * (bits / 8), "invalid WAV alignment");
                format = Some((encoding, channels, rate, bits));
            } else if &chunk[..4] == b"data" {
                ensure!(data.is_none(), "multiple data chunks are unsupported");
                data = Some((start, size));
            }
            file.seek(SeekFrom::Start(start + size + size % 2))?;
        }
        let (encoding,channels,rate,bits) = format.context("WAV format missing")?;
        let (data_offset,size) = data.context("WAV data missing")?;
        let align = channels * (bits / 8);
        ensure!(size > 0 && size % align as u64 == 0, "invalid WAV data size");
        Ok(Self {file,data_offset,frames:(size / align as u64) as usize,rate,channels,bits,encoding})
    }

    fn read(&mut self, frame: usize, count: usize) -> Result<Vec<f32>> {
        let mut result = vec![0.0f32; count * self.channels];
        let actual = count.min(self.frames.saturating_sub(frame));
        if actual == 0 { return Ok(result); }
        let width = self.bits / 8;
        self.file.seek(SeekFrom::Start(self.data_offset + (frame * self.channels * width) as u64))?;
        let mut bytes = vec![0u8; actual * self.channels * width]; self.file.read_exact(&mut bytes)?;
        for (i, chunk) in bytes.chunks_exact(width).enumerate() {
            let value = match (self.encoding, self.bits) {
                (3,32) => f32::from_le_bytes(chunk.try_into().unwrap()),
                (1,16) => i16::from_le_bytes(chunk.try_into().unwrap()) as f32 / 32768.0,
                (1,24) => {
                    let signed = ((chunk[0] as i32) | ((chunk[1] as i32) << 8) | ((chunk[2] as i32) << 16)) << 8 >> 8;
                    signed as f32 / 8388608.0
                },
                (1,32) => i32::from_le_bytes(chunk.try_into().unwrap()) as f32 / 2147483648.0,
                _ => unreachable!(),
            };
            ensure!(value.is_finite(), "non-finite input audio"); result[i] = value;
        }
        Ok(result)
    }
}

fn header(file: &mut File, frames: usize, rate: u32, channels: usize) -> Result<()> {
    let bytes = frames.checked_mul(channels * 4).context("output too long")?;
    ensure!(bytes <= u32::MAX as usize - 36, "output too long");
    file.write_all(b"RIFF")?; file.write_all(&(bytes as u32 + 36).to_le_bytes())?; file.write_all(b"WAVEfmt ")?;
    file.write_all(&16u32.to_le_bytes())?; file.write_all(&3u16.to_le_bytes())?; file.write_all(&(channels as u16).to_le_bytes())?;
    file.write_all(&rate.to_le_bytes())?; file.write_all(&(rate * channels as u32 * 4).to_le_bytes())?;
    file.write_all(&(channels as u16 * 4).to_le_bytes())?; file.write_all(&32u16.to_le_bytes())?;
    file.write_all(b"data")?; file.write_all(&(bytes as u32).to_le_bytes())?; Ok(())
}

fn write_samples(file: &mut File, samples: &[f32]) -> Result<()> {
    let mut bytes = Vec::with_capacity(samples.len()*4);
    for value in samples { ensure!(value.is_finite(), "non-finite transformed audio"); bytes.extend_from_slice(&value.to_le_bytes()); }
    file.write_all(&bytes)?; Ok(())
}

fn check_cancelled(cancelled: &AtomicBool) -> Result<()> {
    ensure!(!cancelled.load(Ordering::Acquire), "studio transform cancelled");
    Ok(())
}

pub fn transform(args: &Value, cancelled: &AtomicBool) -> Result<Value> {
    let input = PathBuf::from(args["input"].as_str().context("missing input")?);
    let output = PathBuf::from(args["output"].as_str().context("missing output")?);
    let speed = args["speed"].as_f64().context("missing speed")?;
    let pitch = args["pitch_semitones"].as_f64().context("missing pitch")?;
    ensure!(speed.is_finite() && (0.25..=4.0).contains(&speed) && pitch.is_finite() && (-24.0..=24.0).contains(&pitch), "speed or pitch outside mobile limits");
    ensure!(input.is_absolute() && output.is_absolute() && input != output && !output.exists(), "output must be a new file");
    let mut wave = Wave::open(&input)?;
    let out_frames = (wave.frames as f64 / speed).round() as usize;
    ensure!(out_frames > 0, "output duration must be positive");
    let part = output.with_extension(format!("{}.part", args["request_id"].as_str().unwrap_or("studio")));
    let mut file = OpenOptions::new().create_new(true).write(true).open(&part)?;
    let result = (|| -> Result<Value> {
        header(&mut file,out_frames,wave.rate,wave.channels)?;
        if speed == 1.0 && pitch == 0.0 {
            for start in (0..wave.frames).step_by(8192) {
                check_cancelled(cancelled)?;
                write_samples(&mut file,&wave.read(start,8192.min(wave.frames-start))?)?;
            }
        } else {
            let mut engine = Stretch::preset_default(wave.channels as u32, wave.rate);
            if args["preserve_formants"].as_bool().unwrap_or(true) { engine.set_formant_factor(1.0,true); }
            engine.set_transpose_factor(2f32.powf(pitch as f32 / 12.0),Some((8000.0 / wave.rate as f32).min(0.5)));
            let il = engine.input_latency(); let ol = engine.output_latency();
            engine.seek(&wave.read(0,il)?,speed);
            let mut cursor = il; let mut consumed = 0f64; let mut produced = 0usize;
            while produced < out_frames {
                check_cancelled(cancelled)?;
                let block = 512.min(out_frames-produced);
                let target = consumed + speed * block as f64;
                let count = (target.round()-consumed.round()).max(0.0) as usize;
                let samples = wave.read(cursor,count)?;
                let mut transformed = vec![0f32; block * wave.channels];
                engine.process(&samples,&mut transformed);
                let skip = ol.saturating_sub(produced).min(block);
                write_samples(&mut file,&transformed[skip*wave.channels..])?;
                cursor += count; consumed=target; produced+=block;
            }
            let mut tail = vec![0f32; ol*wave.channels]; engine.flush(&mut tail);
            let skip = ol.saturating_sub(out_frames);
            write_samples(&mut file,&tail[skip*wave.channels..])?;
        }
        check_cancelled(cancelled)?;
        file.sync_all()?;
        ensure!(file.metadata()?.len() == 44 + (out_frames * wave.channels * 4) as u64, "output frame count mismatch");
        if output.exists() { bail!("output already exists"); }
        std::fs::rename(&part,&output)?;
        Ok(json!({"ok":true,"sample_rate":wave.rate,"channels":wave.channels,"frames":out_frames,"backend":"signalsmith_stretch","preserve_formants":args["preserve_formants"].as_bool().unwrap_or(true)}))
    })();
    if result.is_err() { let _=std::fs::remove_file(&part); }
    result
}
