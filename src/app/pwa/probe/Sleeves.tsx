import { memo, useLayoutEffect, useRef, useState } from "react";
import { Cover, Vinyl, type Song } from "./Records";
import styles from "./pwa.module.css";

type Props = {
  songs: Song[];
  reduced: boolean;
  onSelect: (song: Song) => void;
  onStep: (step: number) => void;
};

type Display = {
  phase: "ready" | "withdraw" | "exchange" | "release";
  shown: Song[];
  previous?: Song[];
};
const ready = (shown: Song[]): Display => ({phase: "ready", shown});
const folded = "translateX(1.4%) scale(.88) rotate(-35deg)";
const ease = "cubic-bezier(.22,.74,.18,1)";

export const Sleeves = memo(function Sleeves({ songs, reduced, onSelect, onStep }: Props) {
  const stage = useRef<HTMLDivElement>(null);
  const disc = useRef<HTMLSpanElement>(null);
  const gesture = useRef<{x: number; y: number; pointer: number} | null>(null);
  const swiped = useRef(false);
  const latest = useRef(songs);
  const [display, setDisplay] = useState<Display>(() => ready(songs));
  const {phase, shown, previous} = display;
  const outgoing = previous?.[0] && !shown.some(song => song.id === previous[0].id) ? previous[0] : null;

  // Keep the original label AND sleeve until the disc is physically inside.
  // A rapid sequence coalesces to the most recently requested track. Browsing
  // never blocks audio selection, which happens immediately in the player.
  useLayoutEffect(() => {
    latest.current = songs;
    if (display.shown === songs) return;
    if (reduced || !songs.length || !display.shown.length || stage.current?.closest("[inert]")) {
      setDisplay(ready(songs));
    } else if (display.phase === "ready") {
      setDisplay(display.shown[0].id === songs[0].id ? ready(songs) : {phase: "withdraw", shown: display.shown});
    }
  }, [display, songs, reduced]);

  useLayoutEffect(() => {
    const vinyl = disc.current;
    const rack = stage.current;
    if (phase === "ready" || !vinyl || !rack) return;
    const animations: Animation[] = [];
    const animate = (element: Element, frames: Keyframe[], duration: number) => {
      const animation = element.animate(frames, {duration, fill: "both"});
      animations.push(animation);
      return animation;
    };
    const exchange = () => {
      const target = latest.current;
      if (target[0]?.id === shown[0]?.id) setDisplay({phase: "release", shown: target});
      else setDisplay({phase: "exchange", previous: shown, shown: target});
    };
    if (phase === "withdraw") {
      animate(vinyl, [
        {transform: getComputedStyle(vinyl).transform, easing: "cubic-bezier(.36,0,.24,1)"},
        {transform: folded},
      ], 330).onfinish = exchange;
    } else if (phase === "exchange") {
      // The disc stays hidden for this entire phase, including the gap
      // between the jackets when both of them are facing edge-on.
      const css = getComputedStyle(rack);
      const slot = (i: number) => css.getPropertyValue("--slot-" + (i < 0 ? 2 : i)).trim();
      for (const node of rack.querySelectorAll("button")) {
        const from = previous?.findIndex(item => item.id === node.dataset.id) ?? -1;
        const to = Number(node.dataset.slot);
        if (from === to) continue;
        const a = {transform: slot(from), opacity: from < 0 ? 0 : 1, zIndex: from < 0 ? 1 : 4-from};
        const b = {transform: slot(to), opacity: to < 0 ? 0 : 1, zIndex: to < 0 ? 0 : 4-to};
        if (to === 0 || from === 0) {
          const turn = to === 0
            ? "translate3d(-61%,-9%,22px) rotateZ(-10deg) rotateY(-51deg) scale(.97)"
            : "translate3d(15%,6%,-15px) rotateZ(4deg) rotateY(53deg) scale(.96)";
          animate(node, [
            {...a, offset: 0, easing: "cubic-bezier(.39,0,.28,1)"},
            {transform: turn, offset: .405, zIndex: a.zIndex, opacity: 1},
            {transform: turn, offset: .415, zIndex: b.zIndex, opacity: 1, easing: ease},
            {...b, offset: 1},
          ], 560);
        } else animate(node, [{...a,easing:ease}, b], 460);
      }
      let active = true;
      void Promise.all(animations.map(animation => animation.finished)).then(() => {
        if (active) exchange();
      }, () => { /* Unmounted or reduced motion enabled. */ });
      return () => { active = false; animations.forEach(animation => animation.cancel()); };
    } else {
      animate(vinyl, [{transform: folded, easing: ease}, {transform: getComputedStyle(vinyl).transform}], 430).onfinish =
        () => setDisplay(ready(shown));
    }
    return () => animations.forEach(animation => { animation.onfinish = null; animation.cancel(); });
  }, [phase, previous, shown]);

  return <div className={styles.stack} ref={stage} data-size={shown.length} data-phase={phase}
    onPointerDown={event => {
      if (!event.isPrimary || event.button !== 0) return;
      swiped.current = false;
      gesture.current = {x:event.clientX, y:event.clientY, pointer:event.pointerId};
    }}
    onPointerMove={event => {
      const start = gesture.current;
      if (!start || start.pointer !== event.pointerId) return;
      const dx = event.clientX - start.x;
      if (Math.abs(dx) < 8 || Math.abs(dx) < Math.abs(event.clientY - start.y)) return;
      swiped.current = true;
      event.currentTarget.setPointerCapture(event.pointerId);
      if (!reduced) event.currentTarget.style.setProperty("--pull", Math.tanh(dx/95).toString());
    }}
    onPointerCancel={event => { gesture.current = null; event.currentTarget.style.removeProperty("--pull"); }}
    onPointerUp={event => {
      const start = gesture.current;
      if (!start || start.pointer !== event.pointerId) return;
      const dx = event.clientX - start.x;
      gesture.current = null;
      event.currentTarget.style.removeProperty("--pull");
      if (swiped.current && Math.abs(dx) > 35) onStep(dx < 0 ? 1 : -1);
    }}
    onPointerLeave={() => { if (!swiped.current) gesture.current = null; }}>
    <span className={styles.vinyl} aria-hidden="true" ref={disc}><Vinyl song={shown[0]}/></span>
    {(outgoing ? [...shown,outgoing] : shown).map((song,index) => {
      const leaving = index >= shown.length;
      return <button key={song.id} data-id={song.id} data-slot={leaving ? -1 : index}
        tabIndex={leaving ? -1 : 0} aria-hidden={leaving} disabled={leaving}
        aria-label={index ? `切换到 ${song.title}` : `打开 ${song.title} 播放页`}
        onClick={event => { if (!event.detail || !swiped.current) onSelect(song); }}>
        <Cover song={song}/>
      </button>;
    })}
  </div>;
});
