"""Private room extensions. The running room server remains the authority for membership."""
import collections
import hmac
import http.client
import json
import re
import secrets
import socket
import threading
import time
from http.cookies import CookieError, SimpleCookie
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

SAMPLE_RATE = 48000
MAX_SEGMENT = 65536
SEGMENT_WINDOW = 12
ROOM_RE = r"[A-Za-z0-9_-]{1,64}"
EPOCH_RE = r"[A-Za-z0-9_-]{12,64}"
TOKEN_RE = r"[A-Za-z0-9_-]{24,100}"
LOCK = threading.RLock()
ROOMS = {}


class Problem(Exception):
    def __init__(self, status, message):
        self.status = status
        self.message = message


def require(condition, status, message):
    if not condition:
        raise Problem(status, message)


class Room:
    def __init__(self):
        self.seen = time.monotonic()
        self.guest_seen = self.stream_seen = self.host_seen = float("-inf")
        self.guest = self.ticket = ""
        self.catalog_revision = ""
        self.visual = {}
        self.revision = 0
        self.serial = int(time.time() * 1000)
        self.requests = collections.OrderedDict()
        self.commands = collections.OrderedDict()
        self.epoch = ""
        self.recent_epochs = collections.deque(maxlen=32)
        self.last_index = -1
        self.next_sequence = 0
        self.frame_clock = 0
        self.discontinuities = 0
        self.segments = collections.deque()
        self.last_chunk = float("-inf")

    def presence(self):
        now = time.monotonic()
        return dict(guestOnline=now - max(self.guest_seen, self.stream_seen) < 20,
                    liveListening=now - self.stream_seen < 12)

    def ready(self):
        return len(self.segments) >= 3 and time.monotonic() - self.last_chunk < 6


def collect_rooms():
    now = time.monotonic()
    for key in list(ROOMS):
        if now - ROOMS[key].seen > 180:
            del ROOMS[key]


def member(room_id, token, guest, catalog=False):
    require(re.fullmatch(TOKEN_RE, token), 403, "房间身份无效。")
    with LOCK:
        previous = ROOMS.get(room_id)
        known = previous.catalog_revision if previous else ""
    action = ("state" if catalog or not known else "state?known=" + known) if guest else "commands?after=9007199254740991"
    conn = http.client.HTTPConnection("127.0.0.1", 8789, timeout=3)
    try:
        conn.request("GET", f"/api/rooms/{room_id}/{action}", headers={"Authorization": "Bearer " + token})
        response = conn.getresponse()
        if response.status != 200:
            raise Problem(response.status if response.status in (403, 410) else 503, "房间已结束或身份已失效。" if response.status in (403, 410) else "房间暂时无法连接。")
        if guest:
            require(response.getheader("Set-Cookie") is not None, 403, "此操作需要来宾身份。")
        data = json.load(response)
    except (ValueError, OSError, http.client.HTTPException) as error:
        raise Problem(503, "房间暂时无法连接。") from error
    finally:
        conn.close()
    with LOCK:
        collect_rooms()
        room = ROOMS.get(room_id)
        if room is None:
            room = ROOMS[room_id] = Room()
        room.seen = time.monotonic()
        if guest:
            room.catalog_revision = str(data["catalogRev"])
        return room, data


def adts_frames(data):
    """Count complete 48 kHz stereo AAC-LC raw data blocks. No transcoding on the ECS."""
    offset = frames = 0
    while offset + 7 <= len(data):
        a, b, c, d, e, f, g = data[offset:offset + 7]
        length = ((d & 3) << 11) | (e << 3) | (f >> 5)
        header = 7 if b & 1 else 9
        require(a == 255 and b & 0xF6 == 0xF0 and c >> 6 == 1 and (c >> 2) & 15 == 3
                and ((c & 1) << 2 | d >> 6) == 2 and header < length <= len(data) - offset,
                400, "AAC 音频分段无效。")
        offset += length
        frames += (g & 3) + 1
    require(offset == len(data) and 0 < frames <= 69, 400, "AAC 音频分段时长无效。")
    return frames


def id3_timestamp(timestamp):
    payload = b"com.apple.streaming.transportStreamTimestamp\0" + (timestamp % (1 << 33)).to_bytes(8, "big")
    frame = b"PRIV" + len(payload).to_bytes(4, "big") + bytes(2) + payload
    # ID3v2.3 tag size is sync-safe. This single PRIV frame is shorter than 128 bytes.
    return b"ID3\x03\0\0" + bytes((0, 0, 0, len(frame))) + frame


def append_chunk(room, epoch, index, raw, frames):
    if epoch == room.epoch and index <= room.last_index:
        return
    fresh = epoch != room.epoch
    if fresh:
        require(index == 0 and epoch not in room.recent_epochs, 409, "需要从新的音频分段开始。")
        if room.epoch:
            room.recent_epochs.append(room.epoch)
        room.epoch, room.last_index = epoch, -1
    require(index == room.last_index + 1, 409, "音频分段顺序已过期。")
    if fresh:
        # Expired audio from before a pause/seek must never be part of the new live edge.
        room.segments.clear()
        if room.next_sequence:
            room.discontinuities += 1
    timestamp = room.frame_clock * 1024 * 90000 // SAMPLE_RATE
    seq = room.next_sequence
    segment = (seq, frames * 1024 / SAMPLE_RATE, id3_timestamp(timestamp) + raw)
    room.segments.append(segment)
    if len(room.segments) > SEGMENT_WINDOW:
        room.segments.popleft()
    room.frame_clock += frames
    room.next_sequence += 1
    room.last_index = index
    room.last_chunk = time.monotonic()


def playlist(room):
    require(room.segments and time.monotonic() - room.last_chunk < 12, 503, "正在等待房主音频。")
    lines = ["#EXTM3U", "#EXT-X-VERSION:3", "#EXT-X-TARGETDURATION:1",
             f"#EXT-X-MEDIA-SEQUENCE:{room.segments[0][0]}",
             f"#EXT-X-DISCONTINUITY-SEQUENCE:{room.discontinuities}"]
    for seq, duration, _ in room.segments:
        lines.extend((f"#EXTINF:{duration:.6f},", f"segment/{seq}.aac"))
    return ("\n".join(lines) + "\n").encode()


def enqueue(room, state, body):
    request_id = body.get("requestId")
    ident, kind = body.get("id"), body.get("type")
    require(isinstance(request_id, str) and re.fullmatch(r"[A-Za-z0-9_-]{8,100}", request_id)
            and isinstance(ident, str) and 0 < len(ident) <= 180 and kind in ("next", "enqueue"),
            400, "点歌请求无效。")
    if request_id in room.requests:
        seq = room.requests[request_id]
        command = room.commands[seq]
        require((kind, ident) == (command["type"], command["id"]), 409, "请重新选择歌曲。")
        return {"seq": seq}
    require(time.monotonic() - room.host_seen < 20, 426, "请房主更新或打开新版 Pipo 后再加入队列。")
    require(any(t["id"] == ident for t in state["searchResults"] + state["queue"]), 409, "搜索结果已更新，请重新选歌。")
    require(sum("ok" not in c for c in room.commands.values()) < 20, 429, "请等待房主确认已有点歌。")
    room.serial += 1
    seq = room.serial
    room.commands[seq] = dict(seq=seq, id=ident, type=kind)
    room.requests[request_id] = seq
    if len(room.requests) > 120:
        for key, previous in room.requests.items():
            if "ok" in room.commands[previous]:
                del room.commands[previous]
                del room.requests[key]
                break
    return {"seq": seq}


def query_number(query, key):
    value = query.get(key, ["0"])[0]
    require(re.fullmatch(r"[0-9]{1,16}", value), 400, "序号无效。")
    return int(value)


class Handler(BaseHTTPRequestHandler):
    server_version = "Pipo"
    sys_version = ""

    def setup(self):
        super().setup()
        self.connection.settimeout(8)

    def log_message(self, *args):
        pass

    def body(self, limit):
        value = self.headers.get("Content-Length", "")
        if not value and self.command == "POST" and self.headers.get("Transfer-Encoding") is None:
            return b""
        require(re.fullmatch(r"[0-9]{1,9}", value) and int(value) <= limit
                and self.headers.get("Transfer-Encoding") is None, 413, "请求体过大或长度无效。")
        data = self.rfile.read(int(value))
        require(len(data) == int(value), 400, "请求体不完整。")
        return data

    def json_body(self, limit=4096):
        try:
            body = json.loads(self.body(limit) or b"{}")
        except (ValueError, RecursionError):
            raise Problem(400, "请求内容无效。")
        require(isinstance(body, dict), 400, "请求内容无效。")
        return body

    def reply(self, status, data, mime="application/json; charset=utf-8", cookie=None, cache="private, no-store"):
        if not isinstance(data, bytes):
            data = json.dumps(data, separators=(",", ":"), ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", mime)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", cache)
        self.send_header("X-Content-Type-Options", "nosniff")
        if cookie:
            self.send_header("Set-Cookie", cookie)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(data)

    def dispatch(self):
        url = urlsplit(self.path)
        method = self.command
        if url.path == "/listen-live/health" and method in ("GET", "HEAD"):
            return self.reply(200, {"ok": True})
        font = re.fullmatch(r"/listen-live/fonts/(inter-(?:bold|regular|variable)\.woff2)", url.path)
        if font and method in ("GET", "HEAD"):
            try:
                data = (Path(__file__).parent / "fonts" / font[1]).read_bytes()
            except FileNotFoundError:
                raise Problem(404, "字体不存在。")
            return self.reply(200, data, "font/woff2", cache="public, max-age=604800")
        match = re.fullmatch(rf"/listen-live/rooms/({ROOM_RE})/(session|queue(?:/status)?|visual|index\.m3u8|segment/[0-9]{{1,16}}\.aac|chunks/({EPOCH_RE})/([0-9]{{1,16}}))", url.path)
        require(match, 404, "地址不存在。")
        rid, action, epoch, index = match.groups()
        query = parse_qs(url.query, max_num_fields=6)
        token = self.headers.get("Authorization", "").removeprefix("Bearer ")
        cookie = None
        mime = "application/json; charset=utf-8"
        if action == "index.m3u8" or action.startswith("segment/"):
            require(method in ("GET", "HEAD"), 405, "不支持该操作。")
            cookies = SimpleCookie()
            try:
                cookies.load(self.headers.get("Cookie", ""))
            except CookieError:
                pass
            ticket = cookies.get("pipo_listen")
            with LOCK:
                room = ROOMS.get(rid)
                require(ticket and room and room.ticket and ticket.value.isascii()
                        and hmac.compare_digest(ticket.value, room.ticket), 403, "请从已加入的房间收听。")
                token = room.guest
            member(rid, token, True)
            with LOCK:
                if action == "index.m3u8":
                    result, mime = playlist(room), "application/vnd.apple.mpegurl"
                else:
                    seq = int(action[8:-4])
                    result = next((data for n, _, data in room.segments if n == seq), None)
                    require(result is not None, 404, "音频分段已过期。")
                    mime = "audio/aac"
                room.stream_seen = time.monotonic()
        elif action == "session" and method == "POST":
            room, _ = member(rid, token, True)
            self.json_body()
            with LOCK:
                if room.guest != token:
                    room.guest, room.ticket = token, secrets.token_urlsafe(32)
                room.guest_seen = time.monotonic()
                cookie = f"pipo_listen={room.ticket}; Path=/listen-live/rooms/{rid}/; Max-Age=86400; HttpOnly; Secure; SameSite=Strict"
                result = dict(ready=room.ready(), playlist=f"/listen-live/rooms/{rid}/index.m3u8",
                              queueEnabled=time.monotonic() - room.host_seen < 20, visualRev=room.revision)
        elif epoch and method == "PUT":
            room, _ = member(rid, token, False)
            data = self.body(MAX_SEGMENT)
            frames = adts_frames(data)
            with LOCK:
                append_chunk(room, epoch, int(index), data, frames)
                result = room.presence()
        elif action == "queue" and method == "GET":
            after = query_number(query, "after")
            room, _ = member(rid, token, False)
            with LOCK:
                room.host_seen = time.monotonic()
                result = dict(commands=[c for n, c in room.commands.items() if n > after and "ok" not in c], **room.presence())
        elif action == "queue" and method == "POST":
            room, state = member(rid, token, True, catalog=True)
            body = self.json_body()
            with LOCK:
                result = enqueue(room, state, body)
        elif action == "queue" and method == "PUT":
            room, _ = member(rid, token, False)
            body = self.json_body()
            seq, ok, message = body.get("seq"), body.get("ok"), body.get("message", "")
            require(type(seq) is int and type(ok) is bool and isinstance(message, str), 400, "房主确认无效。")
            with LOCK:
                command = room.commands.get(seq)
                require(command is not None, 404, "点歌请求已过期。")
                if "ok" not in command:
                    command.update(ok=ok, message=message[:180])
                result = {"accepted": True}
        elif action == "queue/status" and method == "GET":
            room, _ = member(rid, token, True)
            seq = query_number(query, "seq")
            with LOCK:
                cmd = room.commands.get(seq)
                require(cmd is not None, 404, "点歌请求已过期。")
                result = dict(done="ok" in cmd, ok=cmd.get("ok"), message=cmd.get("message", ""))
        elif action == "visual" and method == "PUT":
            room, _ = member(rid, token, False)
            body = self.json_body(512 * 1024)
            ident = body.get("trackId")
            require(isinstance(ident, str) and 0 < len(ident) <= 180, 400, "歌曲标识无效。")
            require(isinstance(body.get("lyrics", []), list) and isinstance(body.get("colors", {}), dict), 400, "歌词格式无效。")
            visual = {k: body[k] for k in ("trackId", "lyrics", "colors", "album") if k in body}
            with LOCK:
                if room.visual != visual:
                    room.visual = visual
                    room.revision += 1
                result = {"revision": room.revision}
        elif action == "visual" and method == "GET":
            room, _ = member(rid, token, True)
            with LOCK:
                result = dict(revision=room.revision, unchanged=True) if query.get("known") == [str(room.revision)] else dict(room.visual, revision=room.revision)
        else:
            raise Problem(405, "不支持该操作。")
        self.reply(200, result, mime, cookie)

    def handle_one(self):
        try:
            self.dispatch()
        except Problem as error:
            self.reply(error.status, {"error": error.message})
        except (ValueError, UnicodeError, RecursionError):
            self.reply(400, {"error": "请求内容无效。"})
        except (BrokenPipeError, ConnectionResetError, socket.timeout):
            self.close_connection = True

    do_GET = do_HEAD = do_POST = do_PUT = handle_one


class LiveServer(ThreadingHTTPServer):
    daemon_threads = True
    slots = threading.BoundedSemaphore(16)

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

    def service_actions(self):
        with LOCK:
            collect_rooms()


if __name__ == "__main__":
    LiveServer(("127.0.0.1", 8790), Handler).serve_forever()
