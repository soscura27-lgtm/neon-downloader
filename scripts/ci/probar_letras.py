#!/usr/bin/env python3
"""Comprueba que las fuentes de letras de la app siguen respondiendo como la app espera.

Hace las mismas peticiones que app/src/main/java/com/deniscerri/ytdl/ui/lyrics/ (YouTube Music y LRCLIB) con
algunos vídeos conocidos y enseña lo que llega: nombre real de la canción, tipo de vídeo, si hay letra, si viene
con tiempos y de dónde. No compila nada. Lo usa .github/workflows/probar-letras.yml.

Uso: python3 scripts/ci/probar_letras.py [idDeVideo ...]
"""
import json
import re
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

API = "https://music.youtube.com/youtubei/v1/"
ORIGIN = "https://music.youtube.com"
USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:133.0) Gecko/20100101 Firefox/133.0"
ANDROID_VERSION = "7.21.50"
LRCLIB = "https://lrclib.net/api/"
LRCLIB_AGENT = "YTDLnis (https://github.com/deniscerri/ytdlnis)"

# Vídeos de prueba: videoclips oficiales conocidos (de cada uno se prueba también su canción, si YouTube Music la da)
VIDEOS = ["kJQP7kiw5Fk", "dQw4w9WgXcQ", "fJ9rUzIMcZQ", "JGwWNGJdvx8"]

visitor_data = None
problemas = []
songs_in_queue = []


def web_version():
    return "1." + time.strftime("%Y%m%d", time.gmtime()) + ".01.00"


def context(client, version):
    c = {"clientName": client, "clientVersion": version, "hl": "es", "gl": "MX"}
    if visitor_data:
        c["visitorData"] = visitor_data
    return {"client": c, "user": {}}


def post(endpoint, body):
    global visitor_data
    headers = {
        "Content-Type": "application/json",
        "User-Agent": USER_AGENT,
        "Accept": "*/*",
        "Origin": ORIGIN,
        "Referer": ORIGIN + "/",
    }
    if visitor_data:
        headers["X-Goog-Visitor-Id"] = visitor_data
    req = urllib.request.Request(API + endpoint + "?prettyPrint=false", data=json.dumps(body).encode(), headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=25) as r:
            data = json.loads(r.read().decode())
    except urllib.error.HTTPError as e:
        print(f"    {endpoint}: HTTP {e.code}")
        return None
    vd = (data.get("responseContext") or {}).get("visitorData")
    if vd:
        visitor_data = vd
    return data


def obj(d, *keys):
    for k in keys:
        if not isinstance(d, dict):
            return None
        d = d.get(k)
    return d


def runs_text(d, key):
    f = (d or {}).get(key) or {}
    runs = f.get("runs")
    if runs is None:
        return f.get("simpleText", "")
    return "".join(r.get("text", "") for r in runs)


def duration(text):
    try:
        parts = [int(p) for p in text.strip().split(":")]
    except ValueError:
        return 0
    total = 0
    for p in parts:
        total = total * 60 + p
    return total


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
        elif group == 0 and text.strip() and text.strip() not in {"&", ",", "y", "and", "x", "·"}:
            artists.append(text.strip())
    return {
        "videoId": video.get("videoId"),
        "title": runs_text(video, "title").strip(),
        "artists": artists,
        "album": album,
        "duration": duration(runs_text(video, "lengthText")),
        "type": obj(video, "navigationEndpoint", "watchEndpoint", "watchEndpointMusicSupportedConfigs",
                    "watchEndpointMusicConfig", "musicVideoType") or "",
        "counterpart": duration(runs_text(counterpart, "lengthText")) if counterpart else 0,
        "counterpartId": (counterpart or {}).get("videoId"),
    }


def info(video_id):
    data = post("next", {"context": context("WEB_REMIX", web_version()), "videoId": video_id, "isAudioOnly": True})
    if data is None:
        return None
    tabs = obj(data, "contents", "singleColumnMusicWatchNextResultsRenderer", "tabbedRenderer",
               "watchNextTabbedResultsRenderer", "tabs")
    if not tabs:
        print("    next: sin pestañas (cambió el formato)")
        problemas.append(f"{video_id}: next sin pestañas")
        return None
    lyrics_id, queue = None, None
    for i, tab in enumerate(tabs):
        tr = tab.get("tabRenderer") or {}
        q = obj(tr, "content", "musicQueueRenderer", "content", "playlistPanelRenderer", "contents")
        if q and queue is None:
            queue = q
        browse = obj(tr, "endpoint", "browseEndpoint") or {}
        page = obj(browse, "browseEndpointContextSupportedConfigs", "browseEndpointContextMusicConfig", "pageType") or ""
        bid = browse.get("browseId") or ""
        print(f"    pestaña {i}: pageType={page or '-'} browseId={bid[:24] or '-'} unselectable={tr.get('unselectable')}")
        if bid and (page == "MUSIC_PAGE_TYPE_TRACK_LYRICS" or (not page and i == 1)):
            lyrics_id = bid
    for item in (queue or [])[:4]:
        keys = list(item.keys())
        video = item.get("playlistPanelVideoRenderer") or obj(item, "playlistPanelVideoWrapperRenderer",
                                                              "primaryRenderer", "playlistPanelVideoRenderer") or {}
        kind = obj(video, "navigationEndpoint", "watchEndpoint", "watchEndpointMusicSupportedConfigs",
                   "watchEndpointMusicConfig", "musicVideoType")
        print(f"    cola: {keys} {video.get('videoId')} {kind} {runs_text(video, 'title')[:40]!r}")
        if kind == "MUSIC_VIDEO_TYPE_ATV" and video.get("videoId") != video_id:
            songs_in_queue.append(video.get("videoId"))
    current = None
    for item in queue or []:
        wrapper = item.get("playlistPanelVideoWrapperRenderer")
        video = item.get("playlistPanelVideoRenderer") or obj(wrapper, "primaryRenderer", "playlistPanelVideoRenderer")
        if not video:
            continue
        cp = obj((obj(wrapper, "counterpart") or [{}])[0], "counterpartRenderer", "playlistPanelVideoRenderer") if wrapper else None
        track = parse_track(video, cp)
        if video.get("videoId") == video_id or video.get("selected"):
            current = track
            break
        if current is None:
            current = track
    if current is None:
        print("    next: sin la pista actual en la cola")
        problemas.append(f"{video_id}: next sin cola")
    return current, lyrics_id


def timed(data):
    d = obj(data, "contents", "elementRenderer", "newElement", "type", "componentType", "model",
            "timedLyricsModel", "lyricsData")
    if not d or not d.get("timedLyricsData"):
        return None
    items = d["timedLyricsData"]
    print(f"    letra (Android): lyricsData={sorted(d.keys())} timedLyricsData={len(items)} elementos")
    for item in items[:2]:
        print("      ejemplo:", json.dumps(item, ensure_ascii=False)[:400])
    lines = []
    for item in items:
        start = obj(item, "cueRange", "startTimeMilliseconds")
        if start is None:
            continue
        lines.append((int(str(start)), (item.get("lyricLine") or "").strip()))
    return lines, d.get("sourceMessage", "")


def plain(data):
    for c in obj(data, "contents", "sectionListRenderer", "contents") or []:
        shelf = c.get("musicDescriptionShelfRenderer")
        if not shelf:
            continue
        text = runs_text(shelf, "description").strip()
        if text:
            return text, runs_text(shelf, "footer").strip()
    return None


def lyrics(browse_id):
    a = post("browse", {"context": context("ANDROID_MUSIC", ANDROID_VERSION), "browseId": browse_id})
    t = timed(a) if a else None
    result = (None, 0)
    if t:
        lines, src = t
        print(f"    letra (Android): CON TIEMPOS, {len(lines)} líneas leídas, fuente={src!r}")
        for ms, text in lines[:3]:
            print(f"      [{ms / 1000:7.2f}] {text}")
        if lines:
            result = ("timed", lines[-1][0])
        elif t[1] is not None and "staticLayout" in (obj(a, "contents", "elementRenderer", "newElement", "type",
                                                         "componentType", "model", "timedLyricsModel",
                                                         "lyricsData") or {}):
            print("    letra (Android): variante sin tiempos (staticLayout): la app usa la letra de la web")
        else:
            problemas.append(f"{browse_id}: la letra con tiempos llegó pero no se pudo leer ninguna línea")
    p = plain(a) if a else None
    if p:
        print(f"    letra (Android): solo texto, {len(p[0].splitlines())} líneas, fuente={p[1]!r}")
    else:
        keys = list((a or {}).get("contents", {}).keys()) if a else None
        print(f"    letra (Android): nada (contents={keys})")
    w = post("browse", {"context": context("WEB_REMIX", web_version()), "browseId": browse_id})
    p2 = plain(w) if w else None
    if p2:
        first = [l for l in p2[0].splitlines() if l.strip()][:2]
        print(f"    letra (web): solo texto, {len(p2[0].splitlines())} líneas, fuente={p2[1]!r} -> {first}")
        return result if result[0] else ("plain", 0)
    print("    letra (web): nada")
    if not result[0]:
        problemas.append(f"{browse_id}: hay pestaña de letra pero no llegó ninguna letra")
    return result


def lrclib(path, params):
    url = LRCLIB + path + "?" + urllib.parse.urlencode({k: v for k, v in params.items() if v})
    req = urllib.request.Request(url, headers={"User-Agent": LRCLIB_AGENT})
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            return json.loads(r.read().decode())
    except urllib.error.HTTPError as e:
        return {"http": e.code}


def probe(video_id, follow_counterpart=True):
    print(f"\n=== {video_id} ===")
    result = info(video_id)
    if not result:
        return
    track, lyrics_id = result
    if not track:
        return
    matches = track["type"] in ("MUSIC_VIDEO_TYPE_ATV", "MUSIC_VIDEO_TYPE_OFFICIAL_SOURCE_MUSIC") or (
        track["type"] == "MUSIC_VIDEO_TYPE_OMV" and track["counterpart"] > 0 and track["duration"] > 0
        and abs(track["counterpart"] - track["duration"]) <= 3)
    print(f"    canción={track['title']!r} artistas={track['artists']} álbum={track['album']!r}")
    print(f"    duración={track['duration']}s tipo={track['type'] or '-'} otra versión={track['counterpartId']} "
          f"({track['counterpart']}s) -> tiempos valen para este vídeo: {matches}")
    if lyrics_id:
        kind, last = lyrics(lyrics_id)
        if kind == "timed" and track["duration"] and last > (track["duration"] + 5) * 1000:
            problemas.append(f"{video_id}: la última línea ({last} ms) va después del final del vídeo")
    else:
        print("    sin pestaña de letra")
    if track["title"] and track["artists"]:
        g = lrclib("get", {"track_name": track["title"], "artist_name": track["artists"][0],
                           "duration": str(track["duration"]) if track["duration"] else None})
        if "http" in g:
            print(f"    LRCLIB get: HTTP {g['http']}")
        else:
            print(f"    LRCLIB get: id={g.get('id')} {g.get('artistName')!r} - {g.get('trackName')!r} "
                  f"dura={g.get('duration')} con tiempos={bool(g.get('syncedLyrics'))}")
        s = lrclib("search", {"q": f"{track['artists'][0]} {track['title']}"})
        if isinstance(s, list):
            print(f"    LRCLIB search: {len(s)} resultados; primero="
                  f"{(s[0].get('artistName'), s[0].get('trackName'), s[0].get('duration')) if s else None}")
    if follow_counterpart and track["counterpartId"]:
        probe(track["counterpartId"], follow_counterpart=False)


# --- La letra del propio vídeo (como app/src/main/java/com/deniscerri/ytdl/ui/lyrics/VideoLyrics.kt) ---

SOUND_TAGS = re.compile(
    r"[\[(（]\s*(m[uú]sica|music|musique|musik|aplausos?|applause|risas?|laughter|instrumental|intro|outro|"
    r"silencio|silence|canto|singing|vocalizing|vocalizaci[oó]n|♪+)\s*[\])）]", re.IGNORECASE)


def clean(raw):
    line = SOUND_TAGS.sub(" ", raw)
    line = re.sub(r"\[[^\]]{0,40}]", " ", line)
    line = line.replace("♪", " ").replace("♫", " ").replace(">>", " ")
    return re.sub(r"\s+", " ", line).strip()


def parse_json3(text):
    out = []
    for event in json.loads(text).get("events", []):
        segs = event.get("segs")
        start = event.get("tStartMs", -1)
        if not segs or start < 0:
            continue
        parts = [clean(p) for p in "".join(s.get("utf8", "") for s in segs).split("\n")]
        parts = [p for p in parts if p]
        for i, part in enumerate(parts):
            out.append((start + event.get("dDurationMs", 0) * i // len(parts), part))
    out.sort()
    dedup = []
    for line in out:
        if dedup and dedup[-1][1].lower() == line[1].lower():
            continue
        dedup.append(line)
    return dedup


def parse_json3_words(text):
    words = []
    for event in json.loads(text).get("events", []):
        start = event.get("tStartMs", -1)
        if start < 0:
            continue
        for seg in event.get("segs") or []:
            word = clean(seg.get("utf8", ""))
            if word:
                words.append((start + seg.get("tOffsetMs", 0), word))
    words.sort(key=lambda w: w[0])
    verses, current = [], []
    state = {"start": 0, "last": 0}

    def ends(word):
        return word[-1:] in ".?!"

    def flush():
        if not current:
            return
        prev = verses[-1] if verses else None
        if len(current) <= 2 and prev and not prev[2] and len(prev[1]) + len(current) <= 12:
            prev[1].extend(current)
            prev[2] = ends(current[-1])
        else:
            verses.append([state["start"], list(current), ends(current[-1])])
        current.clear()
    for time_ms, word in words:
        pause = time_ms - state["last"] >= 1800 and len(current) >= 3
        if current and (ends(current[-1]) or pause or len(current) >= 12):
            flush()
        if not current:
            state["start"] = time_ms
        current.append(word)
        state["last"] = time_ms
    flush()
    out = []
    for start, verse_words, _ in verses:
        line = " ".join(verse_words).strip()
        if line.endswith(".") and not line.endswith(".."):
            line = line[:-1]
        if line:
            out.append((start, line))
    return out


def probe_video_lyrics(video_id):
    exe = shutil.which("yt-dlp")
    if not exe:
        print("    (yt-dlp no está instalado: se salta la letra del vídeo)")
        return
    url = "https://www.youtube.com/watch?v=" + video_id
    run = subprocess.run([exe, "--skip-download", "--no-warnings", "--ignore-no-formats-error", "--print",
                          "%(.{language,subtitles,automatic_captions})j", url],
                         capture_output=True, text=True, timeout=180)
    lines = [l for l in run.stdout.splitlines() if l.startswith("{")]
    if not lines:
        err = (run.stderr.strip().splitlines() or ["?"])[-1]
        print(f"    letra del vídeo: yt-dlp no pudo leerlo ({err[:160]}) — normal en GitHub si YouTube lo bloquea")
        return
    info = json.loads(lines[-1])
    manual = {k: v for k, v in (info.get("subtitles") or {}).items() if k != "live_chat"}
    auto = info.get("automatic_captions") or {}
    orig = [k for k in auto if k.endswith("-orig")]
    print(f"    letra del vídeo: idioma={info.get('language')} subtítulos del autor={sorted(manual)[:8]} "
          f"automáticos={len(auto)} idiomas, original={orig}")
    if auto and not orig:
        problemas.append(f"{video_id}: los subtítulos automáticos no traen ningún idioma '-orig'")
    lang = info.get("language") or (orig[0][:-5] if orig else None)
    manual_key = next((k for k in manual if lang and (k == lang or k.startswith(lang + "-"))), None)
    for label, tracks, key in (("del autor", manual, manual_key),
                               ("automáticos", auto, orig[0] if orig else None)):
        if not key:
            continue
        link = next((f["url"] for f in tracks[key] if f.get("ext") == "json3"), None)
        if not link:
            print(f"      {label} ({key}): sin json3")
            continue
        try:
            with urllib.request.urlopen(urllib.request.Request(link, headers={"User-Agent": "Mozilla/5.0"}),
                                        timeout=30) as r:
                body = r.read().decode()
        except Exception as e:  # noqa: BLE001 - diagnóstico
            print(f"      {label} ({key}): la dirección no se pudo leer ({e}); la app lo bajaría con yt-dlp")
            continue
        parsed = (parse_json3_words(body) if label == "automáticos" else parse_json3(body)) if body.strip() else []
        print(f"      {label} ({key}): {len(parsed)} líneas; primeras: {[t for _, t in parsed[:6]]}")


def main():
    videos = sys.argv[1:] or VIDEOS
    for v in videos:
        try:
            probe(v)
            probe_video_lyrics(v)
        except Exception as e:  # noqa: BLE001 - es un diagnóstico: se cuenta y se sigue
            print(f"    ERROR: {type(e).__name__}: {e}")
            problemas.append(f"{v}: {type(e).__name__}: {e}")
    # también una canción (no un videoclip): sus tiempos son los de la letra
    for v in songs_in_queue[:2]:
        try:
            probe(v, follow_counterpart=False)
        except Exception as e:  # noqa: BLE001
            print(f"    ERROR: {type(e).__name__}: {e}")
            problemas.append(f"{v}: {type(e).__name__}: {e}")
    print("\nvisitorData recibido:", bool(visitor_data))
    if problemas:
        print("\nPROBLEMAS:")
        for p in problemas:
            print(" -", p)
        sys.exit(1)
    print("\nTodo responde como espera la app.")


if __name__ == "__main__":
    main()
