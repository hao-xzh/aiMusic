import type { ReactNode } from "react";
import styles from "./pwa.module.css";

const paths = {
  search: <><circle cx="10.5" cy="10.5" r="7.3"/><path d="m16 16 5 5"/></>,
  back: <path d="M20 12H4m7-7-7 7 7 7"/>,
  down: <path d="m5 9 7 7 7-7"/>,
  arrow: <path d="M6 18 18 6M7 6h11v11"/>,
  play: <path fill="currentColor" stroke="none" d="M5.5 4.2c0-1.2 1.14-1.9 2.24-1.25l12.32 7.78c1 .66 1 1.88 0 2.54L7.74 21.05c-1.1.65-2.24-.05-2.24-1.25z"/>,
  shuffle: <path d="M3 6h2.5C11 6 13 18 18 18h3m-3.4-3.5L21 18l-3.4 3.5M3 18h2.5c2 0 3.4-1.7 4.7-3.7m3.6-4.6C15 7.8 16 6 18 6h3m-3.4-3.5L21 6l-3.4 3.5" />,
  sort: <path d="M3 5h11M3 11h8M3 17h5m10-13v16m-3.5-3.5L18 20l3.5-3.5"/>,
  add: <path d="M12 4v16M4 12h16" />,
  rack: <path d="M3.5 4v16M8 4v16m4-16v16M16 4l5 15" />,
  queue: <path d="M3 5h18M3 12h11M3 19h11M18 10.5l4 3.5-4 3.5z" />,
  close: <path d="m5 5 14 14M5 19 19 5" />,
  remove: <><path d="M3.5 6h17M9 6V3.5h6V6M6 6l1 14.5h10L18 6M10 10v6.5M14 10v6.5" /></>,
  lyrics: <><path d="M8 19H6a3 3 0 0 1-3-3V6.5a3 3 0 0 1 3-3h12a3 3 0 0 1 3 3V16a3 3 0 0 1-3 3h-5l-5 3z"/><path d="M7.5 9H16.5M7.5 13h6"/></>,
  next: <path stroke="none" fill="currentColor" d="M18.4 4.7a1.4 1.4 0 0 1 2.8 0v14.6a1.4 1.4 0 0 1-2.8 0v-6.6L6.1 20.4c-1.34.83-2.7.13-2.7-1.47V5.07c0-1.58 1.36-2.3 2.7-1.47l12.3 7.7z"/>,
  speaker: <><path d="M3 9h4l5-4.5v15L7 15H3z" /><path d="M15.8 8.5a5 5 0 0 1 0 7M18.5 5.8a9 9 0 0 1 0 12.4" /></>,
  muted: <path d="M3 9h4l5-4.5v15L7 15H3zM16 10l5 5m-5 0 5-5" />,
  focus: <path d="M4 9V4h5m6 0h5v5M4 15v5h5m6 0h5v-5"/>,
  restore: <path d="M9 4v5H4m16 0h-5V4M9 20v-5H4m16 0h-5v5" />,
} satisfies Record<string, ReactNode>;

export function Icon({ name, size = 21 }: { name: keyof typeof paths; size?: number }) {
  return <svg aria-hidden="true" width={size} height={size} viewBox="0 0 24 24" fill="none"
    stroke="currentColor" strokeWidth="1.7" strokeLinejoin="round" strokeLinecap="round">{paths[name]}</svg>;
}

export function PlayGlyph() {
  return <span aria-hidden="true" className={styles.playGlyph}><i/><i/></span>;
}

export function Signal() {
  return <span aria-hidden="true" className={styles.signal}><i/><i/><i/><i/><i/></span>;
}
