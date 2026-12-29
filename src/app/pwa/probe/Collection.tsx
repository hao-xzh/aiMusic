import { memo, useEffect, useLayoutEffect, useMemo, useRef, useState, type CSSProperties } from "react";
import { Cover, useRecordColors, type Song } from "./Records";
import { Sleeves } from "./Sleeves";
import { Icon, Signal } from "./Icons";
import styles from "./pwa.module.css";

export const time = (value: number) => `${Math.floor(value / 60)}:${String(Math.floor(value % 60)).padStart(2, "0")}`;
const tabs = ["歌曲", "专辑", "歌手"];
const compare = new Intl.Collator("zh-Hans", { numeric: true, sensitivity: "base" });
const delay = (index: number) => ({ "--index": Math.min(index, 6) }) as CSSProperties;

type Group = { key: string; name: string; artist?: string; songs: Song[] };
function groupSongs(items: Song[], byArtist: boolean) {
  const groups = new Map<string, Group>();
  for (const song of items) {
    const name = byArtist ? song.artist : song.album;
    const artist = byArtist ? undefined : song.albumArtist ?? song.artist;
    const key = JSON.stringify([name, artist]);
    let group = groups.get(key);
    if (!group) {
      group = { key, name, artist, songs: [] };
      groups.set(key, group);
    }
    group.songs.push(song);
  }
  if (!byArtist) {
    for (const group of groups.values()) group.songs.sort((a,b) =>
      (a.disc ?? 1) - (b.disc ?? 1) || (a.number ?? Infinity) - (b.number ?? Infinity));
  }
  return [...groups.values()];
}

function artworkSet(items: Song[], currentId?: string | null) {
  const unique: Song[] = [];
  const seen = new Set<string>();
  const active = currentId && items.find(item => item.id === currentId);
  for (const item of [...(active ? [active] : []), ...items.filter(item => item.cover), ...items]) {
    const key = item.album === "未知专辑" ? item.id : item.album + "\n" + (item.albumArtist || item.artist);
    if (seen.has(key)) continue;
    seen.add(key);
    unique.push(item);
    if (unique.length === 3) break;
  }
  return unique;
}

// A family of Bézier curves responds to playback and to pointer movement.
// Painting stays inside the banner. No per-frame React updates or video decoder.
const Grooves = memo(function Grooves({ playing, reduced }: { playing: boolean; reduced: boolean }) {
  const canvas = useRef<HTMLCanvasElement>(null);
  const phase = useRef(0);
  useEffect(() => {
    const node = canvas.current!;
    const ctx = node.getContext("2d");
    if (!ctx) return;
    const banner = node.parentElement!;
    const stage = banner.closest<HTMLElement>("[data-playing]");
    let target = 0, tilt = 0, amplitude = 0, frame = 0, last = 0, visible = true;
    let gradient: CanvasGradient | undefined;
    const draw = (now: number) => {
      frame = 0;
      if (!visible || !gradient) return;
      if (last && now - last < 32) { frame = requestAnimationFrame(draw); return; }
      if (playing && !reduced) phase.current += Math.min(64, now - last) / 1900;
      last = now;
      tilt += (target - tilt) * .1;
      const level = playing && !reduced ? Number(stage?.style.getPropertyValue("--energy")) || 0 : 0;
      amplitude += (level - amplitude) * .12;
      const t = phase.current;
      ctx.clearRect(0,0,1200,330);
      ctx.strokeStyle = gradient;
      ctx.lineWidth = .95;
      for (let i = 0; i < 53; i++) {
        const f = i / 52;
        const crest = (40 + amplitude * 48) * Math.sin(t + f * 2) + tilt * 35;
        ctx.beginPath();
        ctx.moveTo(140, 230 + f * 150);
        ctx.bezierCurveTo(375, 390 - f * 170, 480, 20 + f * 302 + crest, 715, 135 + 142 * f);
        ctx.bezierCurveTo(925, 230 + f * 18 - crest, 1080, 44 + f * 160 + crest, 1260, 142 + f * 150);
        ctx.stroke();
      }
      if (!reduced && (playing || Math.abs(tilt - target) > .002)) frame = requestAnimationFrame(draw);
    };
    const wake = () => { if (!frame) frame = requestAnimationFrame(draw); };
    const resize = new ResizeObserver(() => {
      const dpr = Math.min(2, window.devicePixelRatio || 1);
      node.width = Math.round(node.clientWidth * dpr);
      node.height = Math.round(node.clientHeight * dpr);
      ctx.setTransform(node.width / 1200, 0, 0, node.height / 330, 0, 0);
      gradient = ctx.createLinearGradient(160,0,1160,0);
      gradient.addColorStop(0, "rgba(113,124,141,0)");
      gradient.addColorStop(.45, "rgba(113,124,141,.32)");
      gradient.addColorStop(1, "rgba(80,90,113,.49)");
      wake();
    });
    const observer = new IntersectionObserver(([entry]) => { visible = entry.isIntersecting; if (visible) wake(); });
    const move = (event: PointerEvent) => {
      target = (event.clientY - node.getBoundingClientRect().top) / node.clientHeight - .5;
      wake();
    };
    const reset = () => { target = 0; wake(); };
    resize.observe(node);
    observer.observe(node);
    if (!reduced) {
      banner.addEventListener("pointermove", move);
      banner.addEventListener("pointerleave", reset);
    }
    return () => {
      resize.disconnect(); observer.disconnect(); cancelAnimationFrame(frame);
      banner.removeEventListener("pointermove", move);
      banner.removeEventListener("pointerleave", reset);
    };
  }, [playing, reduced]);
  return <canvas aria-hidden="true" ref={canvas} className={styles.grooves}/>;
});

type Props = {
  songs: Song[]; currentId: string | null; playing: boolean; reduced: boolean; busy: boolean;
  onPick: (songs: Song[], song: Song, expand: boolean) => void;
  onShelf: () => void; onImport: () => void; onToggle: () => void; onExpand: () => void;
  transition: (update: () => void, done?: () => void) => void;
};

export const Collection = memo(function Collection({ songs, currentId, playing, reduced, busy, onPick, onShelf, onImport, onToggle, onExpand, transition }: Props) {
  const [tab, setTab] = useState(0);
  const [sort, setSort] = useState("added");
  const [query, setQuery] = useState("");
  const [selected, setSelected] = useState("");
  const [limit, setLimit] = useState(80);
  const scroll = useRef<HTMLDivElement>(null);
  const origin = useRef({top: 0, limit, sort, query});
  const shared = useRef<{key: string; src: string; node: HTMLElement} | null>(null);
  const search = useRef<HTMLInputElement>(null);
  const albums = useMemo(() => groupSongs(songs, false), [songs]);
  const artists = useMemo(() => groupSongs(songs, true), [songs]);
  const allGroups = tab === 1 ? albums : artists;
  const detail = allGroups.find(item => item.key === selected);
  const context = detail?.songs || songs;
  const keyword = query.trim().toLocaleLowerCase();
  const filtered = useMemo(() => {
    const rows = context.filter(item => !keyword ||
      [item.title, item.album, item.artist].some(field => field.toLocaleLowerCase().includes(keyword)));
    if (sort === "title") rows.sort((a,b) => compare.compare(a.title,b.title));
    if (sort === "artist") rows.sort((a,b) => compare.compare(a.artist,b.artist));
    if (sort === "duration") rows.sort((a,b) => (b.duration || 0) - (a.duration || 0));
    return rows;
  }, [context, keyword, sort]);
  const groups = useMemo(() => {
    if (!tab || detail) return [];
    if (!keyword && sort === "added") return allGroups;
    return groupSongs(filtered, tab === 2);
  }, [allGroups, tab, detail, filtered, keyword, sort]);
  const albumCount = useMemo(() => (keyword ? groupSongs(filtered, false) : albums)
    .filter(group => group.name !== "未知专辑").length, [albums, keyword, filtered]);
  const featured = keyword && filtered.length ? filtered : context;
  const stack = useMemo(() => artworkSet(featured, currentId), [featured, currentId]);
  const colors = useRecordColors(stack[0]);
  const total = filtered.reduce((sum,item) => sum + (item.duration || 0), 0);
  const hours = Math.floor(total / 3600);
  const rows = !tab || detail;
  const browse = (group?: Group, tile?: HTMLButtonElement) => {
    if (group) origin.current = {top: scroll.current?.scrollTop ?? 0, limit, sort, query};
    const target = group ? {limit: 80, sort: "added", query: ""} : origin.current;
    const source = group ? tile : scroll.current?.querySelector('[data-slot="0"]');
    const image = source?.querySelector("img");
    const rect = image?.getBoundingClientRect();
    const bottom = scroll.current?.getBoundingClientRect().bottom ?? 0;
    const match = image?.naturalWidth && rect && rect.top >= 0 && rect.bottom <= bottom && !reduced &&
      (group ? image.getAttribute("src") === artworkSet(group.songs, currentId)[0]?.cover : true);
    const flight = match ? {key: group?.key ?? selected, src: image.src, node: image.parentElement!} : null;
    shared.current = flight;
    if (flight) flight.node.style.viewTransitionName = "pipo-library-print";
    transition(() => {
      setSelected(group?.key ?? ""); setLimit(target.limit); setQuery(target.query); setSort(target.sort);
    }, () => {
      if (shared.current !== flight) return;
      if (flight) flight.node.style.removeProperty("view-transition-name");
      shared.current = null;
    });
  };
  // Restore the grid only once its original rows are laid out.
  useLayoutEffect(() => {
    const container = scroll.current;
    if (!container) return;
    container.scrollTop = selected ? 0 : origin.current.top;
    const flight = shared.current;
    if (!flight) return;
    const destination = selected ? container.querySelector('[data-slot="0"]') :
      Array.from(container.querySelectorAll<HTMLElement>("[data-group]")).find(node => node.dataset.group === flight.key);
    const image = destination?.querySelector("img");
    if (!image?.parentElement || image.src !== flight.src) return;
    // Capture the landing pose, not the first (transparent) entrance frame.
    const entering = selected ? destination?.parentElement : destination;
    entering?.getAnimations().forEach(animation => { if (animation instanceof CSSAnimation) animation.finish(); });
    flight.node = image.parentElement;
    flight.node.style.viewTransitionName = "pipo-library-print";
  }, [selected]);
  const play = (song: Song, expand: boolean) => {
    if (song.id === currentId) {
      if (expand) onExpand();
      else onToggle();
    } else onPick(filtered, song, expand);
  };
  const playAll = (random: boolean) => {
    const order = [...filtered];
    if (!order.length) return;
    if (random) {
      for (let i = order.length - 1; i > 0; i--) {
        const j = Math.floor(Math.random() * (i + 1));
        [order[i], order[j]] = [order[j], order[i]];
      }
    }
    onPick(order, order[0], false);
  };
  return <div className={styles.collection} ref={scroll}>
    <div className={styles.banner} style={colors}>
      <Grooves playing={playing} reduced={reduced}/>
      <header className={styles.header}>
        <div className={styles.brand}>
          <svg aria-hidden="true" viewBox="0 0 44 36" width="40" height="34" fill="none" stroke="currentColor" strokeWidth="3">
            <g transform="rotate(26 22 18)">
              <ellipse cx="13" cy="18" rx="8" ry="15"/><ellipse cx="22" cy="18" rx="8" ry="15"/><ellipse cx="31" cy="18" rx="8" ry="15"/>
            </g>
          </svg>Pipo
        </div>
        <div className={styles.actions}>
          <label className={styles.search} data-filled={!!query}>
            <Icon name="search" size={18}/>
            <input aria-label="搜索音乐库" ref={search} placeholder="歌曲、专辑或歌手" value={query}
              onChange={event => { setQuery(event.target.value); setLimit(80); }}
              onKeyDown={event => { if (event.key === "Escape") { setQuery(""); search.current?.blur(); } }} />
            {query && <button aria-label="清空搜索" onClick={() => { setQuery(""); search.current?.focus(); }}><Icon name="close" size={16}/></button>}
          </label>
          <button className={styles.add} disabled={busy} onClick={onImport} aria-label="导入音乐">
            <Icon name="add" size={18}/><span>导入音乐</span>
          </button>
        </div>
      </header>
      <div className={styles.hero}>
        <div key={selected} className={styles.intro} data-detail={!!detail}>
          <h1 title={detail?.name}>{detail?.name || "我的音乐"}</h1>
          <p>{detail?.artist && <span>{detail.artist} · </span>}{filtered.length} 首歌曲
            {!detail && albumCount > 0 && <> · {albumCount} 张专辑</>}
            {total > 0 && filtered.every(item => !!item.duration) && <span className={styles.total}> · {hours
              ? `${hours} 小时 ${Math.floor(total % 3600 / 60)} 分` : `${Math.floor(total/60)} 分 ${Math.floor(total%60)} 秒`}</span>}
          </p>
          <div className={styles.playAll}>
            <button disabled={!filtered.length} onClick={() => playAll(false)}><Icon name="play" size={17}/>播放全部</button>
            <button disabled={!filtered.length} aria-label="随机播放" title="随机播放" onClick={() => playAll(true)}><Icon name="shuffle" size={19}/></button>
          </div>
        </div>
        <Sleeves key={`sleeves-${selected}`} songs={stack} reduced={reduced}
          onSelect={song => song.id === currentId ? onExpand() : onPick(featured, song, false)}
          onStep={step => {
            if (featured.length < 2) return;
            const i = featured.findIndex(item => item.id === stack[0]?.id);
            onPick(featured, featured[(i + step + featured.length) % featured.length], false);
          }}/>
      </div>
    </div>
    <section className={styles.catalog} aria-label="音乐库">
      <div className={styles.nav}>
        {detail ? <button className={styles.return} onClick={() => browse()}><Icon name="back" size={18}/>{tabs[tab]}列表</button> :
          <div className={styles.tabs}>
            {tabs.map((label, i) => <button key={label} aria-pressed={tab === i} onClick={() => { setTab(i); setLimit(80); }}>{label}</button>)}
            <i style={{ transform: `translateX(${100*tab}%)` }}/>
          </div>}
        <div className={styles.viewOptions}>
        <button className={styles.rackLink} onClick={onShelf} aria-label="打开唱片架" title="打开唱片架"><Icon name="rack" size={18}/><span>唱片架</span></button>
        <label className={styles.sort}>
          <Icon name="sort" size={17}/>
          <select aria-label="排序方式" value={sort} onChange={event => setSort(event.target.value)}>
            <option value="added">{detail && tab === 1 ? "专辑顺序" : "导入顺序"}</option>
            <option value="title">歌曲名称</option><option value="artist">歌手名称</option><option value="duration">歌曲时长</option>
          </select>
        </label>
        </div>
      </div>
      {rows ? <div key={selected || "songs"} className={styles.songs}>
        <div className={styles.columns} aria-hidden="true"><span>#</span><span>歌曲名称</span><span>歌手</span><span>专辑</span><span>时长</span></div>
        {filtered.slice(0,limit).map((song,i) => <div key={song.id} className={styles.row} style={delay(i)} aria-current={song.id === currentId}>
          <span className={styles.index}>{song.id === currentId && playing ? <Signal/> : String(i+1).padStart(2,"0")}</span>
          <button className={styles.rowMain} onClick={() => play(song,false)} title={song.title}>
            <span className={styles.rowArt}><Cover song={song}/>{song.id === currentId && playing && <Signal/>}</span>
            <span className={styles.songTitle}><strong>{song.title}</strong><small>{song.artist}</small></span>
          </button>
          <span title={song.artist}>{song.artist}</span>
          <span title={song.album}>{song.album}</span>
          <span>{song.duration ? time(song.duration) : "—"}</span>
          <button aria-label={`查看 ${song.title} 播放页`} className={styles.go} onClick={() => play(song,true)}><Icon name="arrow" size={18}/></button>
        </div>)}
      </div> : <div key={tab} className={styles.groups} data-artists={tab === 2}>
        {groups.slice(0,limit).map((group,index) => <button key={group.key} style={delay(index)} title={group.name}
          data-group={group.key} onClick={event => browse(group, event.currentTarget)}>
          {tab === 2 ? <span className={styles.artistSet}>
            {artworkSet(group.songs, currentId).map(item => <Cover key={item.id} song={item}/>)}
          </span> : <Cover song={group.songs.find(item => item.cover) || group.songs[0]}/>}
          <strong>{group.name}</strong><small>{group.artist ? group.artist + " · " : ""}{group.songs.length} 首歌曲</small>
        </button>)}
      </div>}
      {!filtered.length && !busy && <p className={styles.empty}>没有找到匹配的音乐</p>}
      {(rows ? filtered : groups).length > limit && <button className={styles.more} onClick={() => setLimit(previous => previous + 80)}>显示更多</button>}
    </section>
  </div>;
});
