import { memo, useEffect, useMemo, useRef, useState, type CSSProperties } from "react";
import { blend, cssRgb, luma, usePalette, type RGB } from "@/lib/pwa/palette";
import type { PwaTrack } from "@/lib/pwa-library";
import { readTrackTags, type TrackTags } from "@/lib/pwa/track-tags";
import styles from "./pwa.module.css";

export const originalCovers = [
  "/pwa/artwork/originals/afterglow.png",
  "/pwa/artwork/originals/blue-hour.png",
  "/pwa/artwork/originals/first-light.png",
];

export type Song = Omit<TrackTags, "cover" | "title"> & {
  id: string; title: string; artist: string; album: string; cover?: string;
};

const originalTitles = ["Afterglow", "Blue Hour", "First Light"];
const originalInks: RGB[] = [[202, 73, 38], [35, 80, 173], [92, 127, 62]];

export function albumCaption(song?: Song) {
  const album = song?.album;
  return album && album !== "未知专辑" && !/^(www\.|https?:)/i.test(album) ? album : "";
}

export function useRecordColors(song?: Song) {
  // Inline demo artwork in the standalone HTML must never go to an artwork API.
  const url = song?.cover;
  const palette = usePalette(url?.startsWith("blob:") || url?.startsWith("/") ? url : undefined);
  const base = palette.accent || palette.ambient || originalInks[originalCovers.indexOf(url ?? "")] || labelTone(song).ink;
  const ink = blend(base, [18, 26, 42], Math.max(.08, (luma(base) - 90) / Math.max(1, luma(base) - 26)))!;
  return { "--album-color": cssRgb(base), "--accent-ink": cssRgb(ink) } as CSSProperties;
}

function describe(track: PwaTrack, info?: Omit<TrackTags, "cover"> & { cover?: string }): Song {
  const n = originalTitles.indexOf(track.name);
  const original = n >= 0 && track.id === `pipo-demo-${n + 1}`;
  return {
    ...info,
    id: track.id,
    title: info?.title || track.name,
    artist: info?.artist || info?.albumArtist || (original ? "Pipo Originals" : "未知歌手"),
    album: info?.album || (original ? track.name : "未知专辑"),
    cover: info?.cover || (original ? originalCovers[n] : undefined),
    duration: info?.duration || (original ? (track.size - 44) / 64000 : undefined),
  };
}

export function useRecords(tracks: PwaTrack[]) {
  // Immutable imported IDs let us reuse metadata after editing lyrics or adding
  // another batch. Artwork URLs live exactly as long as their library entries.
  const cache = useRef(new Map<string, Song>());
  const [revision, bump] = useState(0);
  useEffect(() => {
    const saved = cache.current;
    return () => {
      for (const song of saved.values()) if (song.cover?.startsWith("blob:")) URL.revokeObjectURL(song.cover);
      saved.clear();
    };
  }, []);
  useEffect(() => {
    let retired = false;
    const saved = cache.current;
    const ids = new Set(tracks.map(track => track.id));
    for (const [id, song] of saved) {
      if (ids.has(id)) continue;
      if (song.cover?.startsWith("blob:")) URL.revokeObjectURL(song.cover);
      saved.delete(id);
    }
    const pending = tracks.filter(track => !saved.has(track.id) && !describe(track).cover);
    async function scan() {
      for (let i = 0; i < pending.length; i += 4) {
        const batch = pending.slice(i, i + 4);
        const tags = await Promise.all(batch.map(track => readTrackTags(track.blob)));
        if (retired) return;
        batch.forEach((track, index) => {
          const { cover, ...data } = tags[index];
          saved.set(track.id, describe(track, { ...data, cover: cover && URL.createObjectURL(cover) }));
        });
        bump(value => value + 1);
      }
    }
    void scan();
    return () => { retired = true; };
  }, [tracks]);
  return useMemo(() => tracks.map(track => cache.current.get(track.id) || describe(track)), [tracks, revision]);
}

const labelColors: [string, RGB][] = [
  ["#f1dcd1", [170,80,56]], ["#dee8d8", [64,102,83]], ["#dce5fa", [54,88,142]],
  ["#ece2f2", [112,82,138]], ["#f4e9c4", [149,104,49]], ["#d2e7ea", [53,101,112]],
];

function labelTone(song?: Song) {
  const label = albumCaption(song) || song?.title;
  const initial = (label?.match(/[\p{L}\p{N}]/u)?.[0] || "♪").toUpperCase();
  const palette = (label?.codePointAt(0) || 0) + (label?.length || 0);
  const [paper, ink] = labelColors[palette % labelColors.length];
  return {initial, paper, ink};
}

function RecordLabel({ song }: { song?: Song }) {
  const {initial, paper, ink: tone} = labelTone(song);
  const ink = cssRgb(tone);
  return <span className={styles.noCover} role="img" aria-label="无内嵌封面" style={{ backgroundColor: paper, color: ink }}>
    <svg viewBox="0 0 100 100" aria-hidden="true" fill="none" stroke="currentColor">
      <g strokeWidth=".35" opacity=".68">
        {Array.from({ length: 19 }, (_, i) => <circle key={i} cx="50" cy="50" r={23 + i * 1.25}/>)}
      </g>
      <circle cx="50" cy="50" r="20" fill="currentColor" />
      <text x="50" y="59" fontSize="26" fontFamily="Georgia, serif" fontStyle="italic" textAnchor="middle" stroke="none" fill={paper}>{initial}</text>
    </svg>
  </span>;
}

export function Cover({ song, className = "" }: { song?: Song; className?: string }) {
  const [failed, setFailed] = useState<string>();
  return <span className={`${styles.cover} ${className}`}>
    {song?.cover && failed !== song.cover ?
      <img alt="" draggable={false} loading="lazy" src={song.cover} onError={() => setFailed(song.cover)} /> :
      <RecordLabel song={song}/>}
  </span>;
}

// Hold the previous print until a replacement has decoded. Fast skips retain
// the dominant layer and never build an unbounded stack of large images.
export const ArtworkFade = memo(function ArtworkFade({song, className}: {song?: Song; className: string}) {
  const [layers, setLayers] = useState(() => ({ base: song, top: undefined as Song | undefined, start: 0 }));
  useEffect(() => {
    let stale = false;
    const show = () => {
      if (stale) return;
      const now = performance.now();
      setLayers(old => {
        const visible = old.top ?? old.base;
        if (visible?.id === song?.id && visible?.cover === song?.cover && visible?.title === song?.title) return old;
        if (!song || !visible || matchMedia("(prefers-reduced-motion: reduce)").matches) {
          return {base: song, top: undefined, start: 0};
        }
        const base = old.top && now - old.start > 330 ? old.top : old.base;
        return {base, top: song, start: now};
      });
    };
    if (song?.cover) {
      const image = new Image();
      image.src = song.cover;
      void image.decode().then(show, show);
    } else show();
    return () => { stale = true; };
  }, [song]);
  return <span className={`${styles.artLayers} ${className}`} aria-hidden="true">
    <Cover song={layers.base}/>
    {layers.top && <span key={layers.start} className={styles.incoming}
      onAnimationEnd={event => {
        if (event.target === event.currentTarget) setLayers(old => ({base: old.top, top: undefined, start: 0}));
      }}><Cover song={layers.top}/></span>}
  </span>;
});

// Only the printed centre turns. The highlights belong to the room and
// stay still above the concentric grooves while the label moves below.
export function Vinyl({ song }: { song?: Song }) {
  return <span className={styles.discFace} aria-hidden="true">
    <span className={styles.press}>
      <Cover song={song}/>
    </span>
  </span>;
}
