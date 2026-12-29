"""Private authoritative listening rooms. Run on loopback behind the HTTPS service."""
import fcntl
import gzip
import hashlib
import hmac
import ipaddress
import json
import logging
import math
import os
import re
import secrets
import shutil
import socket
import tempfile
import threading
import time
from collections import deque
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
from datetime import datetime, timezone
from http import HTTPStatus
from http.cookies import SimpleCookie
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

from room_audio import AudioStore, allowed_media, transition_tail_start
from room_catalog import COVER_DOMAINS, resolve, search, trusted_url


PREFIX = "/together/v2"
ORIGIN = os.environ.get("PIPO_ORIGIN", "https://8.166.101.20").rstrip("/")
HOST_HASH = os.environ.get("PIPO_HOST_HASH", "")
IDLE_SECONDS = 24 * 60 * 60
INVITE_SECONDS = 900
CLAIM_RETRY_SECONDS = 180
MAX_QUEUE = 180
MAX_LIBRARY = 3000
MAX_POSITION = 24 * 60 * 60 * 1000
MAX_JSON = 2 * 1024 * 1024
REQUEST_ID = re.compile(r"[A-Za-z0-9_.:-]{1,96}")
URL_ID = r"[A-Za-z0-9_-]{1,64}"
MEDIA_RATE = max(4096, int(os.environ.get("PIPO_V2_AUDIO_BPS", "73728")))
PROGRAM_AHEAD_MS = 14000
PROGRAM_MIN_AHEAD_MS = 6500
PROGRAM_TRIM_INTERVAL_MS = 300000
PROGRAM_KEEP_BEHIND_MS = 180000
MANUAL_SEAM_MS = 250
LOG = logging.getLogger("pipo.room.v2")


class Problem(Exception):
    def __init__(self, status, error):
        self.status = status
        self.error = error


def token():
    return secrets.token_urlsafe(24)


def digest(value):
    return hashlib.sha256(value.encode("utf-8", errors="replace")).hexdigest()


def milliseconds(value):
    if isinstance(value, int):
        return max(0, min(MAX_POSITION, value))
    if isinstance(value, float) and math.isfinite(value):
        return max(0, min(MAX_POSITION, int(value)))
    return 0


def string(value, limit):
    if isinstance(value, str):
        return value[:limit].encode("utf-8", errors="replace").decode("utf-8")
    return ""


def clean_track(value):
    if not isinstance(value, dict):
        return None
    ident = string(value.get("id"), 180)
    if not ident:
        return None
    cover = trusted_url(value.get("cover"), COVER_DOMAINS, cover=True)
    if len(cover) > 1024:
        cover = ""
    return {
        "id": ident,
        "title": string(value.get("title"), 300),
        "artist": string(value.get("artist"), 300),
        "album": string(value.get("album"), 300),
        "provider": string(value.get("provider"), 40),
        "cover": cover,
        "durationMs": milliseconds(value.get("durationMs")),
    }


def clean_lyrics(value):
    if not isinstance(value, list):
        return []
    lines = []
    remaining = 240000
    for line in value[:800]:
        if not isinstance(line, dict):
            continue
        words = line.get("words")
        entry = {"ms": milliseconds(line.get("ms")), "text": string(line.get("text"), 550)}
        if "translation" in line:
            entry["translation"] = string(line["translation"], 550)
        remaining -= 70 + 3 * (len(entry["text"]) + len(entry.get("translation", "")))
        if remaining <= 0:
            break
        if "endMs" in line:
            entry["endMs"] = milliseconds(line["endMs"])
        if isinstance(words, list):
            entry["words"] = []
            for word in words[:100]:
                if not isinstance(word, dict):
                    continue
                clean_word = {"ms": milliseconds(word.get("ms")), "text": string(word.get("text"), 120)}
                remaining -= 85 + 3 * len(clean_word["text"])
                if remaining <= 0:
                    break
                for key in ("endMs", "durationMs", "startMs"):
                    if key in word:
                        clean_word[key] = milliseconds(word[key])
                entry["words"].append(clean_word)
        lines.append(entry)
    return sorted(lines, key=lambda line: line["ms"])


@dataclass
class TransitionDelivery:
    style: str
    sent_roles: set = field(default_factory=set)


@dataclass
class ProgramSegment:
    path: Path
    duration_ms: int
    discontinuity: bool
    delivery: TransitionDelivery | None = None


@dataclass
class Link:
    ident: str
    key: str
    switch_at: int
    resume_at: int
    source_start: int
    media_handoff: int
    style: str
    reason: str
    overlap_ms: int = 0
    first_index: int = 0


@dataclass
class Room:
    id: str
    host_hash: str
    invite_hash: str
    invite_until: float
    touched: float
    queue: list = field(default_factory=list)
    guest_token: str = ""
    claim_hash: str = ""
    claim_until: float = 0
    current: str = ""
    revision: int = 1
    intent: bool = False
    position: int = 0
    waiting_for_next: bool = False
    sources: dict = field(default_factory=dict)
    requests: dict = field(default_factory=dict)
    library: dict = field(default_factory=dict)
    library_generation: int = 0
    library_enabled: bool = False
    clock: float | None = None
    epoch: str = field(default_factory=token)
    asset_key: str = ""
    results: dict = field(default_factory=dict)
    host_tracks: dict = field(default_factory=dict)
    resolving: dict = field(default_factory=dict)
    catalog_failed: set = field(default_factory=set)
    failed_sources: set = field(default_factory=set)
    prepared_sources: dict = field(default_factory=dict)
    program: deque = field(default_factory=deque)
    program_first_sequence: int = 0
    program_discontinuities: int = 0
    program_window_start: int = 0
    program_end_position: int = 0
    media_origin_at_ms: int = 0
    media_offset: int = 0
    program_next: str = ""
    program_end: bool = False
    program_index: int = 0
    program_discontinuity: bool = False
    source_start: int = 0
    preparing: str = ""
    link: Link | None = None

    def persisted(self, now):
        return {key: getattr(self, key) for key in (
            "id", "host_hash", "invite_hash", "invite_until", "touched", "queue", "guest_token",
            "claim_hash", "claim_until", "current", "revision", "intent", "sources", "requests",
            "library", "library_generation", "library_enabled", "waiting_for_next",
        )} | {"position": self.at(now)}

    def at(self, now):
        return self.position + (int((now - self.clock) * 1000) if self.clock is not None else 0)

    def track(self):
        return next((track for track in self.queue if track["id"] == self.current), None)

    def neighbor(self, direction):
        identifiers = [track["id"] for track in self.queue]
        if self.current in identifiers:
            index = identifiers.index(self.current) + direction
            if 0 <= index < len(identifiers):
                return identifiers[index]
        return ""

    def reset_media(self):
        self.epoch = token()
        while self.program:
            self.program.popleft().path.unlink(missing_ok=True)
        self.program_first_sequence = 0
        self.program_discontinuities = 0
        self.program_window_start = 0
        self.program_end_position = 0
        self.media_origin_at_ms = 0
        self.media_offset = 0
        self.program_next = ""
        self.program_end = False
        self.program_index = 0
        self.program_discontinuity = False
        self.source_start = 0
        self.preparing = ""
        self.link = None
        self.waiting_for_next = False


class Rooms:
    def __init__(self, root):
        self.root = root
        self.root.mkdir(parents=True, mode=0o700, exist_ok=True)
        self.program_directory = tempfile.TemporaryDirectory(dir=self.root, prefix=".pipo-program-")
        self.program_root = Path(self.program_directory.name)
        self.path = self.root / "room.json"
        self.lock = threading.RLock()
        self.audio = AudioStore(self.root / "audio")
        self.catalog = ThreadPoolExecutor(max_workers=2, thread_name_prefix="room-catalog")
        self.resolve_slots = threading.BoundedSemaphore(2)
        self.search_slots = threading.BoundedSemaphore(2)
        self.stop = threading.Event()
        self.room = self.restore()
        self.active_assets = set()
        self.last_save = time.monotonic()
        self.saved_revision = self.room.revision if self.room else 0
        self.ticker = threading.Thread(target=self.tick_loop, name="room-clock", daemon=True)
        self.ticker.start()

    def restore(self):
        try:
            raw = json.loads(self.path.read_bytes())
        except FileNotFoundError:
            return None
        except (ValueError, OSError):
            LOG.warning("Could not read persisted room state")
            return None
        touched = raw.get("touched") if isinstance(raw, dict) else None
        if not isinstance(touched, (float, int)) or time.time() - touched > IDLE_SECONDS:
            self.path.unlink(missing_ok=True)
            return None
        try:
            return Room(**raw)
        except (TypeError, ValueError):
            LOG.warning("Could not restore persisted room state")
            return None

    def save(self, now):
        if self.room is None:
            self.path.unlink(missing_ok=True)
        else:
            payload = self.room.persisted(now)
            with tempfile.NamedTemporaryFile(dir=self.root, prefix=".room-", delete=False) as output:
                temporary = Path(output.name)
                try:
                    output.write(json.dumps(payload, separators=(",", ":")).encode())
                    output.flush()
                    os.fsync(output.fileno())
                    os.replace(temporary, self.path)
                finally:
                    temporary.unlink(missing_ok=True)
        self.last_save = now
        self.saved_revision = self.room.revision if self.room else 0

    def current(self, ident):
        room = self.room
        if room and time.time() - room.touched > IDLE_SECONDS:
            self.end(room)
            room = None
        if room is None or room.id != ident:
            raise Problem(410, "房间已结束，请重新邀请。")
        return room

    def end(self, room):
        if self.room is room:
            self.room = None
            self.save(time.monotonic())
            room.reset_media()
            self.sync_assets(room)

    def auth(self, room, supplied):
        if supplied:
            if hmac.compare_digest(digest(supplied), room.host_hash):
                return "host"
            if room.guest_token and hmac.compare_digest(digest(supplied), digest(room.guest_token)):
                return "guest"
        raise Problem(403, "房间身份已失效，请重新邀请。")

    def authorize_creator(self, supplied):
        if not supplied or not HOST_HASH or not hmac.compare_digest(digest(supplied), HOST_HASH):
            raise Problem(401, "开房码不正确。")

    def invite_url(self, room, invite):
        return f"{ORIGIN}/#join2={room.id}.{invite}"

    def create(self, supplied, body):
        self.authorize_creator(supplied)
        if self.room is not None:
            if time.time() - self.room.touched <= IDLE_SECONDS:
                raise Problem(409, "已有活动房间，请先结束原房间。")
            self.end(self.room)
        rows = body.get("queue")
        if not isinstance(rows, list):
            raise Problem(400, "播放队列无效。")
        queue = {}
        for value in rows[:MAX_QUEUE]:
            track = clean_track(value)
            if track:
                queue.setdefault(track["id"], track)
        current = string(body.get("trackId"), 180)
        if current not in queue:
            current = next(iter(queue), "")
        host, invite, now = token(), token(), time.time()
        self.room = Room(token(), digest(host), digest(invite), now + INVITE_SECONDS, now,
                         list(queue.values()), current=current, intent=bool(current and body.get("playing") is True),
                         position=milliseconds(body.get("positionMs")) if current else 0)
        self.save(time.monotonic())
        return {"id": self.room.id, "hostToken": host, "inviteUrl": self.invite_url(self.room, invite)}

    def resume(self, supplied):
        self.authorize_creator(supplied)
        if self.room is None:
            raise Problem(410, "没有可继续的房间。")
        room = self.current(self.room.id)
        host = token()
        joined = bool(room.guest_token)
        invite_url = ""
        now = time.time()
        room.touched = now
        room.host_hash = digest(host)
        if not joined:
            invite = token()
            room.invite_hash = digest(invite)
            room.invite_until = now + INVITE_SECONDS
            invite_url = self.invite_url(room, invite)
        self.save(time.monotonic())
        return {"id": room.id, "hostToken": host, "inviteUrl": invite_url, "guestJoined": joined}

    def join(self, room, body):
        invite = string(body.get("invite"), 96)
        claim = string(body.get("claimId"), 96)
        if not REQUEST_ID.fullmatch(claim):
            raise Problem(400, "加入请求标识无效。")
        if not invite or not hmac.compare_digest(digest(invite), room.invite_hash):
            raise Problem(403, "邀请已失效，请重新邀请。")
        now = time.time()
        if room.guest_token:
            if now <= room.claim_until and hmac.compare_digest(digest(claim), room.claim_hash):
                return room.guest_token
            raise Problem(409, "朋友已加入，此邀请只可领取一次。")
        if now > room.invite_until:
            raise Problem(403, "邀请已失效，请重新邀请。")
        room.guest_token = token()
        room.claim_hash = digest(claim)
        room.claim_until = now + CLAIM_RETRY_SECONDS
        room.touched = now
        room.revision += 1
        self.save(time.monotonic())
        return room.guest_token

    def source_key(self, room, ident):
        source = room.sources.get(ident)
        if source and source.get("mediaUrl"):
            return digest(f"{room.id}\n{ident}\n{source['mediaUrl']}")
        return ""

    def playback_source_key(self, room, ident):
        key = room.prepared_sources.get(ident)
        return key if key and self.audio.get(key) else self.source_key(room, ident)

    def put_source(self, room, raw, host=False):
        track = clean_track(raw)
        if track is None:
            return False
        ident = track["id"]
        queued = any(item["id"] == ident for item in room.queue)
        if not host and not queued and ident not in room.results:
            return False
        old = room.sources.get(ident, {})
        if old.get("host") and not host and (old.get("mediaUrl") or old.get("provider") == "netease_cloud"):
            return False
        current_key = self.source_key(room, ident)
        url = string(raw["mediaUrl"], 8192) if "mediaUrl" in raw else old.get("mediaUrl", "")
        if url and not allowed_media(url):
            raise Problem(400, "此音源地址不受支持。")
        track = {key: value or old.get(key) or (0 if key == "durationMs" else "") for key, value in track.items()}
        lyrics = clean_lyrics(raw["lyrics"]) if "lyrics" in raw else old.get("lyrics", [])
        if host and not queued:
            self.remember_result(room, track)
            room.host_tracks.pop(ident, None)
            room.host_tracks[ident] = track
            if len(room.host_tracks) > 160:
                room.host_tracks.pop(next(iter(room.host_tracks)))
        if not queued and not url and not lyrics:
            return False
        source = track | {"mediaUrl": url, "lyrics": lyrics, "host": host or bool(old.get("host"))}
        source["instrumental"] = raw.get("instrumental", old.get("instrumental")) is True
        for field_name in ("vocalStartMs", "vocalEndMs"):
            if field_name in raw:
                source[field_name] = milliseconds(raw[field_name])
            elif field_name in old:
                source[field_name] = old[field_name]
        if source == old:
            return False
        active = ident in (room.current, room.neighbor(1), room.neighbor(2))
        if active and current_key and self.audio.get(current_key):
            room.prepared_sources.setdefault(ident, current_key)
        room.sources.pop(ident, None)
        room.sources[ident] = source
        protected = {room.current, room.neighbor(1), room.neighbor(-1)}
        while len(room.sources) > 16:
            expired = next(key for key in room.sources if key not in protected)
            room.sources.pop(expired)
        for index, item in enumerate(room.queue):
            if item["id"] == ident:
                room.queue[index] = {key: value or item.get(key) for key, value in track.items()}
                break
        audio_changed = current_key != self.source_key(room, ident) and ident not in room.prepared_sources
        cues_changed = any(old.get(key) != source.get(key) for key in ("lyrics", "instrumental", "vocalStartMs", "vocalEndMs"))
        if audio_changed:
            if ident == room.current:
                room.position = room.at(time.monotonic())
                room.clock = None
                room.asset_key = ""
                room.reset_media()
            elif ident == room.program_next:
                self.discard_prefetch(room)
            elif ident == room.neighbor(1):
                room.preparing = ""
        elif cues_changed and not room.link and ident in (room.current, room.neighbor(1)):
            room.preparing = ""
        return True

    def remember_result(self, room, track):
        room.results.pop(track["id"], None)
        room.results[track["id"]] = track
        if len(room.results) > 240:
            room.results.pop(next(iter(room.results)))

    def publish(self, room, body):
        tracks = body.get("tracks")
        if not isinstance(tracks, list):
            raise Problem(400, "音源列表无效。")
        tracks = [raw for raw in tracks[:8] if isinstance(raw, dict)]
        for raw in tracks:
            url = string(raw.get("mediaUrl"), 8192)
            if url and not allowed_media(url):
                raise Problem(400, "此音源地址不受支持。")
        changed = False
        for raw in tracks:
            if self.put_source(room, raw, host=True):
                changed = True
        if changed:
            room.revision += 1
            self.save(time.monotonic())
        return {"ok": True, "revision": room.revision}

    def register_library(self, room, body):
        tracks, generation = body.get("tracks"), body.get("generation")
        if not isinstance(tracks, list) or len(tracks) > 150 or type(generation) is not int or not 0 < generation < 2**53:
            raise Problem(400, "曲库索引请求无效。")
        reset = body.get("reset") is True
        changed = False
        if reset and generation > room.library_generation:
            queued = {row["id"] for row in room.queue}
            for ident in room.library:
                if ident not in room.host_tracks and ident not in queued:
                    room.results.pop(ident, None)
            room.library.clear()
            room.library_generation = generation
            room.library_enabled = bool(tracks)
            changed = True
        if generation == room.library_generation and room.library_enabled:
            for raw in tracks:
                track = clean_track(raw)
                if track is None or not re.fullmatch(r"[0-9]{1,32}", track["id"]):
                    continue
                if track["id"] not in room.library and len(room.library) >= MAX_LIBRARY:
                    break
                entry = track | {"provider": "netease_cloud"}
                if room.library.get(track["id"]) != entry:
                    room.library[track["id"]] = entry
                    changed = True
        if changed:
            self.save(time.monotonic())
        return {"ok": True, "generation": room.library_generation, "count": len(room.library)}

    def lookup(self, room, supplied, query):
        if not self.search_slots.acquire(blocking=False):
            raise Problem(429, "正在搜索，请稍后。")
        try:
            with self.lock:
                current = self.current(room)
                self.auth(current, supplied)
                generation = current.library_generation
                seeded = (list(current.library.values()) + list(current.queue) + list(current.host_tracks.values())
                          + [clean_track(item) for item in current.sources.values()])
            tracks = [result for item in search(query, seeded=seeded) if (result := clean_track(item))]
            with self.lock:
                current = self.current(room)
                self.auth(current, supplied)
                current.touched = time.time()
                if generation != current.library_generation:
                    valid_cloud_ids = set(current.library) | set(current.host_tracks) | {row["id"] for row in current.queue}
                    tracks = [row for row in tracks if row["provider"] != "netease_cloud" or row["id"] in valid_cloud_ids]
                for item in tracks:
                    self.remember_result(current, item)
                return {"tracks": tracks}
        finally:
            self.search_slots.release()

    def resolve_track(self, room, ident):
        now = time.monotonic()
        if room.resolving.get(ident, 0) > now or not self.resolve_slots.acquire(blocking=False):
            return
        room.resolving = {key: until for key, until in room.resolving.items() if until > now}
        room.resolving[ident] = now + 20
        provider = self.track_provider(room, ident)
        future = self.catalog.submit(resolve, ident, provider=provider)

        def finished(result):
            try:
                source = result.result()
                if source and not allowed_media(source.get("mediaUrl", "")):
                    source = None
            except Exception:
                source = None
            try:
                with self.lock:
                    if self.room is room and source and self.put_source(room, source):
                        room.catalog_failed.discard(ident)
                        room.revision += 1
                        self.save(time.monotonic())
                    elif self.room is room and not source:
                        room.catalog_failed.add(ident)
                        if len(room.catalog_failed) > MAX_QUEUE:
                            room.catalog_failed = {ident}
            except Problem:
                LOG.warning("Catalog returned an unsupported room source")
            finally:
                self.resolve_slots.release()

        future.add_done_callback(finished)

    def switch(self, room, ident, position=0):
        room.current = ident
        room.position = position
        room.clock = None
        room.asset_key = ""
        room.reset_media()
        if not ident:
            room.intent = False

    def jump(self, room, ident, now):
        link = room.link
        if (link and link.ident == ident and link.style != "direct" and room.clock is not None
                and 0 <= link.switch_at - room.at(now) <= MANUAL_SEAM_MS):
            self.follow(room, now, action="manual-near-seam")
        else:
            self.switch(room, ident)

    def command(self, room, role, body):
        requested = body.get("requestId")
        if not isinstance(requested, str) or not REQUEST_ID.fullmatch(requested):
            raise Problem(400, "操作标识无效。")
        request_key = f"{role}:{requested}"
        if request_key in room.requests:
            return {"ok": True, "revision": room.requests[request_key]}
        if len(room.requests) >= 50000:
            raise Problem(429, "房间操作次数已达上限，请重新开房。")
        kind = body.get("type")
        ident = string(body.get("id"), 180)
        before = string(body.get("beforeId"), 180)
        now = time.monotonic()
        self.advance(room, now)
        if kind == "seek":
            expected_track = body.get("expectedTrackId")
            expected_epoch = body.get("expectedEpoch")
            if not isinstance(expected_track, str) or not expected_track:
                raise Problem(400, "缺少跳转曲目标识。")
            if expected_track != room.current or ("expectedEpoch" in body and expected_epoch != room.epoch):
                raise Problem(409, "房间播放已更新，请刷新后再跳转。")
        next_before = room.neighbor(1)
        tracks = {item["id"]: item for item in room.queue}
        if kind in ("select", "enqueue", "playNext"):
            item = tracks.get(ident) or room.results.get(ident)
            if item is None:
                raise Problem(404, "曲目已移除或搜索结果已更新。")
            if ident not in tracks:
                if len(room.queue) >= MAX_QUEUE:
                    raise Problem(409, "房间队列已满。")
                room.queue.append(item)
            if kind == "select":
                self.jump(room, ident, now)
                room.intent = True
            elif not room.current:
                self.switch(room, ident)
            elif kind == "playNext" and ident != room.current:
                room.queue.remove(item)
                current = next(index for index, track in enumerate(room.queue) if track["id"] == room.current)
                room.queue.insert(current + 1, item)
        elif kind in ("remove", "move"):
            if ident not in tracks or (kind == "move" and before and before not in tracks):
                raise Problem(404, "曲目已从队列移除。")
            if ident != before or kind == "remove":
                fallback = room.neighbor(1) or room.neighbor(-1)
                room.queue.remove(tracks[ident])
                if kind == "move":
                    index = next((i for i, item in enumerate(room.queue) if item["id"] == before), len(room.queue))
                    room.queue.insert(index, tracks[ident])
                elif ident == room.current:
                    self.switch(room, fallback)
        elif kind in ("next", "previous"):
            target = room.neighbor(1 if kind == "next" else -1)
            if kind == "next" and room.waiting_for_next and not room.link:
                target = room.neighbor(2) or target
            if target or (kind == "previous" and room.current):
                self.jump(room, target or room.current, now)
        elif kind == "seek":
            if room.current:
                requested_position = milliseconds(body.get("positionMs"))
                duration = self.duration(room, self.audio.get(room.asset_key))
                self.switch(room, room.current, min(requested_position, duration) if duration else requested_position)
        elif kind == "pause":
            room.position = room.at(now)
            room.clock = None
            room.intent = False
        elif kind == "play":
            if room.current:
                duration = self.duration(room, self.audio.get(room.asset_key))
                if duration and room.at(now) >= duration and not (room.link or room.waiting_for_next):
                    self.switch(room, room.current)
                room.intent = True
        else:
            raise Problem(400, "未知房间操作。")
        if next_before != room.neighbor(1):
            self.discard_prefetch(room)
        room.revision += 1
        self.advance(room, now)
        room.requests[request_key] = room.revision
        self.save(now)
        LOG.info("room control action=%s members=%d", kind, 1 + bool(room.guest_token))
        return {"ok": True, "revision": room.revision}

    def discard_prefetch(self, room):
        if room.link or room.program_end:
            waiting_for_next = room.waiting_for_next
            room.reset_media()
            room.waiting_for_next = waiting_for_next
        else:
            room.preparing = ""

    def duration(self, room, asset):
        if asset:
            return asset.duration_ms
        track = room.track()
        return track["durationMs"] if track else 0

    def sync_assets(self, room):
        keep = set()
        if self.room is room:
            active = [ident for ident in (room.current, room.neighbor(1), room.neighbor(2)) if ident]
            room.prepared_sources = {ident: room.prepared_sources[ident] for ident in active if ident in room.prepared_sources}
            for ident in active:
                key = self.playback_source_key(room, ident)
                source = room.sources.get(ident, {})
                if not key:
                    if self.track_provider(room, ident) != "netease_cloud":
                        self.resolve_track(room, ident)
                    continue
                keep.add(key)
                status = self.audio.status(key)
                if status == "error":
                    room.failed_sources.add(key)
                    if not source.get("host"):
                        self.resolve_track(room, ident)
                if status == "ready":
                    room.failed_sources.discard(key)
                    room.prepared_sources[ident] = key
                if status in ("missing", "error"):
                    self.audio.submit(key, source["mediaUrl"])
            if room.link:
                keep.add(room.link.key)
            if room.preparing:
                keep.add(room.preparing)
        for key in self.active_assets - keep:
            self.audio.drop(key)
        self.active_assets = keep
        room.failed_sources.intersection_update(keep)

    def track_provider(self, room, ident):
        return next((track["provider"] for track in room.queue if track["id"] == ident), "")

    def needs_source(self, room, ident):
        if not ident:
            return False
        key = self.playback_source_key(room, ident)
        if key:
            return key in room.failed_sources or self.audio.status(key) == "error"
        return ident in room.catalog_failed or self.track_provider(room, ident) == "netease_cloud"

    def add_segments(self, room, segments, discontinuity=False, delivery=None):
        sequence = room.program_first_sequence + len(room.program)
        staged = []
        try:
            for index, segment in enumerate(segments):
                path = self.program_root / f"{room.epoch}-{sequence + index}.ts"
                os.link(segment.path, path)
                staged.append(ProgramSegment(path, segment.duration_ms, discontinuity and index == 0, delivery))
        except OSError:
            for item in staged:
                item.path.unlink(missing_ok=True)
            raise
        room.program.extend(staged)
        room.program_end_position += sum(item.duration_ms for item in staged)

    def seed_program(self, room, asset, position):
        if room.media_origin_at_ms:
            return
        room.media_origin_at_ms = int(time.time() * 1000) - position
        if position < PROGRAM_TRIM_INTERVAL_MS:
            return
        cutoff = position - PROGRAM_KEEP_BEHIND_MS
        for segment in asset.segments:
            end = room.program_window_start + segment.duration_ms
            if end > cutoff:
                break
            room.program_window_start = end
            room.program_first_sequence += 1
            room.program_index += 1
        room.program_end_position = room.program_window_start

    def trim_program(self, room, position):
        playhead = room.media_offset + position
        if playhead - room.program_window_start < PROGRAM_TRIM_INTERVAL_MS:
            return
        cutoff = playhead - PROGRAM_KEEP_BEHIND_MS
        while len(room.program) > 1:
            segment = room.program[0]
            end = room.program_window_start + segment.duration_ms
            if end > cutoff:
                break
            segment.path.unlink(missing_ok=True)
            room.program.popleft()
            room.program_window_start = end
            room.program_first_sequence += 1
            room.program_discontinuities += int(segment.discontinuity)

    def append_track(self, room, asset, start_ms, end_ms=None):
        position = 0
        last = room.program_index
        for index, segment in enumerate(asset.segments[last:], start=last):
            if index == last:
                position = sum(part.duration_ms for part in asset.segments[:last])
            end = position + segment.duration_ms
            if position >= start_ms:
                if end_ms is not None and position >= end_ms:
                    return
                discontinuity = room.program_discontinuity
                self.add_segments(room, (segment,), discontinuity)
                room.program_discontinuity = False
            position = end
            room.program_index = index + 1

    def prepare_program(self, room, asset, position):
        if room.link or room.program_end:
            return
        next_id = room.neighbor(1)
        next_key = self.playback_source_key(room, next_id)
        incoming = self.audio.get(next_key) if next_key else None
        cut = asset.duration_ms
        if not asset.segments:
            return
        self.seed_program(room, asset, position)
        can_append = incoming is not None and next_key != room.asset_key
        reason = "mix-pending"
        if can_append:
            mix_key = digest(f"transition\n{room.asset_key}\n{next_key}")
            if room.preparing != mix_key or self.audio.status(mix_key) in ("missing", "error"):
                room.preparing = mix_key
                self.audio.submit_transition(mix_key, room.asset_key, next_key,
                                             room.sources.get(room.current, {}), room.sources.get(next_id, {}))
                self.active_assets.add(mix_key)
            transition = self.audio.get_transition(mix_key)
            committed = sum(segment.duration_ms for segment in asset.segments[:room.program_index])
            if (transition and committed <= transition.outgoing_start_ms
                    and room.source_start <= transition.outgoing_start_ms
                    and position < transition.outgoing_start_ms + transition.handoff_ms
                    and position + 22000 >= transition.outgoing_start_ms):
                self.append_track(room, asset, room.source_start, transition.outgoing_start_ms)
                self.add_segments(room, transition.segments, discontinuity=True, delivery=TransitionDelivery(transition.style))
                handoff = transition.outgoing_start_ms + transition.handoff_ms
                media_handoff = room.program_end_position - (transition.duration_ms - transition.handoff_ms)
                room.link = Link(next_id, next_key, handoff, transition.incoming_at_handoff_ms,
                                 transition.incoming_resume_ms, media_handoff, transition.style, "mix-ready",
                                 transition.overlap_ms)
                room.program_next = next_id
                # Make the incoming side available when the current playlist reaches the mix.
                self.append_incoming(room, incoming)
                return
            if transition:
                reason = "mix-boundary-unavailable"
            elif self.audio.status(mix_key) == "error":
                reason = "mix-failed"
        # Only spend unadvertised tail segments as playback approaches the buffer floor.
        reserve_at = transition_tail_start(asset, native=bool(self.audio.splice)) if next_id else cut
        self.append_track(room, asset, room.source_start, min(reserve_at, position + PROGRAM_AHEAD_MS))
        if room.program_end_position - (room.media_offset + position) < PROGRAM_MIN_AHEAD_MS:
            self.append_track(room, asset, room.source_start, position + PROGRAM_MIN_AHEAD_MS)
        if can_append and room.program_index == len(asset.segments):
            if room.waiting_for_next:
                reason = "next-ready-after-wait"
            room.link = Link(next_id, next_key, cut, 0, 0, room.program_end_position, "direct", reason)
            room.program_next = next_id
            self.append_incoming(room, incoming)

    def append_incoming(self, room, incoming):
        link = room.link
        limit = min(link.source_start + PROGRAM_AHEAD_MS, transition_tail_start(incoming, native=bool(self.audio.splice)))
        position = 0
        for index, segment in enumerate(incoming.segments):
            start = position
            position += segment.duration_ms
            if start < link.source_start:
                continue
            if start >= limit:
                break
            self.add_segments(room, (segment,), link.first_index == 0)
            link.first_index = index + 1

    def follow(self, room, now, action="natural"):
        link = room.link
        overshoot = max(0, room.at(now) - link.switch_at)
        position = link.resume_at + overshoot
        room.current = link.ident
        room.position = position
        room.clock = now
        room.asset_key = link.key
        room.source_start = link.source_start
        room.media_offset = link.media_handoff - link.resume_at
        room.program_index = link.first_index
        room.program_discontinuity = link.first_index == 0
        room.program_next = ""
        room.link = None
        room.preparing = ""
        room.waiting_for_next = False
        room.revision += 1
        LOG.info("room playback action=%s members=%d transition=%s reason=%s overlap_ms=%d",
                 action, 1 + bool(room.guest_token), link.style, link.reason, link.overlap_ms)

    def advance(self, room, now):
        if not room.current:
            self.sync_assets(room)
            return
        self.sync_assets(room)
        key = self.playback_source_key(room, room.current)
        asset = self.audio.get(key) if key else None
        if asset is None:
            if room.clock is not None:
                room.position = room.at(now)
                room.clock = None
                room.revision += 1
            return
        if room.asset_key != key:
            room.asset_key = key
            room.position = min(room.position, asset.duration_ms)
            room.revision += 1
        if room.intent and room.clock is None and not room.waiting_for_next:
            room.clock = now
            room.revision += 1
        at = room.at(now)
        self.prepare_program(room, asset, at)
        if room.link:
            # A published transition owns its handoff, including AAC padding past the source duration.
            if room.intent and at >= room.link.switch_at:
                self.follow(room, now)
                self.sync_assets(room)
        elif (room.intent or room.waiting_for_next) and at >= asset.duration_ms:
            next_id = room.neighbor(1)
            if next_id:
                if not room.waiting_for_next:
                    room.position = asset.duration_ms
                    room.clock = None
                    room.waiting_for_next = True
                    room.revision += 1
                    next_key = self.playback_source_key(room, next_id)
                    next_status = self.audio.status(next_key) if next_key else "unresolved"
                    LOG.info("room playback action=natural members=%d transition=wait reason=next-%s",
                             1 + bool(room.guest_token), next_status)
            else:
                room.position = asset.duration_ms
                room.clock = None
                room.intent = False
                room.waiting_for_next = False
                room.program_end = True
                room.revision += 1
        self.trim_program(room, room.at(now))

    def state(self, room, role, known):
        now = time.monotonic()
        self.advance(room, now)
        track = room.track()
        asset = self.audio.get(room.asset_key) if room.asset_key else None
        duration = self.duration(room, asset)
        at = room.at(now)
        position = min(at, duration) if duration else at
        awaiting_next = room.waiting_for_next and not room.link
        media = ""
        fallback = ""
        if asset:
            base = f"{PREFIX}/rooms/{room.id}/media/{room.epoch}"
            fallback = f"{base}/audio-{room.asset_key}.m4a"
            media = f"{base}/index.m3u8" if room.program else fallback
        media_position = at if room.link else position
        media_absolute = max(0, room.media_offset + media_position) if room.program else position
        window_start = room.program_window_start if room.program else 0
        state = {
            "mode": "server", "revision": room.revision, "track": track, "queue": room.queue[:],
            "playing": room.clock is not None, "playRequested": room.intent, "positionMs": position,
            "durationMs": duration, "serverTime": int(time.time() * 1000),
            "lyrics": room.sources.get(room.current, {}).get("lyrics", []), "mediaPath": media,
            "fallbackMediaPath": fallback,
            "mediaPositionMs": max(0, media_absolute - window_start) if role == "host" else media_absolute,
            "mediaAbsolutePositionMs": media_absolute, "mediaWindowStartMs": window_start,
            "mediaOriginAtMs": room.media_origin_at_ms,
            "mediaEpoch": room.epoch, "guestJoined": bool(room.guest_token),
            "status": "buffering" if awaiting_next or (track and not asset) else "ready" if asset else "idle",
            "mediaError": "",
        }
        missing_source = room.neighbor(1) if awaiting_next else room.current if not asset else ""
        if self.needs_source(room, missing_source):
            key = self.playback_source_key(room, missing_source)
            if key:
                state["mediaError"] = self.audio.error_message(key) or "音源暂时无法播放，正在重试。也可以先切换歌曲。"
            else:
                state["mediaError"] = "暂时没有可用音源，正在等房主补充。也可以先切换歌曲。"
        if role == "host":
            state["hostNeeds"] = [ident for ident in (room.current, room.neighbor(1)) if self.needs_source(room, ident)]
            state["librarySharing"] = room.library_enabled
            state["libraryGeneration"] = room.library_generation
            state["libraryCount"] = len(room.library)
        if known == str(room.revision):
            for field_name in ("track", "queue", "lyrics"):
                del state[field_name]
        return state

    def tick_loop(self):
        while not self.stop.wait(0.35):
            try:
                with self.lock:
                    room = self.room
                    if room is None:
                        continue
                    if time.time() - room.touched > IDLE_SECONDS:
                        self.end(room)
                        continue
                    now = time.monotonic()
                    self.advance(room, now)
                    interval = 5 if room.clock is not None else 60
                    if self.saved_revision != room.revision or now - self.last_save >= interval:
                        self.save(now)
            except Exception:
                LOG.exception("Room maintenance failed")
                self.stop.wait(2)

    def close(self):
        self.stop.set()
        self.ticker.join()
        with self.lock:
            self.save(time.monotonic())
        self.catalog.shutdown(wait=True, cancel_futures=True)
        self.audio.close()
        self.program_directory.cleanup()


class AudioPace:
    def __init__(self):
        self.lock = threading.Lock()
        self.next_send = 0.0

    def wait(self, count):
        with self.lock:
            now = time.monotonic()
            start = max(now, self.next_send)
            self.next_send = start + count / MEDIA_RATE
        delay = start - time.monotonic()
        if delay > 0:
            time.sleep(delay)


class Handler(BaseHTTPRequestHandler):
    server_version = "PipoRoom"
    sys_version = ""

    def setup(self):
        super().setup()
        self.connection.settimeout(10)
        try:
            self.connection.setsockopt(socket.IPPROTO_IP, socket.IP_TOS, 0x20)
        except OSError:
            pass

    def log_message(self, *args):
        pass

    def bearer(self):
        value = self.headers.get("Authorization", "")
        return value[7:] if value.startswith("Bearer ") else ""

    def media_token(self):
        if "Authorization" in self.headers:
            return self.bearer()
        cookies = SimpleCookie()
        cookies.load(self.headers.get("Cookie", ""))
        cookie = cookies.get("pipo_v2_member")
        return cookie.value if cookie else ""

    def body(self):
        try:
            size = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            raise Problem(400, "请求长度无效。") from None
        if not 0 <= size <= MAX_JSON:
            raise Problem(413, "请求内容过大。")
        if not size:
            return {}
        data = self.rfile.read(size)
        if len(data) != size:
            raise Problem(400, "请求内容不完整。")
        try:
            parsed = json.loads(data)
        except (UnicodeError, ValueError, RecursionError):
            raise Problem(400, "请求内容无效。") from None
        if not isinstance(parsed, dict):
            raise Problem(400, "请求内容无效。")
        return parsed

    def headers_for(self, status, content_type, size, cookie="", extra=()):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(size))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Referrer-Policy", "no-referrer")
        if cookie:
            self.send_header("Set-Cookie", cookie)
        for key, value in extra:
            self.send_header(key, value)
        self.end_headers()
        self.response_started = True

    def reply(self, status, result, cookie=""):
        data = json.dumps(result, ensure_ascii=False, separators=(",", ":")).encode()
        extra = (("Vary", "Accept-Encoding"),)
        accepted = self.headers.get("Accept-Encoding", "").split(",")
        if len(data) > 1024 and any(value.strip().lower() == "gzip" for value in accepted):
            data = gzip.compress(data, compresslevel=2, mtime=0)
            extra += (("Content-Encoding", "gzip"),)
        self.headers_for(status, "application/json; charset=utf-8", len(data), cookie, extra)
        if self.command != "HEAD":
            self.wfile.write(data)

    def member_cookie(self, ident, value):
        return (f"pipo_v2_member={value}; Path={PREFIX}/rooms/{ident}/media/; "
                "Secure; HttpOnly; SameSite=Strict")

    def hls(self, room):
        lines = ["#EXTM3U", "#EXT-X-VERSION:6", "#EXT-X-TARGETDURATION:3",
                 f"#EXT-X-MEDIA-SEQUENCE:{room.program_first_sequence}",
                 f"#EXT-X-DISCONTINUITY-SEQUENCE:{room.program_discontinuities}",
                 "#EXT-X-START:TIME-OFFSET=0.000,PRECISE=YES"]
        position = room.program_window_start
        for seq, segment in enumerate(room.program, start=room.program_first_sequence):
            if segment.discontinuity:
                lines.append("#EXT-X-DISCONTINUITY")
            if seq == room.program_first_sequence or segment.discontinuity:
                when = datetime.fromtimestamp((room.media_origin_at_ms + position) / 1000, tz=timezone.utc)
                lines.append(f"#EXT-X-PROGRAM-DATE-TIME:{when.isoformat(timespec='milliseconds')}")
            lines.extend((f"#EXTINF:{segment.duration_ms / 1000:.3f},", f"{seq}.ts"))
            position += segment.duration_ms
        if room.program_end:
            lines.append("#EXT-X-ENDLIST")
        return ("\n".join(lines) + "\n").encode("ascii")

    def media(self, ident, epoch, name):
        rooms = self.server.rooms
        if not self.server.media_slots.acquire(blocking=False):
            raise Problem(429, "音频请求较多，请稍后。")
        try:
            member = self.media_token()
            asset_key = ""
            delivery = None
            with rooms.lock:
                room = rooms.current(ident)
                role = rooms.auth(room, member)
                if not hmac.compare_digest(room.epoch, epoch):
                    raise Problem(410, "该音频已失效，请刷新房间。")
                if name == "index.m3u8":
                    if not room.program:
                        raise Problem(404, "音频正在准备。")
                    body = self.hls(room)
                    file = None
                    room.touched = time.time()
                else:
                    if name.startswith("audio-"):
                        asset_key = name[6:-4]
                        if asset_key != room.asset_key:
                            raise Problem(410, "该音频已失效，请刷新房间。")
                        asset = rooms.audio.get(asset_key)
                        if asset is None:
                            raise Problem(404, "音频正在准备。")
                        path, mime = asset.path, asset.mime
                    else:
                        index = int(name[:-3]) - room.program_first_sequence
                        if index < 0:
                            raise Problem(410, "音频分段已离开回听窗口，请重新加载。")
                        if index >= len(room.program):
                            raise Problem(404, "音频分段尚未就绪。")
                        segment = room.program[index]
                        path, mime, delivery = segment.path, "video/mp2t", segment.delivery
                    try:
                        file = path.open("rb")
                    except FileNotFoundError:
                        raise Problem(404, "音频正在准备。") from None
            if file is None:
                self.headers_for(200, "application/vnd.apple.mpegurl", len(body))
                if self.command == "GET":
                    self.wfile.write(body)
            else:
                with file:
                    self.serve_file(room, epoch, member, asset_key, file, mime, role, delivery)
        finally:
            self.server.media_slots.release()

    def check_stream(self, room, epoch, member, asset_key):
        rooms = self.server.rooms
        if rooms.room is not room or room.epoch != epoch or (asset_key and room.asset_key != asset_key):
            raise Problem(410, "该音频已失效，请刷新房间。")
        rooms.auth(room, member)

    def serve_file(self, room, epoch, member, asset_key, file, mime, role, delivery):
        size = os.fstat(file.fileno()).st_size
        start, end = 0, size - 1
        header = self.headers.get("Range", "")
        if header:
            match = re.fullmatch(r"bytes=(\d{0,18})-(\d{0,18})", header, re.ASCII)
            if match and any(match.groups()):
                first, last = match.groups()
                if first:
                    start = int(first)
                    if last:
                        end = min(end, int(last))
                else:
                    start = max(0, size - int(last))
            if not match or not any(match.groups()) or start > end:
                self.headers_for(416, mime, 0, extra=(("Content-Range", f"bytes */{size}"), ("Accept-Ranges", "bytes")))
                return
        extra = [("Accept-Ranges", "bytes")]
        if header:
            extra.append(("Content-Range", f"bytes {start}-{end}/{size}"))
        with self.server.rooms.lock:
            self.check_stream(room, epoch, member, asset_key)
            room.touched = time.time()
        count = end - start + 1
        self.headers_for(206 if header else 200, mime, count, extra=extra)
        if self.command == "HEAD":
            return
        file.seek(start)
        while start <= end:
            data = file.read(min(end - start + 1, 16384))
            if not data:
                return
            self.server.pace.wait(len(data))
            with self.server.rooms.lock:
                try:
                    self.check_stream(room, epoch, member, asset_key)
                except Problem:
                    return
            self.wfile.write(data)
            start += len(data)
        if delivery and count >= 188:
            with self.server.rooms.lock:
                if role not in delivery.sent_roles:
                    delivery.sent_roles.add(role)
                    LOG.info("transition_media_sent role=%s style=%s", role, delivery.style)

    def dispatch(self):
        self.response_started = False
        try:
            self.route()
        except Problem as error:
            try:
                self.reply(error.status, {"error": error.error})
            except OSError:
                self.close_connection = True
        except (BrokenPipeError, ConnectionResetError, TimeoutError):
            self.close_connection = True
        except Exception:
            LOG.exception("Room request failed")
            if not self.response_started:
                try:
                    self.reply(HTTPStatus.INTERNAL_SERVER_ERROR, {"error": "房间服务暂时不可用。"})
                except OSError:
                    pass
            self.close_connection = True

    def route(self):
        url = urlsplit(self.path)
        verb = self.command
        if url.path == f"{PREFIX}/health" and verb in ("GET", "HEAD"):
            return self.reply(200, {"status": "ok", "mode": "server"})
        match = re.fullmatch(
            rf"{PREFIX}/rooms/({URL_ID})/media/({URL_ID})/(index\.m3u8|audio-[0-9a-f]{{64}}\.m4a|[0-9]{{1,12}}\.ts)",
            url.path,
        )
        if match and verb in ("GET", "HEAD"):
            return self.media(*match.groups())
        origin = self.headers.get("Origin")
        if origin and origin != ORIGIN:
            raise Problem(403, "请使用同源房间页面。")
        rooms = self.server.rooms
        supplied = self.bearer()
        if url.path == f"{PREFIX}/rooms" and verb == "POST":
            body = self.body()
            with rooms.lock:
                result = rooms.create(supplied, body)
            return self.reply(200, result)
        if url.path == f"{PREFIX}/rooms/resume" and verb == "POST":
            with rooms.lock:
                result = rooms.resume(supplied)
            return self.reply(200, result)
        match = re.fullmatch(rf"{PREFIX}/rooms/({URL_ID})(?:/(join|state|commands|search|sources|library))?", url.path)
        if not match:
            raise Problem(404, "地址不存在。")
        ident, action = match.groups()
        if action == "search" and verb == "GET":
            query = string(parse_qs(url.query).get("q", [""])[0], 120).strip()
            if not query:
                raise Problem(400, "请输入歌名或歌手。")
            return self.reply(200, rooms.lookup(ident, supplied, query))
        expected = {None: "DELETE", "join": "POST", "state": "GET", "commands": "POST", "sources": "PUT", "library": "PUT"}
        if verb != expected.get(action):
            raise Problem(405, "不支持该操作。")
        body = self.body() if verb in ("PUT", "POST") else {}
        cookie = ""
        with rooms.lock:
            room = rooms.current(ident)
            if action == "join":
                guest = rooms.join(room, body)
                result = {"guestToken": guest}
                cookie = self.member_cookie(ident, guest)
            else:
                role = rooms.auth(room, supplied)
                room.touched = time.time()
                if action == "state":
                    known = parse_qs(url.query).get("known", [""])[0]
                    result = rooms.state(room, role, known)
                    cookie = self.member_cookie(ident, supplied)
                elif action == "commands":
                    result = rooms.command(room, role, body)
                elif role != "host":
                    raise Problem(403, "该操作仅房主可用。")
                elif action == "sources":
                    result = rooms.publish(room, body)
                elif action == "library":
                    result = rooms.register_library(room, body)
                else:
                    rooms.end(room)
                    result = {"closed": True}
        return self.reply(200, result, cookie)

    do_GET = do_HEAD = do_POST = do_PUT = do_DELETE = dispatch


class RoomServer(ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 24

    def __init__(self, address, rooms):
        self.rooms = rooms
        self.slots = threading.BoundedSemaphore(24)
        self.media_slots = threading.BoundedSemaphore(6)
        self.pace = AudioPace()
        if ":" in address[0]:
            self.address_family = socket.AF_INET6
        super().__init__(address, Handler)

    def process_request(self, request, client_address):
        if not self.slots.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, client_address)
        except BaseException:
            self.slots.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self.slots.release()


def main():
    logging.basicConfig(level=logging.INFO)
    if not re.fullmatch(r"[0-9a-f]{64}", HOST_HASH):
        raise SystemExit("Missing PIPO_HOST_HASH")
    if not ORIGIN.startswith("https://"):
        raise SystemExit("PIPO_ORIGIN must be HTTPS")
    bind = os.environ.get("PIPO_V2_BIND", "127.0.0.1")
    if not ipaddress.ip_address(bind).is_loopback:
        raise SystemExit("The room daemon must listen on loopback")
    root = Path(os.environ.get("PIPO_V2_DATA_DIR", "~/.local/state/pipo-room-v2")).expanduser()
    root.mkdir(parents=True, mode=0o700, exist_ok=True)
    if root.stat().st_mode & 0o077:
        raise SystemExit("PIPO_V2_DATA_DIR must be private")
    with (root / ".lock").open("a+b") as lockfile:
        try:
            fcntl.flock(lockfile, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise SystemExit("The room data directory is already in use") from None
        for temporary in root.glob(".room-*"):
            if temporary.is_file() and not temporary.is_symlink():
                temporary.unlink()
        for temporary in root.glob(".pipo-program-*"):
            if re.fullmatch(r"\.pipo-program-[a-z0-9_]{8}", temporary.name) and temporary.is_dir() and not temporary.is_symlink():
                shutil.rmtree(temporary)
        rooms = Rooms(root)
        try:
            with RoomServer((bind, int(os.environ.get("PIPO_V2_PORT", "8791"))), rooms) as server:
                server.serve_forever()
        finally:
            rooms.close()


if __name__ == "__main__":
    main()
