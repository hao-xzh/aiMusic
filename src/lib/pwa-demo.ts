import type { PwaTrack } from "./pwa-library";

const SAMPLE_RATE = 16_000;
const WAVE_SIZE = 4096;
const TAIL_SECONDS = 2.4;

const PITCH_CLASSES = {
  C: 0, "C#": 1, D: 2, E: 4, F: 5, "F#": 6, G: 7, "G#": 8, A: 9, Bb: 10, B: 11,
};

type Pitch = `${keyof typeof PITCH_CLASSES}${2 | 3 | 4 | 5 | 6}`;
type Chord = readonly [bass: Pitch, ...tones: [Pitch, Pitch, Pitch, Pitch]];
type MelodyNote = readonly [beat: number, pitch: Pitch, beats: number, gain: number];
type FigureNote = readonly [beat: number, tone: 0 | 1 | 2 | 3, beats: number, gain: number, pan: number];
type Bar = readonly [chord: Chord, ...melody: MelodyNote[]];

function makeVoice(harmonics: number[], attack: number, decay: number, release: number) {
  const wave = new Float32Array(WAVE_SIZE);
  const energy = harmonics.reduce((sum, harmonic) => sum + Math.abs(harmonic), 0);
  for (let i = 0; i < wave.length; i++) {
    const phase = i * 2 * Math.PI / wave.length;
    wave[i] = harmonics.reduce((sample, harmonic, index) => (
      sample + harmonic * Math.sin(phase * (index + 1))
    ), 0) / energy;
  }

  return {
    wave,
    attackFrames: Math.round(attack * SAMPLE_RATE),
    decayStep: Math.exp(-decay / SAMPLE_RATE),
    releaseFrames: Math.round(release * SAMPLE_RATE),
  };
}

const keys = makeVoice([1, 0.23, 0.09, 0.04, 0.025], 0.019, 1.55, 0.65);
const glass = makeVoice([1, 0.08, 0.29, 0.055, 0, 0.065], 0.046, 1.38, 0.96);
const pad = makeVoice([1, 0.28, 0.13, 0.04], 0.82, 0.23, 1.2);
const low = makeVoice([1, 0.16, 0.04], 0.14, 0.64, 0.78);

type Voice = ReturnType<typeof makeVoice>;

type Piece = {
  name: string;
  bpm: number;
  beatsPerBar: number;
  room: number;
  lead: Voice;
  figure: readonly FigureNote[];
  bars: readonly Bar[];
  poem: readonly string[];
};

const cMajorNine: Chord = ["C2", "G3", "B3", "D4", "E4"];
const cSixNine: Chord = ["C2", "G3", "A3", "D4", "E4"];
const aMinorNine: Chord = ["A2", "G3", "B3", "C4", "E4"];
const fMajorNine: Chord = ["F2", "A3", "C4", "E4", "G4"];
const cOverE: Chord = ["E2", "G3", "C4", "D4", "E4"];
const dMinorNine: Chord = ["D2", "F3", "A3", "C4", "E4"];
const dMinorNineWithHighA: Chord = ["D2", "F3", "C4", "E4", "A4"];
const bFlatMajor: Chord = ["Bb2", "F3", "A3", "C4", "E4"];
const gMinorNine: Chord = ["G2", "F3", "A3", "Bb3", "D4"];
const aDominant: Chord = ["A2", "G3", "Bb3", "C#4", "E4"];
const aMajorNine: Chord = ["A2", "G#3", "B3", "C#4", "E4"];
const eOverGSharp: Chord = ["G#2", "E3", "G#3", "B3", "F#4"];
const fSharpMinorNine: Chord = ["F#2", "E3", "G#3", "A3", "C#4"];
const dMajorNine: Chord = ["D2", "A3", "C#4", "E4", "F#4"];
const bMinorNine: Chord = ["B2", "A3", "C#4", "D4", "F#4"];
const eSuspended: Chord = ["E2", "E3", "A3", "B3", "F#4"];

const pieces: readonly Piece[] = [
  {
    name: "Afterglow",
    bpm: 82,
    beatsPerBar: 4,
    room: 0.23,
    lead: keys,
    figure: [
      [0, 0, 1.15, 0.085, -0.37],
      [0.75, 1, 1.4, 0.062, -0.2],
      [1.5, 2, 1.5, 0.076, 0.23],
      [2.5, 3, 1.15, 0.064, 0.36],
      [3.5, 1, 0.45, 0.044, -0.28],
    ],
    bars: [
      [cMajorNine, [1, "E5", 0.65, 0.17], [2, "G5", 1.25, 0.2]],
      [["B2", "G3", "A3", "D4", "G4"], [0.5, "A5", 0.7, 0.18], [1.5, "G5", 1.65, 0.16]],
      [aMinorNine, [0, "E5", 0.9, 0.18], [1.5, "C5", 0.4, 0.15], [2.2, "B4", 1.2, 0.13]],
      [fMajorNine, [1, "A4", 1.2, 0.17], [2.5, "G4", 1, 0.13]],
      [cOverE, [0.5, "E5", 0.58, 0.18], [1.5, "G5", 0.55, 0.21], [2.25, "A5", 1.2, 0.2]],
      [dMinorNineWithHighA, [0.5, "F5", 0.8, 0.19], [1.75, "E5", 1.55, 0.16]],
      [["G2", "F3", "A3", "C4", "E4"], [0, "D5", 0.8, 0.15], [1.5, "C5", 0.6, 0.13], [2.75, "A4", 0.55, 0.12]],
      [cMajorNine, [0.5, "G4", 1.35, 0.17], [2.5, "D5", 0.65, 0.12]],
      [aMinorNine, [0, "E5", 0.5, 0.2], [0.75, "G5", 0.5, 0.18], [1.5, "A5", 0.85, 0.22], [2.75, "C6", 0.85, 0.19]],
      [["G2", "G3", "B3", "D4", "E4"], [0.5, "B5", 0.75, 0.18], [1.75, "G5", 1.3, 0.17]],
      [fMajorNine, [0, "A5", 1.15, 0.21], [1.5, "G5", 0.55, 0.16], [2.5, "E5", 0.85, 0.15]],
      [cOverE, [0.5, "D5", 0.6, 0.13], [1.5, "E5", 1.75, 0.17]],
      [dMinorNineWithHighA, [0, "F5", 0.9, 0.19], [1.25, "E5", 0.6, 0.15], [2.25, "D5", 1, 0.14]],
      [["G2", "F3", "A3", "D4", "E4"], [0.5, "A4", 0.9, 0.15], [2, "B4", 0.9, 0.14]],
      [cSixNine, [0, "C5", 1, 0.19], [1.5, "D5", 0.7, 0.14], [2.5, "E5", 1.15, 0.17]],
      [cSixNine, [0, "G4", 1.15, 0.15], [1.5, "C5", 2.15, 0.13]],
    ],
    poem: [
      "[00:00.00]潮线收起最后一寸金色",
      "[00:09.00]礁石还留着白昼的体温",
      "[00:20.00]远处的帆掠过倒影",
      "[00:31.00]海面把晚风放慢",
      "[00:42.00]天色暗了，余温还在",
    ],
  },
  {
    name: "Blue Hour",
    bpm: 60,
    beatsPerBar: 3,
    room: 0.32,
    lead: glass,
    figure: [
      [0.35, 0, 1.05, 0.069, -0.29],
      [1.2, 2, 0.85, 0.067, 0.34],
      [2.25, 1, 0.7, 0.045, 0.13],
    ],
    bars: [
      [dMinorNine, [0.7, "A4", 0.6, 0.16], [1.85, "F4", 0.86, 0.14]],
      [bFlatMajor, [0.2, "E4", 0.9, 0.15], [1.8, "C5", 0.75, 0.12]],
      [gMinorNine, [0.5, "Bb4", 0.85, 0.17], [1.7, "A4", 0.8, 0.13]],
      [aDominant, [0.8, "G4", 0.85, 0.14], [2.25, "E4", 0.46, 0.11]],
      [dMinorNine, [0, "D4", 1.1, 0.15], [1.85, "A4", 0.8, 0.16]],
      [["A2", "F3", "A3", "C4", "E4"], [0.5, "C5", 0.7, 0.16], [1.75, "E5", 1, 0.17]],
      [bFlatMajor, [0.35, "F5", 0.85, 0.18], [1.8, "E5", 0.75, 0.14]],
      [["A2", "F3", "A3", "C4", "D4"], [0.5, "D5", 1.75, 0.15]],
      [gMinorNine, [0.5, "Bb4", 0.8, 0.16], [1.75, "D5", 0.9, 0.17]],
      [["C2", "G3", "Bb3", "D4", "F4"], [0.25, "F5", 1.15, 0.2], [1.85, "G5", 0.8, 0.16]],
      [fMajorNine, [0.45, "A5", 1, 0.18], [1.85, "G5", 0.87, 0.13]],
      [bFlatMajor, [0.4, "E5", 1, 0.16], [1.95, "C5", 0.65, 0.13]],
      [gMinorNine, [0.5, "Bb4", 1.15, 0.16]],
      [aDominant, [0.75, "G4", 0.59, 0.14], [1.7, "E4", 0.75, 0.13]],
      [dMinorNine, [0.35, "A4", 0.65, 0.15], [1.6, "F4", 0.92, 0.13]],
      [["D2", "F3", "A3", "D4", "E4"], [0.85, "D4", 1.9, 0.13]],
    ],
    poem: [
      "[00:00.00]暮色从水下升起",
      "[00:11.00]一盏渔火在远处漂着",
      "[00:21.00]浪把月亮揉碎，又捧回来",
      "[00:33.00]看不见岸，只听见潮声",
      "[00:44.00]夜渐深，渔火还亮着",
    ],
  },
  {
    name: "First Light",
    bpm: 128,
    beatsPerBar: 6,
    room: 0.19,
    lead: keys,
    figure: [
      [0, 0, 1.4, 0.092, -0.35],
      [1, 2, 1.15, 0.056, 0.31],
      [2, 1, 0.8, 0.058, -0.29],
      [3, 3, 1.35, 0.081, 0.32],
      [4.5, 2, 1.15, 0.057, -0.12],
    ],
    bars: [
      [aMajorNine, [1, "B4", 0.7, 0.14], [2, "C#5", 0.8, 0.16], [3, "E5", 2, 0.19]],
      [eOverGSharp, [0.5, "F#5", 1.6, 0.19], [3, "E5", 0.8, 0.14], [4.5, "B4", 1.25, 0.12]],
      [fSharpMinorNine, [1, "C#5", 1.15, 0.16], [3, "A4", 2, 0.14]],
      [dMajorNine, [0.5, "F#4", 1.2, 0.15], [3, "A4", 2.25, 0.14]],
      [bMinorNine, [0, "B4", 1.25, 0.18], [2, "C#5", 0.8, 0.13], [3, "D5", 1.65, 0.18]],
      [dMajorNine, [0, "F#5", 2.9, 0.19], [3.5, "E5", 1.3, 0.14]],
      [eSuspended, [1, "B4", 0.82, 0.15], [2, "C#5", 0.88, 0.14], [3, "E5", 1.7, 0.19]],
      [["E2", "E3", "G#3", "B3", "F#4"], [0.5, "G#5", 1.5, 0.17], [3, "F#5", 1.6, 0.16]],
      [aMajorNine, [0, "E5", 0.8, 0.18], [1, "F#5", 0.8, 0.18], [2, "G#5", 0.8, 0.17], [3, "A5", 2.2, 0.2]],
      [eOverGSharp, [0, "G#5", 1.6, 0.17], [2, "F#5", 0.8, 0.16], [3, "E5", 1.65, 0.17]],
      [fSharpMinorNine, [1, "C#5", 1.25, 0.17], [3, "E5", 1.6, 0.16], [5, "F#5", 0.65, 0.13]],
      [["C#2", "G#3", "B3", "E4", "G#4"], [0, "G#5", 2.15, 0.18], [3.5, "E5", 1.6, 0.13]],
      [dMajorNine, [0, "F#5", 1.65, 0.17], [2, "E5", 0.7, 0.15], [3, "D5", 2, 0.14]],
      [bMinorNine, [0.5, "C#5", 1.25, 0.15], [3, "B4", 1.8, 0.14]],
      [eSuspended, [1, "B4", 0.85, 0.14], [2, "C#5", 0.85, 0.14], [3, "F#5", 2, 0.17]],
      [["A2", "F#3", "B3", "C#4", "E4"], [0, "E5", 1.7, 0.16], [2, "C#5", 0.85, 0.14], [3, "A4", 2.6, 0.15]],
    ],
    poem: [
      "[00:00.00]晨雾里，海与天还没有分开",
      "[00:09.00]浅粉沿着云边洇开",
      "[00:18.00]潮水漫过昨夜的脚印",
      "[00:28.00]沙上留下了一串脚印",
      "[00:39.00]一直通向亮起来的地方",
    ],
  },
];

function mixNote(
  left: Float32Array,
  right: Float32Array,
  voice: Voice,
  pitch: Pitch,
  start: number,
  length: number,
  gain: number,
  pan: number,
  detune = 0,
) {
  const startFrame = Math.round(start * SAMPLE_RATE);
  const heldFrames = Math.round(length * SAMPLE_RATE);
  const frames = Math.min(heldFrames + voice.releaseFrames, left.length - startFrame);
  const pitchClass = pitch.slice(0, -1) as keyof typeof PITCH_CLASSES;
  const midi = (Number(pitch.slice(-1)) + 1) * 12 + PITCH_CLASSES[pitchClass];
  const frequency = 440 * 2 ** ((midi - 69 + detune / 100) / 12);
  const phaseStep = frequency * WAVE_SIZE / SAMPLE_RATE;
  const leftGain = gain * Math.sqrt((1 - pan) / 2);
  const rightGain = gain * Math.sqrt((1 + pan) / 2);
  let phase = 0;
  let decay = 1;

  for (let i = 0; i < frames; i++) {
    const waveIndex = Math.floor(phase);
    const waveStart = voice.wave[waveIndex & (WAVE_SIZE - 1)];
    const waveEnd = voice.wave[(waveIndex + 1) & (WAVE_SIZE - 1)];
    const waveSample = waveStart + (waveEnd - waveStart) * (phase - waveIndex);
    const fade = i < voice.attackFrames
      ? i / voice.attackFrames
      : i < heldFrames ? 1 : 1 - (i - heldFrames) / voice.releaseFrames;
    const sample = waveSample * decay * fade * fade;
    left[startFrame + i] += sample * leftGain;
    right[startFrame + i] += sample * rightGain;
    phase += phaseStep;
    decay *= voice.decayStep;
  }
}

function addRoom(left: Float32Array, right: Float32Array, wet: number) {
  const delayLeft = new Float32Array(Math.round(SAMPLE_RATE * 0.067));
  const delayRight = new Float32Array(Math.round(SAMPLE_RATE * 0.103));
  const delayRoom = new Float32Array(Math.round(SAMPLE_RATE * 0.151));
  let filteredLeft = 0;
  let filteredRight = 0;
  let filteredRoom = 0;
  let leftIndex = 0;
  let rightIndex = 0;
  let roomIndex = 0;
  let peak = 0;
  const fadeFrames = SAMPLE_RATE;

  for (let i = 0; i < left.length; i++) {
    const dryLeft = left[i];
    const dryRight = right[i];
    filteredLeft += 0.32 * (delayLeft[leftIndex] - filteredLeft);
    filteredRight += 0.27 * (delayRight[rightIndex] - filteredRight);
    filteredRoom += 0.21 * (delayRoom[roomIndex] - filteredRoom);
    delayLeft[leftIndex] = dryLeft + 0.38 * filteredRight + 0.18 * filteredRoom;
    delayRight[rightIndex] = dryRight + 0.4 * filteredLeft - 0.16 * filteredRoom;
    delayRoom[roomIndex] = (dryLeft + dryRight) * 0.5 + 0.2 * (filteredLeft + filteredRight) + 0.28 * filteredRoom;
    if (++leftIndex === delayLeft.length) leftIndex = 0;
    if (++rightIndex === delayRight.length) rightIndex = 0;
    if (++roomIndex === delayRoom.length) roomIndex = 0;

    const fade = Math.min(1, (left.length - 1 - i) / fadeFrames);
    left[i] = (dryLeft + wet * (filteredLeft + 0.65 * filteredRoom)) * fade;
    right[i] = (dryRight + wet * (filteredRight + 0.6 * filteredRoom)) * fade;
    peak = Math.max(peak, Math.abs(left[i]), Math.abs(right[i]));
  }

  return peak;
}

function encodeWav(left: Float32Array, right: Float32Array, gain: number) {
  const bytesPerFrame = 4;
  const dataBytes = left.length * bytesPerFrame;
  const buffer = new ArrayBuffer(44 + dataBytes);
  const view = new DataView(buffer);
  const writeTag = (offset: number, tag: string) => {
    for (let i = 0; i < tag.length; i++) view.setUint8(offset + i, tag.charCodeAt(i));
  };
  writeTag(0, "RIFF");
  view.setUint32(4, 36 + dataBytes, true);
  writeTag(8, "WAVE");
  writeTag(12, "fmt ");
  view.setUint32(16, 16, true);
  view.setUint16(20, 1, true);
  view.setUint16(22, 2, true);
  view.setUint32(24, SAMPLE_RATE, true);
  view.setUint32(28, SAMPLE_RATE * bytesPerFrame, true);
  view.setUint16(32, bytesPerFrame, true);
  view.setUint16(34, 16, true);
  writeTag(36, "data");
  view.setUint32(40, dataBytes, true);
  for (let i = 0; i < left.length; i++) {
    const offset = 44 + i * bytesPerFrame;
    view.setInt16(offset, left[i] * gain, true);
    view.setInt16(offset + 2, right[i] * gain, true);
  }
  return new Blob([buffer], { type: "audio/wav" });
}

function renderPiece(piece: Piece) {
  const beatSeconds = 60 / piece.bpm;
  const barSeconds = piece.beatsPerBar * beatSeconds;
  const frames = Math.ceil((piece.bars.length * barSeconds + TAIL_SECONDS) * SAMPLE_RATE);
  const left = new Float32Array(frames);
  const right = new Float32Array(frames);
  const padPans = [-0.63, 0.42, -0.3, 0.63];
  const padDetune = [-5, 3, -2, 5];

  piece.bars.forEach(([[bass, ...tones], ...melody], index) => {
    const start = index * barSeconds;
    const finalBar = index === piece.bars.length - 1;
    const swell = 0.86 + 0.14 * Math.sin(index * Math.PI / (piece.bars.length - 1));

    mixNote(left, right, low, bass, start, barSeconds * 0.88, 0.16 * swell, 0);
    tones.forEach((tone, position) => {
      const offset = position * 0.049;
      mixNote(left, right, pad, tone, start + offset, barSeconds * 0.94 - offset,
        0.055 * swell, padPans[position], padDetune[position]);
    });

    for (const [beat, tone, beats, gain, pan] of piece.figure) {
      if (finalBar && beat > piece.beatsPerBar * 0.5) break;
      mixNote(left, right, keys, tones[tone], start + beat * beatSeconds,
        beats * beatSeconds, gain * swell, pan);
    }
    for (const [beat, pitch, beats, gain] of melody) {
      mixNote(left, right, piece.lead, pitch, start + beat * beatSeconds,
        beats * beatSeconds, gain * swell, 0.09);
    }
  });

  const peak = addRoom(left, right, piece.room);
  return encodeWav(left, right, 32767 * Math.min(1.65, 0.76 / peak));
}

export function createDemoTracks(): PwaTrack[] {
  const addedAt = Date.now();
  return pieces.map((piece, index) => {
    const blob = renderPiece(piece);
    return {
      id: `pipo-demo-${index + 1}`,
      name: piece.name,
      blob,
      size: blob.size,
      mime: blob.type,
      addedAt: addedAt + index,
      lrc: piece.poem.join("\n"),
    };
  });
}
