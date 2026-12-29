"""Single private listening room. Run behind TLS, or supply PIPO_CERT and PIPO_KEY."""
import gzip
import hashlib
import hmac
import http.client
import ipaddress
import json
import math
import mimetypes
import os
import re
import secrets
import socket
import ssl
import tempfile
import threading
import time
import urllib.parse
from http.cookies import SimpleCookie, CookieError
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

PUBLIC = Path(__file__).resolve().parent / "public"
BASE = os.environ.get("PIPO_ORIGIN", "https://8.166.101.20").rstrip("/")
HOST_HASH = os.environ.get("PIPO_HOST_HASH", "")
LOCK = threading.RLock()
ROOM = None
MAX_BODY = 262144
ROOM_IDLE = 180
INVITE_LIFE = 900
AUDIO_RATE = int(os.environ.get("PIPO_AUDIO_BPS", "73728"))
MEDIA_DOMAINS = ("music.126.net", "music.163.com", "qqmusic.qq.com", "stream.qqmusic.qq.com", "music.tc.qq.com", "qqmusic.tc.qq.com", "kugou.com", "kgimg.com", "kuwo.cn", "kuwo.com.cn")

def now_ms():
    return int(time.time() * 1000)

def token():
    return secrets.token_urlsafe(30)

def same(first, second):
    return isinstance(first, str) and isinstance(second, str) and bool(first and second) and hmac.compare_digest(first.encode(), second.encode())

class Problem(Exception):
    def __init__(self, status, message):
        self.status, self.message = status, message

def fail(code, message):
    raise Problem(code, message)

def text_field(value, limit):
    return value[:limit] if isinstance(value, str) else ""

def number(value, cap):
    return min(cap, max(0, int(value))) if type(value) in (int, float) and math.isfinite(value) else 0

def clean_track(value):
    if not isinstance(value, dict):
        return None
    ident = text_field(value.get("id"), 180)
    if not ident:
        return None
    cover = text_field(value.get("cover"), 2048)
    if not cover.startswith(("https://", "http://")):
        cover = ""
    return dict(id=ident,title=text_field(value.get("title"),300),artist=text_field(value.get("artist"),300),cover=cover)

def clean_tracks(items):
    if not isinstance(items, list):
        return []
    return [t for obj in items[:180] if (t := clean_track(obj))]

def allowed_media(url):
    try:
        u = urllib.parse.urlsplit(url)
        host = (u.hostname or "").lower()
        return (u.scheme in ("https","http") and not u.username and not u.password and
                u.port in (None, 80 if u.scheme == "http" else 443) and
                any(host == d or host.endswith("." + d) for d in MEDIA_DOMAINS))
    except ValueError:
        return False

def live_room(room_id):
    global ROOM
    if ROOM and time.monotonic() - ROOM["lastSeen"] > ROOM_IDLE:
        ROOM = None
    if not ROOM or ROOM["id"] != room_id:
        fail(410, "房间已结束，请让朋友重新开房。")
    return ROOM

def new_room():
    return dict(id=secrets.token_urlsafe(12),hostToken=token(),invite=token(),
                created=time.monotonic(),lastSeen=time.monotonic(),guestToken="",claimedInvite="",claimId="",mediaCookie=token(),mediaKey=token(),
                trackEpoch=0,trackSince=time.monotonic(),uploadFile=None,uploadType="",uploadNeeded=False,track=None,queue=[],lyrics=[],searchResults=[],mediaUrl="",playing=False,positionMs=0,
                durationMs=0,updatedAt=now_ms(),clock=time.monotonic(),ack=0,serial=0,searchSeq=0,catalogRev=1,commands=[])

def role(room, supplied, which):
    if not same(supplied,room[which+"Token"]):
        fail(403, "房间身份无效，请重新邀请。")

def position(room):
    elapsed = (time.monotonic()-room["clock"])*1000 if room["playing"] else 0
    return int(min(room["durationMs"] or 86400000,room["positionMs"]+elapsed))

def put_state(room, body):
    old_catalog = tuple(room[k] for k in ("track","queue","lyrics","mediaUrl"))
    if "track" in body:
        track = clean_track(body["track"])
        if (track or {}).get("id") != (room["track"] or {}).get("id"):
            room.update(trackEpoch=room["trackEpoch"]+1,trackSince=time.monotonic(),uploadFile=None,uploadType="",uploadNeeded=False,mediaUrl="",mediaKey=token(),lyrics=[],positionMs=0,durationMs=0,clock=time.monotonic())
        room["track"] = track
    current_position = position(room)
    if "queue" in body:
        room["queue"] = clean_tracks(body["queue"])
    if "lyrics" in body:
        rows = body["lyrics"] if isinstance(body["lyrics"],list) else []
        room["lyrics"] = sorted((dict(ms=number(row.get("ms"),86400000),text=text_field(row.get("text"),550))
                                  for row in rows[:1200] if isinstance(row,dict)),key=lambda row:row["ms"])
    if "durationMs" in body:
        room["durationMs"] = number(body["durationMs"],86400000)
    room["positionMs"] = number(body["positionMs"],86400000) if "positionMs" in body else current_position
    if "mediaUrl" in body:
        url = text_field(body["mediaUrl"],8192)
        room["mediaUrl"] = url if allowed_media(url) else ""
    if "playing" in body:
        room["playing"] = body["playing"] is True
    if old_catalog != tuple(room[k] for k in ("track","queue","lyrics","mediaUrl")):
        room["catalogRev"] += 1
    room["clock"] = room["lastSeen"] = time.monotonic()
    room["updatedAt"] = now_ms()
    room["ack"] = max(room["ack"], min(room["serial"],number(body.get("ack"),2**53)))
    room["commands"] = [c for c in room["commands"] if c["seq"] > room["ack"]]

def snapshot(room, known):
    keys = ("playing","durationMs","searchSeq","ack","updatedAt","catalogRev")
    if known == str(room["catalogRev"]):
        return dict({k:room[k] for k in keys},positionMs=position(room),serverTime=now_ms(),guestJoined=bool(room["guestToken"]))
    keys += ("track","queue","lyrics","searchResults")
    media = "/api/rooms/{}/audio/{}".format(room["id"],room["mediaKey"]) if room["mediaUrl"] or room["uploadFile"] else ""
    return dict({k:room[k] for k in keys},positionMs=position(room),serverTime=now_ms(),guestJoined=bool(room["guestToken"]),mediaPath=media)

def authorize_browser_audio(handler,room):
    handler.audio_cookie = "pipo_audio={}; Path=/api/rooms/{}/audio/; Max-Age=86400; HttpOnly; SameSite=Strict; Secure".format(room["mediaCookie"],room["id"])

def json_action(handler, path, query, body):
    global ROOM
    auth = handler.headers.get("Authorization","").removeprefix("Bearer ")
    method = handler.command
    if path == "/api/rooms" and method == "POST":
        if not HOST_HASH or not same(hashlib.sha256(auth.encode()).hexdigest(),HOST_HASH):
            fail(401,"开房码不正确。")
        if ROOM and time.monotonic()-ROOM["lastSeen"] <= ROOM_IDLE:
            fail(409,"已有活动房间，请先从原手机结束房间。")
        ROOM = new_room()
        return dict(id=ROOM["id"],hostToken=ROOM["hostToken"],inviteUrl=BASE+"/#join="+ROOM["id"]+"."+ROOM["invite"])
    match = re.fullmatch(r"/api/rooms/([A-Za-z0-9_-]{1,64})(?:/(join|state|commands|search))?",path)
    if not match:
        fail(404,"地址不存在。")
    room = live_room(match[1])
    action = match[2]
    if action == "join" and method == "POST":
        claim = text_field(body.get("claimId"),100)
        claim = claim if re.fullmatch(r"[a-zA-Z0-9_-]{20,100}",claim) else ""
        invite_hash = hashlib.sha256(text_field(body.get("invite"),100).encode()).hexdigest()
        if room["guestToken"]:
            if same(claim,room["claimId"]) and same(invite_hash,room["claimedInvite"]):
                authorize_browser_audio(handler,room)
                return {"guestToken":room["guestToken"]}
            fail(409,"朋友已加入，邀请只能使用一次。")
        if time.monotonic()-room["created"] > INVITE_LIFE or not same(body.get("invite"),room["invite"]):
            fail(403,"邀请已失效，请重新开房。")
        room.update(guestToken=token(),invite="",claimId=claim,claimedInvite=invite_hash)
        authorize_browser_audio(handler,room)
        return {"guestToken":room["guestToken"]}
    if method == "DELETE" and action is None:
        role(room,auth,"host")
        ROOM = None
        return {"closed":True}
    if method == "PUT" and action == "state":
        role(room,auth,"host")
        put_state(room,body)
        return {"ack":room["ack"],"guestJoined":bool(room["guestToken"])}
    if method == "GET" and action == "state":
        is_host = same(auth,room["hostToken"])
        if not is_host:
            role(room,auth,"guest")
            authorize_browser_audio(handler,room)
        state = snapshot(room,query.get("known",[""])[0])
        if is_host:
            state.pop("mediaPath",None)
        return state
    if method == "GET" and action == "commands":
        role(room,auth,"host")
        try:
            after = int(query.get("after",["0"])[0])
        except ValueError:
            fail(400,"序号无效。")
        return {"commands":[c for c in room["commands"] if c["seq"] > after],"guestJoined":bool(room["guestToken"]),
                "uploadTrackId":room["track"]["id"] if room["guestToken"] and room["track"] and not room["uploadFile"] and (room["uploadNeeded"] or (not room["mediaUrl"] and time.monotonic()-room["trackSince"]>4)) else ""}
    if method == "PUT" and action == "search":
        role(room,auth,"host")
        seq = number(body.get("seq"),2**53)
        if room["searchSeq"] <= seq <= room["serial"]:
            room.update(searchSeq=seq,searchResults=clean_tracks(body.get("tracks")),catalogRev=room["catalogRev"]+1)
        return {"ok":True}
    if method == "POST" and action == "commands":
        role(room,auth,"guest")
        if len(room["commands"]) >= 30:
            fail(429,"正在等待房主手机，请稍后。")
        typ = body.get("type")
        cmd = {"type":typ}
        if typ == "select":
            ident = body.get("id")
            if not any(t["id"] == ident for t in room["queue"]+room["searchResults"]+[room["track"] or {"id":None}]) or not ident:
                fail(400,"歌曲已从队列移除，请刷新。")
            cmd["id"] = ident
        elif typ == "search":
            cmd["query"] = text_field(body.get("query"),120).strip()
            if not cmd["query"]:
                fail(400,"请输入歌名或歌手。")
        elif typ == "seek":
            cmd["positionMs"] = number(body.get("positionMs"),86400000)
        elif typ not in ("play","pause"):
            fail(400,"未知操作。")
        room["serial"] += 1
        cmd["seq"] = room["serial"]
        room["commands"].append(cmd)
        return {"seq":room["serial"]}
    fail(405,"不支持该操作。")

# Resolve only approved provider hosts, pin a public address for the actual connection
# (including redirects), and send neither visitor nor Android account credentials.
def open_media(url, method, byte_range):
    for _ in range(4):
        if not allowed_media(url):
            fail(502,"音源地址不可用。")
        u = urllib.parse.urlsplit(url)
        port = u.port or (443 if u.scheme == "https" else 80)
        addresses = socket.getaddrinfo(u.hostname,port,type=socket.SOCK_STREAM)
        public = [a for a in addresses if ipaddress.ip_address(a[4][0]).is_global and not ipaddress.ip_address(a[4][0]).is_multicast]
        if not public or len(public) != len(addresses):
            fail(502,"音源地址不可用。")
        headers = {"Accept-Encoding":"identity","User-Agent":"Mozilla/5.0","Connection":"close"}
        if byte_range:
            headers["Range"] = byte_range
        if u.hostname.endswith(".music.126.net"):
            headers["Referer"] = "https://music.163.com/"
        conn = (http.client.HTTPSConnection if u.scheme == "https" else http.client.HTTPConnection)(u.hostname,port,timeout=8)
        last = None
        for ai in public:
            sock = socket.socket(ai[0],ai[1],ai[2])
            sock.settimeout(8)
            try:
                sock.connect(ai[4])
                conn.sock = ssl.create_default_context().wrap_socket(sock,server_hostname=u.hostname) if u.scheme=="https" else sock
                break
            except OSError as error:
                last = error
                sock.close()
        if not conn.sock:
            raise last or OSError("media connection")
        try:
            conn.request(method,urllib.parse.urlunsplit(("","",u.path or "/",u.query,"")),headers=headers)
            response = conn.getresponse()
            if response.status not in (301,302,303,307,308):
                return conn,response
            url = urllib.parse.urljoin(url,response.getheader("Location",""))
            response.close()
        except BaseException:
            conn.close()
            raise
        conn.close()
    fail(502,"音源重定向过多。")

# Only one room and one guest. Bound aggregate streaming rate across range requests.
UPLOAD_SLOT = threading.BoundedSemaphore(1)
STREAM_SLOTS = threading.BoundedSemaphore(3)
PACE_LOCK = threading.Lock()
NEXT_BYTE = 0.0
PACED_BYTES = 0

# Observe the public interface without touching network qdiscs or RustDesk.
def public_tx_counter():
    try:
        for route in Path("/proc/net/route").read_text().splitlines()[1:]:
            fields = route.split()
            if len(fields)>3 and fields[1]=="00000000" and int(fields[3],16)&1:
                return Path("/sys/class/net")/fields[0]/"statistics/tx_bytes"
    except (OSError, ValueError):
        pass
    return None

TX_COUNTER = public_tx_counter()
LAST_SAMPLE = (0.,0,0)
EFFECTIVE_RATE = AUDIO_RATE

def available_rate():
    global LAST_SAMPLE,EFFECTIVE_RATE
    now=time.monotonic()
    previous,previous_tx,previous_media=LAST_SAMPLE
    if TX_COUNTER and now-previous>=0.8:
        try:
            tx=int(TX_COUNTER.read_text())
            if previous:
                other=max(0,(tx-previous_tx-(PACED_BYTES-previous_media))/(now-previous))
                # At 3 Mbit/s leave ~55 KiB/s of headroom and yield more as other traffic grows.
                EFFECTIVE_RATE=min(AUDIO_RATE,max(2048,int(320000-other)))
            LAST_SAMPLE=(now,tx,PACED_BYTES)
        except (OSError,ValueError):
            EFFECTIVE_RATE=AUDIO_RATE
    return max(1024,EFFECTIVE_RATE)

def pace(size):
    global NEXT_BYTE,PACED_BYTES
    with PACE_LOCK:
        start = max(time.monotonic(),NEXT_BYTE)
        NEXT_BYTE = start + size / available_rate()
        PACED_BYTES += size
    delay = start-time.monotonic()
    if delay > 0:
        time.sleep(delay)

class Handler(BaseHTTPRequestHandler):
    server_version = "Pipo"
    sys_version = ""
    # Default HTTP/1.0 ends upstream streams that omit a content length.
    def setup(self):
        super().setup()
        self.connection.settimeout(12)
        try:
            self.connection.setsockopt(socket.IPPROTO_IP,socket.IP_TOS,0x20)
        except OSError:
            pass

    def log_message(self, fmt, *args):
        # Invite/stream query tokens must never enter access logs.
        pass

    def base_headers(self):
        self.send_header("X-Content-Type-Options","nosniff")
        self.send_header("Cache-Control","no-store")
        self.send_header("Referrer-Policy","no-referrer")
        self.send_header("X-Frame-Options","DENY")
        self.send_header("Content-Security-Policy","default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src https: data: 'self'; media-src 'self' blob: data:; connect-src 'self'; frame-ancestors 'none'; object-src 'none'; base-uri 'none'")

    def reply(self, status, data, mime="application/json; charset=utf-8"):
        if isinstance(data,bytes):
            raw = data
        else:
            raw = json.dumps(data,ensure_ascii=False,separators=(",",":"),allow_nan=False).encode()
        compress = len(raw)>1024 and "gzip" in self.headers.get("Accept-Encoding","") and not mime.startswith("audio/")
        if compress:
            raw=gzip.compress(raw,compresslevel=2,mtime=0)
        self.send_response(status)
        self.base_headers()
        self.send_header("Content-Type",mime)
        if getattr(self,"audio_cookie",None):
            self.send_header("Set-Cookie",self.audio_cookie)
        if compress:
            self.send_header("Content-Encoding","gzip")
            self.send_header("Vary","Accept-Encoding")
        self.send_header("Content-Length",str(len(raw)))
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(raw)

    def upload(self, room_id, track):
        def check_current():
            room = live_room(room_id)
            role(room,self.headers.get("Authorization","").removeprefix("Bearer "),"host")
            if not track or not room["track"] or room["track"]["id"] != track:
                fail(409,"房间已切歌。")
            return room
        with LOCK:
            generation = check_current()["trackEpoch"]
        if not UPLOAD_SLOT.acquire(blocking=False):
            fail(429,"另一首歌仍在传输。")
        tmp = None
        try:
            limit = 32 * 1024 * 1024
            chunked = self.headers.get("Transfer-Encoding","").lower()=="chunked"
            if chunked and self.headers.get("Content-Length"):
                fail(400,"音频请求无效。")
            try:
                remaining = None if chunked else int(self.headers.get("Content-Length","0"))
            except ValueError:
                fail(400,"音频长度无效。")
            if remaining is not None and not 0 < remaining <= limit:
                fail(413,"单曲超过房间传输上限或文件为空。")
            tmp = tempfile.TemporaryFile()
            total = 0
            started = time.monotonic()
            deadline = started+360
            while True:
                if chunked:
                    line = self.rfile.readline(64)
                    token_size = line.strip().split(b";",1)[0]
                    if not re.fullmatch(b"[A-Fa-f0-9]{1,10}",token_size):
                        fail(400,"音频传输中断。")
                    remaining = int(token_size,16)
                if not remaining:
                    break
                if total + remaining > limit:
                    fail(413,"单曲超过房间传输上限。")
                while remaining:
                    if time.monotonic()>deadline:
                        fail(408,"音频传输超时。")
                    with LOCK:
                        current = check_current()
                        if current["trackEpoch"] != generation:
                            fail(409,"房间已切歌。")
                    buf = self.rfile.read(min(65536,remaining))
                    if not buf:
                        fail(400,"音频传输中断。")
                    total += len(buf)
                    remaining -= len(buf)
                    tmp.write(buf)
                    delay = started + total / (224 * 1024) - time.monotonic()
                    if delay > 0:
                        time.sleep(delay)
                if not chunked:
                    break
                if self.rfile.read(2) != bytes([13,10]):
                    fail(400,"音频传输中断。")
            if not total:
                fail(400,"音频为空。")
            mime = self.headers.get_content_type()
            tmp.seek(0)
            header = tmp.read(16)
            if header[4:8] == b"ftyp":
                mime="audio/mp4"
            elif header.startswith(b"fLaC"):
                mime="audio/flac"
            elif header.startswith(b"OggS"):
                mime="audio/ogg"
            elif header.startswith(b"RIFF") and header[8:12] == b"WAVE":
                mime="audio/wav"
            elif header.startswith(b"ID3") or (len(header)>1 and header[0]==255 and header[1]&224==224):
                mime = "audio/aac" if header[:2] in (bytes([255,241]),bytes([255,249])) else "audio/mpeg"
            elif mime not in {"audio/mpeg","audio/aac","audio/mp4","audio/flac","audio/ogg","audio/wav"}:
                fail(415,"此音频格式暂不可分享。")
            with LOCK:
                room = check_current()
                if room["trackEpoch"] != generation:
                    fail(409,"房间已切歌。")
                room.update(uploadFile=tmp,uploadType=mime,uploadNeeded=False,mediaKey=token(),catalogRev=room["catalogRev"]+1)
                tmp = None
            self.reply(200,{"ok":True})
        finally:
            if tmp is not None:
                tmp.close()
            UPLOAD_SLOT.release()

    def local_media(self,room,key,f,mime,byte_range):
        size = os.fstat(f.fileno()).st_size
        start,end = 0,size-1
        if byte_range:
            first,last = byte_range[6:].split("-")
            if first:
                start = int(first)
                if last:
                    end = min(end,int(last))
            else:
                start = max(0,size-int(last))
            if start > end:
                self.send_response(416)
                self.base_headers()
                self.send_header("Content-Range",f"bytes */{size}")
                self.send_header("Content-Length","0")
                self.end_headers()
                return
        self.send_response(206 if byte_range else 200)
        self.base_headers()
        self.send_header("Content-Type",mime)
        self.send_header("Accept-Ranges","bytes")
        self.send_header("Content-Length",str(end-start+1))
        if byte_range:
            self.send_header("Content-Range",f"bytes {start}-{end}/{size}")
        self.end_headers()
        if self.command == "GET":
            while start<=end:
                with LOCK:
                    if ROOM is not room or room["mediaKey"] != key or time.monotonic()-room["lastSeen"] > ROOM_IDLE:
                        break
                buf=os.pread(f.fileno(),min(8192,end-start+1),start)
                if not buf:
                    break
                pace(len(buf))
                self.wfile.write(buf)
                start+=len(buf)

    def relay(self,room_id,key):
        with LOCK:
            room = live_room(room_id)
            cookies = SimpleCookie()
            try:
                cookies.load(self.headers.get("Cookie",""))
            except CookieError:
                pass
            identity = cookies.get("pipo_audio")
            if not identity or not same(identity.value,room["mediaCookie"]):
                fail(403,"请从已加入的房间收听。")
            if not room["guestToken"] or not same(key,room["mediaKey"]) or not (room["mediaUrl"] or room["uploadFile"]):
                fail(403,"此歌曲的收听链接已失效。")
            url = room["mediaUrl"]
            uploaded,mime = room["uploadFile"],room["uploadType"]
        byte_range = self.headers.get("Range","")
        if byte_range and not re.fullmatch(r"bytes=(?:[0-9]{1,18}-[0-9]{0,18}|-[0-9]{1,18})",byte_range):
            fail(416,"播放范围无效。")
        if not STREAM_SLOTS.acquire(blocking=False):
            fail(429,"上一段音频仍在切换，请稍后。")
        conn = response = None
        try:
            if uploaded is not None:
                return self.local_media(room,key,uploaded,mime,byte_range)
            try:
                conn,response = open_media(url,self.command,byte_range)
            except (OSError,http.client.HTTPException,Problem):
                with LOCK:
                    if room["mediaKey"] == key:
                        room["uploadNeeded"]=True
                fail(502,"正在等待房主手机提供音频。")
            if byte_range and (response.status in (200,416) or
                               response.status==206 and not response.getheader("Content-Range")):
                with LOCK:
                    if room["mediaKey"] == key:
                        room["uploadNeeded"]=True
                fail(503,"音源不支持分段读取，正在等待手机补传。")
            if response.status not in (200,206):
                with LOCK:
                    if room["mediaKey"] == key:
                        room["uploadNeeded"]=True
                fail(502,"当前音源无法在房间播放，请切换歌曲。")
            content_type = (response.getheader("Content-Type") or "application/octet-stream").split(";")[0].lower()
            if not (content_type.startswith("audio/") or content_type in {"application/octet-stream","binary/octet-stream","application/ogg","video/mp4"}):
                with LOCK:
                    if room["mediaKey"] == key:
                        room["uploadNeeded"]=True
                fail(502,"当前音源返回的内容无法播放。")
            if content_type in {"application/octet-stream","binary/octet-stream"}:
                ext = urllib.parse.urlsplit(url).path.lower().split(".")[-1]
                content_type = {"mp3":"audio/mpeg","m4a":"audio/mp4","flac":"audio/flac","ogg":"audio/ogg","aac":"audio/aac"}.get(ext,content_type)
            self.send_response(response.status)
            self.base_headers()
            self.send_header("Content-Type",content_type)
            for h in ("Content-Length","Content-Range","Accept-Ranges"):
                value = response.getheader(h)
                if value and not any(ord(c)<32 for c in value):
                    self.send_header(h,value)
            self.end_headers()
            if self.command == "GET":
                try:
                    while True:
                        chunk = response.read(8192)
                        if not chunk:
                            break
                        with LOCK:
                            if ROOM is not room or room["mediaKey"] != key or time.monotonic()-room["lastSeen"]>ROOM_IDLE:
                                break
                        pace(len(chunk))
                        self.wfile.write(chunk)
                except (OSError,http.client.HTTPException):
                    self.close_connection = True
        finally:
            if response is not None:
                response.close()
            if conn is not None:
                conn.close()
            STREAM_SLOTS.release()

    def handle_api(self):
        u = urllib.parse.urlsplit(self.path)
        if u.path == "/health" and self.command in ("HEAD","GET"):
            return self.reply(200,{"status":"ok"})
        static = {"/":"index.html","/app.js":"app.js","/style.css":"style.css"}
        if u.path in static and self.command in ("HEAD","GET"):
            filename = static[u.path]
            return self.reply(200,(PUBLIC/filename).read_bytes(),mimetypes.guess_type(filename)[0]+"; charset=utf-8")
        if self.command in ("HEAD","GET"):
            media = re.fullmatch(r"/api/rooms/([\w-]{1,64})/audio/([\w-]{1,90})",u.path,flags=re.ASCII)
            if media:
                return self.relay(media[1],media[2])
        origin = self.headers.get("Origin")
        if origin and origin != BASE:
            fail(403,"请通过邀请页进入。")
        upload = re.fullmatch(r"/api/rooms/([A-Za-z0-9_-]{1,64})/audio-upload",u.path)
        if self.command=="PUT" and upload:
            return self.upload(upload[1],urllib.parse.parse_qs(u.query).get("track",[""])[0])
        body = {}
        if self.command in ("POST","PUT","DELETE"):
            try:
                size = int(self.headers.get("Content-Length","0"))
            except ValueError:
                fail(400,"请求无效。")
            if size < 0 or size > MAX_BODY:
                fail(413,"数据过大。")
            if size:
                try:
                    body = json.loads(self.rfile.read(size))
                except (UnicodeError,ValueError,RecursionError):
                    fail(400,"请求内容无效。")
                if not isinstance(body,dict):
                    fail(400,"请求内容无效。")
        with LOCK:
            result = json_action(self,u.path,urllib.parse.parse_qs(u.query),body)
        self.reply(200,result)

    def dispatch(self):
        try:
            self.handle_api()
        except Problem as e:
            self.reply(e.status,{"error":e.message})
        except (BrokenPipeError,ConnectionResetError,TimeoutError):
            self.close_connection = True
        except (OSError,http.client.HTTPException,ValueError):
            self.reply(502,{"error":"音源或网络暂时不可用。"})

    do_GET = do_HEAD = do_POST = do_PUT = do_DELETE = dispatch

class RoomServer(ThreadingHTTPServer):
    daemon_threads = True
    slots = threading.BoundedSemaphore(24)
    def service_actions(self):
        global ROOM
        with LOCK:
            if ROOM and time.monotonic()-ROOM["lastSeen"]>ROOM_IDLE:
                ROOM=None

    def process_request(self,request,client_address):
        if not self.slots.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try:
            super().process_request(request,client_address)
        except BaseException:
            self.slots.release()
            raise

    def process_request_thread(self,request,client_address):
        try:
            # Perform TLS handshake inside this bounded worker, never in accept().
            if self.tls is not None:
                request.settimeout(8)
                request=self.tls.wrap_socket(request,server_side=True)
            super().process_request_thread(request,client_address)
        except OSError:
            self.shutdown_request(request)
        finally:
            self.slots.release()

def main():
    if not re.fullmatch("[0-9a-f]{64}",HOST_HASH):
        raise SystemExit("Missing PIPO_HOST_HASH")
    bind = os.environ.get("PIPO_BIND","127.0.0.1")
    cert,key = os.environ.get("PIPO_CERT"),os.environ.get("PIPO_KEY")
    if not (cert and key) and not ipaddress.ip_address(bind).is_loopback:
        raise SystemExit("Public listeners require TLS")
    with RoomServer((bind,int(os.environ.get("PIPO_PORT","8789"))),Handler) as server:
        server.tls = None
        if cert and key:
            server.tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            server.tls.minimum_version = ssl.TLSVersion.TLSv1_2
            server.tls.load_cert_chain(cert,key)
        server.serve_forever()

if __name__ == "__main__":
    main()
