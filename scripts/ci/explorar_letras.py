#!/usr/bin/env python3
"""Exploración (temporal): qué responden las posibles fuentes nuevas de letras desde GitHub Actions."""
import base64
import json
import re
import time
import urllib.error
import urllib.parse
import urllib.request
import zlib

UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
SONGS = [
    ("DtMF", "Bad Bunny", 237),
    ("Despacito", "Luis Fonsi", 229),
    ("Si Antes Te Hubiera Conocido", "KAROL G", 195),
    ("Ella Baila Sola", "Eslabon Armado", 165),
    ("Tu Falta De Querer", "Mon Laferte", 290),
    ("Lamento Boliviano", "Enanitos Verdes", 222),
    ("Bohemian Rhapsody", "Queen", 355),
]


def http(url, data=None, headers=None, method=None, timeout=20):
    h = {"User-Agent": UA}
    h.update(headers or {})
    if isinstance(data, (dict, list)):
        data = json.dumps(data).encode()
        h.setdefault("Content-Type", "application/json")
    elif isinstance(data, str):
        data = data.encode()
    req = urllib.request.Request(url, data=data, headers=h, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read()
            if r.headers.get("Content-Encoding") == "gzip":
                raw = zlib.decompress(raw, 16 + zlib.MAX_WBITS)
            return r.status, raw.decode("utf-8", "replace"), dict(r.headers)
    except urllib.error.HTTPError as e:
        body = e.read().decode("utf-8", "replace")
        return e.code, body, dict(e.headers)
    except Exception as e:  # noqa
        return -1, repr(e), {}


def short(o, n=600):
    s = json.dumps(o, ensure_ascii=False) if not isinstance(o, str) else o
    return s if len(s) <= n else s[:n] + f"…(+{len(s) - n})"


def title(t):
    print("\n" + "=" * 100 + "\n" + t + "\n" + "=" * 100, flush=True)


# ---------------------------------------------------------------------------------------------------------------
# YouTube (web): buscar vídeos y ver "Música de este vídeo" y la descripción
# ---------------------------------------------------------------------------------------------------------------
YT = "https://www.youtube.com/youtubei/v1/"


def yt_ctx(version):
    return {"client": {"clientName": "WEB", "clientVersion": version, "hl": "es", "gl": "MX"}, "user": {}}


def yt(endpoint, body, version):
    return http(YT + endpoint + "?prettyPrint=false", body,
                {"Origin": "https://www.youtube.com", "Referer": "https://www.youtube.com/",
                 "X-Youtube-Client-Name": "1", "X-Youtube-Client-Version": version})


def find_keys(o, pred, path="", out=None, depth=0):
    if out is None:
        out = []
    if depth > 40:
        return out
    if isinstance(o, dict):
        for k, v in o.items():
            p = path + "." + k
            if pred(k):
                out.append((p, v))
            find_keys(v, pred, p, out, depth + 1)
    elif isinstance(o, list):
        for i, v in enumerate(o):
            find_keys(v, pred, path + f"[{i}]", out, depth + 1)
    return out


def explore_youtube():
    title("YouTube web: versión de cliente")
    versions = [time.strftime("2.%Y%m%d.01.00", time.gmtime(time.time() - 2 * 86400)), "2.20250101.01.00"]
    version = None
    for v in versions:
        code, body, _ = yt("search", {"context": yt_ctx(v), "query": "despacito letra"}, v)
        print(v, code, len(body))
        if code == 200:
            version = v
            break
    if not version:
        print("SIN CLIENTE WEB")
        return
    queries = ["despacito letra", "dtmf bad bunny letra", "ella baila sola cover", "bohemian rhapsody lyrics",
               "si antes te hubiera conocido karol g letra", "tu falta de querer mon laferte en vivo"]
    for q in queries:
        code, body, _ = yt("search", {"context": yt_ctx(version), "query": q}, version)
        data = json.loads(body) if code == 200 else {}
        vids = [v for _, v in find_keys(data, lambda k: k == "videoRenderer")][:3]
        for vr in vids:
            vid = vr.get("videoId")
            t = "".join(r.get("text", "") for r in (vr.get("title") or {}).get("runs", []))
            owner = "".join(r.get("text", "") for r in (vr.get("ownerText") or {}).get("runs", []))
            title(f"next {vid} | {t} | {owner}")
            c2, b2, _ = yt("next", {"context": yt_ctx(version), "videoId": vid}, version)
            if c2 != 200:
                print("next", c2, b2[:200])
                continue
            nd = json.loads(b2)
            music = find_keys(nd, lambda k: "usic" in k and "Renderer" in k or k in ("videoAttributeViewModel", "carouselLockupRenderer", "infoRowRenderer"))
            seen = set()
            for p, v in music:
                key = p.split(".")[-1]
                if key in seen and key != "infoRowRenderer":
                    continue
                seen.add(key)
                print("  ", p[-160:], "=>", short(v, 900))
            desc = find_keys(nd, lambda k: k == "attributedDescriptionBodyText")
            if desc:
                print("  DESCRIPCIÓN:", short(desc[0][1].get("content", ""), 300))
            else:
                d2 = find_keys(nd, lambda k: k == "description")
                print("  (sin attributedDescriptionBodyText)", [p for p, _ in d2][:5])


# ---------------------------------------------------------------------------------------------------------------
# YouTube Music: búsqueda de canciones
# ---------------------------------------------------------------------------------------------------------------
def explore_ytm_search():
    title("YouTube Music: buscar canciones")
    version = time.strftime("1.%Y%m%d.01.00", time.gmtime())
    for t, a, d in SONGS[:4]:
        body = {"context": {"client": {"clientName": "WEB_REMIX", "clientVersion": version, "hl": "es", "gl": "MX"}, "user": {}},
                "query": f"{a} {t}", "params": "EgWKAQIIAWoMEA4QChADEAQQCRAF"}
        code, raw, _ = http("https://music.youtube.com/youtubei/v1/search?prettyPrint=false", body,
                            {"Origin": "https://music.youtube.com", "Referer": "https://music.youtube.com/"})
        print(f"\n[{t} - {a}] HTTP {code}")
        if code != 200:
            print(raw[:300])
            continue
        data = json.loads(raw)
        items = [v for _, v in find_keys(data, lambda k: k == "musicResponsiveListItemRenderer")][:3]
        for it in items:
            cols = it.get("flexColumns", [])
            texts = []
            for c in cols:
                runs = (((c.get("musicResponsiveListItemFlexColumnRenderer") or {}).get("text") or {}).get("runs") or [])
                texts.append(" | ".join(r.get("text", "") for r in runs))
            vid = ((it.get("playlistItemData") or {}).get("videoId"))
            mvt = find_keys(it, lambda k: k == "musicVideoType")
            print("  ", vid, texts, mvt[0][1] if mvt else "")
        if items:
            print("   primer item (crudo):", short(items[0], 1500))


# ---------------------------------------------------------------------------------------------------------------
# Musixmatch (API de la app de escritorio)
# ---------------------------------------------------------------------------------------------------------------
MXM = "https://apic-desktop.musixmatch.com/ws/1.1/"
MXM_HEADERS = {"Cookie": "AWSELBCORS=0; AWSELB=0", "Authority": "apic-desktop.musixmatch.com"}


def mxm(action, params):
    params = dict(params)
    params["app_id"] = "web-desktop-app-v1.0"
    params["t"] = str(int(time.time() * 1000))
    code, body, headers = http(MXM + action + "?" + urllib.parse.urlencode(params), headers=MXM_HEADERS)
    return code, body, headers


def explore_musixmatch():
    title("Musixmatch")
    token = None
    for attempt in range(3):
        code, body, headers = mxm("token.get", {"user_language": "es"})
        print("token.get", code, short(body, 400), "set-cookie:", short(headers.get("Set-Cookie", ""), 200))
        try:
            d = json.loads(body)
            if d["message"]["header"]["status_code"] == 200:
                token = d["message"]["body"]["user_token"]
                break
        except Exception as e:  # noqa
            print("  error", e)
        time.sleep(5)
    if not token:
        print("SIN TOKEN")
        return
    for t, a, d in SONGS:
        code, body, _ = mxm("macro.subtitles.get", {
            "format": "json", "namespace": "lyrics_richsynched", "subtitle_format": "mxm",
            "q_track": t, "q_artist": a, "q_duration": str(d), "f_subtitle_length": str(d), "usertoken": token})
        print(f"\n[{t} - {a}] HTTP {code} {len(body)}")
        try:
            m = json.loads(body)["message"]
            print("  header:", short(m.get("header"), 200))
            calls = (m.get("body") or {}).get("macro_calls") or {}
            for name, call in calls.items():
                h = (call.get("message") or {}).get("header")
                b = (call.get("message") or {}).get("body")
                print("  ", name, short(h, 200))
                if name == "matcher.track.get" and isinstance(b, dict):
                    tr = b.get("track", {})
                    print("     track:", {k: tr.get(k) for k in ("track_id", "track_name", "artist_name", "album_name", "track_length", "has_lyrics", "has_subtitles", "has_richsync", "instrumental", "track_isrc")})
                if name == "track.lyrics.get" and isinstance(b, dict):
                    ly = b.get("lyrics") or {}
                    print("     lyrics:", {k: ly.get(k) for k in ("restricted", "instrumental", "lyrics_language", "lyrics_copyright")}, short(ly.get("lyrics_body", ""), 160))
                if name == "track.subtitles.get" and isinstance(b, dict):
                    sl = b.get("subtitle_list") or []
                    if sl:
                        sub = sl[0].get("subtitle", {})
                        print("     subtitle:", {k: sub.get(k) for k in ("subtitle_length", "subtitle_language", "restricted")}, short(sub.get("subtitle_body", ""), 300))
                    else:
                        print("     subtitle: vacío", short(b, 200))
        except Exception as e:  # noqa
            print("  error", e, body[:300])
        time.sleep(1)
    # búsqueda libre
    code, body, _ = mxm("track.search", {"q": "bad bunny dtmf", "page_size": "5", "page": "1", "s_track_rating": "desc", "usertoken": token, "format": "json"})
    print("\ntrack.search", code, short(body, 1200))


# ---------------------------------------------------------------------------------------------------------------
# NetEase
# ---------------------------------------------------------------------------------------------------------------
def explore_netease():
    title("NetEase")
    for t, a, d in SONGS[:5]:
        q = f"{t} {a}"
        code, body, _ = http("https://music.163.com/api/search/get?" + urllib.parse.urlencode({"s": q, "type": 1, "limit": 5}),
                             headers={"Referer": "https://music.163.com/", "Cookie": "appver=2.0.2"})
        print(f"\n[{q}] search HTTP {code}", short(body, 200))
        try:
            songs = json.loads(body)["result"]["songs"]
        except Exception:
            continue
        for s in songs[:3]:
            print("   ", s.get("id"), s.get("name"), [x.get("name") for x in s.get("artists", [])], s.get("duration"))
        if songs:
            sid = songs[0]["id"]
            c2, b2, _ = http(f"https://music.163.com/api/song/lyric?id={sid}&lv=1&kv=1&tv=-1",
                             headers={"Referer": "https://music.163.com/", "Cookie": "appver=2.0.2"})
            try:
                lrc = json.loads(b2).get("lrc", {}).get("lyric", "")
            except Exception:
                lrc = b2
            print("    lyric HTTP", c2, short(lrc, 300))


# ---------------------------------------------------------------------------------------------------------------
# KuGou
# ---------------------------------------------------------------------------------------------------------------
def explore_kugou():
    title("KuGou")
    for t, a, d in SONGS[:5]:
        q = f"{a} - {t}"
        code, body, _ = http("https://mobileservice.kugou.com/api/v3/search/song?" + urllib.parse.urlencode(
            {"version": 9108, "plat": 0, "pagesize": 8, "showtype": 0, "keyword": q}))
        print(f"\n[{q}] search HTTP {code}", short(body, 200))
        try:
            info = json.loads(body)["data"]["info"]
        except Exception:
            continue
        for s in info[:3]:
            print("   ", s.get("hash"), s.get("songname"), s.get("singername"), s.get("duration"))
        if not info:
            continue
        h = info[0]["hash"]
        c2, b2, _ = http("https://krcs.kugou.com/search?" + urllib.parse.urlencode(
            {"ver": 1, "man": "yes", "client": "mobi", "keyword": "", "duration": "", "hash": h, "album_audio_id": ""}))
        print("    krcs", c2, short(b2, 300))
        try:
            cand = json.loads(b2)["candidates"][0]
            c3, b3, _ = http("https://lyrics.kugou.com/download?" + urllib.parse.urlencode(
                {"fmt": "lrc", "charset": "utf8", "client": "pc", "ver": 1, "id": cand["id"], "accesskey": cand["accesskey"]}))
            content = json.loads(b3).get("content", "")
            print("    lrc:", short(base64.b64decode(content).decode("utf-8", "replace"), 300))
        except Exception as e:  # noqa
            print("    sin letra", e)


# ---------------------------------------------------------------------------------------------------------------
# Genius
# ---------------------------------------------------------------------------------------------------------------
def explore_genius():
    title("Genius")
    for t, a, d in SONGS[:5]:
        q = f"{a} {t}"
        code, body, _ = http("https://genius.com/api/search/song?" + urllib.parse.urlencode({"q": q, "per_page": 5}))
        print(f"\n[{q}] search HTTP {code}", short(body, 150))
        try:
            hits = json.loads(body)["response"]["sections"][0]["hits"]
        except Exception:
            continue
        for h in hits[:3]:
            r = h["result"]
            print("   ", r.get("id"), r.get("title"), "|", r.get("primary_artist", {}).get("name"), "|", r.get("url"), r.get("lyrics_state"), r.get("instrumental"))
        if hits:
            url = hits[0]["result"]["url"]
            c2, page, _ = http(url, headers={"Accept": "text/html", "Accept-Language": "es"})
            blocks = re.findall(r'<div[^>]+data-lyrics-container="true"[^>]*>', page)
            print("    page HTTP", c2, len(page), "contenedores:", len(blocks))
            idx = page.find('data-lyrics-container="true"')
            print("    trozo:", short(page[idx:idx + 700] if idx >= 0 else page[:300], 700))
            sid = hits[0]["result"]["id"]
            c3, emb, _ = http(f"https://genius.com/songs/{sid}/embed.js")
            print("    embed.js HTTP", c3, len(emb), short(emb[:400], 400))


def main():
    for f in (explore_youtube, explore_ytm_search, explore_musixmatch, explore_netease, explore_kugou, explore_genius):
        try:
            f()
        except Exception as e:  # noqa
            print("FALLO", f.__name__, repr(e))


if __name__ == "__main__":
    main()
