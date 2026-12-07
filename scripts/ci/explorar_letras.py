#!/usr/bin/env python3
"""Exploración (temporal, 2.ª): cobertura de cada fuente con canciones en español y fuentes de texto."""
import html
import json
import re
import time
import urllib.error
import urllib.parse
import urllib.request
import zlib

UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
MOBILE_UA = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
SONGS = [
    ("DtMF", "Bad Bunny"),
    ("Si Antes Te Hubiera Conocido", "KAROL G"),
    ("Ella Baila Sola", "Eslabon Armado"),
    ("Tu Falta De Querer", "Mon Laferte"),
    ("Lamento Boliviano", "Enanitos Verdes"),
    ("Amor Eterno", "Rocío Dúrcal"),
    ("El Rey", "Vicente Fernández"),
    ("AMG", "Natanael Cano"),
    ("Y LLORO", "Junior H"),
    ("La Planta", "Caos"),
    ("Coqueta", "Heredero"),
    ("Oye Mujer", "Raymix"),
    ("Hasta la Raíz", "Natalia Lafourcade"),
    ("Shape of You", "Ed Sheeran"),
]


def http(url, data=None, headers=None, timeout=20):
    h = {"User-Agent": UA}
    h.update(headers or {})
    if isinstance(data, (dict, list)):
        data = json.dumps(data).encode()
        h.setdefault("Content-Type", "application/json")
    elif isinstance(data, str):
        data = data.encode()
    req = urllib.request.Request(url, data=data, headers=h)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read()
            if r.headers.get("Content-Encoding") == "gzip":
                raw = zlib.decompress(raw, 16 + zlib.MAX_WBITS)
            return r.status, raw.decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")
    except Exception as e:  # noqa
        return -1, repr(e)


def short(s, n=300):
    s = s if isinstance(s, str) else json.dumps(s, ensure_ascii=False)
    s = s.replace("\n", " / ")
    return s if len(s) <= n else s[:n] + f"…(+{len(s) - n})"


def head(t):
    print("\n" + "=" * 100 + "\n" + t + "\n" + "=" * 100, flush=True)


def find_keys(o, pred, out=None):
    if out is None:
        out = []
    if isinstance(o, dict):
        for k, v in o.items():
            if pred(k):
                out.append(v)
            find_keys(v, pred, out)
    elif isinstance(o, list):
        for v in o:
            find_keys(v, pred, out)
    return out


def runs(o):
    if not isinstance(o, dict):
        return ""
    if "runs" in o:
        return "".join(r.get("text", "") for r in o["runs"])
    return o.get("simpleText", "")


# ---------------------------------------------------------------------------------------------------------------
YTM = "https://music.youtube.com/youtubei/v1/"
visitor = None


def ytm(endpoint, body, client="WEB_REMIX", version=None):
    global visitor
    version = version or time.strftime("1.%Y%m%d.01.00", time.gmtime())
    ctx = {"client": {"clientName": client, "clientVersion": version, "hl": "es", "gl": "MX"}, "user": {}}
    if visitor:
        ctx["client"]["visitorData"] = visitor
    body = dict(body, context=ctx)
    h = {"Origin": "https://music.youtube.com", "Referer": "https://music.youtube.com/"}
    if visitor:
        h["X-Goog-Visitor-Id"] = visitor
    code, raw = http(YTM + endpoint + "?prettyPrint=false", body, h)
    if code != 200:
        return None
    d = json.loads(raw)
    visitor = (d.get("responseContext") or {}).get("visitorData") or visitor
    return d


def ytm_cover(title, artist):
    d = ytm("search", {"query": f"{artist} {title}", "params": "EgWKAQIIAWoMEA4QChADEAQQCRAF"})
    if not d:
        return "search falló"
    items = find_keys(d, lambda k: k == "musicResponsiveListItemRenderer")
    if not items:
        return "sin resultados"
    it = items[0]
    vid = (it.get("playlistItemData") or {}).get("videoId")
    cols = [runs((c.get("musicResponsiveListItemFlexColumnRenderer") or {}).get("text")) for c in it.get("flexColumns", [])]
    nd = ytm("next", {"videoId": vid, "isAudioOnly": True})
    browse = None
    for tab in find_keys(nd, lambda k: k == "tabRenderer"):
        b = ((tab.get("endpoint") or {}).get("browseEndpoint") or {})
        pt = (((b.get("browseEndpointContextSupportedConfigs") or {}).get("browseEndpointContextMusicConfig") or {}).get("pageType"))
        if pt == "MUSIC_PAGE_TYPE_TRACK_LYRICS":
            browse = b.get("browseId")
    if not browse:
        return f"{vid} {cols[:2]} -> sin pestaña de letra"
    a = ytm("browse", {"browseId": browse}, "ANDROID_MUSIC", "7.21.50")
    timed = find_keys(a or {}, lambda k: k == "timedLyricsData")
    if timed and timed[0]:
        return f"{vid} {cols[:2]} -> CON TIEMPOS ({len(timed[0])} líneas)"
    w = ytm("browse", {"browseId": browse})
    desc = find_keys(w or {}, lambda k: k == "musicDescriptionShelfRenderer")
    if desc:
        return f"{vid} {cols[:2]} -> texto: {short(runs(desc[0].get('description')), 60)}"
    return f"{vid} {cols[:2]} -> pestaña sin letra"


# ---------------------------------------------------------------------------------------------------------------
def lrclib(title, artist):
    code, raw = http("https://lrclib.net/api/search?" + urllib.parse.urlencode({"track_name": title, "artist_name": artist}),
                     headers={"User-Agent": "YTDLnis (https://github.com/deniscerri/ytdlnis)"})
    try:
        arr = json.loads(raw)
    except Exception:
        return f"HTTP {code}"
    if not arr:
        return "nada"
    s = sum(1 for x in arr if x.get("syncedLyrics"))
    return f"{len(arr)} resultados, {s} con tiempos; 1.º: {arr[0].get('trackName')} - {arr[0].get('artistName')}"


def netease(title, artist):
    code, raw = http("https://music.163.com/api/search/get?" + urllib.parse.urlencode({"s": f"{title} {artist}", "type": 1, "limit": 8}),
                     headers={"Referer": "https://music.163.com/"})
    try:
        songs = json.loads(raw)["result"].get("songs") or []
    except Exception:
        return f"HTTP {code} {short(raw, 100)}"
    if not songs:
        return "nada"
    s = songs[0]
    c2, r2 = http(f"https://music.163.com/api/song/lyric?id={s['id']}&lv=1&tv=-1", headers={"Referer": "https://music.163.com/"})
    try:
        j = json.loads(r2)
        lrc = (j.get("lrc") or {}).get("lyric") or ""
    except Exception:
        lrc = ""
    lines = [l for l in lrc.splitlines() if re.match(r"\[\d+:\d+", l)]
    return f"{s['name']} - {[a['name'] for a in s.get('artists', [])]} {s.get('duration')}ms -> {len(lines)} líneas con tiempo; {short(' | '.join(lines[2:4]), 90)}"


# ---------------------------------------------------------------------------------------------------------------
def letras(title, artist):
    q = f"{artist} {title}"
    code, raw = http("https://solr.sscdn.co/letras/m1/?" + urllib.parse.urlencode({"q": q, "wt": "json", "callback": "LetrasSug"}),
                     headers={"Referer": "https://www.letras.com/"})
    m = re.search(r"LetrasSug\((.*)\)\s*;?\s*$", raw, re.S)
    if not m:
        return f"search HTTP {code} {short(raw, 150)}"
    try:
        docs = json.loads(m.group(1))["response"]["docs"]
    except Exception as e:  # noqa
        return f"json? {e} {short(m.group(1), 150)}"
    songs = [d for d in docs if d.get("t") == "2" or d.get("url")]
    if not songs:
        return "nada " + short(docs[:2], 200)
    d = songs[0]
    url = f"https://www.letras.com/{d.get('dns')}/{d.get('url')}/"
    c2, page = http(url, headers={"Accept-Language": "es"})
    m2 = re.search(r'<div class="lyric-original">(.*?)</div>', page, re.S)
    if not m2:
        idx = page.find("lyric")
        return f"{short(d, 200)} page HTTP {c2} sin lyric-original; {short(page[idx:idx + 200], 200)}"
    text = m2.group(1)
    text = re.sub(r"<br\s*/?>", "\n", text)
    text = re.sub(r"</p>\s*<p>", "\n\n", text)
    text = html.unescape(re.sub(r"<[^>]+>", "", text)).strip()
    return f"{d.get('txt')} - {d.get('art')} ({url}) -> {len(text.splitlines())} líneas: {short(text, 120)}"


# ---------------------------------------------------------------------------------------------------------------
def genius_try():
    head("Genius: otros intentos")
    for ua in (UA, MOBILE_UA):
        for url in ("https://genius.com/api/search/multi?q=bad%20bunny%20dtmf", "https://genius.com/api/search/song?q=bad%20bunny%20dtmf",
                    "https://genius.com/Bad-bunny-dtmf-lyrics"):
            code, raw = http(url, headers={"User-Agent": ua, "Accept": "application/json, text/html"})
            print(code, url, "mobile" if ua == MOBILE_UA else "desktop", short(raw, 80))
    # página archivada, para probar el lector de letras
    code, raw = http("https://archive.org/wayback/available?url=genius.com/Bad-bunny-dtmf-lyrics")
    print("wayback", code, short(raw, 300))
    try:
        snap = json.loads(raw)["archived_snapshots"]["closest"]["url"]
    except Exception:
        return
    snap = re.sub(r"/web/(\d+)/", r"/web/\1id_/", snap)
    code, page = http(snap)
    print("archivada", code, len(page))
    for m in re.finditer(r'<div[^>]*data-lyrics-container="true"[^>]*>', page):
        print("  contenedor:", m.group(0)[:200])
    i = page.find('data-lyrics-container="true"')
    print("  trozo:", page[i:i + 2500].replace("\n", " "))
    j = page.find('data-lyrics-container="true"', i + 10)
    if j > 0:
        print("  trozo 2:", page[j:j + 800].replace("\n", " "))


# ---------------------------------------------------------------------------------------------------------------
def deezer_try():
    head("Deezer anónimo")
    code, raw = http("https://auth.deezer.com/login/anonymous?jo=p&rto=c&i=c")
    print("auth", code, short(raw, 200))
    try:
        jwt = json.loads(raw)["jwt"]
    except Exception:
        return
    code, raw = http("https://api.deezer.com/search?" + urllib.parse.urlencode({"q": 'artist:"Bad Bunny" track:"DtMF"'}))
    try:
        tid = json.loads(raw)["data"][0]["id"]
    except Exception:
        print("search", code, short(raw, 200))
        return
    q = {"operationName": "SynchronizedTrackLyrics", "variables": {"trackId": str(tid)},
         "query": "query SynchronizedTrackLyrics($trackId: String!) { track(trackId: $trackId) { id lyrics { id text copyright writers synchronizedLines { lrcTimestamp line duration } } } }"}
    code, raw = http("https://pipe.deezer.com/api", q, {"Authorization": "Bearer " + jwt})
    print("lyrics", code, short(raw, 600))


def simpmusic_try():
    head("SimpMusic (por vídeo)")
    for vid in ("TiebZllW8As", "kJQP7kiw5Fk", "mi-JD4jGVUQ"):
        code, raw = http(f"https://api-lyrics.simpmusic.org/v1/{vid}")
        print(vid, code, short(raw, 300))


def ovh_try():
    head("lyrics.ovh")
    for t, a in SONGS[:3]:
        code, raw = http(f"https://api.lyrics.ovh/v1/{urllib.parse.quote(a)}/{urllib.parse.quote(t)}", timeout=15)
        print(a, t, code, short(raw, 150))


def main():
    head("Cobertura por canción")
    for t, a in SONGS:
        print(f"\n### {t} — {a}", flush=True)
        for name, f in (("YTM", ytm_cover), ("LRCLIB", lrclib), ("NetEase", netease), ("letras.com", letras)):
            try:
                print(f"  {name:10}: {f(t, a)}", flush=True)
            except Exception as e:  # noqa
                print(f"  {name:10}: FALLO {e!r}")
    for f in (genius_try, deezer_try, simpmusic_try, ovh_try):
        try:
            f()
        except Exception as e:  # noqa
            print("FALLO", f.__name__, repr(e))


if __name__ == "__main__":
    main()
