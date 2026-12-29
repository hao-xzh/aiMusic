import { memo, useEffect, useRef, useState, type CSSProperties } from "react";
import { ArtworkFade, Cover, type Song } from "./Records";
import { Icon } from "./Icons";
import styles from "./shelf.module.css";

type Props = {
  songs: Song[]; currentId: string | null; playing: boolean;
  onChoose: (id: string) => void; onClose: () => void; onList: () => void; onToggle: () => void;
};
const wrap = (i: number, count: number) => ((i % count) + count) % count;
const unit = (x: number) => Math.max(0, Math.min(x, 1));
const ease = (x: number) => x * x * (3 - 2 * x);
const pad = (n: number) => String(n).padStart(2, "0");
const reducedMotion = () => window.matchMedia("(prefers-reduced-motion: reduce)").matches;

type Frame = { position: number; opening: number };
type Motion = { frame: number; target: number; chooseId?: string };
type Drag = { pointer: number; x: number; time: number; width: number; speed: number; travel: number; opening: number };

// The same standing-spine pivot and opening gap as Pipo's RecordShelfRenderer.
// Native works in camera coordinates. Here one unit is a sleeve's CSS width.
function pose(offset: number, opening: number, radius: number) {
  const distance = Math.abs(offset);
  const side = Math.sign(offset);
  const lift = 1 - ease(unit(distance));
  const open = lift * (.56 + .44 * opening);
  const standing = 90 + side * (15 - 7 * ease(unit(distance / 4)));
  const yaw = standing + (18 - standing) * open;
  const angle = yaw * Math.PI / 180;
  const pivot = .46 * (1 - lift);
  const x = .19 * offset + side * .54 * (1 - lift) + pivot * Math.cos(angle);
  const y = -4 * open + 2 * ease(unit(distance / 3));
  const z = -pivot * Math.sin(angle) + .055 * open;
  return {
    "--case-opacity": ease(unit((radius - distance) / .6)),
    zIndex: 1000 - Math.round(distance * 100),
    transform: `translate3d(${100 * x}%, ${y}%, calc(var(--edge) * ${z})) rotateZ(${-3.5 * open}deg) rotateY(${yaw}deg) rotateX(${12 * open}deg)`,
  } as CSSProperties;
}

const Case = memo(function Case({ song, number }: { song: Song; number: number }) {
  return <>
    <Cover song={song} className={styles.front}/>
    <span className={styles.back}><Cover song={song}/></span>
    <span className={styles.spine}>
      {song.cover && <img alt="" src={song.cover} draggable={false}/>}
      <span>{pad(number)}　{song.title}　·　{song.artist}</span>
    </span>
    <span className={styles.edge}/>
    <span className={styles.top}/>
    <span className={styles.base}/>
  </>;
});

export const RecordShelf = memo(function RecordShelf({ songs, currentId, playing, onClose, onList, onChoose, onToggle }: Props) {
  const [frame, setFrame] = useState<Frame>(() => ({
    position: Math.max(0, songs.findIndex(song => song.id === currentId)), opening: 1,
  }));
  const visual = useRef(frame);
  const motion = useRef<Motion | null>(null);
  const [readyId, setReadyId] = useState<string | null>(null);
  const delivered = useRef<string | null>(null);
  const [dragging, setDragging] = useState(false);
  const drag = useRef<Drag | null>(null);
  const moved = useRef(false);
  const wheel = useRef(-Infinity);
  const scene = useRef<HTMLDivElement>(null);
  const count = songs.length;
  const centre = Math.round(frame.position);
  const number = count ? wrap(centre, count) : 0;
  const song = songs[number];
  const handingOff = readyId !== null && readyId === song?.id;

  useEffect(() => () => {
    if (motion.current) cancelAnimationFrame(motion.current.frame);
  }, []);
  useEffect(() => {
    if (!handingOff || !readyId || delivered.current === readyId) return;
    delivered.current = readyId;
    onChoose(readyId);
  }, [handingOff, onChoose, readyId]);

  if (!song) return null;
  const current = currentId === song.id;
  const draw = (position: number, opening: number) => {
    const next = { position, opening };
    visual.current = next;
    setFrame(next);
  };
  const stop = () => {
    if (motion.current) cancelAnimationFrame(motion.current.frame);
    motion.current = null;
  };
  const settle = (target: number, chooseId?: string, releaseSpeed?: number) => {
    if (handingOff) return;
    if (motion.current?.target === target) {
      if (chooseId) motion.current.chooseId = chooseId;
      return;
    }
    const from = visual.current;
    stop();
    const distance = target - from.position;
    if (reducedMotion() || (!distance && from.opening === 1)) {
      draw(target, 1);
      setReadyId(chooseId ?? null);
      return;
    }

    // Both gestures and settling update the same position, including interrupted turns.
    const travelTime = distance ? Math.min(490, 250 + 65 * Math.abs(distance)) : 0;
    const openTime = 145;
    const duration = travelTime + openTime;
    const slope = distance && releaseSpeed !== undefined
      ? Math.max(0, Math.min(3, releaseSpeed * travelTime / distance)) : 1.8;
    const start = performance.now();
    const next: Motion = { frame: 0, target, chooseId };
    const advance = (now: number) => {
      const elapsed = now - start;
      if (elapsed >= duration) {
        motion.current = null;
        draw(target, 1);
        setReadyId(next.chooseId ?? null);
        return;
      }
      const t = travelTime ? unit(elapsed / travelTime) : 1;
      const progress = ease(t) + slope * t * (1 - t) ** 2;
      const close = ease(unit(elapsed / 105));
      const rest = distance ? from.opening * (1 - close) : from.opening;
      const opening = rest + (1 - rest) * ease(unit((elapsed - travelTime) / openTime));
      draw(from.position + distance * progress, opening);
      next.frame = requestAnimationFrame(advance);
    };
    motion.current = next;
    next.frame = requestAnimationFrame(advance);
  };
  const turn = (step: number) => {
    if (count < 2 || dragging) return;
    settle((motion.current?.target ?? Math.round(visual.current.position)) + step);
  };
  const flip = (step: number) => <button aria-label={step < 0 ? "上一张" : "下一张"} disabled={count < 2}
    onClick={() => turn(step)}><Icon name="back" size={24}/></button>;
  // A rack slot keeps its identity through a wrap. Its edge copy fades out in place.
  const radius = Math.min(7, count / 2 + .3);
  const first = Math.ceil(frame.position - radius);
  const last = Math.floor(frame.position + radius);
  const indexes = Array.from({length: last - first + 1}, (_, i) => first + i);
  const finishDrag = (pointer: number, time?: number) => {
    const d = drag.current;
    if (!d || d.pointer !== pointer) return;
    drag.current = null;
    if (!moved.current) return;
    const speed = time !== undefined && time - d.time < 85 ? d.speed : 0;
    const fling = Math.max(-1.6, Math.min(1.6, speed * 105));
    setDragging(false);
    settle(Math.round(visual.current.position + fling), undefined, speed);
  };
  return <div className={styles.shelf} onKeyDown={event => {
    if (event.key === "ArrowLeft" || event.key === "ArrowRight") {
      event.preventDefault();
      if (scene.current?.contains(event.target as Node)) scene.current.focus({preventScroll: true});
      turn(event.key === "ArrowLeft" ? -1 : 1);
    }
  }}>
    <ArtworkFade song={song} className={styles.wash}/>
    <div className={styles.bar}>
      <button aria-label="关闭唱片架" onClick={() => { stop(); onClose(); }}><Icon name="down" size={26}/></button>
      <h2>播放队列</h2>
      <button aria-label="切换到列表" title="切换到列表" onClick={() => { stop(); onList(); }}><Icon name="queue" size={24}/></button>
    </div>
    <div ref={scene} className={styles.scene} role="group" aria-label="3D 唱片架" tabIndex={-1} data-drag={dragging}
      onWheel={event => {
        if (count < 2 || event.ctrlKey) return;
        const delta = Math.abs(event.deltaX) > Math.abs(event.deltaY) ? event.deltaX : event.deltaY;
        if (Math.abs(delta) > 4 && event.timeStamp - wheel.current > 230) {
          wheel.current = event.timeStamp; turn(Math.sign(delta));
        }
      }}
      onPointerDown={event => {
        if (!event.isPrimary || event.button !== 0 || handingOff) return;
        moved.current = false;
        if (count < 2) return;
        const card = event.currentTarget.querySelector("button");
        if (!card?.offsetWidth) return;
        drag.current = {
          pointer: event.pointerId, x: event.clientX, time: event.timeStamp,
          width: card.offsetWidth * .53, speed: 0, travel: 0, opening: visual.current.opening,
        };
      }}
      onPointerMove={event => {
        const d = drag.current;
        if (!d || d.pointer !== event.pointerId || handingOff) return;
        const dx = event.clientX - d.x;
        if (!moved.current) {
          if (Math.abs(dx) < 6) return;
          d.opening = visual.current.opening;
          stop();
          event.currentTarget.setPointerCapture(event.pointerId);
          moved.current = true;
          setDragging(true);
        }
        const amount = -dx / d.width;
        d.speed = .6 * d.speed + .4 * amount / Math.max(8, event.timeStamp - d.time);
        d.time = event.timeStamp;
        d.x = event.clientX;
        d.travel += Math.abs(amount);
        draw(visual.current.position + amount, d.opening * (1 - ease(unit(d.travel / .5))));
      }}
      onPointerUp={event => finishDrag(event.pointerId, event.timeStamp)}
      onPointerCancel={event => finishDrag(event.pointerId)}
      onLostPointerCapture={event => finishDrag(event.pointerId)}
      onPointerLeave={() => { if (!moved.current) drag.current = null; }}>
      {indexes.map(index => {
        const i = wrap(index, count);
        const item = songs[i];
        const offset = index - frame.position;
        const clone = offset <= -count / 2 || offset > count / 2;
        const focused = index === centre;
        const target = motion.current?.target ?? centre;
        return <button className={styles.case} key={index} style={pose(offset, frame.opening, radius)} title={item.title}
          data-open={focused && (current || handingOff)} aria-hidden={clone || undefined} tabIndex={clone ? -1 : undefined}
          aria-label={(index === target ? "播放 " : "翻到 ") + item.title}
          onMouseDown={clone ? event => event.preventDefault() : undefined}
          onClick={event => {
            if (event.detail && moved.current) return;
            settle(index, index === (motion.current?.target ?? Math.round(visual.current.position)) ? item.id : undefined);
          }}><Case song={item} number={i + 1}/></button>;
      })}
    </div>
    <div className={styles.footer}>
      <div className={styles.caption} aria-live="polite" aria-atomic="true">
        <div className={styles.captionTrack} key={song.id}>
          <span>{pad(number + 1)}　/　{pad(count)}</span>
          <h3>{song.title}</h3>
          <p>{song.artist}</p>
        </div>
      </div>
      <div className={styles.buttons}>
        {flip(-1)}
        <button className={styles.play} aria-label={current && playing ? "暂停" : "播放所选歌曲"}
          onClick={() => {
            if (handingOff || dragging) return;
            if (current) onToggle();
            else settle(centre, song.id);
          }}>
          {current && playing ? <svg width="26" height="26" viewBox="0 0 26 26" aria-hidden="true"><path fill="currentColor" d="M5 3h6v20H5zM15 3h6v20h-6z"/></svg> : <Icon name="play" size={25}/>}
        </button>
        {flip(1)}
      </div>
    </div>
  </div>;
});
