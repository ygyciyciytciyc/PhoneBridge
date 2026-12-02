#!/usr/bin/env python3
"""Authenticated YTMusic helper for the ML4W Notes command backend.

Playlist name resolution deliberately searches the authenticated user's library
instead of the public catalogue. Some accounts return an empty list from
get_library_playlists() even while YouTube Music's own library browse UI shows
playlists, so this helper has three library-only resolution paths:
  1) search(..., filter="playlists", scope="library")
  2) get_library_playlists(limit=None)
  3) raw authenticated FEmusic_liked_playlists /browse parsing
"""
from __future__ import annotations

import argparse
import json
import os
import random
from pathlib import Path
from typing import Any

from ytmusicapi import YTMusic

XDG_CONFIG = Path(os.environ.get("XDG_CONFIG_HOME", Path.home() / ".config")).expanduser()
AUTH_FILE = XDG_CONFIG / "ytmusic-quickshell" / "browser.json"


def emit(obj: Any) -> None:
    print(json.dumps(obj, ensure_ascii=False))


def ytm() -> YTMusic:
    if not AUTH_FILE.is_file():
        raise RuntimeError(f"YTMusic auth file missing: {AUTH_FILE}")
    return YTMusic(str(AUTH_FILE), language="en")


def artist_text(item: dict[str, Any]) -> str:
    artists = item.get("artists") or []
    names = [a.get("name", "") for a in artists if isinstance(a, dict)]
    return ", ".join(x for x in names if x)


def song_record(item: dict[str, Any]) -> dict[str, Any] | None:
    video_id = item.get("videoId")
    if not video_id:
        return None
    album = item.get("album")
    return {
        "videoId": str(video_id),
        "title": item.get("title") or "Unknown title",
        "artist": artist_text(item),
        "album": album.get("name") if isinstance(album, dict) else album,
    }


def search_song(query: str, index: int) -> dict[str, Any]:
    results = ytm().search(query, filter="songs", limit=max(20, index))
    songs = [r for r in (song_record(x) for x in results) if r]
    if index < 1 or index > len(songs):
        raise RuntimeError(f"search returned {len(songs)} playable songs; requested #{index}")
    return {"song": songs[index - 1], "count": len(songs)}


def normalize_playlist(item: Any, source: str) -> dict[str, Any] | None:
    if not isinstance(item, dict):
        return None
    title = str(item.get("title") or "").strip()
    playlist_id = item.get("playlistId") or item.get("browseId")
    if not isinstance(playlist_id, str):
        return None
    if playlist_id.startswith("VL"):
        playlist_id = playlist_id[2:]
    if not title or not playlist_id:
        return None
    return {"title": title, "playlistId": playlist_id, "source": source}


def _walk(obj: Any):
    if isinstance(obj, dict):
        yield obj
        for value in obj.values():
            yield from _walk(value)
    elif isinstance(obj, list):
        for value in obj:
            yield from _walk(value)


def _text_value(obj: Any) -> str:
    if isinstance(obj, str):
        return obj.strip()
    if not isinstance(obj, dict):
        return ""
    simple = obj.get("simpleText")
    if isinstance(simple, str) and simple.strip():
        return simple.strip()
    runs = obj.get("runs")
    if isinstance(runs, list):
        return "".join(
            str(run.get("text") or "")
            for run in runs if isinstance(run, dict)
        ).strip()
    return ""


def _playlist_id_from_renderer(renderer: dict[str, Any]) -> str | None:
    for node in _walk(renderer):
        browse_id = node.get("browseId")
        if isinstance(browse_id, str) and browse_id.startswith("VL") and len(browse_id) > 2:
            return browse_id[2:]
    return None


def _renderer_title(renderer: dict[str, Any]) -> str:
    for key in ("title", "headline", "text"):
        value = _text_value(renderer.get(key))
        if value:
            return value
    columns = renderer.get("flexColumns")
    if isinstance(columns, list):
        for col in columns:
            if not isinstance(col, dict):
                continue
            inner = col.get("musicResponsiveListItemFlexColumnRenderer")
            if isinstance(inner, dict):
                value = _text_value(inner.get("text"))
                if value:
                    return value
    return ""


def raw_library_playlists(api: YTMusic) -> list[dict[str, Any]]:
    send = getattr(api, "_send_request", None)
    if not callable(send):
        return []
    try:
        response = send("browse", {"browseId": "FEmusic_liked_playlists"})
    except Exception:
        return []
    if not isinstance(response, dict):
        return []

    renderer_keys = (
        "musicTwoRowItemRenderer",
        "musicResponsiveListItemRenderer",
        "musicGridItemRenderer",
        "gridPlaylistRenderer",
    )
    found: dict[str, dict[str, Any]] = {}
    for node in _walk(response):
        for key in renderer_keys:
            renderer = node.get(key)
            if not isinstance(renderer, dict):
                continue
            playlist_id = _playlist_id_from_renderer(renderer)
            title = _renderer_title(renderer)
            if not playlist_id or not title:
                continue
            if title.casefold() in {"playlists", "new playlist", "add playlist"}:
                continue
            found.setdefault(playlist_id, {
                "title": title,
                "playlistId": playlist_id,
                "source": "raw-browse",
            })
    return list(found.values())


def library_search(api: YTMusic, name: str) -> list[dict[str, Any]]:
    try:
        raw = api.search(
            name,
            filter="playlists",
            scope="library",
            limit=50,
            ignore_spelling=True,
        ) or []
    except TypeError:
        # Older ytmusicapi builds may not accept ignore_spelling here.
        raw = api.search(name, filter="playlists", scope="library", limit=50) or []
    except Exception:
        return []
    return [p for p in (normalize_playlist(x, "library-search") for x in raw) if p]


def library_listing(api: YTMusic) -> list[dict[str, Any]]:
    try:
        raw = api.get_library_playlists(limit=None) or []
    except Exception:
        return []
    return [p for p in (normalize_playlist(x, "library-list") for x in raw) if p]


def choose_playlist(name: str) -> dict[str, Any]:
    api = ytm()
    needle = name.casefold().strip()
    seen: set[str] = set()
    all_candidates: list[dict[str, Any]] = []

    # Search is first because it asks YouTube Music's authenticated library for
    # this exact text instead of depending on one specific library page layout.
    for group in (
        library_search(api, name),
        library_listing(api),
        raw_library_playlists(api),
    ):
        for p in group:
            pid = str(p.get("playlistId") or "")
            if not pid or pid in seen:
                continue
            seen.add(pid)
            all_candidates.append(p)

        exact = [p for p in all_candidates if str(p.get("title", "")).casefold().strip() == needle]
        if exact:
            return exact[0]

    partial = [p for p in all_candidates if needle in str(p.get("title", "")).casefold()]
    if partial:
        # Prefer the shortest partial title; it is normally the most specific.
        partial.sort(key=lambda p: (len(str(p.get("title", ""))), str(p.get("title", "")).casefold()))
        return partial[0]

    names = [str(p.get("title") or "") for p in all_candidates if p.get("title")]
    hint = "; library has: " + ", ".join(names[:15]) if names else ""
    raise RuntimeError(f'playlist "{name}" was not found in your authenticated YouTube Music library{hint}')


def playlist_info(name: str) -> dict[str, Any]:
    picked = choose_playlist(name)
    return {"playlist": picked}


def playlist_tracks(name: str) -> dict[str, Any]:
    api = ytm()
    picked = choose_playlist(name)
    full = api.get_playlist(picked["playlistId"], limit=None)
    tracks = [r for r in (song_record(x) for x in (full.get("tracks") or [])) if r]
    if not tracks:
        raise RuntimeError(f'playlist "{picked["title"]}" contains no playable tracks')
    return {"playlist": picked, "tracks": tracks}


def list_playlists() -> dict[str, Any]:
    api = ytm()
    merged: dict[str, dict[str, Any]] = {}
    for group in (library_listing(api), raw_library_playlists(api)):
        for p in group:
            merged.setdefault(p["playlistId"], p)
    return {
        "count": len(merged),
        "playlists": list(merged.values()),
    }


def history(which: str) -> dict[str, Any]:
    items = [r for r in (song_record(x) for x in ytm().get_history()) if r]
    if not items:
        raise RuntimeError("YouTube Music history is empty")
    if which.casefold() == "random":
        chosen = random.choice(items)
        index = items.index(chosen) + 1
    else:
        index = int(which)
        if index < 1 or index > len(items):
            raise RuntimeError(f"history has {len(items)} playable entries; requested #{index}")
        chosen = items[index - 1]
    return {"song": chosen, "historyIndex": index, "count": len(items)}


def recommendation(current_video_id: str | None) -> dict[str, Any]:
    api = ytm()
    candidates: list[dict[str, Any]] = []
    if current_video_id:
        try:
            watch = api.get_watch_playlist(videoId=current_video_id, limit=25, radio=True)
            for item in watch.get("tracks") or []:
                rec = song_record(item)
                if rec and rec["videoId"] != current_video_id:
                    candidates.append(rec)
        except Exception:
            pass
    if not candidates:
        for row in api.get_home(limit=6):
            for item in row.get("contents") or []:
                rec = song_record(item)
                if rec:
                    candidates.append(rec)
    if not candidates:
        candidates = [r for r in (song_record(x) for x in api.get_history()) if r]
    if not candidates:
        raise RuntimeError("could not find a playable personalized recommendation")
    return {"song": random.choice(candidates), "candidateCount": len(candidates)}


def doctor() -> dict[str, Any]:
    result = {"authFile": str(AUTH_FILE), "authExists": AUTH_FILE.is_file()}
    if not AUTH_FILE.is_file():
        result.update(ok=False, error="browser authentication JSON is missing")
        return result
    try:
        api = ytm()
        # Keep the health check conservative: an empty playlist list is still a
        # successful authenticated request on this account. Playlist *resolution*
        # uses the library-search/raw-browse fallbacks above.
        listed = api.get_library_playlists(limit=1)
        result["libraryPlaylists"] = len(listed or [])
        result["ok"] = True
    except Exception as exc:
        try:
            hist = api.get_history()
            result["historyEntries"] = len(hist or [])
            result["ok"] = True
            result["warning"] = str(exc) or exc.__class__.__name__
        except Exception as second:
            result["ok"] = False
            result["error"] = str(second) or repr(second) or second.__class__.__name__
    return result


def main() -> int:
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)

    s = sub.add_parser("search")
    s.add_argument("query")
    s.add_argument("index", type=int)

    pi = sub.add_parser("playlist-info")
    pi.add_argument("name")

    pl = sub.add_parser("playlist")
    pl.add_argument("name")

    sub.add_parser("playlists")

    h = sub.add_parser("history")
    h.add_argument("which")

    r = sub.add_parser("recommend")
    r.add_argument("--current-video-id", default="")

    sub.add_parser("doctor")

    args = p.parse_args()
    try:
        if args.cmd == "search":
            out = search_song(args.query, args.index)
        elif args.cmd == "playlist-info":
            out = playlist_info(args.name)
        elif args.cmd == "playlist":
            out = playlist_tracks(args.name)
        elif args.cmd == "playlists":
            out = list_playlists()
        elif args.cmd == "history":
            out = history(args.which)
        elif args.cmd == "recommend":
            out = recommendation(args.current_video_id or None)
        else:
            out = doctor()
        emit({"ok": True, **out})
        return 0
    except Exception as exc:
        emit({"ok": False, "error": str(exc) or repr(exc) or exc.__class__.__name__})
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
