import { memo, useCallback, useLayoutEffect, useRef, useState, type CSSProperties, type RefObject } from "react";
import { findActiveLineIdx, type LrcLine } from "@/lib/lrc";
import type { Clock } from "./Soundscape";
import styles from "./lyrics.module.css";

const FOCUS_POINT = .44;

type LyricsProps = {
  lines: LrcLine[];
  clock: RefObject<Clock>;
  onSeek: (seconds: number) => void;
  reduced: boolean;
  duration?: number;
  scrub?: number | null;
};

export const Lyrics = memo(function Lyrics({ lines, clock, onSeek, reduced, duration = 0, scrub = null }: LyricsProps) {
  const list = useRef<HTMLDivElement>(null);
  const flow = useRef<HTMLDivElement>(null);
  const browsing = useRef(0);
  const lifts = useRef<Animation[]>([]);
  const scrollFrame = useRef(0);
  const previousActive = useRef<number | null>(null);
  const scrubbing = scrub !== null;
  const [{active, target}, setLine] = useState({active: -1, target: 0});

  useLayoutEffect(() => {
    const cursor = clock.current;
    let last = -2, focus = -2;
    const follow = (time: number, moving: boolean) => {
      const index = findActiveLineIdx(lines, time);
      const next = lines[index + 1];
      const lead = moving && next && index >= 0 ? Math.min(.25, (next.time - lines[index].time) * .5) : 0;
      const row = next && time >= next.time - lead ? index + 1 : Math.max(0, index);
      if (index !== last || row !== focus) {
        last = index; focus = row;
        setLine({active: index, target: row});
      }
    };
    cursor.follow = follow;
    follow(cursor.time, false);
    return () => { cursor.follow = undefined; };
  }, [lines, clock]);

  const stopLifts = useCallback(() => {
    cancelAnimationFrame(scrollFrame.current);
    for (const lift of lifts.current) lift.cancel();
    lifts.current = [];
  }, []);

  const stopBrowsing = useCallback(() => {
    window.clearTimeout(browsing.current);
    browsing.current = 0;
    list.current?.removeAttribute("data-browsing");
  }, []);

  const center = useCallback((animate: boolean, staggerAt?: number) => {
    const container = list.current;
    const content = flow.current;
    if (!container || !content || browsing.current || content.querySelector(":focus-visible")) return;
    const row = content.querySelector<HTMLElement>('[data-center="true"]') ?? content.firstElementChild;
    if (!(row instanceof HTMLElement)) return;
    const top = Math.max(0, row.offsetTop + row.offsetHeight / 2 - container.clientHeight * FOCUS_POINT);
    const origin = container.scrollTop;
    const delta = top - origin;
    stopLifts();
    if (!animate || reduced) {
      container.scrollTop = top;
      return;
    }
    if (Math.abs(delta) < 1) return;
    const startTime = performance.now();
    const scroll = (now: number) => {
      const t = Math.min(1, Math.max(0, now - startTime) / (staggerAt === undefined ? 350 : 480));
      container.scrollTop = origin + delta * (1 - (1 - t) ** 3);
      if (t < 1) scrollFrame.current = requestAnimationFrame(scroll);
    };
    scrollFrame.current = requestAnimationFrame(scroll);

    if (staggerAt === undefined || delta <= 0) return;
    const start = Math.max(0, staggerAt - 1);
    const end = Math.min(content.children.length, staggerAt + 4);
    for (let i = start; i < end; i++) {
      const delay = i - start;
      const lift = content.children[i].animate(
        [{ transform: `translateY(${delay * 3}px)` }, { transform: "translateY(0)" }],
        { duration: 460, delay: delay * 22, easing: "cubic-bezier(.22,.75,.24,1)", fill: "backwards" },
      );
      lifts.current.push(lift);
    }
  }, [reduced, stopLifts]);

  useLayoutEffect(() => {
    const container = list.current;
    const content = flow.current;
    const first = content?.firstElementChild;
    const last = content?.lastElementChild;
    if (!container || !content || !(first instanceof HTMLElement) || !(last instanceof HTMLElement)) return;

    const browse = () => {
      stopLifts();
      container.setAttribute("data-browsing", "true");
      window.clearTimeout(browsing.current);
      browsing.current = window.setTimeout(() => {
        stopBrowsing();
        center(true);
      }, 3000);
    };

    const browseWithKeys = (event: KeyboardEvent) => {
      if (["ArrowDown", "ArrowUp", "PageDown", "PageUp", "Home", "End"].includes(event.key)) browse();
    };
    const followOnBlur = (event: FocusEvent) => {
      if (!(event.relatedTarget instanceof Node) || !container.contains(event.relatedTarget)) center(true);
    };

    const measure = () => {
      const height = container.clientHeight;
      // Measure the edge rows so even wrapped lyrics can rest at the same focus point.
      content.style.setProperty("--lead", `${Math.max(0, height * FOCUS_POINT - first.offsetHeight / 2)}px`);
      content.style.setProperty("--tail", `${Math.max(0, height * (1 - FOCUS_POINT) - last.offsetHeight / 2)}px`);
      center(false);
    };
    measure();
    const resize = new ResizeObserver(measure);
    resize.observe(container);
    resize.observe(content);
    container.addEventListener("wheel", browse, { passive: true });
    container.addEventListener("touchmove", browse, { passive: true });
    container.addEventListener("keydown", browseWithKeys);
    container.addEventListener("focusout", followOnBlur);
    return () => {
      stopBrowsing();
      stopLifts();
      previousActive.current = null;
      resize.disconnect();
      container.removeEventListener("wheel", browse);
      container.removeEventListener("touchmove", browse);
      container.removeEventListener("keydown", browseWithKeys);
      container.removeEventListener("focusout", followOnBlur);
    };
  }, [lines, center, stopBrowsing, stopLifts]);

  useLayoutEffect(() => {
    const previous = previousActive.current;
    previousActive.current = target;
    if (scrubbing) stopBrowsing();
    const adjacent = previous !== null && Math.abs(target - previous) === 1;
    center(adjacent && !scrubbing, adjacent && target > previous && !scrubbing ? target : undefined);
  }, [target, center, lines, scrubbing, stopBrowsing]);

  const start = lines[active]?.time;
  const end = lines[active + 1]?.time ?? duration;
  // Read the parent's media clock through CSS. LRC provides a single interval per line.
  const timing = start !== undefined && Number.isFinite(duration) && duration > 0 && end > start
    ? { "--line-rate": duration / (end - start), "--line-offset": start / (end - start) } as CSSProperties
    : undefined;

  return <div className={styles.lyrics} data-reduced={reduced}>
    {lines.length ? <div className={styles.list} ref={list} role="group" aria-label="同步歌词">
      <div className={styles.flow} ref={flow} style={timing}>
        {lines.map((line, index) => {
          const distance = index - active;
          const tone = distance === 0 ? "current" : distance === 1 ? "next" : distance === -1 ? "previous"
            : Math.abs(distance) === 2 ? "near" : "far";
          return <button type="button" className={styles.row} key={index} data-tone={tone} data-center={index === target}
            aria-current={distance === 0} onClick={() => {
            stopBrowsing();
            onSeek(line.time);
            if (index === active) center(true);
          }}>
            <span className={styles.text} dir="auto">{line.text}</span>
          </button>;
        })}
      </div>
    </div> : <div className={styles.empty}>
      <div className={styles.record} aria-hidden="true"><span className={styles.orbit} /></div>
      <p>暂无歌词</p>
    </div>}
  </div>;
});
