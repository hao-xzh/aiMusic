"""Public, anonymous catalogue lookup for the private server playback room."""
import concurrent.futures
import html
import itertools
import json
import re
import threading
import time
import unicodedata
import urllib.error
import urllib.parse
import urllib.request
import uuid
from collections import OrderedDict
from http.client import HTTPException

NETEASE = "https://interface.music.163.com"
NETEASE_WEB = "https://music.163.com"
QQ_WEB = "https://y.qq.com"
QQ_PUBLIC = "https://c.y.qq.com"
QQ_RPC = "https://u.y.qq.com/cgi-bin/musicu.fcg"
NETEASE_MEDIA = ("music.126.net", "music.163.com")
QQ_MEDIA = ("qqmusic.qq.com", "music.tc.qq.com", "qqmusic.tc.qq.com")
COVER_DOMAINS = NETEASE_MEDIA + ("gtimg.cn", "gtimg.com", "kgimg.com", "kuwo.cn")
CREDENTIAL_KEYS = {
    "cookie", "authorization", "access_token", "accesstoken", "refresh_token",
    "token", "session", "sessionid", "session_id", "music_u", "music_a",
    "qqmusic_key", "musickey", "qm_keyst", "skey", "csrf", "__csrf",
}
TIMEOUT = 4
TRACK_LIMIT_MS = 6 * 60 * 60 * 1000
MAX_RESPONSE = 2 * 1024 * 1024
MAX_SEEDED_TRACKS = 3500  # The room's 3,000 shared library entries plus its queue and source metadata.
LRC_TIMESTAMP = re.compile(r"\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\]")
YRC_LINE = re.compile(r"^\[(\d{1,9}),(\d{1,9})\](.*)$")
YRC_WORD = re.compile(r"\((\d{1,9}),(\d{1,9}),-?\d{1,4}\)")
CACHE = OrderedDict()
CACHE_LOCK = threading.Lock()


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


HTTP = urllib.request.build_opener(NoRedirect)


def json_get(url, params, referer):
    request = urllib.request.Request(
        url + "?" + urllib.parse.urlencode(params),
        headers={"Referer": referer, "User-Agent": "Mozilla/5.0"},
    )
    try:
        with HTTP.open(request, timeout=TIMEOUT) as response:
            raw = response.read(MAX_RESPONSE + 1)
        if len(raw) <= MAX_RESPONSE:
            value = json.loads(raw.decode("utf-8-sig"))
            return value if isinstance(value, dict) else {}
    except urllib.error.HTTPError as error:
        error.close()
    except (OSError, ValueError, HTTPException):
        pass
    return {}


def trusted_url(value, domains, *, cover=False):
    if not isinstance(value, str) or not value or len(value) > 8192:
        return ""
    try:
        parsed = urllib.parse.urlsplit("https:" + value if value.startswith("//") else value)
        host = parsed.hostname or ""
        if (parsed.scheme not in ("http", "https") or parsed.port not in (None, 80 if parsed.scheme == "http" else 443)
                or parsed.username or parsed.password or parsed.fragment
                or not any(host == domain or host.endswith("." + domain) for domain in domains)):
            return ""
        if not cover:
            params = urllib.parse.parse_qs(parsed.query, keep_blank_values=True, max_num_fields=64)
            if any(key.lower() in CREDENTIAL_KEYS or (key.lower() == "uin" and not set(values) <= {"", "0"})
                   for key, values in params.items()):
                return ""
        return urllib.parse.urlunsplit(("https", host, parsed.path, "" if cover else parsed.query, ""))
    except ValueError:
        return ""


def full_audio(url, expected_sizes):
    """Compare the CDN length to the provider's full file sizes, not its preview URL flags."""
    if not url or not expected_sizes:
        return False
    request = urllib.request.Request(url, headers={"Range": "bytes=0-511", "User-Agent": "Mozilla/5.0"})
    try:
        with HTTP.open(request, timeout=TIMEOUT) as response:
            content_range = re.fullmatch(r"bytes 0-511/([0-9]{1,12})", response.headers.get("Content-Range", ""))
            if response.status != 206 or not content_range or int(content_range[1]) not in expected_sizes:
                return False
            if not response.headers.get_content_type().startswith("audio/"):
                return False
            sample = response.read(512)
            return len(sample) == 512 and (
                sample.startswith(b"ID3") or sample[4:8] == b"ftyp" or sample[:2] in (b"\xff\xfb", b"\xff\xf3", b"\xff\xf2")
            )
    except urllib.error.HTTPError as error:
        error.close()
    except (OSError, HTTPException):
        pass
    return False


def text(value):
    return html.unescape(value).strip()[:300] if isinstance(value, str) else ""


def bounded_ms(value):
    return min(value, TRACK_LIMIT_MS) if type(value) is int and value > 0 else 0


def track(ident, title, artist, album, cover, duration_ms, provider):
    if not isinstance(ident, str) or not 0 < len(ident) <= 180 or not text(title):
        return None
    return dict(id=ident, title=text(title), artist=text(artist), album=text(album),
                cover=trusted_url(cover, COVER_DOMAINS, cover=True), durationMs=bounded_ms(duration_ms),
                provider=provider)


def artist_names(rows, separator):
    return separator.join(row["name"] for row in rows if isinstance(row, dict) and isinstance(row.get("name"), str))


def netease_track(row):
    album = row.get("al") or {}
    if type(row.get("id")) is not int or row["id"] <= 0:
        return None
    return track(str(row["id"]), row.get("name"), artist_names(row.get("ar") or [], ", "), album.get("name"),
                 album.get("picUrl"), row.get("dt"), "netease")


def qq_track(mid, title, singers, album, cover_mid, duration):
    if not isinstance(mid, str) or not re.fullmatch(r"[A-Za-z0-9]{8,32}", mid):
        return None
    cover = ""
    if isinstance(cover_mid, str) and re.fullmatch(r"[A-Za-z0-9_]{8,32}", cover_mid):
        cover = "https://y.gtimg.cn/music/photo_new/T002R300x300M000" + cover_mid + ".jpg"
    return track("qq:" + mid, title, artist_names(singers or [], "/"), album, cover,
                 duration * 1000 if type(duration) is int else 0, "qq")


def search_netease(query, limit):
    data = json_get(NETEASE + "/api/cloudsearch/pc", dict(s=query, type=1, limit=limit, offset=0), NETEASE_WEB + "/")
    if data.get("code") != 200:
        return []
    rows = (data.get("result") or {}).get("songs") or []
    return [netease_track(row) for row in rows[:limit] if isinstance(row, dict)]


def search_qq(query, limit):
    data = json_get(QQ_PUBLIC + "/soso/fcgi-bin/client_search_cp",
                    dict(w=query, format="json", n=limit, p=1), QQ_WEB + "/")
    if data.get("code") != 0:
        return []
    rows = (((data.get("data") or {}).get("song") or {}).get("list") or [])
    return [qq_track(row.get("songmid"), row.get("songname"), row.get("singer"),
                     row.get("albumname"), row.get("albummid"), row.get("interval"))
            for row in rows[:limit] if isinstance(row, dict)]


def provider_id(ident):
    if ident.startswith("qq:"):
        return "qq"
    return "netease" if ident.isascii() and ident.isdecimal() else ""


def search_key(value):
    return " ".join(unicodedata.normalize("NFKC", value).casefold().split())


def search(query, *, seeded=(), limit=24):
    """Merge public platforms with the authorized host's own room seeds, without source URLs."""
    query = query.strip()[:120]
    if not query:
        return []
    limit = min(max(limit, 1), 48)
    keywords = search_key(query).split()
    matches = {}
    for row in itertools.islice(seeded, MAX_SEEDED_TRACKS):
        if not isinstance(row, dict) or not isinstance(row.get("id"), str):
            continue
        searchable = search_key(" ".join(text(row.get(key)) for key in ("title", "artist", "album")))
        if not all(word in searchable for word in keywords):
            continue
        provider = row.get("provider")
        if provider not in ("netease_cloud", "netease", "qq"):
            provider = provider_id(row["id"])
        item = track(row["id"], row.get("title"), row.get("artist"), row.get("album"),
                     row.get("cover"), row.get("durationMs"), provider)
        if item and (item["id"] not in matches or provider == "netease_cloud"):
            matches[item["id"]] = item
    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
        netease = pool.submit(search_netease, query, limit)
        qq = pool.submit(search_qq, query, limit)
        paired = itertools.zip_longest(netease.result(), qq.result())
        combined = itertools.chain(matches.values(), itertools.chain.from_iterable(paired))
        result = {}
        for item in combined:
            if item:
                result.setdefault(item["id"], item)
                if len(result) >= limit:
                    break
    return list(result.values())


def parse_lrc(value):
    lines = {}
    if not isinstance(value, str):
        return lines
    value = html.unescape(value)
    offset = re.search(r"(?im)^\[offset:([+-]?\d{1,7})\]", value)
    shift = int(offset[1]) if offset else 0
    for raw in value.splitlines()[:2400]:
        stamps = list(LRC_TIMESTAMP.finditer(raw))
        lyric = raw[stamps[-1].end():].strip()[:550] if stamps else ""
        if not lyric:
            continue
        for stamp in stamps:
            ms = int(stamp[1]) * 60_000 + int(stamp[2]) * 1000 + int((stamp[3] or "0").ljust(3, "0")) + shift
            if 0 <= ms <= TRACK_LIMIT_MS:
                lines.setdefault(ms, lyric)
    return lines


def parse_yrc(value):
    lines = {}
    if not isinstance(value, str):
        return lines
    for raw in value.splitlines()[:1200]:
        line = YRC_LINE.match(raw)
        if not line:
            continue
        ms = bounded_ms(int(line[1]))
        body = line[3]
        marks = list(YRC_WORD.finditer(body))
        words = []
        for index, word in enumerate(marks[:180]):
            start, duration = int(word[1]), int(word[2])
            stop = marks[index + 1].start() if index + 1 < len(marks) else len(body)
            sung = html.unescape(body[word.end():stop])[:80]
            if sung and ms <= start < start + duration <= TRACK_LIMIT_MS:
                words.append(dict(ms=start, endMs=start + duration, text=sung))
        if words:
            lines[ms] = dict(ms=ms, text="".join(word["text"] for word in words).strip()[:550], words=words)
    return lines


def timed_lyrics(primary, translation, word_timing=None):
    translated = parse_lrc(translation)
    lines = parse_yrc(word_timing)
    if not lines:
        lines = {ms: dict(ms=ms, text=line) for ms, line in parse_lrc(primary).items()}
    result = []
    for ms in sorted(lines)[:1200]:
        row = lines[ms]
        if ms in translated:
            row["translation"] = translated[ms]
        result.append(row)
    return result


def resolve_netease(ident):
    number = int(ident)
    details = json_get(NETEASE + "/api/v3/song/detail",
                       dict(c=json.dumps([dict(id=number)]), ids=json.dumps([number])), NETEASE_WEB + "/")
    row = next((item for item in details.get("songs", []) if isinstance(item, dict) and item.get("id") == number), None)
    if not row or not (metadata := netease_track(row)) or not metadata["durationMs"]:
        return None
    rights = next((entry for entry in details.get("privileges", []) if isinstance(entry, dict)
                   and entry.get("id") == number), {})
    if rights.get("st") != 0 or row.get("fee") not in (0, 8):
        return None
    standard = (row.get("l") or {}).get("size")
    if type(standard) is not int or standard <= 512:
        return None
    resolved = json_get(NETEASE + "/api/song/enhance/player/url/v1",
                        dict(ids=json.dumps([number]), level="standard", encodeType="mp3"), NETEASE_WEB + "/")
    audio = next((item for item in resolved.get("data", []) if isinstance(item, dict) and item.get("id") == number), {})
    media = ""
    if (audio.get("code") == 200 and audio.get("freeTrialInfo") is None
            and type(audio.get("time")) is int and abs(audio["time"] - metadata["durationMs"]) <= 2500
            and audio.get("size") == standard):
        media = trusted_url(audio.get("url"), NETEASE_MEDIA)
    if not media:
        # The provider's public player can directly authorize its standard MP3 by redirect.
        public_player = NETEASE_WEB + "/song/media/outer/url?" + urllib.parse.urlencode({"id": ident + ".mp3"})
        request = urllib.request.Request(public_player, headers={"Referer": NETEASE_WEB + "/", "User-Agent": "Mozilla/5.0"})
        try:
            with HTTP.open(request, timeout=TIMEOUT):
                pass
        except urllib.error.HTTPError as error:
            if error.code in (301, 302, 303, 307, 308):
                media = trusted_url(error.headers.get("Location"), NETEASE_MEDIA)
            error.close()
        except (OSError, HTTPException):
            pass
    if not full_audio(media, {standard}):
        return None
    lyric = json_get(NETEASE_WEB + "/api/song/lyric", dict(id=number, lv=-1, kv=-1, tv=-1, yv=-1), NETEASE_WEB + "/")
    metadata.update(mediaUrl=media, lyrics=timed_lyrics((lyric.get("lrc") or {}).get("lyric"),
                    (lyric.get("tlyric") or {}).get("lyric"), (lyric.get("yrc") or {}).get("lyric")))
    return metadata


def resolve_qq(mid):
    details = json_get(QQ_PUBLIC + "/v8/fcg-bin/fcg_play_single_song.fcg",
                       dict(songmid=mid, format="json"), QQ_WEB + "/")
    row = next((item for item in details.get("data", []) if isinstance(item, dict) and item.get("mid") == mid), None)
    if not row:
        return None
    album = row.get("album") or {}
    metadata = qq_track(mid, row.get("name"), row.get("singer"), album.get("name"), album.get("mid") or album.get("pmid"),
                        row.get("interval"))
    if not metadata or not metadata["durationMs"]:
        return None
    details_file = row.get("file") or {}
    expected = {size for level in ("size_96aac", "size_128mp3")
                if type(size := details_file.get(level)) is int and size > 512}
    expected.discard(details_file.get("size_try"))
    if not expected:
        return None
    comm = dict(uin="0", format="json", ct=24, cv=0, platform="yqq.json", needNewCode=1)
    params = dict(guid=str(uuid.uuid4().int % 10**10).zfill(10), songmid=[mid], songtype=[row.get("type", 0)],
                  uin="0", loginflag=0, platform="20")
    args = dict(comm=comm, req_0=dict(module="vkey.GetVkeyServer", method="CgiGetVkey", param=params))
    response = json_get(QQ_RPC, dict(format="json", data=json.dumps(args, separators=(",", ":"))), QQ_WEB + "/")
    block = response.get("req_0") or {}
    data = block.get("data") or {}
    if response.get("code") != 0 or block.get("code") != 0:
        return None
    for item in data.get("midurlinfo", []):
        if item.get("songmid") == mid and item.get("result") == 0 and isinstance(item.get("purl"), str):
            purl = item["purl"]
            break
    else:
        return None
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]+\.(?:m4a|mp3)\?[^\s#]+", purl):
        return None
    media = next((valid for base in data.get("sip", []) if isinstance(base, str)
                  and (valid := trusted_url(base.rstrip("/") + "/" + purl, QQ_MEDIA))), "")
    if not full_audio(media, expected):
        return None
    lyric = json_get(QQ_PUBLIC + "/lyric/fcgi-bin/fcg_query_lyric_new.fcg",
                     dict(songmid=mid, format="json", nobase64=1, g_tk=5381, loginUin=0, hostUin=0,
                          platform="yqq.json", needNewCode=0), QQ_WEB + "/portal/player.html")
    metadata.update(mediaUrl=media, lyrics=timed_lyrics(lyric.get("lyric"), lyric.get("trans")))
    return metadata


def resolve(ident, *, provider=None):
    """Resolve only a complete public track; host-supplied sources stay scoped to the room."""
    if not isinstance(ident, str) or not 0 < len(ident) <= 180 or provider == "netease_cloud":
        return None
    now = time.monotonic()
    with CACHE_LOCK:
        cached = CACHE.get(ident)
        if cached and cached[0] > now:
            CACHE.move_to_end(ident)
            return cached[1]
    result = None
    if re.fullmatch(r"[1-9][0-9]{0,18}", ident):
        result = resolve_netease(ident)
    elif re.fullmatch(r"qq:[A-Za-z0-9]{8,32}", ident):
        result = resolve_qq(ident[3:])
    with CACHE_LOCK:
        CACHE[ident] = (time.monotonic() + (90 if result else 12), result)
        CACHE.move_to_end(ident)
        if len(CACHE) > 120:
            CACHE.popitem(last=False)
    return result
