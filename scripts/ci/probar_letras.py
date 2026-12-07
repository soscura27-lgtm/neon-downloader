#!/usr/bin/env python3
"""Comprueba que la búsqueda de letras de la app sigue funcionando con vídeos reales.

Repite, paso a paso, lo que hace app/src/main/java/com/deniscerri/ytdl/ui/lyrics/LyricsFinder.kt:
  1. qué canción es: YouTube Music (nombre real si el vídeo es una canción oficial) y la página del vídeo en YouTube
     (su sección "Música", que es la canción que YouTube reconoció por cómo suena, y los artistas del vídeo);
  2. con esos nombres, todas las fuentes a la vez: la letra de YouTube Music del propio vídeo, la de la canción buscada
     en YouTube Music, LRCLIB, NetEase, la descripción del vídeo y lyrics.ovh;
  3. qué letra enseñaría la app (la primera con tiempos que valgan, por orden de preferencia; si no, la mejor sin
     tiempos) y cuánto tardaría.
También prueba "Buscar otra letra" (las tres fuentes a la vez) y, con yt-dlp, "Sacar la letra del vídeo".

Termina con error si alguna fuente dejó de responder o cambió de formato, o si se encuentran pocas letras. No compila
nada. Lo usa .github/workflows/probar-letras.yml.

Uso: python3 scripts/ci/probar_letras.py [idDeVideo ...]
"""
import json
import shutil
import subprocess
import sys
import threading
import time
import unicodedata
import urllib.error
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor

import regex as re  # como las expresiones de Kotlin: \p{L}, \p{So}...

# Vídeos de prueba: vídeos con letra subidos por otros, covers, directos y videoclips oficiales
VIDEOS = [
    "gm3-m2CFVWM", "4X4uckVyk9o", "6qw9NX8x90E", "SusylI-b7yo",  # vídeos con letra
    "kF4p5U3LySE", "owoBbD44kvg",  # covers
    "5R1RGl4WQP8", "U3JMbM8fZgw",  # directos
    "kJQP7kiw5Fk", "dQw4w9WgXcQ", "5zLnaNY58j8",  # videoclips oficiales y otros
]

HL, GL = "es", "MX"
BROWSER_AGENT = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
                 "Chrome/131.0.0.0 Safari/537.36")
YTM_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:133.0) Gecko/20100101 Firefox/133.0"
YTM_API = "https://music.youtube.com/youtubei/v1/"
YTM_ORIGIN = "https://music.youtube.com"
ANDROID_VERSION = "7.21.50"
SONGS_FILTER = "EgWKAQIIAWoMEA4QChADEAQQCRAF"
YT_NEXT = "https://www.youtube.com/youtubei/v1/next?prettyPrint=false"
LRCLIB = "https://lrclib.net/api/"
LRCLIB_AGENT = "YTDLnis (https://github.com/deniscerri/ytdlnis)"
NETEASE = "https://music.163.com/api/"
OVH = "https://api.lyrics.ovh/v1/"

# como en LyricsFinder.kt
SYNC_TOLERANCE_SEC = 3
SOURCES_TIMEOUT_S = 14
MAX_QUERIES = 2
MAX_YTM_TRACKS = 3
MAX_RECOGNIZED = 2
OPTIONAL = {"lyrics.ovh"}
RANKS = {"YTM vídeo": 0, "YTM búsqueda": 1, "LRCLIB": 2, "NetEase": 3, "descripción": 4, "lyrics.ovh": 5}

visitor_data = None
lock = threading.Lock()
calls = {}  # fuente -> [peticiones, fallos, último error]
problemas = []


class HttpError(Exception):
    pass


def count(source, error=None):
    with lock:
        entry = calls.setdefault(source, [0, 0, ""])
        entry[0] += 1
        if error is not None:
            entry[1] += 1
            entry[2] = str(error)[:200]


def http(source, url, data=None, headers=None, timeout=15, none_codes=(404,)):
    """El texto de la respuesta; None si responde con uno de [none_codes]; HttpError si no se pudo preguntar."""
    h = {"User-Agent": BROWSER_AGENT}
    h.update(headers or {})
    body = None
    if data is not None:
        body = json.dumps(data).encode()
        h["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=body, headers=h)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            text = r.read().decode("utf-8", "replace")
        count(source)
        return text
    except urllib.error.HTTPError as e:
        if e.code in none_codes:
            count(source)
            return None
        count(source, f"HTTP {e.code}")
        raise HttpError(f"{source}: HTTP {e.code}") from e
    except Exception as e:  # noqa: BLE001 - se cuenta como fallo de la fuente
        count(source, repr(e))
        raise HttpError(f"{source}: {e!r}") from e


def obj(d, *keys):
    for k in keys:
        if not isinstance(d, dict):
            return None
        d = d.get(k)
    return d


def runs_text(d, key):
    f = (d or {}).get(key) or {}
    if not isinstance(f, dict):
        return ""
    r = f.get("runs")
    if r is None:
        return f.get("simpleText", "")
    return "".join(x.get("text", "") for x in r)


def parse_duration(text):
    try:
        parts = [int(p.strip()) for p in text.strip().split(":")]
    except ValueError:
        return 0
    if not parts or len(parts) > 3:
        return 0
    total = 0
    for p in parts:
        total = total * 60 + p
    return total


def lines_of(text):
    """Como lines() de Kotlin."""
    return text.replace("\r\n", "\n").replace("\r", "\n").split("\n")


# ---------------------------------------------------------------------------------------------------------------
# YouTube Music (YoutubeMusicLyrics.kt)
# ---------------------------------------------------------------------------------------------------------------

SEPARATORS = {"&", ",", "y", "and", "x", "·"}
TIME = re.compile(r"^\d{1,2}(:\d{2}){1,2}$")
SONG_TYPES = {"MUSIC_VIDEO_TYPE_ATV", "MUSIC_VIDEO_TYPE_OMV", "MUSIC_VIDEO_TYPE_OFFICIAL_SOURCE_MUSIC"}
START_KEYS = ["startTimeMilliseconds", "startTimeMs", "startMs", "startTimeMillis"]
TEXT_KEYS = ["lyricLine", "text", "line", "lyric"]


def ytm_web_version():
    return "1." + time.strftime("%Y%m%d", time.gmtime()) + ".01.00"


def ytm_context(client, version):
    c = {"clientName": client, "clientVersion": version, "hl": HL, "gl": GL}
    if visitor_data:
        c["visitorData"] = visitor_data
    return {"client": c, "user": {}}


def ytm_post(endpoint, body, source="YouTube Music"):
    global visitor_data
    headers = {"User-Agent": YTM_AGENT, "Accept": "*/*", "Origin": YTM_ORIGIN, "Referer": YTM_ORIGIN + "/"}
    if visitor_data:
        headers["X-Goog-Visitor-Id"] = visitor_data
    text = http(source, YTM_API + endpoint + "?prettyPrint=false", body, headers, none_codes=(400, 404))
    if text is None:
        return None
    data = json.loads(text)
    vd = (data.get("responseContext") or {}).get("visitorData")
    if vd:
        visitor_data = vd
    return data


def ytm_info(video_id):
    data = ytm_post("next", {"context": ytm_context("WEB_REMIX", ytm_web_version()), "videoId": video_id,
                             "isAudioOnly": True})
    if data is None:
        return None
    tabs = obj(data, "contents", "singleColumnMusicWatchNextResultsRenderer", "tabbedRenderer",
               "watchNextTabbedResultsRenderer", "tabs")
    if not tabs:
        problemas.append(f"{video_id}: YouTube Music 'next' llegó sin pestañas (cambió el formato)")
        return None
    lyrics_id, queue = None, None
    for i, tab in enumerate(tabs):
        tr = tab.get("tabRenderer") or {}
        q = obj(tr, "content", "musicQueueRenderer", "content", "playlistPanelRenderer", "contents")
        if q and queue is None:
            queue = q
        browse = obj(tr, "endpoint", "browseEndpoint")
        if not browse:
            continue
        page = obj(browse, "browseEndpointContextSupportedConfigs", "browseEndpointContextMusicConfig",
                   "pageType") or ""
        bid = browse.get("browseId") or ""
        if bid and (page == "MUSIC_PAGE_TYPE_TRACK_LYRICS" or (not page and i == 1)):
            lyrics_id = bid
    current, fallback = None, None
    for item in queue or []:
        wrapper = item.get("playlistPanelVideoWrapperRenderer")
        video = item.get("playlistPanelVideoRenderer") or obj(wrapper, "primaryRenderer", "playlistPanelVideoRenderer")
        if not video:
            continue
        cp = None
        if wrapper and wrapper.get("counterpart"):
            cp = obj(wrapper["counterpart"][0], "counterpartRenderer", "playlistPanelVideoRenderer")
        track = parse_track(video, cp)
        if video.get("videoId") == video_id or video.get("selected"):
            current = track
            break
        if fallback is None:
            fallback = track
    current = current or fallback or {"title": "", "artists": [], "album": "", "duration": 0, "type": "",
                                      "counterpart": 0}
    current["lyricsBrowseId"] = lyrics_id
    current["isSong"] = current["type"] in SONG_TYPES
    t = current["type"]
    current["timingMatchesSong"] = t in ("MUSIC_VIDEO_TYPE_ATV", "MUSIC_VIDEO_TYPE_OFFICIAL_SOURCE_MUSIC") or (
        t == "MUSIC_VIDEO_TYPE_OMV" and current["counterpart"] > 0 and current["duration"] > 0
        and abs(current["counterpart"] - current["duration"]) <= 3)
    return current


def parse_track(video, counterpart):
    artists, album, group = [], "", 0
    for run in obj(video, "longBylineText", "runs") or []:
        text = run.get("text", "")
        if text.strip() == "•":
            group += 1
            continue
        browse_id = obj(run, "navigationEndpoint", "browseEndpoint", "browseId") or ""
        if browse_id.startswith("MPRE"):
            album = text.strip()
        elif group == 0 and text.strip() and text.strip() not in SEPARATORS:
            artists.append(text.strip())
    return {
        "title": runs_text(video, "title").strip(),
        "artists": artists,
        "album": album,
        "duration": parse_duration(runs_text(video, "lengthText")),
        "type": obj(video, "navigationEndpoint", "watchEndpoint", "watchEndpointMusicSupportedConfigs",
                    "watchEndpointMusicConfig", "musicVideoType") or "",
        "counterpart": parse_duration(runs_text(counterpart, "lengthText")) if counterpart else 0,
    }


def collect(node, name, out, depth=0):
    if depth > 60:
        return out
    if isinstance(node, dict):
        for key, value in node.items():
            if key == name and isinstance(value, dict):
                out.append(value)
            else:
                collect(value, name, out, depth + 1)
    elif isinstance(node, list):
        for value in node:
            collect(value, name, out, depth + 1)
    return out


def find_string(node, name, depth=0):
    if depth > 30:
        return None
    if isinstance(node, dict):
        if isinstance(node.get(name), str):
            return node[name]
        for value in node.values():
            found = find_string(value, name, depth + 1)
            if found is not None:
                return found
    elif isinstance(node, list):
        for value in node:
            found = find_string(value, name, depth + 1)
            if found is not None:
                return found
    return None


def search_songs(query):
    if not query.strip():
        return []
    data = ytm_post("search", {"context": ytm_context("WEB_REMIX", ytm_web_version()), "query": query,
                               "params": SONGS_FILTER}, source="YouTube Music (búsqueda)")
    if data is None:
        return []
    out = []
    for item in collect(data, "musicResponsiveListItemRenderer", []):
        song = parse_song(item)
        if song and all(o["videoId"] != song["videoId"] for o in out):
            out.append(song)
    return out


def parse_song(item):
    columns = item.get("flexColumns")
    if not isinstance(columns, list):
        return None

    def column(i):
        try:
            return columns[i]["musicResponsiveListItemFlexColumnRenderer"]["text"]["runs"]
        except (IndexError, KeyError, TypeError):
            return None

    title_runs = column(0)
    if title_runs is None:
        return None
    title = "".join(r.get("text", "") for r in title_runs).strip()
    watch = obj(title_runs[0], "navigationEndpoint", "watchEndpoint") if title_runs else None
    video_id = obj(item, "playlistItemData", "videoId") or (watch or {}).get("videoId") or ""
    if not video_id or not title:
        return None
    artists, album, duration, group = [], "", 0, 0
    for run in column(1) or []:
        text = run.get("text", "").strip()
        if text == "•":
            group += 1
            continue
        browse_id = obj(run, "navigationEndpoint", "browseEndpoint", "browseId") or ""
        if browse_id.startswith("MPRE"):
            album = text
        elif TIME.fullmatch(text):
            duration = parse_duration(text)
        elif group == 0 and text and text not in SEPARATORS:
            artists.append(text)
    config = obj(watch, "watchEndpointMusicSupportedConfigs", "watchEndpointMusicConfig") if watch else None
    kind = config.get("musicVideoType", "") if isinstance(config, dict) else find_string(item, "musicVideoType")
    return {"videoId": video_id, "title": title, "artists": artists, "album": album, "duration": duration,
            "type": kind or ""}


def unwrap(item):
    if "cueRange" in item or "lyricLine" in item or len(item) != 1:
        return item
    inner = next(iter(item.values()))
    return inner if isinstance(inner, dict) else item


def start_of(item):
    for place in (item.get("cueRange"), item.get("timeRange"), item):
        if not isinstance(place, dict):
            continue
        for key in START_KEYS:
            if key in place:
                try:
                    return int(float(str(place[key])))
                except ValueError:
                    pass
    return None


def text_of(item):
    for key in TEXT_KEYS:
        if key not in item:
            continue
        value = item[key]
        if isinstance(value, dict):
            if "runs" in value:
                return "".join(r.get("text", "") for r in value["runs"]).strip()
            return value.get("simpleText", "").strip()
        return str(value).strip()
    return ""


def parse_timed(data):
    d = obj(data, "contents", "elementRenderer", "newElement", "type", "componentType", "model",
            "timedLyricsModel", "lyricsData")
    if not isinstance(d, dict) or not isinstance(d.get("timedLyricsData"), list):
        return None
    lines = []
    for item in d["timedLyricsData"]:
        if not isinstance(item, dict):
            continue
        item = unwrap(item)
        start = start_of(item)
        if start is not None:
            lines.append((start, text_of(item)))
    if not any(t for _, t in lines):
        return None
    lines.sort(key=lambda x: x[0])
    text = "\n".join(t for _, t in lines if t.strip() and t != "♪").strip()
    return {"lines": lines, "text": text, "timed": True, "note": d.get("sourceMessage", "").strip()}


def parse_plain(data):
    for c in obj(data, "contents", "sectionListRenderer", "contents") or []:
        shelf = c.get("musicDescriptionShelfRenderer")
        if not shelf:
            continue
        text = runs_text(shelf, "description").replace("\r\n", "\n").strip()
        if text:
            return {"lines": [(-1, x.strip()) for x in lines_of(text)], "text": text, "timed": False,
                    "note": runs_text(shelf, "footer").strip()}
    return None


def ytm_lyrics(browse_id):
    try:
        android = ytm_post("browse", {"context": ytm_context("ANDROID_MUSIC", ANDROID_VERSION), "browseId": browse_id})
    except HttpError:
        android = None
    timed = parse_timed(android) if android else None
    if timed is None and android:
        p = parse_plain(android)
        if p:
            return p
    request = {"context": ytm_context("WEB_REMIX", ytm_web_version()), "browseId": browse_id}
    if timed is not None:
        try:
            web = ytm_post("browse", request)
        except HttpError:
            web = None
    else:
        web = ytm_post("browse", request)
    plain = parse_plain(web) if web else None
    if timed is None:
        return plain
    if plain is None:
        return timed
    return {"lines": timed["lines"], "text": plain["text"], "timed": True, "note": timed["note"] or plain["note"]}


# ---------------------------------------------------------------------------------------------------------------
# La página del vídeo en YouTube (YoutubeVideoInfo.kt)
# ---------------------------------------------------------------------------------------------------------------

def walk(node, visit, depth=0):
    if depth > 60:
        return
    if isinstance(node, dict):
        for key, value in node.items():
            visit(key, value)
            if isinstance(value, (dict, list)):
                walk(value, visit, depth + 1)
    elif isinstance(node, list):
        for value in node:
            if isinstance(value, (dict, list)):
                walk(value, visit, depth + 1)


def yt_text(value):
    if isinstance(value, str):
        return value
    if isinstance(value, dict):
        if value.get("content"):
            return value["content"]
        if value.get("simpleText"):
            return value["simpleText"]
        if isinstance(value.get("runs"), list):
            return "".join(r.get("text", "") for r in value["runs"])
    return ""


def page_info(video_id):
    version = "2." + time.strftime("%Y%m%d", time.gmtime(time.time() - 2 * 86400)) + ".01.00"
    body = {"context": {"client": {"clientName": "WEB", "clientVersion": version, "hl": HL, "gl": GL}, "user": {}},
            "videoId": video_id}
    headers = {"Origin": "https://www.youtube.com", "Referer": "https://www.youtube.com/",
               "X-Youtube-Client-Name": "1", "X-Youtube-Client-Version": version}
    text = http("YouTube (página del vídeo)", YT_NEXT, body, headers, none_codes=(400, 404))
    if text is None:
        return None
    data = json.loads(text)
    songs, artists, found = [], [], {"body": None, "attributed": None, "title": "", "channel": ""}

    def visit(key, value):
        if key == "horizontalCardListRenderer" and isinstance(value, dict):
            for card in value.get("cards") or []:
                vm = (card or {}).get("videoAttributeViewModel")
                if not isinstance(vm, dict):
                    continue
                title = yt_text(vm.get("title")).strip()
                artist = yt_text(vm.get("subtitle")).strip()
                if not title or not artist:
                    continue
                music_id = obj(vm, "onTap", "innertubeCommand", "watchEndpoint", "videoId") or None
                credits = obj(vm, "overflowMenuOnTap", "innertubeCommand", "confirmDialogEndpoint") is not None
                if music_id is None and not credits:
                    continue
                album = yt_text(vm.get("secondarySubtitle")).strip()
                if all(not (s["title"] == title and s["artist"] == artist) for s in songs):
                    songs.append({"title": title, "artist": artist, "album": album, "musicVideoId": music_id})
        elif key == "videoAttributesSectionViewModel" and isinstance(value, dict):
            for item in value.get("videoAttributeViewModels") or []:
                vm = (item or {}).get("videoAttributeViewModel")
                if not isinstance(vm, dict):
                    continue
                name = yt_text(vm.get("title")).strip()
                if name and not yt_text(vm.get("subtitle")).strip() and name not in artists:
                    artists.append(name)
        elif key == "attributedDescriptionBodyText" and isinstance(value, dict) and found["body"] is None:
            found["body"] = value.get("content") or None
        elif key == "attributedDescription" and isinstance(value, dict) and found["attributed"] is None:
            found["attributed"] = value.get("content") or None
        elif key == "videoPrimaryInfoRenderer" and isinstance(value, dict) and not found["title"]:
            found["title"] = runs_text(value, "title")
        elif key == "videoOwnerRenderer" and isinstance(value, dict) and not found["channel"]:
            found["channel"] = runs_text(value, "title")

    walk(data, visit)
    return {"songs": songs, "artists": artists, "description": found["body"] or found["attributed"] or "",
            "title": found["title"], "channel": found["channel"]}


# ---------------------------------------------------------------------------------------------------------------
# LRCLIB (LrcLibUtil.kt), NetEase (NetEaseLyrics.kt), lyrics.ovh (LyricsOvh.kt)
# ---------------------------------------------------------------------------------------------------------------

LRC_STAMP = re.compile(r"\[(\d+):(\d+(?:\.\d+)?)]")


def parse_lrc(text):
    out = []
    for raw in lines_of(text or ""):
        stamps = list(LRC_STAMP.finditer(raw))
        if not stamps:
            continue
        content = raw[stamps[-1].end():].strip()
        for m in stamps:
            out.append((int((int(m.group(1)) * 60 + float(m.group(2))) * 1000), content))
    out.sort(key=lambda x: x[0])
    return out


def lrclib_lyrics(o):
    if o.get("instrumental"):
        return None
    synced = parse_lrc(o.get("syncedLyrics") or "")
    plain = o.get("plainLyrics") or ""
    if not plain.strip():
        plain = "\n".join(t for _, t in synced)
    if not synced and not plain.strip():
        return None
    return {"id": o.get("id"), "trackName": o.get("trackName") or "", "artistName": o.get("artistName") or "",
            "albumName": o.get("albumName") or "", "duration": int(float(o.get("duration") or 0)),
            "synced": synced, "plain": plain}


def lrclib_get(path, params):
    query = urllib.parse.urlencode({k: v for k, v in params.items() if v})
    return http("LRCLIB", LRCLIB + path + ("?" + query if query else ""), headers={"User-Agent": LRCLIB_AGENT},
                none_codes=(400, 404))


def lrclib_exact(title, artist, duration):
    if not title.strip() or not artist.strip() or duration <= 0:
        return None
    text = lrclib_get("get", {"track_name": title, "artist_name": artist, "duration": str(duration)})
    return lrclib_lyrics(json.loads(text)) if text else None


def lrclib_search(query):
    text = lrclib_get("search", {"q": query})
    return [x for x in (lrclib_lyrics(o) for o in json.loads(text)) if x] if text else []


NE_HEADERS = {"Referer": "https://music.163.com/"}
NE_CREDIT = re.compile(
    r"^\s*(作词|作曲|编曲|制作人|制作|混音|母带|录音|和声|和音|吉他|贝斯|鼓|弦乐|监制|出品|发行|统筹|策划|词|曲|"
    r"lyrics by|lyricist|composed by|composer|written by|writer|producer|produced by|arranged by|"
    r"arranger|mixed by|mastered by|op|sp)\s*[:：]", re.IGNORECASE)


def netease_search(query, limit=8):
    if not query.strip():
        return []
    text = http("NetEase", f"{NETEASE}search/get?s={urllib.parse.quote_plus(query)}&type=1&limit={limit}",
                headers=NE_HEADERS)
    songs = (obj(json.loads(text), "result", "songs") or []) if text else []
    out = []
    for s in songs:
        sid, title = int(s.get("id") or 0), (s.get("name") or "").strip()
        if sid <= 0 or not title:
            continue
        artists = [a.get("name", "").strip() for a in (s.get("artists") or s.get("ar") or []) if a.get("name")]
        album = ((s.get("album") or s.get("al") or {}).get("name") or "").strip()
        out.append({"id": sid, "title": title, "artists": artists, "album": album,
                    "duration": int(s.get("duration") or s.get("dt") or 0) // 1000})
    return out


def netease_lyrics(song_id):
    text = http("NetEase", f"{NETEASE}song/lyric?id={song_id}&lv=1&tv=-1", headers=NE_HEADERS)
    if not text:
        return None
    j = json.loads(text)
    if j.get("nolyric") or j.get("uncollected"):
        return None
    raw = (j.get("lrc") or {}).get("lyric") or ""
    if not raw.strip() or "纯音乐" in raw:
        return None
    parsed = [x for x in parse_lrc(raw) if not NE_CREDIT.search(x[1])]
    timed = len(parsed) >= 2 and any(t != parsed[0][0] for t, _ in parsed)
    if timed:
        lines = [(t, x.strip()) for t, x in parsed]
    else:
        lines = [(-1, x) for x in (re.sub(r"\[[^\]]*]", "", l).strip() for l in lines_of(raw))
                 if not NE_CREDIT.search(x)]
    body = re.sub(r"\n{3,}", "\n\n", "\n".join(x for _, x in lines)).strip()
    if sum(c.isalpha() for c in body) < 20:
        return None
    return {"lines": lines, "text": body, "timed": timed}


OVH_HEADING = re.compile(r"^(\[?\s*(letra de|lyrics of|lyrics for)\b.*|paroles de la chanson .* par .*)$",
                         re.IGNORECASE)
OVH_SECTION = re.compile(r"^\[[^\]]{1,60}]$")


def ovh_lyrics(title, artist):
    if not title.strip() or not artist.strip():
        return None
    url = OVH + urllib.parse.quote(artist.strip(), safe="") + "/" + urllib.parse.quote(title.strip(), safe="")
    text = http("lyrics.ovh", url, timeout=8)
    if not text:
        return None
    raw = (json.loads(text).get("lyrics") or "").replace("\r\n", "\n").replace("\r", "\n").strip()
    if not raw:
        return None
    rows = [r.strip() for r in raw.split("\n")]
    blanks = sum(1 for r in rows if not r)
    if blanks > 0 and blanks >= (len(rows) - blanks) * 8 // 10:
        collapsed, run = [], 0
        for r in rows:
            if not r:
                run += 1
                continue
            if run >= 2 and collapsed:
                collapsed.append("")
            run = 0
            collapsed.append(r)
        rows = collapsed
    out = []
    for r in rows:
        if OVH_HEADING.fullmatch(r):
            continue
        if OVH_SECTION.fullmatch(r) or not r:
            if out and out[-1]:
                out.append("")
            continue
        out.append(r)
    while out and not out[-1]:
        out.pop()
    body = "\n".join(out).strip()
    return body if sum(c.isalpha() for c in body) >= 40 else None


# ---------------------------------------------------------------------------------------------------------------
# La letra pegada en la descripción (DescriptionLyrics en VideoLyrics.kt)
# ---------------------------------------------------------------------------------------------------------------

D_MARKER = re.compile(r"^\W*(letra|lyrics?|paroles|testo|letras|songtext)\b.{0,30}$", re.IGNORECASE)
D_NOT_LYRICS = re.compile(
    r"(https?://|www\.|@\w|#\w|suscr[ií]b|subscribe|s[ií]gueme|s[ií]guenos|follow|instagram|tiktok|facebook|"
    r"twitter|spotify|apple music|deezer|amazon music|soundcloud|youtube music|booking|contrataci|"
    r"management|merch|tickets|boletos|gira |tour |℗|©|copyright|all rights|derechos reservados|"
    r"video oficial|official video|official music|lyric video|v[ií]deo musical|director|producid|"
    r"producer|prod\.|mezcla|mixed|mastered|masteriz|grabad|recorded|filmad|filmed|descarga|download|"
    r"stream|escucha |listen |patreon|paypal|donaci|link|enlace|canal|channel)", re.IGNORECASE)
D_CREDIT = re.compile(r"^[\p{L} .&/'-]{1,30}:\s*\S.*$")


def is_verse(row):
    if not row.strip() or len(row) > 90 or D_NOT_LYRICS.search(row):
        return False
    if D_CREDIT.fullmatch(row) and not row.rstrip().endswith(":"):
        return False
    return sum(c.isalpha() for c in row) >= 2


def verse_block(rows, start):
    out, i = [], start
    while i < len(rows) and not rows[i].strip():
        i += 1
    blanks = 0
    while i < len(rows):
        row = rows[i]
        if not row.strip():
            blanks += 1
            if blanks > 1:
                break
            out.append("")
        elif is_verse(row):
            blanks = 0
            out.append(row)
        else:
            break
        i += 1
    while out and not out[-1].strip():
        out.pop()
    return out or None


def description_lyrics(description):
    if not description.strip():
        return None
    rows = [r.strip() for r in description.replace("\r\n", "\n").split("\n")]
    verses = lambda b: sum(1 for l in b if l.strip())  # noqa: E731
    marker = next((i for i, r in enumerate(rows) if D_MARKER.fullmatch(r)), -1)
    if marker >= 0:
        b = verse_block(rows, marker + 1)
        if b and verses(b) >= 4:
            return "\n".join(b).strip()
    best, i = None, 0
    while i < len(rows):
        if is_verse(rows[i]):
            b = verse_block(rows, i)
            if b:
                if best is None or verses(b) > verses(best):
                    best = b
                i += len(b)
                continue
        i += 1
    return "\n".join(best).strip() if best and verses(best) >= 8 else None


# ---------------------------------------------------------------------------------------------------------------
# Del título a canción y artista (TitleParser en LyricsFinder.kt)
# ---------------------------------------------------------------------------------------------------------------

JUNK_BRACKETS = re.compile(
    r"\s*[(\[【][^)\]】]*(official|oficial|video|vídeo|videoclip|audio|lyric|lyrics|letra|visuali[sz]er|"
    r"\bhd\b|\bhq\b|\b4k\b|\bmv\b|m/v|remaster|explicit|expl[ií]cito|clean|subtitulad|sub español|"
    r"traduc|translat|karaoke)[^)\]】]*[)\]】]", re.IGNORECASE)
ANY_BRACKETS = re.compile(r"\s*[(\[【][^)\]】]*[)\]】]")
TRAILING = re.compile(r"\s+(?:\||//|｜)\s+.*$")
PIPE = re.compile(r"\s*(?:\||//|｜)\s*")
DASH = re.compile(r"\s+[-–—‒―−~]\s+")
QUOTED = re.compile(r'^(.*?)\s*["“”«]([^"“”«»]{1,80})["“”»]\s*(.*)$')
HASHTAGS = re.compile(r"(^|\s)#\S+")
SYMBOLS = re.compile(r"[\p{So}‍️]+")
FEAT = re.compile(r"\s*[(\[]?\s*\b(?:ft\.?|feat\.?|featuring)\s+[^)\]]*[)\]]?", re.IGNORECASE)
TOPIC = re.compile(r"\s*-\s*(?:topic|tema)\s*$", re.IGNORECASE)
CHANNEL_WORDS = re.compile(r"(?:\s*\b(?:official|oficial|music)|vevo)\s*$", re.IGNORECASE)
CAMEL = re.compile(r"(?<=[a-zà-ÿ])(?=[A-ZÀ-Þ])")
EDGE = re.compile(r"^[\s\-–—:|,.]+|[\s\-–—:|,.]+$")
SPACES = re.compile(r"\s{2,}")
NOISE = re.compile(
    r"\b(en vivo|live|covers?|karaoke|ac[uú]stic[oa]|acoustic|unplugged|lyrics?|letras?|official|oficial|"
    r"video|vídeo|videoclip|audio|hd|4k|sesi[oó]n|session|concierto|concert|tour|gira|(19|20)\d{2})\b",
    re.IGNORECASE)
PERFORMANCE = re.compile(
    r"\b(covers?|karaoke|en vivo|live|ac[uú]stic[oa]|acoustic|unplugged|versi[oó]n|tributo|tribute)\b", re.IGNORECASE)
ARTIST_SPLIT = re.compile(
    r"\s*(?:,|&|/|\+|\bx\b|\by\b|\band\b|\bwith\b|\bcon\b|\bfeat\.?|\bft\.?|\bfeaturing\b)\s*", re.IGNORECASE)
JUNK_WORDS = {
    "official", "oficial", "video", "videoclip", "clip", "audio", "lyric", "lyrics", "letra", "letras", "con",
    "with", "visualizer", "visualiser", "hd", "hq", "4k", "mv", "music", "musical", "sub", "subs", "subtitulado",
    "subtitulada", "subtitulos", "espanol", "english", "ingles", "traducida", "traducido", "traduccion",
    "translation", "translated", "karaoke", "en", "vivo", "live", "remaster", "remastered", "explicit", "clean",
    "version", "full", "y", "and", "the", "de", "la", "el", "new", "nuevo", "nueva", "estreno", "premiere",
}


def normalize(text):
    plain = re.sub(r"\p{Mn}+", "", unicodedata.normalize("NFD", text.lower()))
    return re.sub(r"[^\p{L}\p{N}]+", " ", plain).strip()


def contains_words(text, part):
    return bool(part.strip()) and bool(text.strip()) and f" {part} " in f" {text} "


def is_junk(part):
    words = [w for w in normalize(part).split(" ") if w]
    return bool(words) and all(w in JUNK_WORDS or w.isdigit() for w in words)


def similar(a, b):
    x, y = normalize(a).replace(" ", ""), normalize(b).replace(" ", "")
    return bool(x) and bool(y) and (x == y or y in x or x in y)


def clean_title(raw, keep_sections=False):
    t = SYMBOLS.sub(" ", raw)
    t = HASHTAGS.sub(" ", t)
    t = JUNK_BRACKETS.sub("", t)
    if not keep_sections:
        t = TRAILING.sub("", t)
    return SPACES.sub(" ", t).strip()


def bare_title(raw):
    return SPACES.sub(" ", FEAT.sub("", ANY_BRACKETS.sub("", clean_title(raw)))).strip()


def clean_channel(raw):
    channel = TOPIC.sub("", raw.strip())
    for _ in range(2):
        channel = CHANNEL_WORDS.sub("", channel)
    if " " not in channel:
        channel = CAMEL.sub(" ", channel)
    return channel.strip()


def readings(raw_title, raw_artist):
    channel = clean_channel(raw_artist)
    title = clean_title(raw_title, keep_sections=True)
    sections = [s.strip() for s in PIPE.split(title) if s.strip() and not is_junk(s)]
    main = next((s for s in sections if DASH.search(s)), None) or (sections[0] if sections else title)
    dashed = [s.strip() for s in DASH.split(main) if s.strip() and not is_junk(s)]
    pair = None
    if len(dashed) >= 2:
        pair = (dashed[0], " - ".join(dashed[1:]))
    elif len(sections) >= 2:
        pair = (sections[0], sections[1])
    if pair:
        left, right = pair
        if channel and similar(right, channel) and not similar(left, channel):
            return [(left, right), (right, left)]
        return [(right, left), (left, right)]
    m = QUOTED.fullmatch(main)
    if m:
        song = m.group(2).strip()
        artist = EDGE.sub("", m.group(1)) or EDGE.sub("", m.group(3))
        if is_junk(artist):
            artist = ""
        if song:
            out = [(song, artist or channel)]
            if artist and channel:
                out.append((song, channel))
            return out
    if normalize(channel) and normalize(main) != normalize(channel) and contains_words(normalize(main), normalize(channel)):
        without = SPACES.sub(" ", EDGE.sub("", re.sub(re.escape(channel), " ", main, flags=re.IGNORECASE)))
        if without.strip() and without != main:
            return [(without, channel), (main, channel)]
    return [(main or raw_title.strip(), channel)]


def candidates(track, info, page):
    out = {}

    def add(title, artist):
        t, a = title.strip(), artist.strip()
        if not t or is_junk(t):
            return
        out.setdefault(normalize(t) + "|" + normalize(a), (t, a))

    def add_variants(title, artist):
        add(title, artist)
        add(clean_title(title), artist)
        add(bare_title(title), artist)

    if page and len(page["songs"]) <= MAX_RECOGNIZED:
        for s in page["songs"]:
            add_variants(s["title"], s["artist"])
    if info and info["isSong"] and info["title"]:
        add_variants(info["title"], info["artists"][0] if info["artists"] else "")
        if len(info["artists"]) > 1:
            add(bare_title(info["title"]), ", ".join(info["artists"]))
    people = page["artists"] if page else []
    words = normalize(track["title"])
    hint = next((p for p in people if contains_words(words, normalize(p))), None)
    for artist in dict.fromkeys(a for a in (hint, track["artist"], people[0] if people else None) if a is not None):
        for title, who in readings(track["title"], artist):
            add_variants(title, who)
    if info and not info["isSong"] and info["title"] and info["title"] != track["title"]:
        title, artist = readings(info["title"], hint or (info["artists"][0] if info["artists"] else track["artist"]))[0]
        add_variants(title, artist)
    return list(out.values())


def artist_parts(raw):
    return [p for p in (normalize(x) for x in ARTIST_SPLIT.split(raw)) if len(p) >= 2]


def comparable_title(raw):
    return normalize(FEAT.sub("", clean_title(raw)))


def matches(track_name, artist_name, title, artist):
    wanted, found = comparable_title(title), comparable_title(track_name)
    if not wanted or not found:
        return False
    wanted_artists = artist_parts(artist)
    if not wanted_artists:
        return found == wanted
    if not (found == wanted or contains_words(found, wanted) or contains_words(wanted, found)):
        return False
    found_artist, found_artists = normalize(artist_name), artist_parts(artist_name)
    return any(contains_words(found_artist, w) for w in wanted_artists) or \
        any(contains_words(w, p) for p in found_artists for w in wanted_artists)


def head(raw_title):
    bare = FEAT.sub(" ", ANY_BRACKETS.sub(" ", clean_title(raw_title, keep_sections=True)))
    main = next((x.strip() for x in PIPE.split(bare) if x.strip() and not is_junk(x)), None)
    if main is None:
        return ""
    m = NOISE.search(main)
    cut = main[:m.start()] if m else main
    return SPACES.sub(" ", EDGE.sub("", cut)) or SPACES.sub(" ", main).strip()


def contained_in(track_name, artist_name, text):
    """El nombre y, aparte, algún artista ("Ella baila sola (Cover)" no vale para el grupo Ella Baila Sola)."""
    words = normalize(text)
    title = next((t for t in (comparable_title(track_name), normalize(bare_title(track_name)))
                  if t and contains_words(words, t)), None)
    if title is None:
        return False
    rest = f" {words} ".replace(f" {title} ", " ", 1).strip()
    return any(contains_words(rest, a) for a in artist_parts(artist_name))


def same_name(track_name, name):
    found = normalize(bare_title(track_name))
    return bool(found) and found == normalize(bare_title(name))


def matches_any(track_name, artist_name, names):
    return any(matches(track_name, artist_name, t, a) for t, a in names)


def same_title(track_name, names):
    found = comparable_title(track_name)
    return any(comparable_title(t) == found for t, _ in names)


def make_clues(track, duration, names, weak):
    """Como Clues en LyricsFinder.kt."""
    h = head(track["title"]) if weak else ""
    seen, by_name = set(), []

    def key(text):
        return " ".join(sorted(w for w in normalize(text).split(" ") if w))

    for title, artist in names:
        if key(f"{title} {artist}") not in seen:
            seen.add(key(f"{title} {artist}"))
            by_name.append(f"{artist} {title}".strip())
    if h and key(h) not in seen:
        queries = by_name[:MAX_QUERIES - 1] + [h]
    else:
        queries = by_name[:MAX_QUERIES]
    return {"track": track, "duration": duration, "names": names, "weak": weak, "head": h,
            "performance": weak and bool(PERFORMANCE.search(track["title"])), "queries": queries}


def accepts(clues, track_name, artist_name):
    return matches_any(track_name, artist_name, clues["names"]) or \
        (clues["weak"] and contained_in(track_name, artist_name, clues["track"]["title"]))


# ---------------------------------------------------------------------------------------------------------------
# Cada fuente (LyricsFinder.kt)
# ---------------------------------------------------------------------------------------------------------------

def timing_fits(lyrics_sec, playing_sec):
    return playing_sec <= 0 or lyrics_sec <= 0 or abs(lyrics_sec - playing_sec) <= SYNC_TOLERANCE_SEC


def gap(a, b):
    return abs(a - b) if a > 0 and b > 0 else 10 ** 9


def result(source, title, artist, synced, text, lines, note=""):
    return {"source": source, "title": title, "artist": artist, "synced": synced, "text": text,
            "lines": len([1 for _, t in lines if t.strip()]), "note": note}


def from_youtube(found, info, track, synced):
    first, second = readings(track["title"], track["artist"])[0]
    is_song = info["isSong"] or not info["type"]
    return result("YTM", info["title"] if is_song and info["title"] else first,
                  ", ".join(info["artists"]) if is_song and info["artists"] else second,
                  synced, found["text"], found["lines"] if synced else [(-1, x) for x in lines_of(found["text"])],
                  found["note"])


def youtube_music_song(video_id, clues):
    info = ytm_info(video_id)
    if not info or not info["lyricsBrowseId"]:
        return None
    found = ytm_lyrics(info["lyricsBrowseId"])
    if not found:
        return None
    fits = found["timed"] and timing_fits(info["duration"], clues["duration"])
    r = from_youtube(found, info, clues["track"], fits)
    r["via"] = f"{video_id} ({info['duration']}s, {info['type'] or '-'})"
    return r


def source_ytm_search(clues, page):
    tried = {clues["track"]["videoId"]}
    state = {"plain": None, "opened": 0}

    def try_track(video_id):
        if state["opened"] >= MAX_YTM_TRACKS or video_id in tried:
            return None
        tried.add(video_id)
        state["opened"] += 1
        lyrics = youtube_music_song(video_id, clues)
        if lyrics is None:
            return None
        if lyrics["synced"] or clues["performance"]:
            return lyrics
        state["plain"] = state["plain"] or lyrics
        return None

    recognized = page["songs"] if page and len(page["songs"]) <= MAX_RECOGNIZED else []
    for s in recognized:
        if s["musicVideoId"]:
            r = try_track(s["musicVideoId"])
            if r:
                return r
    for query in clues["queries"]:
        if state["opened"] >= MAX_YTM_TRACKS:
            break
        found = [s for s in search_songs(query) if s["videoId"] not in tried]
        songs = [s for s in found if accepts(clues, s["title"], ", ".join(s["artists"]))]
        songs.sort(key=lambda s: (not same_title(s["title"], clues["names"]), gap(s["duration"], clues["duration"])))
        if not songs and clues["performance"] and query == clues["head"]:
            songs = [s for s in found if same_name(s["title"], clues["head"])][:1]
        for s in songs[:2]:
            r = try_track(s["videoId"])
            if r:
                return r
    return state["plain"]


def from_lrclib(x, synced):
    text = x["plain"].replace("\r\n", "\n").strip()
    lines = x["synced"] if synced else [(-1, l) for l in lines_of(text)]
    r = result("LRCLIB", x["trackName"], x["artistName"], synced, text, lines)
    r["via"] = f"id {x['id']} ({x['duration']}s)"
    return r


def source_lrclib(clues):
    plain = None
    names = clues["names"]
    if names:
        title, artist = names[0]
        ex = lrclib_exact(title, artist, clues["duration"])
        if ex and accepts(clues, ex["trackName"], ex["artistName"]):
            if ex["synced"]:
                return from_lrclib(ex, True)
            plain = from_lrclib(ex, False)

    def order(items):
        return sorted(items, key=lambda x: (not same_title(x["trackName"], names), gap(x["duration"], clues["duration"])))

    for query in clues["queries"]:
        if clues["performance"] and plain:
            return plain
        found = [x for x in lrclib_search(query) if accepts(clues, x["trackName"], x["artistName"])]
        synced = order([x for x in found if x["synced"] and timing_fits(x["duration"], clues["duration"])])
        if synced:
            return from_lrclib(synced[0], True)
        if plain is None and found:
            plain = from_lrclib(order(found)[0], False)
    return plain


def source_netease(clues):
    tried, plain = set(), None
    names = clues["names"]
    for query in clues["queries"]:
        songs = [s for s in netease_search(query)
                 if s["id"] not in tried and accepts(clues, s["title"], ", ".join(s["artists"]))]
        songs.sort(key=lambda s: (not same_title(s["title"], names), gap(s["duration"], clues["duration"])))
        for s in songs[:2]:
            tried.add(s["id"])
            found = netease_lyrics(s["id"])
            if not found:
                continue
            synced = found["timed"] and timing_fits(s["duration"], clues["duration"])
            r = result("NetEase", s["title"], ", ".join(s["artists"]), synced, found["text"],
                       found["lines"] if synced else [(-1, x) for x in lines_of(found["text"])])
            r["via"] = f"id {s['id']} ({s['duration']}s)"
            if synced or clues["performance"]:
                return r
            plain = plain or r
    return plain


def source_ovh(clues):
    for title, artist in clues["names"][:MAX_QUERIES]:
        text = ovh_lyrics(title, artist)
        if text:
            return result("lyrics.ovh", title, artist, False, text, [(-1, x) for x in lines_of(text)])
    return None


def timed_call(fn, *args):
    start = time.time()
    try:
        return fn(*args), time.time() - start, None
    except Exception as e:  # noqa: BLE001 - se informa y se sigue
        return None, time.time() - start, e


# ---------------------------------------------------------------------------------------------------------------
# Un vídeo entero, como la app
# ---------------------------------------------------------------------------------------------------------------

def describe(r):
    if r is None:
        return "-"
    kind = "CON TIEMPOS" if r["synced"] else "texto"
    note = f" [{r['note']}]" if r.get("note") else ""
    via = f" vía {r['via']}" if r.get("via") else ""
    first = [l for l in r["text"].split("\n") if l.strip()][:2]
    return f"{kind}: {r['title']!r} — {r['artist']!r}, {r['lines']} líneas{note}{via} -> {first}"


def probe(video_id):
    print(f"\n=== {video_id} ===", flush=True)
    with ThreadPoolExecutor(2) as pool:
        f_info = pool.submit(timed_call, ytm_info, video_id)
        f_page = pool.submit(timed_call, page_info, video_id)
        info, t_info, e_info = f_info.result()
        page, t_page, e_page = f_page.result()
    if e_info:
        print(f"  YouTube Music: ERROR {e_info}")
    if e_page:
        print(f"  página del vídeo: ERROR {e_page}")
    if page and not page["title"]:
        problemas.append(f"{video_id}: la página del vídeo llegó sin título (cambió el formato)")

    track = {
        "videoId": video_id,
        "title": (page or {}).get("title") or (info or {}).get("title", ""),
        "artist": (page or {}).get("channel") or ", ".join((info or {}).get("artists", [])),
        "duration": (info or {}).get("duration", 0),
    }
    print(f"  suena: {track['title']!r} — canal {track['artist']!r}, {track['duration']} s")
    if info:
        print(f"  YouTube Music ({t_info:.1f} s): tipo={info['type'] or '-'} canción={info['title']!r} "
              f"artistas={info['artists']} letra={'sí' if info['lyricsBrowseId'] else 'no'} "
              f"tiempos del vídeo valen={info['timingMatchesSong']}")
    if page:
        print(f"  página ({t_page:.1f} s): música reconocida={[(s['title'], s['artist'], s['musicVideoId']) for s in page['songs']]} "
              f"artistas={page['artists']} descripción={len(page['description'])} letras")

    results, times = {}, {}
    # la letra de YouTube Music del propio vídeo
    own_time = 0.0
    if info and info["lyricsBrowseId"]:
        found, own_time, err = timed_call(ytm_lyrics, info["lyricsBrowseId"])
        if err:
            print(f"  YTM vídeo: ERROR {err}")
        elif found:
            results["YTM vídeo"] = from_youtube(found, info, track, found["timed"] and info["timingMatchesSong"])
            times["YTM vídeo"] = own_time
    print(f"  YTM vídeo    ({own_time:4.1f} s): {describe(results.get('YTM vídeo'))}")

    identify = max(t_info, t_page) if page or info else 0
    if results.get("YTM vídeo", {}).get("synced") and info and info["timingMatchesSong"]:
        winner, waited = results["YTM vídeo"], t_info + own_time
        print(f"  => la app enseña: {describe(winner)} (lista en {waited:.1f} s)")
        return {"video": video_id, "winner": winner, "waited": waited, "names": []}

    names = candidates(track, info, page)
    duration = info["duration"] if info and info["duration"] > 0 else track["duration"]
    recognized = page["songs"] if page and len(page["songs"]) <= MAX_RECOGNIZED else []
    weak = not recognized and not (info and info["isSong"])
    clues = make_clues(track, duration, names, weak)
    print(f"  nombres: {names[:6]}{' …' if len(names) > 6 else ''}")
    print(f"  búsquedas: {clues['queries']}" + (f" (sin saber qué canción es; cover/directo: {clues['performance']})"
                                                if weak else ""))

    jobs = {}
    if clues["queries"]:
        jobs.update({"YTM búsqueda": (source_ytm_search, clues, page), "LRCLIB": (source_lrclib, clues),
                     "NetEase": (source_netease, clues)})
    if names:
        jobs["lyrics.ovh"] = (source_ovh, clues)
    if jobs:
        with ThreadPoolExecutor(4) as pool:
            futures = {name: pool.submit(timed_call, *job) for name, job in jobs.items()}
            for name, future in futures.items():
                value, elapsed, err = future.result()
                times[name] = elapsed
                if err:
                    print(f"  {name:12} ({elapsed:4.1f} s): ERROR {err}")
                    continue
                if value:
                    results[name] = value
                print(f"  {name:12} ({elapsed:4.1f} s): {describe(value)}")
    if page:
        text = description_lyrics(page["description"])
        if text:
            title, artist = names[0] if names else readings(track["title"], track["artist"])[0]
            results["descripción"] = result("descripción", title, artist, False, text,
                                            [(-1, x) for x in lines_of(text)])
        print(f"  descripción          : {describe(results.get('descripción'))}")

    if clues["performance"]:
        # cover o directo que YouTube no reconoció: la letra de la original, sin tiempos
        results = {k: dict(v, synced=False) for k, v in results.items()}
    winner = best(results)
    waited = identify + race_wait(results, times, untimed=clues["performance"])
    print(f"  => la app enseña: {describe(winner)} (lista en {waited:.1f} s)")
    return {"video": video_id, "winner": winner, "waited": waited, "names": names}


def best(results):
    ordered = sorted(results, key=lambda k: RANKS[k])
    for k in ordered:
        if results[k]["synced"]:
            return dict(results[k], rank=k)
    return dict(results[ordered[0]], rank=ordered[0]) if ordered else None


def race_wait(results, times, untimed=False):
    """Cuánto esperaría la app a las fuentes: hasta que ninguna de las que faltan pueda mejorar lo que ya hay."""
    pending = {k for k in times if k not in ("YTM vídeo", "descripción")}
    have = {k: v for k, v in results.items() if k == "descripción"}

    def can_improve(name):
        best_now = best(have)
        if best_now is None:
            return True
        can_sync, rank, best_rank = name != "lyrics.ovh" and not untimed, RANKS[name], RANKS[best_now["rank"]]
        return (can_sync and rank < best_rank) if best_now["synced"] else (can_sync or rank < best_rank)

    waited = 0.0
    for name in sorted(pending, key=lambda k: times[k]):
        if not any(can_improve(k) for k in pending):
            break
        pending.discard(name)
        waited = times[name]
        if results.get(name):
            have[name] = results[name]
    return min(waited, SOURCES_TIMEOUT_S)


# ---------------------------------------------------------------------------------------------------------------
# "Buscar otra letra" y "Sacar la letra del vídeo"
# ---------------------------------------------------------------------------------------------------------------

def probe_manual_search(query):
    print(f"\n=== Buscar otra letra: {query!r} ===")
    for name, fn in (("YouTube Music", lambda: search_songs(query)),
                     ("LRCLIB", lambda: lrclib_search(query)),
                     ("NetEase", lambda: netease_search(query))):
        value, elapsed, err = timed_call(fn)
        if err:
            print(f"  {name}: ERROR {err}")
            problemas.append(f"Buscar otra letra: {name} falló ({err})")
            continue
        first = value[0] if value else None
        label = (first.get("title") or first.get("trackName"), first.get("artists") or first.get("artistName")) \
            if first else None
        print(f"  {name} ({elapsed:.1f} s): {len(value)} resultados; primero={label}")
        if not value:
            problemas.append(f"Buscar otra letra: {name} no encontró nada con {query!r}")


def probe_video_lyrics(video_id):
    exe = shutil.which("yt-dlp")
    if not exe:
        print("  (yt-dlp no está instalado: se salta)")
        return
    run = subprocess.run([exe, "--skip-download", "--no-warnings", "--ignore-no-formats-error", "--print",
                          "%(.{language,subtitles,automatic_captions,description})j",
                          "https://www.youtube.com/watch?v=" + video_id],
                         capture_output=True, text=True, timeout=180)
    rows = [l for l in run.stdout.splitlines() if l.startswith("{")]
    if not rows:
        err = (run.stderr.strip().splitlines() or ["?"])[-1]
        print(f"  {video_id}: yt-dlp no pudo leerlo ({err[:160]}) — normal en GitHub si YouTube lo bloquea")
        return
    data = json.loads(rows[-1])
    manual = sorted(k for k in (data.get("subtitles") or {}) if k != "live_chat")
    auto = data.get("automatic_captions") or {}
    orig = [k for k in auto if k.endswith("-orig")]
    desc = description_lyrics(data.get("description") or "")
    print(f"  {video_id}: idioma={data.get('language')} subtítulos del autor={manual[:8]} "
          f"automáticos={len(auto)} idiomas (original {orig}) letra en la descripción={'sí' if desc else 'no'}")


# ---------------------------------------------------------------------------------------------------------------

def main():
    videos = sys.argv[1:] or VIDEOS
    started = time.time()
    summary = []
    for v in videos:
        try:
            summary.append(probe(v))
        except Exception as e:  # noqa: BLE001 - es un diagnóstico: se cuenta y se sigue
            print(f"  ERROR: {type(e).__name__}: {e}")
            problemas.append(f"{v}: {type(e).__name__}: {e}")
    probe_manual_search("Rick Astley Never Gonna Give You Up")
    print("\n=== Sacar la letra del vídeo (yt-dlp) ===")
    for v in videos[:2]:
        try:
            probe_video_lyrics(v)
        except Exception as e:  # noqa: BLE001
            print(f"  {v}: ERROR {e}")

    print("\n" + "=" * 100 + "\nRESUMEN\n" + "=" * 100)
    found = synced = 0
    for s in summary:
        w = s["winner"]
        if w:
            found += 1
            synced += 1 if w["synced"] else 0
            kind = "con tiempos" if w["synced"] else "texto"
            print(f"  {s['video']}: {w['rank']:12} {kind:11} {w['title']!r} — {w['artist']!r} ({s['waited']:.1f} s)")
        else:
            print(f"  {s['video']}: SIN LETRA (nombres probados: {s['names'][:3]})")
    total = len(summary)
    print(f"\n  {found}/{total} con letra, {synced}/{total} con tiempos. Tiempo total {time.time() - started:.0f} s.")
    print("\n  Peticiones por fuente (total, fallos, último fallo):")
    for source, (n, failed, last) in sorted(calls.items()):
        print(f"    {source}: {n}, {failed} {last}")
        # lyrics.ovh es el último recurso y a veces se cae: si falla, la app sigue sin él
        if n and failed == n and source not in OPTIONAL:
            problemas.append(f"{source}: no respondió ninguna vez ({last})")
    if total and found < total * 0.7:
        problemas.append(f"solo {found} de {total} vídeos tienen letra")
    if total and synced < total * 0.5:
        problemas.append(f"solo {synced} de {total} vídeos tienen letra con tiempos")

    if problemas:
        print("\nPROBLEMAS:")
        for p in problemas:
            print(" -", p)
        sys.exit(1)
    print("\nTodo responde como espera la app.")


if __name__ == "__main__":
    main()
