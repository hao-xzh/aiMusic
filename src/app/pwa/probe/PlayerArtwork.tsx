import { memo, useLayoutEffect, useRef, useState } from "react";
import { Cover, Vinyl, type Song } from "./Records";
import styles from "./pwa.module.css";

type Props = {
  song?: Song; playing: boolean; reduced: boolean; flat: boolean; covered: boolean;
  onStep: (direction: number) => void; onToggle: () => void; onDismiss: () => void;
};
type Drag = { id: number; x: number; y: number; last: number; time: number; speed: number; axis?: "x" | "y" };

export const PlayerArtwork = memo(function PlayerArtwork({
  song, playing, reduced, flat, covered, onStep, onToggle, onDismiss,
}: Props) {
  const [printed, setPrinted] = useState(song);
  const disc = useRef<HTMLSpanElement>(null);
  const drag = useRef<Drag | null>(null);
  const moved = useRef(false);

  // Keep both old prints through the return stroke, even if the audio has
  // already changed. Cancelling a skip also cancels its pending image commit.
  useLayoutEffect(() => {
    if (printed === song) return;
    const node = disc.current;
    if (!node || reduced || flat || covered || printed?.id === song?.id) {
      setPrinted(song);
      return;
    }
    let active = true;
    const image = new Image();
    if (song?.cover) image.src = song.cover;
    const ready = song?.cover ? image.decode().catch(() => undefined) : Promise.resolve();
    const start = getComputedStyle(node).transform;
    const move = node.animate([
      {transform: start, opacity: 1},
      {transform: "translate(-62%,23%) scale(.88) rotate(-32deg)", opacity: 1, offset: .94},
      {transform: "translate(-62%,23%) scale(.88) rotate(-32deg)", opacity: 0},
    ], {duration: 290, easing: "cubic-bezier(.43,0,.23,1)", fill: "both"});
    void Promise.all([move.finished, ready]).then(() => {
      if (active) setPrinted(song);
    }, () => { /* The next selection owns the stroke. */ });
    return () => { active = false; move.cancel(); };
  }, [song, printed, reduced, flat, covered]);

  const release = (button: HTMLButtonElement, dismiss: boolean) => {
    button.style.removeProperty("--slide");
    const player = button.closest<HTMLElement>("section");
    if (!player?.hasAttribute("data-pulling")) return;
    if (dismiss) { onDismiss(); return; }
    const from = getComputedStyle(player);
    const back = player.animate([
      { transform: from.transform, borderRadius: from.borderRadius },
      { transform: "translateY(0) scale(1)", borderRadius: "0px" },
    ], {duration: 350, easing: "cubic-bezier(.16,.85,.24,1)"});
    player.removeAttribute("data-pulling");
    player.style.removeProperty("--drop");
    player.style.removeProperty("--shrink");
    back.onfinish = () => player.removeAttribute("data-returning");
    player.setAttribute("data-returning", "");
  };

  return <button className={styles.sleeve} aria-label={playing ? "轻点封面暂停，左右滑动切歌" : "轻点封面播放，左右滑动切歌"}
    onPointerDown={event => {
      if (!event.isPrimary || event.button !== 0) return;
      moved.current = false;
      drag.current = {id: event.pointerId, x: event.clientX, y: event.clientY, last: event.clientY, time: event.timeStamp, speed: 0};
      event.currentTarget.setPointerCapture(event.pointerId);
    }}
    onPointerMove={event => {
      const start = drag.current;
      if (!start || start.id !== event.pointerId) return;
      const dx = event.clientX - start.x, dy = event.clientY - start.y;
      if (!start.axis && Math.hypot(dx,dy) < 8) return;
      moved.current = true;
      start.axis ??= Math.abs(dx) > Math.abs(dy) ? "x" : "y";
      if (reduced) return;
      if (start.axis === "x") {
        event.currentTarget.style.setProperty("--slide", String(Math.tanh(dx / 160)));
      } else if (!flat && window.innerHeight >= window.innerWidth) {
        const player = event.currentTarget.closest<HTMLElement>("section")!;
        start.speed = (event.clientY - start.last) / Math.max(8, event.timeStamp - start.time);
        start.last = event.clientY; start.time = event.timeStamp;
        player.setAttribute("data-pulling", "");
        player.style.setProperty("--drop", Math.max(0, dy * .88) + "px");
        player.style.setProperty("--shrink", String(Math.max(0, Math.min(1, dy / 210))));
      }
    }}
    onPointerCancel={event => { drag.current = null; release(event.currentTarget, false); }}
    onPointerUp={event => {
      const start = drag.current;
      if (!start || start.id !== event.pointerId) return;
      drag.current = null;
      const dx = event.clientX - start.x, dy = event.clientY - start.y;
      const flick = event.timeStamp - start.time < 85 && start.speed > .62 && dy > 36;
      const dismiss = start.axis === "y" && !flat && window.innerHeight >= window.innerWidth &&
        (dy > Math.min(145, window.innerHeight * .16) || flick);
      if (dismiss && reduced) onDismiss();
      else release(event.currentTarget, dismiss);
      if (start.axis === "x" && Math.abs(dx) > 45) onStep(dx > 0 ? -1 : 1);
    }}
    onClick={event => { if (!event.detail || !moved.current) onToggle(); }}>
    <span className={styles.edition}>
      <span key={printed?.id} ref={disc} className={styles.pressedDisc}><Vinyl song={printed}/></span>
      <span className={styles.jacket}>
        <Cover song={printed} className={styles.heroCover}/>
      </span>
    </span>
  </button>;
});
