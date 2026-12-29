"use client";

import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { flushSync } from "react-dom";
import { RecordShelf } from "./RecordShelf";
import { Lyrics } from "./Lyrics";
import { parseLrc } from "@/lib/lrc";
import { createDemoTracks } from "@/lib/pwa-demo";
import { randomId } from "@/lib/pwa/id";
import { putTracks, readLibrary, readSession, removeTrack, saveLyrics, saveSession, type PwaTrack } from "@/lib/pwa-library";
import { Icon, PlayGlyph, Signal } from "./Icons";
import { useSoundClock, Wave } from "./Soundscape";
import { Collection, time } from "./Collection";
import { albumCaption, ArtworkFade, Cover, originalCovers, useRecords, useRecordColors, type Song } from "./Records";
import { PlayerArtwork } from "./PlayerArtwork";
import styles from "./pwa.module.css";

const errorText = (error: unknown) => error instanceof Error ? error.message : "操作失败，请重试。";

export default function PwaPage() {
  const stage = useRef<HTMLDivElement>(null);
  const transport = useRef<HTMLElement>(null);
  const expansion = useRef<ViewTransition | null>(null);
  const coverFlight = useRef<Animation | null>(null);
  const localApp = typeof window !== "undefined" && location.hostname === "appassets.androidplatform.net";
  const queue = useRef<HTMLDialogElement>(null);
  const [queueView, setQueueView] = useState<"shelf" | "list" | null>(null);
  const [expanded, setExpanded] = useState(false);
  const [order, setOrder] = useState<string[] | null>(null);
  const previewing = useRef(false);
  const audioRef = useRef<HTMLAudioElement>(null);
  const fileRef = useRef<HTMLInputElement>(null);
  const lrcRef = useRef<HTMLInputElement>(null);
  const libraryRef = useRef<PwaTrack[]>([]);
  const currentIdRef = useRef<string | null>(null);
  const objectUrlRef = useRef<string | null>(null);
  const resumeRef = useRef(0);
  const lastSaveRef = useRef(0);
  const [tracks, setTracks] = useState<PwaTrack[]>([]);
  const [currentId, setCurrentId] = useState<string | null>(null);
  const [position, setPosition] = useState(0);
  const [duration, setDuration] = useState(0);
  const [playing, setPlaying] = useState(false);
  const [busy, setBusy] = useState(true);
  const [error, setError] = useState("");
  const [cacheStatus, setCacheStatus] = useState("正在准备离线页面");
  const [online, setOnline] = useState(true);
  const [installed, setInstalled] = useState(false);
  const [mediaSupported, setMediaSupported] = useState(false);
  const [events, setEvents] = useState<string[]>([]);
  const [lyrics, setLyrics] = useState(false);
  const [focus, setFocus] = useState(false);
  const [volume, setVolume] = useState(1);
  const [muted, setMuted] = useState(false);
  const [reduced, setReduced] = useState(false);
  const [scrub, setScrub] = useState<number | null>(null);
  const [dropping, setDropping] = useState(false);
  const dragging = useRef(false);
  const currentIndex = tracks.findIndex(track => track.id === currentId);
  const current = tracks[currentIndex];
  const songs = useRecords(tracks);
  const song = songs[currentIndex];
  const album = albumCaption(song);
  const colors = useRecordColors(song);
  const queued = useMemo(() => {
    if (!order) return songs;
    const byId = new Map(songs.map(item => [item.id, item]));
    return order.flatMap(id => byId.get(id) || []);
  }, [songs, order]);
  const queueNumber = useMemo(() => queued.findIndex(track => track.id === currentId) + 1, [queued, currentId]);
  const shownTime = scrub ?? position;
  const wave = useSoundClock(stage, audioRef, current?.blob, duration, playing, scrub, reduced);
  const lines = useMemo(() => parseLrc(current?.lrc), [current?.lrc]);

  const record = useCallback((message: string) => {
    setEvents(previous => [`${new Date().toLocaleTimeString("zh-CN", { hour12: false })} ${message}`, ...previous].slice(0, 16));
  }, []);
  const persist = useCallback(() => {
    const audio = audioRef.current;
    if (!audio || !currentIdRef.current || previewing.current) return;
    void saveSession({ trackId: currentIdRef.current, positionSec: resumeRef.current || audio.currentTime || 0 })
      .catch(() => setError("播放位置未能保存；请检查设备剩余空间。"));
    lastSaveRef.current = Date.now();
  }, []);
  const play = useCallback(() => {
    const audio = audioRef.current;
    if (!audio?.src) return;
    setError("");
    void audio.play().catch(error => {
      if (error?.name === "AbortError") return;
      setError(error?.name === "NotAllowedError" ? "浏览器暂停了播放，请点播放继续。" : "无法播放此音频，请尝试 MP3、AAC 或 WAV 文件。");
      record(`播放未开始：${error?.name || "未知错误"}`);
    });
  }, [record]);

  // 在同一个 audio 元素上直接切源；后台跨曲不依赖 React 渲染或计时器。
  const selectTrack = useCallback((id: string, autoplay: boolean, resume = 0) => {
    const track = libraryRef.current.find(item => item.id === id);
    const audio = audioRef.current;
    if (!track || !audio) return;
    audio.pause();
    const previousUrl = objectUrlRef.current;
    objectUrlRef.current = URL.createObjectURL(track.blob);
    currentIdRef.current = id;
    resumeRef.current = Math.max(0, resume);
    audio.src = objectUrlRef.current;
    audio.load();
    if (previousUrl) URL.revokeObjectURL(previousUrl);
    dragging.current = false;
    setScrub(null);
    setCurrentId(id); setPosition(resumeRef.current); setDuration(0); setError("");
    record(`已选择：${track.name}`);
    persist();
    if (autoplay) play();
  }, [persist, play, record]);

  const next = useCallback((direction = 1) => {
    const ids = order ?? libraryRef.current.map(item => item.id);
    if (!ids.length) return;
    const index = ids.indexOf(currentIdRef.current || "");
    selectTrack(ids[(index + direction + ids.length) % ids.length], true);
  }, [order, selectTrack]);
  const seek = useCallback((seconds: number) => {
    const audio = audioRef.current;
    if (!audio || !Number.isFinite(audio.duration)) return;
    resumeRef.current = 0;
    audio.currentTime = Math.min(audio.duration, Math.max(0, seconds));
    setPosition(audio.currentTime); persist();
  }, [persist]);
  const updateLibrary = useCallback((items: PwaTrack[]) => {
    libraryRef.current = items; setTracks(items);
  }, []);

  const loadSamples = useCallback(() => {
    const items = createDemoTracks();
    previewing.current = true;
    setOrder(null);
    updateLibrary(items);
    selectTrack(items[0].id, false);
  }, [selectTrack, updateLibrary]);

  useEffect(() => {
    const motion = matchMedia("(prefers-reduced-motion: reduce)");
    const update = () => setReduced(motion.matches);
    update();
    motion.addEventListener("change", update);
    return () => motion.removeEventListener("change", update);
  }, []);

  useEffect(() => {
    let cancelled = false;
    const audio = audioRef.current;
    void Promise.all([readLibrary(), readSession()]).then(([items, session]) => {
      if (cancelled) return;
      if (!items.length) { loadSamples(); return; }
      updateLibrary(items);
      const selected = items.find(item => item.id === session?.trackId) || items[0];
      if (selected) selectTrack(selected.id, false, selected.id === session?.trackId ? session.positionSec : 0);
      record(`本机曲库已恢复：${items.length} 首`);
    }).catch(error => {
      if (cancelled) return;
      loadSamples();
      setError(`无法读取本机曲库：${errorText(error)}`);
    })
      .finally(() => { if (!cancelled) setBusy(false); });
    return () => {
      cancelled = true;
      audio?.pause();
      if (objectUrlRef.current) URL.revokeObjectURL(objectUrlRef.current);
    };
  }, [loadSamples, record, selectTrack, updateLibrary]);

  useEffect(() => {
    const updateOnline = () => setOnline(navigator.onLine);
    updateOnline();
    setInstalled(matchMedia("(display-mode: standalone)").matches || Boolean((navigator as Navigator & { standalone?: boolean }).standalone));
    const onVisibility = () => { persist(); record(document.hidden ? "页面进入后台" : "页面回到前台"); };
    window.addEventListener("online", updateOnline);
    window.addEventListener("offline", updateOnline);
    window.addEventListener("pagehide", persist);
    document.addEventListener("visibilitychange", onVisibility);
    return () => {
      window.removeEventListener("online", updateOnline); window.removeEventListener("offline", updateOnline);
      window.removeEventListener("pagehide", persist); document.removeEventListener("visibilitychange", onVisibility);
    };
  }, [persist, record]);

  useEffect(() => {
    if (!("mediaSession" in navigator)) return;
    setMediaSupported(true);
    const handlers: Partial<Record<MediaSessionAction, MediaSessionActionHandler>> = {
      play, pause: () => audioRef.current?.pause(),
      nexttrack: () => { record("系统媒体控件：下一首"); next(); },
      previoustrack: () => { record("系统媒体控件：上一首"); next(-1); },
      seekto: detail => { if (detail.seekTime != null) seek(detail.seekTime); },
      seekbackward: detail => seek((audioRef.current?.currentTime || 0) - (detail.seekOffset || 10)),
      seekforward: detail => seek((audioRef.current?.currentTime || 0) + (detail.seekOffset || 10)),
    };
    const supported: MediaSessionAction[] = [];
    for (const [action, handler] of Object.entries(handlers)) {
      try { navigator.mediaSession.setActionHandler(action as MediaSessionAction, handler!); supported.push(action as MediaSessionAction); }
      catch { record(`浏览器未提供系统操作：${action}`); }
    }
    return () => {
      supported.forEach(action => navigator.mediaSession.setActionHandler(action, null));
    };
  }, [next, play, record, seek]);

  useEffect(() => {
    if (!song || !("mediaSession" in navigator) || !("MediaMetadata" in window)) return;
    navigator.mediaSession.metadata = new MediaMetadata({
      title: song.title, artist: song.artist, album: song.album,
      artwork: song.cover ? [{ src: new URL(song.cover, location.href).href }] : [],
    });
  }, [song?.title, song?.artist, song?.album, song?.cover]);
  useEffect(() => () => {
    if ("mediaSession" in navigator) {
      navigator.mediaSession.metadata = null;
      navigator.mediaSession.playbackState = "none";
    }
  }, []);

  useEffect(() => {
    if (localApp) { setCacheStatus("本地离线版"); return; }
    if (location.protocol === "file:") {
      setCacheStatus("本地单文件版"); return;
    }
    if (!window.isSecureContext || !("serviceWorker" in navigator)) {
      setCacheStatus("离线页面需要 HTTPS 或 localhost"); return;
    }
    if (process.env.NODE_ENV !== "production") {
      setCacheStatus("开发预览；离线缓存请使用生产构建"); return;
    }
    let cancelled = false;
    const onMessage = (event: MessageEvent) => {
      if (event.data?.type === "CACHE_READY") { setCacheStatus("离线页面已就绪"); record("页面资源缓存完成"); }
      if (event.data?.type === "CACHE_ERROR") setCacheStatus("离线页面缓存未完成，请联网刷新重试");
    };
    navigator.serviceWorker.addEventListener("message", onMessage);
    void navigator.serviceWorker.register("/pwa-sw.js", { scope: "/pwa" }).then(async () => {
      const registration = await navigator.serviceWorker.ready;
      if (cancelled) return;
      const urls = [...new Set([
        ...performance.getEntriesByType("resource").map(entry => entry.name),
        ...Array.from(document.querySelectorAll<HTMLScriptElement>("script[src]")).map(script => script.src),
        ...Array.from(document.querySelectorAll<HTMLLinkElement>('link[rel="stylesheet"]')).map(link => link.href),
      ])].filter(url => { const parsed = new URL(url, location.href); return parsed.origin === location.origin && parsed.pathname.startsWith("/_next/static/"); });
      // Cache the local player itself, independently of the main PWA entry.
      urls.push(location.origin + location.pathname, ...originalCovers.map(path => location.origin + path));
      registration.active?.postMessage({ type: "CACHE_URLS", urls });
    }).catch(error => { if (!cancelled) setCacheStatus(`离线页面未就绪：${errorText(error)}`); });
    return () => { cancelled = true; navigator.serviceWorker.removeEventListener("message", onMessage); };
  }, [localApp, record]);

  const addTracks = async (items: PwaTrack[]) => {
    if (!items.length) return;
    setBusy(true); setError("");
    try {
      await putTracks(items);
      const merged = await readLibrary();
      const keepCurrent = merged.some(track => track.id === currentIdRef.current);
      previewing.current = false;
      setOrder(null);
      updateLibrary(merged);
      if (!keepCurrent) selectTrack(items[0].id, Boolean(audioRef.current && !audioRef.current.paused));
      else persist();
      record(`音频已保存到本机：${items.length} 首`);
    } catch (error) { setError(`保存失败：${errorText(error)} 请检查设备剩余空间。`); }
    finally { setBusy(false); }
  };
  const importFiles = async (files: FileList | null) => {
    if (!files?.length || busy) return;
    const accepted = Array.from(files).filter(file => file.type.startsWith("audio/") || /\.(mp3|m4a|aac|wav|flac|ogg|opus|aiff)$/i.test(file.name));
    if (!accepted.length) { setError("请选择音频文件，例如 MP3、M4A 或 WAV。"); return; }
    await addTracks(accepted.map((file, index) => ({ id: randomId(), name: file.name.replace(/\.[^.]+$/, ""), size: file.size, mime: file.type, addedAt: Date.now() + index, blob: file })));
  };
  const deleteTrack = async (id: string) => {
    setBusy(true);
    try {
      await removeTrack(id);
      const remaining = libraryRef.current.filter(track => track.id !== id);
      const shouldPlay = Boolean(audioRef.current && !audioRef.current.paused);
      setOrder(null);
      updateLibrary(remaining);
      if (currentIdRef.current === id) {
        if (remaining.length) selectTrack(remaining[0].id, shouldPlay);
        else {
          loadSamples();
          await saveSession({ trackId: null, positionSec: 0 });
        }
      }
    } catch (error) { setError(errorText(error)); }
    finally { setBusy(false); }
  };

  const transition = useCallback((update: () => void, done?: () => void) => {
    if (reduced || !document.startViewTransition) { update(); done?.(); return; }
    const effect = document.startViewTransition(() => flushSync(update));
    if (done) void effect.finished.then(done, done);
  }, [reduced]);
  const reveal = useCallback((open: boolean, showLyrics = false) => {
    const update = () => { setExpanded(open); setLyrics(showLyrics); setFocus(false); };
    if (expanded === open || showLyrics || reduced || !document.startViewTransition) {
      // Lyrics use the live cover only. A document transition would crossfade
      // two copies of the jacket, text, and moving waveform.
      expansion.current?.skipTransition();
      const root = stage.current;
      const sleeve = root?.querySelector<HTMLElement>(`.${styles.sleeve}`);
      if (!root || !sleeve || !open || reduced) { update(); return; }
      const print = sleeve.querySelector<HTMLElement>(`.${styles.heroCover}`)!;
      // Sample before cancelling so a quick reversal starts at the visible pose.
      const from = print.getBoundingClientRect();
      coverFlight.current?.cancel();
      root.setAttribute("data-switching-mode", "");
      flushSync(update);
      const to = print.getBoundingClientRect();
      const box = sleeve.getBoundingClientRect();
      root.removeAttribute("data-switching-mode");
      if (!from.width || !to.width) return;
      const scale = from.width / to.width;
      const x = from.left - box.left - (to.left - box.left) * scale;
      const y = from.top - box.top - (to.top - box.top) * scale;
      coverFlight.current = sleeve.animate([
        {transform: `translate(${x}px,${y}px) scale(${scale})`},
        {transform: "translate(0,0) scale(1)"},
      ], {duration: showLyrics ? 215 : 240, easing: "cubic-bezier(.2,.76,.2,1)"});
      return;
    }
    coverFlight.current?.cancel();
    coverFlight.current = null;
    const root = document.documentElement;
    const measureDock = () => {
      const bounds = transport.current?.getBoundingClientRect();
      if (bounds) root.style.setProperty("--pipo-dock-top", bounds.top + "px");
    };
    if (open) measureDock();
    const effect = document.startViewTransition(() => {
      flushSync(update);
      if (!open) measureDock();
      root.dataset.pipoMotion = open ? "open" : "close";
    });
    expansion.current = effect;
    const clear = () => {
      if (expansion.current !== effect) return;
      expansion.current = null;
      delete root.dataset.pipoMotion;
      root.style.removeProperty("--pipo-dock-top");
    };
    void effect.finished.then(clear, clear);
  }, [expanded, reduced]);
  const openShelf = useCallback(() => {
    transition(() => {
      setQueueView("shelf");
      if (!queue.current?.open) queue.current?.showModal();
    });
  }, [transition]);
  const closeQueue = useCallback(() => {
    transition(() => { queue.current?.close(); setQueueView(null); });
  }, [transition]);
  const showList = useCallback(() => transition(() => setQueueView("list")), [transition]);
  useLayoutEffect(() => {
    if (queueView !== "list" || !queue.current) return;
    const dialog = queue.current;
    const active = dialog.querySelector<HTMLElement>('li[aria-current="true"]');
    const header = dialog.querySelector<HTMLElement>("h2")?.parentElement;
    if (!active || !header) { dialog.scrollTop = 0; return; }
    const rowsAbove = Math.max(0, Math.floor((dialog.clientHeight - header.offsetHeight) / active.offsetHeight / 2));
    dialog.scrollTop = Math.max(0, active.offsetTop - header.offsetHeight - rowsAbove * active.offsetHeight);
  }, [queueView]);
  const chooseFromShelf = useCallback((id: string) => {
    if (id !== currentIdRef.current) selectTrack(id, true);
    else if (audioRef.current?.paused) play();
    transition(() => {
      queue.current?.close(); setQueueView(null); setExpanded(true); setLyrics(false); setFocus(false);
    });
  }, [transition, selectTrack, play]);
  const expand = useCallback(() => reveal(true), [reveal]);
  const openFiles = useCallback(() => fileRef.current?.click(), []);
  const onPick = useCallback((list: Song[], item: Song, show: boolean) => {
    setOrder(list.map(entry => entry.id));
    selectTrack(item.id, true);
    if (show) expand();
  }, [expand, selectTrack]);
  const toggleLyrics = useCallback(() => {
    reveal(true, !lyrics);
  }, [lyrics, reveal]);

  const toggle = useCallback(() => {
    if (audioRef.current?.paused) play();
    else audioRef.current?.pause();
  }, [play]);
  useEffect(() => {
    const back = (event: Event) => {
      if (queue.current?.open) closeQueue();
      else if (focus) setFocus(false);
      else if (lyrics) toggleLyrics();
      else if (expanded) reveal(false);
      else return;
      event.preventDefault();
    };
    const shortcut = (event: KeyboardEvent) => {
      if (event.altKey || event.ctrlKey || event.metaKey || queue.current?.open) return;
      if (event.key === "Escape") { back(event); return; }
      if ((event.target as Element)?.closest("input, button, select, summary, [contenteditable]")) return;
      if (event.code === "Space") { event.preventDefault(); if (!event.repeat) toggle(); }
      if (event.key === "ArrowLeft" || event.key === "ArrowRight") {
        event.preventDefault();
        seek((audioRef.current?.currentTime || 0) + (event.key === "ArrowLeft" ? -5 : 5));
      }
    };
    window.addEventListener("keydown", shortcut);
    window.addEventListener("pipo:back", back);
    return () => {
      window.removeEventListener("keydown", shortcut);
      window.removeEventListener("pipo:back", back);
    };
  }, [closeQueue, focus, lyrics, expanded, reveal, seek, toggle, toggleLyrics]);

  const finishScrub = (value: number) => {
    if (!dragging.current) return;
    dragging.current = false;
    setScrub(null);
    seek(value);
  };
  const pickLyrics = async (file: File) => {
    const id = currentIdRef.current;
    if (!id) return;
    setBusy(true);
    setError("");
    try {
      const lrc = await file.text();
      if (!parseLrc(lrc).length) throw new Error("未找到带时间戳的歌词，请选择 LRC 文件。");
      if (!previewing.current) await saveLyrics(id, lrc);
      updateLibrary(libraryRef.current.map(track => track.id === id ? { ...track, lrc } : track));
    } catch (error) { setError(errorText(error)); }
    finally { setBusy(false); }
  };

  const controls = (
    <section key="transport" className={styles.transport} aria-label="播放控制" inert={focus} ref={transport}>
      {!expanded && <button className={styles.mini} disabled={!song} onClick={expand} aria-label="展开播放页">
        <ArtworkFade className={styles.miniCover} song={song}/>
        <span><strong>{song?.title || "正在读取音乐"}</strong><small>{song?.artist}</small></span>
      </button>}
        <div className={styles.timeline}>
          <div className={styles.rail}>
            <Wave {...wave} />
            <span className={styles.needle}/>
            <input aria-label="播放进度" aria-valuetext={time(shownTime)} type="range" min={0} max={duration || 1}
              step="0.01" value={Math.min(shownTime, duration || 1)} disabled={!duration}
              onPointerDown={event => {
                if (!event.isPrimary || event.button !== 0) return;
                dragging.current = true;
                event.currentTarget.setPointerCapture(event.pointerId);
                setScrub(event.currentTarget.valueAsNumber);
              }}
              onKeyDown={event => {
                if (event.key !== "ArrowLeft" && event.key !== "ArrowRight") return;
                event.preventDefault();
                seek(shownTime + (event.key === "ArrowLeft" ? -5 : 5));
              }}
              onChange={event => {
                const seconds = event.currentTarget.valueAsNumber;
                if (dragging.current) setScrub(seconds);
                else seek(seconds);
              }}
              onPointerUp={event => finishScrub(event.currentTarget.valueAsNumber)}
              onLostPointerCapture={event => finishScrub(event.currentTarget.valueAsNumber)}
              onPointerCancel={() => { dragging.current = false; setScrub(null); }} />
          </div>
          <div className={styles.time}><span>{time(shownTime)}</span><span>{time(duration)}</span></div>
        </div>
      <div className={styles.controls}>
          <button aria-label={lyrics ? "收起歌词" : "歌词"} aria-pressed={lyrics} title="歌词" onClick={toggleLyrics}>
            <Icon name="lyrics" size={23}/>
          </button>
          <button disabled={!current} onClick={() => next(-1)} aria-label="上一首" title="上一首" className={styles.previous}>
            <Icon name="next" size={28}/>
          </button>
          <button className={styles.play} disabled={!current} onClick={toggle} aria-label={playing ? "暂停" : "播放"}>
            <PlayGlyph/>
          </button>
          <button disabled={!current} onClick={() => next()} aria-label="下一首" title="下一首"><Icon name="next" size={28}/></button>
          <button aria-label="播放队列" title="播放队列" aria-haspopup="dialog" onClick={openShelf}>
            <Icon name="rack" size={24}/>
          </button>
      </div>
        <div className={styles.volume} inert={focus}>
          <button aria-label={muted || volume === 0 ? "取消静音" : "静音"} onClick={() => {
            const audio = audioRef.current!;
            if (!volume) { audio.volume = 0.65; setVolume(audio.volume); audio.muted = false; }
            else audio.muted = !audio.muted;
            setMuted(audio.muted);
          }}><Icon name={muted || volume === 0 ? "muted" : "speaker"}/></button>
          <input type="range" aria-label="音量" min={0} max={1} step={0.01} value={muted ? 0 : volume}
            onChange={event => {
              const audio = audioRef.current!;
              audio.volume = event.currentTarget.valueAsNumber;
              audio.muted = false;
              setVolume(audio.volume); setMuted(false);
            }} />
        </div>
    </section>
  );

  return (
    <div ref={stage} className={styles.page} style={colors} data-expanded={expanded} data-playing={playing}
      data-focus={focus} data-shelf={queueView === "shelf"} data-lyrics={lyrics} data-scrubbing={scrub !== null}
      onDragOver={event => {
        if (!event.dataTransfer.types.includes("Files")) return;
        event.preventDefault();
        setDropping(true);
      }}
      onDragLeave={event => { if (!event.currentTarget.contains(event.relatedTarget as Node | null)) setDropping(false); }}
      onDrop={event => {
        event.preventDefault();
        setDropping(false);
        void importFiles(event.dataTransfer.files);
      }}>
      <style>{`
        @keyframes pipo-open {
          from { clip-path: inset(var(--pipo-dock-top) 0 0 round 22px 22px 0 0); }
          to { clip-path: inset(0 round 0); }
        }
        :root[data-pipo-motion]::view-transition-old(root),
        :root[data-pipo-motion]::view-transition-new(root) {
          animation: none; mix-blend-mode: normal;
        }
        :root[data-pipo-motion="open"]::view-transition-new(root) {
          animation: pipo-open .49s cubic-bezier(.18,.78,.18,1) both;
        }
        :root[data-pipo-motion="close"]::view-transition-old(root) {
          z-index: 1; animation: pipo-open .4s cubic-bezier(.74,0,.68,.4) reverse both;
        }
        ::view-transition-group(pipo-local-cover), ::view-transition-group(pipo-library-print) {
          animation-duration: .52s;
          animation-timing-function: cubic-bezier(.22,.72,.15,1);
        }
        :root[data-pipo-motion="close"]::view-transition-group(pipo-local-cover) { animation-duration: .4s; }
        ::view-transition-image-pair(pipo-local-cover), ::view-transition-image-pair(pipo-library-print) {
          isolation: isolate; overflow: clip; border-radius: 2%;
        }
      `}</style>
      <audio ref={audioRef} preload="metadata" playsInline
        onLoadedMetadata={() => {
          const audio = audioRef.current!;
          setDuration(Number.isFinite(audio.duration) ? audio.duration : 0);
          if (resumeRef.current && Number.isFinite(audio.duration)) audio.currentTime = Math.min(resumeRef.current, Math.max(0, audio.duration - 0.1));
          resumeRef.current = 0; setPosition(audio.currentTime);
        }}
        onTimeUpdate={() => {
          const audio = audioRef.current!; setPosition(audio.currentTime);
          if (Date.now() - lastSaveRef.current > 5000) persist();
          if ("mediaSession" in navigator && Number.isFinite(audio.duration) && audio.duration > 0) {
            try { navigator.mediaSession.setPositionState({ duration: audio.duration, playbackRate: audio.playbackRate, position: Math.min(audio.currentTime, audio.duration) }); } catch { /* 部分浏览器不支持位置状态。 */ }
          }
        }}
        onPlaying={() => { setPlaying(true); if ("mediaSession" in navigator) navigator.mediaSession.playbackState = "playing"; record("开始播放"); }}
        onPause={() => { setPlaying(false); if ("mediaSession" in navigator) navigator.mediaSession.playbackState = "paused"; persist(); record("播放暂停"); }}
        onEnded={() => { record("播放结束，自动切到下一首"); next(); }}
        onWaiting={() => { setPlaying(false); record("等待音频数据"); }}
        onError={() => { setPlaying(false); if (currentIdRef.current) { setError("此音频无法解码。请尝试 MP3、AAC 或 WAV 格式。"); record(`音频错误：${audioRef.current?.error?.code}`); } }}
      />
      <input ref={fileRef} hidden type="file" accept="audio/*,.mp3,.m4a,.aac,.wav,.flac,.ogg,.opus,.aiff" multiple
        onChange={event => { void importFiles(event.target.files); event.target.value = ""; }} />
      <input ref={lrcRef} hidden type="file" accept=".lrc,text/plain" onChange={event => {
        const file = event.target.files?.[0];
        event.target.value = "";
        if (file) void pickLyrics(file);
      }} />
      <div className={styles.home} inert={expanded}>
        <Collection songs={songs} currentId={currentId} playing={playing && !expanded && !queueView} reduced={reduced} busy={busy}
          onPick={onPick} onShelf={openShelf} onToggle={toggle} onExpand={expand} onImport={openFiles} transition={transition}/>
      </div>
      {expanded && <section className={styles.player} aria-label="正在播放">
        <ArtworkFade className={styles.tint} song={song}/>
        <header className={styles.playerHead}>
          <button aria-label="返回音乐库" onClick={() => reveal(false)}><Icon name="down" size={25}/></button>
          <span>{lyrics ? "歌词" : "正在播放"}</span>
          {lyrics ? <button className={styles.lrc} disabled={busy || !current} onClick={() => lrcRef.current?.click()}
            aria-label={lines.length ? "替换 LRC 歌词" : "导入 LRC 歌词"} title={lines.length ? "替换 LRC 歌词" : "导入 LRC 歌词"}>
            <Icon name="add" size={15}/>LRC
          </button> : <button aria-label={focus ? "退出沉浸模式" : "沉浸模式"} title={focus ? "退出沉浸模式" : "沉浸模式"}
            onClick={() => transition(() => { setFocus(!focus); setLyrics(false); })}><Icon name={focus ? "restore" : "focus"}/></button>}
        </header>
        <div className={styles.listening}>
          <PlayerArtwork song={song} playing={playing} reduced={reduced} flat={lyrics || focus}
            covered={!!queueView} onStep={next} onToggle={toggle} onDismiss={() => reveal(false)}/>
          <div className={styles.info} key={currentId} aria-live="polite">
              <button className={styles.counter} onClick={openShelf} aria-label="在唱片架查看当前歌曲">
                <Icon name="rack" size={16}/>
                {String(queueNumber).padStart(2,"0")}　/　{String(queued.length).padStart(2,"0")}
              </button>
              <h1 title={song?.title}>{song?.title}</h1>
              <p>{song?.artist}{album && album !== song?.title && " · " + album}</p>
            </div>
            {lyrics && <div className={styles.verse}>
              <Lyrics key={currentId} lines={lines} duration={duration} scrub={scrub}
                clock={wave.clock} reduced={reduced} onSeek={seek}/>
            </div>}
          {controls}
        </div>
      </section>}
      {!expanded && controls}

      <dialog className={styles.library} ref={queue} aria-label="播放队列" data-shelf={queueView === "shelf"}
        onCancel={event => { event.preventDefault(); closeQueue(); }}
        onClick={event => { if (event.target === queue.current) closeQueue(); }}>
        {queueView === "shelf" ? <RecordShelf songs={queued} currentId={currentId} playing={playing}
          onChoose={chooseFromShelf} onToggle={toggle} onList={showList} onClose={closeQueue}/> :
        queueView === "list" && <div className={styles.sheet}>
          <div className={styles.queueHeader}>
            <button onClick={openShelf} aria-label="切换到唱片架"><Icon name="rack"/></button>
            <h2>播放队列 <small>{queued.length}</small></h2>
            <button onClick={closeQueue} aria-label="关闭队列"><Icon name="close"/></button>
          </div>
          <ol className={styles.trackList}>
            {queued.map(track => <li key={track.id} aria-current={track.id === currentId}>
              <button className={styles.trackButton} disabled={busy} onClick={() => { selectTrack(track.id, true); closeQueue(); }}>
                <Cover song={track}/>
                <span><strong>{track.title}</strong><small>{track.artist}</small></span>
                {track.id === currentId && <Signal/>}
                {track.duration && <time>{time(track.duration)}</time>}
              </button>
              {!previewing.current && <button className={styles.remove} disabled={busy} aria-label={`从本机曲库移除 ${track.title}`} title="从本机曲库移除"
                onClick={() => void deleteTrack(track.id)}><Icon name="remove" size={17}/></button>}
            </li>)}
          </ol>
          <div className={styles.libraryActions}>
            <button disabled={busy} className={styles.add} onClick={() => fileRef.current?.click()}>
              <Icon name="add" size={18}/>导入音乐
            </button>
            {previewing.current ? <button disabled={busy} onClick={() => void addTracks(tracks)}>保存试听曲</button>
              : !tracks.some(track => track.id.startsWith("pipo-demo-")) &&
                <button disabled={busy} onClick={() => void addTracks(createDemoTracks())}>加入三首试听曲</button>}
          </div>
          {error && <p className={styles.warning} role="alert">{error}</p>}
          {!localApp && <details className={styles.details}>
            <summary>{previewing.current ? "原创试听" : "本机曲库"} · 列表循环</summary>
            {previewing.current && <p>试听曲和它们的歌词暂未保存。选择「保存试听曲」可保留在本机。</p>}
            <p>导入的音频仅存此设备。清除网站数据或系统回收存储后需要重新导入，请保留原文件。</p>
            <p>{installed ? "主屏幕应用" : "网页预览"} · {online ? "在线" : "离线"} · {cacheStatus}</p>
            <p>在 iPhone 上可用 Safari 打开 HTTPS 地址，轻点「分享」→「添加到主屏幕」。</p>
            <details>
              <summary>验证信息与播放记录</summary>
              <p>HTMLAudioElement · {mediaSupported ? "已注册系统媒体控制" : "当前浏览器无 Media Session"}</p>
              <p>iPhone 待实测项包括锁屏跨曲、蓝牙切歌、来电后恢复、离线冷启动。</p>
              <ol>{events.map((event, index) => <li key={index}>{event}</li>)}</ol>
            </details>
          </details>}
        </div>}
      </dialog>
      {error && <button className={styles.error} role="alert" onClick={() => setError("")}>{error}<Icon name="close" size={16}/></button>}
      {dropping && <div className={styles.drop}>松开即可导入音乐</div>}
    </div>
  );
}
