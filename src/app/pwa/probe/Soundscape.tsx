import { memo, useEffect, useLayoutEffect, useMemo, useRef, useState, type RefObject } from "react";
import styles from "./pwa.module.css";

const BINS = 160;
const RATE = 50;
type Envelope = { levels: Float32Array; energy: Float32Array; pulse: Float32Array };
export type Clock = {
  time: number; fraction: number; motion: boolean; draw?: () => void;
  follow?: (time: number, moving: boolean) => void;
};

function sample(values: Float32Array, index: number) {
  if (index < 0 || index >= values.length) return 0;
  const i = Math.floor(index);
  return values[i] + ((values[i + 1] ?? values[i]) - values[i]) * (index - i);
}

// Decode a low-rate copy for the display. Playback stays on the media element.
async function envelope(blob: Blob): Promise<Envelope> {
  const context = new OfflineAudioContext(1, 1, 8000);
  const pcm = await context.decodeAudioData(await blob.arrayBuffer());
  const channels = Array.from({length: pcm.numberOfChannels}, (_, i) => pcm.getChannelData(i));
  const samples = channels[0];
  const stride = pcm.sampleRate / RATE;
  const energy = new Float32Array(Math.ceil(samples.length / stride));
  const pulse = new Float32Array(energy.length);
  const levels = new Float32Array(BINS);
  let peak = 0;
  for (let i = 0; i < energy.length; i++) {
    const first = Math.floor(i * stride);
    const last = Math.min(samples.length, Math.floor((i + 1) * stride));
    let sum = 0;
    for (const channel of channels) {
      for (let s = first; s < last; s++) sum += channel[s] * channel[s];
    }
    energy[i] = Math.sqrt(sum / (channels.length * Math.max(1, last - first)));
    peak = Math.max(peak, energy[i]);
  }
  if (!peak) return { levels, energy, pulse };

  // Keep the shape of each phrase. Limit the influence of an isolated peak,
  // then soften neighbouring bins without shifting the beat in time.
  const raw = new Float32Array(BINS);
  for (let i = 0; i < BINS; i++) {
    const first = Math.floor(i * energy.length / BINS);
    const last = Math.max(first + 1, Math.floor((i + 1) * energy.length / BINS));
    let sum = 0, max = 0;
    for (let j = first; j < last; j++) {
      sum += energy[j] * energy[j];
      max = Math.max(max, energy[j]);
    }
    raw[i] = (.65 * Math.sqrt(sum / (last - first)) + .35 * max) / peak;
  }
  const weights = [1, 4, 7, 10, 7, 4, 1];
  for (let i = 0; i < BINS; i++) {
    for (let j = 0; j < weights.length; j++) {
      levels[i] += raw[Math.min(BINS - 1, Math.max(0, i + j - 3))] * weights[j] / 34;
    }
  }
  // Use the body of the song as the visual range. A floor on that range
  // avoids exaggerating background noise in heavily compressed material.
  const sorted = levels.slice().sort();
  const low = sorted[Math.floor(BINS * .12)];
  const range = Math.max(.19, sorted[Math.floor(BINS * .96)] - low);
  for (let i = 0; i < BINS; i++) {
    const contour = (levels[i] - low) / range;
    levels[i] = Math.min(.94, .54 * Math.sqrt(levels[i]) + .41 * Math.max(0, contour));
  }

  // The difference from a slow moving average isolates accents even in loud
  // masters. Precompute attack and release so seeking is deterministic.
  let average = 0, loudness = 0, accent = 0;
  for (let i = 0; i < energy.length; i++) {
    const value = energy[i] / peak;
    average += (value - average) * .055;
    const onset = Math.min(1, Math.max(0, value - average) * 2.6);
    loudness += (value - loudness) * (value > loudness ? .46 : .14);
    accent += (onset - accent) * (onset > accent ? .54 : .12);
    energy[i] = loudness;
    pulse[i] = accent;
  }
  return { levels, energy, pulse };
}

const envelopes = new WeakMap<Blob, Promise<Envelope>>();
export function useSoundClock(
  stage: RefObject<HTMLDivElement | null>, audio: RefObject<HTMLAudioElement | null>,
  blob: Blob | undefined, duration: number, playing: boolean, preview: number | null, reduced: boolean,
) {
  const [wave, setWave] = useState<Envelope>();
  const clock = useRef<Clock>({time: 0, fraction: 0, motion: false});
  useEffect(() => {
    setWave(undefined);
    if (!blob || !duration || duration > 600 || blob.size > 32 * 1024 * 1024 ||
        typeof OfflineAudioContext === "undefined") return;
    let active = true;
    const data = envelopes.get(blob) ?? envelope(blob);
    envelopes.set(blob, data);
    void data.then(result => { if (active) setWave(result); }).catch(() => envelopes.delete(blob));
    return () => { active = false; };
  }, [blob, duration]);

  useLayoutEffect(() => {
    const element = stage.current!;
    const player = audio.current!;
    const cursor = clock.current;
    let frame = 0;
    const paint = () => {
      cursor.time = preview ?? player.currentTime;
      cursor.fraction = duration ? Math.min(1, cursor.time / duration) : 0;
      cursor.motion = !reduced;
      element.style.setProperty("--played", String(cursor.fraction));
      const level = wave && playing && !reduced && preview === null ? sample(wave.energy, cursor.time * RATE) : 0;
      element.style.setProperty("--energy", String(level));
      cursor.draw?.();
      cursor.follow?.(cursor.time, playing && preview === null && !reduced);
    };
    const run = () => {
      paint();
      frame = requestAnimationFrame(run);
    };
    paint();
    if (playing && preview === null && !reduced) frame = requestAnimationFrame(run);
    else {
      player.addEventListener("seeked", paint);
      player.addEventListener("timeupdate", paint);
    }
    return () => {
      cancelAnimationFrame(frame);
      player.removeEventListener("seeked", paint);
      player.removeEventListener("timeupdate", paint);
    };
  }, [stage, audio, playing, wave, duration, preview, reduced]);
  return useMemo(() => ({ wave, clock }), [wave]);
}

export const Wave = memo(function Wave({ wave, clock }: ReturnType<typeof useSoundClock>) {
  const canvas = useRef<HTMLCanvasElement>(null);
  useLayoutEffect(() => {
    const node = canvas.current;
    const ctx = node?.getContext("2d");
    if (!node || !ctx || !wave) return;
    const cursor = clock.current;
    const resize = new ResizeObserver(([entry]) => {
      const {width, height} = entry.contentRect;
      if (!width || !height) { cursor.draw = undefined; return; }
      const dpr = Math.min(3, window.devicePixelRatio || 1);
      node.width = Math.round(width * dpr);
      node.height = Math.round(height * dpr);
      ctx.setTransform(node.width / width, 0, 0, node.height / height, 0, 0);
      ctx.strokeStyle = getComputedStyle(node).color;
      ctx.lineCap = "round";
      const count = Math.max(1, Math.round(width / 3.6));
      const spacing = width / count;
      ctx.lineWidth = Math.min(2.15, spacing * .58);
      const profile = Float32Array.from({ length: count }, (_, i) =>
        sample(wave.levels, (i + .5) / count * (BINS - 1)));
      cursor.draw = () => {
        ctx.clearRect(0, 0, width, height);
        const time = cursor.time * RATE;
        const amplitude = cursor.motion ? sample(wave.energy, time) : 0;
        const head = width * cursor.fraction;
        for (let i = 0; i < count; i++) {
          const x = (i + .5) * spacing;
          const dx = Math.abs(x - head);
          if (dx < 2.6) continue;
          const distance = dx / width;
          const near = Math.exp(-distance * distance * 38);
          // A short trailing response spreads out from the real playhead.
          // No synthetic oscillator. Pausing freezes the exact same shape.
          const beat = cursor.motion ? sample(wave.pulse, time - distance * RATE * .56) : 0;
          const level = profile[i] * (.74 + amplitude * .08) + (.025 + .32 * near) * beat + near * amplitude * .15;
          const half = Math.max(.25, Math.min(.95, level) * (height - ctx.lineWidth) / 2);
          ctx.globalAlpha = x < head ? .96 : .34 + near * (.13 + .18 * beat);
          ctx.beginPath();
          ctx.moveTo(x, height / 2 - half);
          ctx.lineTo(x, height / 2 + half);
          ctx.stroke();
        }
      };
      cursor.draw();
    });
    resize.observe(node);
    return () => { resize.disconnect(); cursor.draw = undefined; };
  }, [clock, wave]);
  return wave ? <canvas ref={canvas} className={styles.wave} aria-hidden="true"/> : <div className={styles.flatLine}/>;
});
