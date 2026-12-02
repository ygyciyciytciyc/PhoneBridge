#!/usr/bin/env python3
"""Command backend for the ML4W Notes + Calculator popup.

The notes editor remains one plain text file. Slash commands are parsed from a
single completed line and call external integrations without turning notes.txt
into a database.
"""
from __future__ import annotations

import argparse
import fcntl
import hashlib
import importlib.util
import json
import math
import os
import random
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import uuid
import wave
from dataclasses import dataclass
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
from typing import Any
from zoneinfo import ZoneInfo

HOME = Path.home()
XDG_CONFIG = Path(os.environ.get("XDG_CONFIG_HOME", HOME / ".config")).expanduser()
XDG_DATA = Path(os.environ.get("XDG_DATA_HOME", HOME / ".local/share")).expanduser()
NOTES_FILE = XDG_DATA / "ml4w-notes" / "notes.txt"
STATE_DIR = XDG_DATA / "ml4w-notes" / "integrations"
CONFIG_DIR = XDG_CONFIG / "ml4w-notes"
CONFIG_FILE = CONFIG_DIR / "integrations.json"
REMINDERS_FILE = STATE_DIR / "reminders.json"
COUNTDOWN_FILE = STATE_DIR / "countdown.json"
MELODY_FILE = STATE_DIR / "reminder.wav"
TICK_LOCK_FILE = STATE_DIR / "reminders.lock"
YTM_AUTH = XDG_CONFIG / "ytmusic-quickshell" / "browser.json"
YTM_VENV_PY = XDG_DATA / "quickshell-ytmusic" / "venv/bin/python"
YTM_BRIDGE = Path(__file__).with_name("YtMusicBridge.py")
YTM_EXISTING_HELPER = XDG_DATA / "quickshell-ytmusic" / "ytmusic_data.py"
XDG_CACHE = Path(os.environ.get("XDG_CACHE_HOME", HOME / ".cache")).expanduser()
WEATHER_BACKEND = Path(__file__).resolve().parents[1] / "weather" / "WeatherBackend.py"
WEATHER_RELOAD_SIGNAL = XDG_CACHE / "ml4w-weather" / "reload.request.json"

DEFAULT_CONFIG = {
    "pear": {
        "base_url": "http://127.0.0.1:26538",
        "bearer_token": ""
    },
    "obsidian": {
        "vault": ""
    },
    "reminders": {
        "play_melody": True,
        "notification_timeout_ms": 15000
    }
}

DIVIDER_RE = re.compile(r"^\s*────\s+\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\s+────\s*$")
KNOWN_COMMAND_RE = re.compile(r"/(?:delete(?:\s|$)|move\s+|weather(?:/|\s|$)|yt(?:/|\s|$)|obs/|calendar\s+add|add\s+|reminder\s+|countdown\s+)", re.I)


class CommandError(RuntimeError):
    pass


def ensure_dirs() -> None:
    STATE_DIR.mkdir(parents=True, exist_ok=True)
    CONFIG_DIR.mkdir(parents=True, exist_ok=True)


def merge_dict(base: dict[str, Any], extra: dict[str, Any]) -> dict[str, Any]:
    out = json.loads(json.dumps(base))
    for k, v in (extra or {}).items():
        if isinstance(v, dict) and isinstance(out.get(k), dict):
            out[k].update(v)
        else:
            out[k] = v
    return out


def load_config() -> dict[str, Any]:
    ensure_dirs()
    if not CONFIG_FILE.exists():
        atomic_write_json(CONFIG_FILE, DEFAULT_CONFIG)
        return json.loads(json.dumps(DEFAULT_CONFIG))
    try:
        return merge_dict(DEFAULT_CONFIG, json.loads(CONFIG_FILE.read_text(encoding="utf-8")))
    except Exception:
        return json.loads(json.dumps(DEFAULT_CONFIG))


def atomic_write_json(path: Path, obj: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    payload = json.dumps(obj, ensure_ascii=False, indent=2) + "\n"
    fd, tmp = tempfile.mkstemp(prefix=path.name + ".", dir=str(path.parent))
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            f.write(payload)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, path)
    finally:
        try:
            os.unlink(tmp)
        except FileNotFoundError:
            pass


def emit(obj: Any) -> None:
    print(json.dumps(obj, ensure_ascii=False))


def result(ok: bool, message: str, **extra: Any) -> dict[str, Any]:
    return {"ok": ok, "message": message, **extra}


def clean_name(value: str) -> str:
    value = value.strip()
    if value.startswith("(") and value.endswith(")"):
        value = value[1:-1].strip()
    return value


def parse_duration(token: str) -> tuple[int, str]:
    m = re.fullmatch(r"\s*(\d+(?:\.\d+)?)\s*([mhd])\s*", token, re.I)
    if not m:
        raise CommandError("reminder duration must look like 30m, 1h or 2d")
    value = float(m.group(1))
    unit = m.group(2).lower()
    factor = {"m": 60, "h": 3600, "d": 86400}[unit]
    seconds = int(round(value * factor))
    if seconds <= 0:
        raise CommandError("reminder duration must be greater than zero")
    pretty_value = int(value) if value.is_integer() else value
    return seconds, f"{pretty_value}{unit}"


def split_optional_reminder(line: str) -> tuple[str, int | None, str | None]:
    m = re.search(r"\s*/\s*reminder\s+(\d+(?:\.\d+)?\s*[mhd])\s*$", line, re.I)
    if not m:
        return line.strip(), None, None
    seconds, label = parse_duration(m.group(1))
    return line[:m.start()].rstrip(), seconds, label


def parse_date_dmy(value: str) -> date:
    try:
        return datetime.strptime(value.strip(), "%d.%m.%Y").date()
    except ValueError as exc:
        raise CommandError("date must use DD.MM.YYYY") from exc


def parse_hm(value: str) -> tuple[int, int]:
    try:
        t = datetime.strptime(value.strip(), "%H:%M")
        return t.hour, t.minute
    except ValueError as exc:
        raise CommandError("time must use HH:MM") from exc


def system_timezone_name() -> str:
    # timedatectl gives the canonical IANA name on systemd systems.
    try:
        cp = subprocess.run(
            ["timedatectl", "show", "-p", "Timezone", "--value"],
            capture_output=True, text=True, timeout=2, check=False
        )
        name = cp.stdout.strip()
        if name:
            ZoneInfo(name)
            return name
    except Exception:
        pass
    try:
        target = os.path.realpath("/etc/localtime")
        marker = "/zoneinfo/"
        if marker in target:
            name = target.split(marker, 1)[1]
            ZoneInfo(name)
            return name
    except Exception:
        pass
    return "UTC"


def local_zone() -> ZoneInfo:
    try:
        return ZoneInfo(system_timezone_name())
    except Exception:
        return ZoneInfo("UTC")


def iso_local(epoch: float) -> str:
    return datetime.fromtimestamp(epoch, local_zone()).isoformat(timespec="seconds")


def fmt_when(epoch: float, all_day: bool = False) -> str:
    d = datetime.fromtimestamp(epoch, local_zone())
    if all_day:
        return d.strftime("%d.%m.%Y all day")
    return d.strftime("%d.%m.%Y %H:%M")


def ical_escape(s: str) -> str:
    return s.replace("\\", "\\\\").replace("\n", "\\n").replace(",", "\\,").replace(";", "\\;")


@dataclass
class CalEvent:
    summary: str
    start: int
    end: int
    calendar: str
    calendar_uid: str
    event_uid: str
    all_day: bool = False
    recurrence_id: str = ""
    ical_text: str = ""

    def as_dict(self) -> dict[str, Any]:
        return {
            "summary": self.summary,
            "start": self.start,
            "end": self.end,
            "start_iso": iso_local(self.start),
            "end_iso": iso_local(self.end),
            "calendar": self.calendar,
            "calendar_uid": self.calendar_uid,
            "event_uid": self.event_uid,
            "all_day": self.all_day,
            "recurrence_id": self.recurrence_id,
        }


class GnomeCalendar:
    def __init__(self) -> None:
        try:
            import gi
            gi.require_version("EDataServer", "1.2")
            gi.require_version("ECal", "2.0")

            # libical 4.x renamed the introspection namespace version from 3.0
            # to 4.0. Current Arch/CachyOS ships ICalGLib-4.0, while older
            # installations still expose 3.0. Prefer 4.0 and fall back cleanly.
            ical_version = None
            ical_errors = []
            for candidate in ("4.0", "3.0"):
                try:
                    gi.require_version("ICalGLib", candidate)
                    ical_version = candidate
                    break
                except (ValueError, ImportError) as err:
                    ical_errors.append(f"{candidate}: {err}")
            if ical_version is None:
                raise ImportError(
                    "ICalGLib typelib unavailable (tried 4.0 and 3.0): "
                    + "; ".join(ical_errors)
                )

            from gi.repository import EDataServer, ECal, ICalGLib
        except Exception as exc:
            raise CommandError(
                f"GNOME Calendar bridge import failed: {type(exc).__name__}: {exc}"
            ) from exc
        self.EDataServer = EDataServer
        self.ECal = ECal
        self.ICalGLib = ICalGLib
        try:
            self.registry = EDataServer.SourceRegistry.new_sync(None)
        except Exception as exc:
            raise CommandError(f"could not connect to Evolution Data Server: {exc}") from exc
        self._clients: dict[str, Any] = {}

    def sources(self) -> list[Any]:
        try:
            return list(self.registry.list_enabled(self.EDataServer.SOURCE_EXTENSION_CALENDAR))
        except Exception as exc:
            raise CommandError(f"could not list GNOME calendars: {exc}") from exc

    @staticmethod
    def source_name(source: Any) -> str:
        try:
            return source.get_display_name() or "Unnamed calendar"
        except Exception:
            return "Unnamed calendar"

    @staticmethod
    def source_uid(source: Any) -> str:
        try:
            return source.get_uid() or ""
        except Exception:
            return ""

    def find_source(self, name: str) -> Any:
        needle = name.casefold().strip()
        if needle in {"default", "main"}:
            try:
                return self.registry.ref_default_calendar()
            except Exception:
                pass
        sources = self.sources()
        exact = [s for s in sources if self.source_name(s).casefold() == needle]
        partial = [s for s in sources if needle in self.source_name(s).casefold()]
        choices = exact or partial
        if not choices:
            names = ", ".join(self.source_name(s) for s in sources) or "none"
            raise CommandError(f'calendar "{name}" not found. Available: {names}')
        if len(choices) > 1 and not exact:
            names = ", ".join(self.source_name(s) for s in choices)
            raise CommandError(f'calendar name "{name}" is ambiguous: {names}')
        return choices[0]

    def client(self, source: Any) -> Any:
        uid = self.source_uid(source)
        if uid in self._clients:
            return self._clients[uid]
        try:
            client = self.ECal.Client.connect_sync(
                source, self.ECal.ClientSourceType.EVENTS, 10, None
            )
            try:
                client.set_default_timezone(self.ECal.util_get_system_timezone())
            except Exception:
                pass
        except Exception as exc:
            raise CommandError(f'could not open calendar "{self.source_name(source)}": {exc}') from exc
        self._clients[uid] = client
        return client

    def list_names(self) -> list[str]:
        return [self.source_name(s) for s in self.sources()]

    def create_event(
        self,
        summary: str,
        calendar_name: str,
        start: datetime,
        end: datetime,
        all_day: bool,
    ) -> CalEvent:
        source = self.find_source(calendar_name)
        client = self.client(source)
        event_uid = str(uuid.uuid4()) + "@ml4w-notes"
        dtstamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")

        if all_day:
            start_line = "DTSTART;VALUE=DATE:" + start.date().strftime("%Y%m%d")
            end_line = "DTEND;VALUE=DATE:" + end.date().strftime("%Y%m%d")
            start_epoch = int(start.timestamp())
            end_epoch = int(end.timestamp())
        else:
            su = start.astimezone(timezone.utc)
            eu = end.astimezone(timezone.utc)
            start_line = "DTSTART:" + su.strftime("%Y%m%dT%H%M%SZ")
            end_line = "DTEND:" + eu.strftime("%Y%m%dT%H%M%SZ")
            start_epoch = int(su.timestamp())
            end_epoch = int(eu.timestamp())

        ics = "\r\n".join([
            "BEGIN:VEVENT",
            f"UID:{event_uid}",
            f"DTSTAMP:{dtstamp}",
            start_line,
            end_line,
            f"SUMMARY:{ical_escape(summary)}",
            "END:VEVENT",
            "",
        ])
        try:
            component = self.ICalGLib.Component.new_from_string(ics)
        except Exception as exc:
            raise CommandError(f"could not build calendar event: {exc}") from exc
        if component is None:
            raise CommandError("could not build calendar event")

        flags = getattr(self.ECal.OperationFlags, "NONE", 0)
        try:
            # PyGObject removes C out/error parameters from the Python call.
            returned = client.create_object_sync(component, flags, None)
            if isinstance(returned, tuple):
                for item in returned:
                    if isinstance(item, str) and item:
                        event_uid = item
            elif isinstance(returned, str) and returned:
                event_uid = returned
        except Exception as exc:
            raise CommandError(f'GNOME Calendar rejected the event: {exc}') from exc

        return CalEvent(
            summary=summary,
            start=start_epoch,
            end=end_epoch,
            calendar=self.source_name(source),
            calendar_uid=self.source_uid(source),
            event_uid=event_uid,
            all_day=all_day,
        )

    @staticmethod
    def _ical_epoch(t: Any) -> int:
        try:
            return int(t.as_timet())
        except Exception:
            pass
        try:
            return int(t.as_timet_with_zone(t.get_timezone()))
        except Exception:
            pass
        # Last-resort field conversion. generate_instances_sync normally hands
        # absolute instance times, so this path should almost never be needed.
        vals = {
            "year": t.get_year(), "month": t.get_month(), "day": t.get_day(),
            "hour": t.get_hour(), "minute": t.get_minute(), "second": t.get_second(),
        }
        return int(datetime(**vals, tzinfo=local_zone()).timestamp())

    @staticmethod
    def _component_text(icomp: Any) -> str:
        try:
            return str(icomp.as_ical_string() or "")
        except Exception:
            return ""

    def _component_rid(self, icomp: Any, ical_text: str = "") -> str:
        # EDS exposes this utility specifically for identifying detached/
        # generated recurrence instances. Non-recurring events return NULL.
        try:
            rid = self.ECal.util_component_get_recurid_as_string(icomp)
            if rid:
                return str(rid)
        except Exception:
            pass
        # Compatibility fallback: keep only the RECURRENCE-ID value. ECal's
        # get/remove APIs expect the recurrence identifier string, not the
        # whole property line.
        m = re.search(r"(?mi)^RECURRENCE-ID(?:;[^:]*)?:(.+?)\r?$", ical_text or "")
        return m.group(1).strip() if m else ""

    def _generate_for_client(
        self, client: Any, start: int, end: int,
        sink: list[tuple[str, str, int, int, bool, str, str]],
    ) -> None:
        def callback(*args: Any) -> bool:
            if len(args) < 3:
                return True
            icomp, istart, iend = args[0], args[1], args[2]
            try:
                try:
                    title = icomp.get_summary() or ""
                except Exception:
                    title = ""
                try:
                    uid = icomp.get_uid() or ""
                except Exception:
                    uid = ""
                try:
                    all_day = bool(istart.is_date())
                except Exception:
                    all_day = False
                ical_text = self._component_text(icomp)
                rid = self._component_rid(icomp, ical_text)
                sink.append((
                    title, uid, self._ical_epoch(istart),
                    self._ical_epoch(iend), all_day, rid, ical_text,
                ))
            except Exception:
                pass
            return True

        try:
            client.generate_instances_sync(start, end, None, callback, None)
        except TypeError:
            client.generate_instances_sync(start, end, None, callback)

    @staticmethod
    def _match_named_events(events: list[CalEvent], summary: str) -> list[CalEvent]:
        needle = summary.casefold().strip()
        exact = [e for e in events if e.summary.casefold() == needle]
        matches = exact or [e for e in events if needle in e.summary.casefold()]
        matches.sort(key=lambda e: (e.start, e.calendar.casefold(), e.event_uid, e.recurrence_id))
        return matches

    def _events_from_source(
        self,
        source: Any,
        start_epoch: int,
        end_epoch: int,
        include_started: bool = False,
    ) -> list[CalEvent]:
        client = self.client(source)
        generated: list[tuple[str, str, int, int, bool, str, str]] = []
        try:
            self._generate_for_client(client, start_epoch, end_epoch, generated)
        except Exception as exc:
            raise CommandError(
                f'could not query calendar "{self.source_name(source)}": {exc}'
            ) from exc

        now = int(time.time())
        events: list[CalEvent] = []
        for title, uid, start, end, all_day, rid, ical_text in generated:
            if not title:
                continue
            if not include_started and start < now - 60:
                continue
            events.append(CalEvent(
                summary=title,
                start=start,
                end=end,
                calendar=self.source_name(source),
                calendar_uid=self.source_uid(source),
                event_uid=uid,
                all_day=all_day,
                recurrence_id=rid,
                ical_text=ical_text,
            ))
        return events

    def find_events(self, summary: str, horizon_days: int = 1826) -> list[CalEvent]:
        now = int(time.time())
        end = now + horizon_days * 86400
        all_events: list[CalEvent] = []
        for source in self.sources():
            try:
                all_events.extend(self._events_from_source(source, now - 60, end))
            except CommandError:
                continue
        return self._match_named_events(all_events, summary)

    def find_events_in_calendar(
        self,
        summary: str,
        calendar_name: str,
        on_date: date | None = None,
        horizon_days: int = 1826,
    ) -> list[CalEvent]:
        source = self.find_source(calendar_name)
        zone = local_zone()
        now = int(time.time())

        if on_date is None:
            start_epoch = now - 60
            end_epoch = now + horizon_days * 86400
            events = self._events_from_source(source, start_epoch, end_epoch)
        else:
            day_start = datetime(
                on_date.year, on_date.month, on_date.day, tzinfo=zone
            )
            day_end = day_start + timedelta(days=1)
            events = self._events_from_source(
                source,
                int(day_start.timestamp()),
                int(day_end.timestamp()),
                include_started=True,
            )
            events = [
                e for e in events
                if datetime.fromtimestamp(e.start, zone).date() == on_date
            ]

        # Move/delete are destructive operations, so require an exact title
        # match instead of the looser partial fallback used by reminders.
        needle = summary.casefold().strip()
        matches = [e for e in events if e.summary.casefold() == needle]
        matches.sort(key=lambda e: (e.start, e.event_uid, e.recurrence_id))
        return matches

    def nth_event(self, summary: str, n: int = 1) -> CalEvent:
        events = self.find_events(summary)
        if not events:
            raise CommandError(f'no future GNOME Calendar event matching "{summary}" was found')
        if n < 1 or n > len(events):
            raise CommandError(f'only {len(events)} future events match "{summary}"; requested #{n}')
        return events[n - 1]

    def _source_for_event(self, event: CalEvent) -> Any:
        for source in self.sources():
            if self.source_uid(source) == event.calendar_uid:
                return source
        return self.find_source(event.calendar)

    @staticmethod
    def _rewrite_event_times(
        ical_text: str,
        start: datetime,
        end: datetime,
        all_day: bool,
    ) -> str:
        """Replace only top-level VEVENT DTSTART/DTEND/DURATION fields.

        All other iCalendar content—including VALARM reminders, description,
        location, attendees, recurrence metadata, categories, URLs and custom
        X-properties—is kept byte-for-byte apart from line-ending normalization.
        """
        if not ical_text.strip():
            raise CommandError("calendar event had no serializable iCalendar data")

        if all_day:
            start_line = "DTSTART;VALUE=DATE:" + start.date().strftime("%Y%m%d")
            end_line = "DTEND;VALUE=DATE:" + end.date().strftime("%Y%m%d")
        else:
            su = start.astimezone(timezone.utc)
            eu = end.astimezone(timezone.utc)
            start_line = "DTSTART:" + su.strftime("%Y%m%dT%H%M%SZ")
            end_line = "DTEND:" + eu.strftime("%Y%m%dT%H%M%SZ")

        lines = re.split(r"\r?\n", ical_text)
        out: list[str] = []
        in_event = False
        child_depth = 0
        saw_start = False
        saw_end = False

        for line in lines:
            upper = line.upper()
            if upper == "BEGIN:VEVENT":
                in_event = True
                child_depth = 0
                out.append(line)
                continue

            if in_event and child_depth == 0 and upper == "END:VEVENT":
                if not saw_start:
                    out.append(start_line)
                if not saw_end:
                    out.append(end_line)
                out.append(line)
                in_event = False
                continue

            if in_event and upper.startswith("BEGIN:"):
                child_depth += 1
                out.append(line)
                continue

            if in_event and upper.startswith("END:") and child_depth > 0:
                out.append(line)
                child_depth -= 1
                continue

            if in_event and child_depth == 0:
                prop = upper.split(":", 1)[0].split(";", 1)[0]
                if prop == "DTSTART":
                    if not saw_start:
                        out.append(start_line)
                        saw_start = True
                    continue
                if prop == "DTEND":
                    if not saw_end:
                        out.append(end_line)
                        saw_end = True
                    continue
                if prop == "DURATION":
                    # A moved event gets an explicit DTEND; removing DURATION
                    # avoids conflicting end definitions.
                    continue

            out.append(line)

        if not saw_start and "BEGIN:VEVENT" not in ical_text.upper():
            raise CommandError("calendar object did not contain VEVENT data")

        return "\r\n".join(out)

    def move_event(
        self,
        event: CalEvent,
        start: datetime,
        end: datetime,
        all_day: bool,
    ) -> CalEvent:
        source = self._source_for_event(event)
        client = self.client(source)
        ical_text = event.ical_text

        # Very old EDS versions may not serialize the generated component in
        # generate_instances_sync. Fetch the underlying object as a fallback.
        if not ical_text:
            try:
                got = client.get_object_sync(
                    event.event_uid,
                    event.recurrence_id or None,
                    None,
                )
                candidates = got if isinstance(got, (tuple, list)) else [got]
                for candidate in candidates:
                    if hasattr(candidate, "as_ical_string"):
                        ical_text = self._component_text(candidate)
                        break
            except Exception as exc:
                raise CommandError(f"could not read full calendar event: {exc}") from exc

        moved_text = self._rewrite_event_times(ical_text, start, end, all_day)
        try:
            component = self.ICalGLib.Component.new_from_string(moved_text)
        except Exception as exc:
            raise CommandError(f"could not rebuild moved calendar event: {exc}") from exc
        if component is None:
            raise CommandError("could not rebuild moved calendar event")

        flags = getattr(self.ECal.OperationFlags, "NONE", 0)
        mod = (
            getattr(self.ECal.ObjModType, "THIS", 1)
            if event.recurrence_id
            else getattr(self.ECal.ObjModType, "ALL", 3)
        )
        try:
            client.modify_object_sync(component, mod, flags, None)
        except Exception as exc:
            raise CommandError(f'GNOME Calendar rejected the move: {exc}') from exc

        return CalEvent(
            summary=event.summary,
            start=int(start.timestamp()),
            end=int(end.timestamp()),
            calendar=event.calendar,
            calendar_uid=event.calendar_uid,
            event_uid=event.event_uid,
            all_day=all_day,
            recurrence_id=event.recurrence_id,
            ical_text=moved_text,
        )

    def delete_event(self, event: CalEvent) -> None:
        source = self._source_for_event(event)
        client = self.client(source)
        flags = getattr(self.ECal.OperationFlags, "NONE", 0)
        mod = (
            getattr(self.ECal.ObjModType, "THIS", 1)
            if event.recurrence_id
            else getattr(self.ECal.ObjModType, "ALL", 3)
        )
        try:
            client.remove_object_sync(
                event.event_uid,
                event.recurrence_id or None,
                mod,
                flags,
                None,
            )
        except Exception as exc:
            raise CommandError(f'GNOME Calendar rejected the delete: {exc}') from exc


def load_reminders() -> list[dict[str, Any]]:
    try:
        raw = json.loads(REMINDERS_FILE.read_text(encoding="utf-8"))
        return raw if isinstance(raw, list) else []
    except Exception:
        return []


def reminder_id(event: CalEvent, offset: int) -> str:
    raw = f"{event.calendar_uid}|{event.event_uid}|{event.start}|{offset}".encode()
    return hashlib.sha256(raw).hexdigest()[:24]


def schedule_reminder(event: CalEvent, offset: int, offset_label: str) -> dict[str, Any]:
    ensure_dirs()
    due = event.start - offset
    now = int(time.time())
    if event.start <= now:
        raise CommandError("that event has already started")
    if due <= now:
        raise CommandError(
            f"the {offset_label} reminder point is already in the past; choose a shorter reminder"
        )

    reminders = load_reminders()
    rid = reminder_id(event, offset)
    entry = {
        "id": rid,
        "summary": event.summary,
        "start": event.start,
        "start_iso": iso_local(event.start),
        "calendar": event.calendar,
        "calendar_uid": event.calendar_uid,
        "event_uid": event.event_uid,
        "offset_seconds": offset,
        "offset_label": offset_label,
        "due": due,
        "due_iso": iso_local(due),
        "fired": False,
        "created": int(time.time()),
    }
    replaced = False
    for i, old in enumerate(reminders):
        if old.get("id") == rid:
            reminders[i] = entry
            replaced = True
            break
    if not replaced:
        reminders.append(entry)
    reminders.sort(key=lambda r: int(r.get("due", 0)))
    atomic_write_json(REMINDERS_FILE, reminders)
    return entry



def _same_calendar_instance(entry: dict[str, Any], event: CalEvent) -> bool:
    if str(entry.get("calendar_uid") or "") != event.calendar_uid:
        return False
    if str(entry.get("event_uid") or "") != event.event_uid:
        return False
    entry_start = int(entry.get("start") or entry.get("target") or 0)
    return entry_start == int(event.start)


def migrate_notes_event_state(old: CalEvent, new: CalEvent) -> dict[str, int]:
    """Keep Notes-owned reminder/countdown state attached to a moved event."""
    ensure_dirs()
    moved_reminders = 0
    moved_countdown = 0
    now = int(time.time())

    with TICK_LOCK_FILE.open("a+") as lock:
        fcntl.flock(lock.fileno(), fcntl.LOCK_EX)
        reminders = load_reminders()
        for entry in reminders:
            if not _same_calendar_instance(entry, old):
                continue
            offset = int(entry.get("offset_seconds") or 0)
            due = int(new.start) - offset
            # If the exact reminder point moved into the past, preserve the
            # reminder by making it due immediately rather than dropping it.
            if due <= now < new.start:
                due = now
            entry["start"] = int(new.start)
            entry["start_iso"] = iso_local(new.start)
            entry["due"] = due
            entry["due_iso"] = iso_local(due)
            entry["id"] = reminder_id(new, offset)
            if due >= now:
                entry["fired"] = False
                entry.pop("fired_at", None)
                entry.pop("missed", None)
            moved_reminders += 1
        if moved_reminders:
            reminders.sort(key=lambda r: int(r.get("due", 0)))
            atomic_write_json(REMINDERS_FILE, reminders)

        try:
            countdown = json.loads(COUNTDOWN_FILE.read_text(encoding="utf-8"))
        except Exception:
            countdown = {}
        if isinstance(countdown, dict) and _same_calendar_instance(countdown, old):
            countdown["target"] = int(new.start)
            countdown["start"] = int(new.start)
            countdown["target_iso"] = iso_local(new.start)
            countdown["start_iso"] = iso_local(new.start)
            countdown["calendar"] = new.calendar
            countdown["calendar_uid"] = new.calendar_uid
            countdown["event_uid"] = new.event_uid
            atomic_write_json(COUNTDOWN_FILE, countdown)
            moved_countdown = 1

    return {"reminders": moved_reminders, "countdowns": moved_countdown}


def clear_notes_state_for_events(events: list[CalEvent]) -> dict[str, int]:
    """Remove Notes reminders/countdown that point at deleted calendar events."""
    if not events:
        return {"reminders": 0, "countdowns": 0}
    ensure_dirs()
    removed_reminders = 0
    removed_countdown = 0

    with TICK_LOCK_FILE.open("a+") as lock:
        fcntl.flock(lock.fileno(), fcntl.LOCK_EX)
        reminders = load_reminders()
        kept = []
        for entry in reminders:
            if any(_same_calendar_instance(entry, event) for event in events):
                removed_reminders += 1
            else:
                kept.append(entry)
        if removed_reminders:
            atomic_write_json(REMINDERS_FILE, kept)

        try:
            countdown = json.loads(COUNTDOWN_FILE.read_text(encoding="utf-8"))
        except Exception:
            countdown = {}
        if isinstance(countdown, dict) and any(
            _same_calendar_instance(countdown, event) for event in events
        ):
            atomic_write_json(COUNTDOWN_FILE, {})
            removed_countdown = 1

    return {"reminders": removed_reminders, "countdowns": removed_countdown}

def create_melody() -> Path:
    ensure_dirs()
    if MELODY_FILE.exists() and MELODY_FILE.stat().st_size > 1000:
        return MELODY_FILE
    rate = 44100
    frames = bytearray()
    notes = [(659.25, 0.16), (783.99, 0.16), (987.77, 0.24)]
    for freq, duration in notes:
        count = int(rate * duration)
        for i in range(count):
            # Soft envelope to avoid clicks.
            env = min(1.0, i / (rate * 0.015), (count - i) / (rate * 0.025))
            sample = int(0.20 * 32767 * env * math.sin(2 * math.pi * freq * i / rate))
            frames.extend(struct.pack("<h", sample))
        frames.extend(b"\x00\x00" * int(rate * 0.055))
    with wave.open(str(MELODY_FILE), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(rate)
        wf.writeframes(frames)
    return MELODY_FILE


def notification_player() -> list[str] | None:
    for cmd in ("pw-play", "paplay", "aplay"):
        path = shutil.which(cmd)
        if path:
            return [path]
    return None


def fire_reminder(entry: dict[str, Any], cfg: dict[str, Any]) -> None:
    now = int(time.time())
    start = int(entry.get("start", now))
    delta = max(0, start - now)
    if delta >= 3600:
        amount = f"{round(delta / 3600)}h"
    elif delta >= 60:
        amount = f"{max(1, round(delta / 60))}m"
    else:
        amount = "now"
    title = f"Calendar reminder · {entry.get('summary', 'Event')}"
    body = f"Starts in {amount} · {datetime.fromtimestamp(start, local_zone()).strftime('%H:%M')} · {entry.get('calendar', '')}"

    notify = shutil.which("notify-send")
    if notify:
        timeout_ms = str(int(cfg.get("reminders", {}).get("notification_timeout_ms", 15000)))
        try:
            subprocess.Popen(
                [notify, "-a", "ML4W Notes", "-u", "critical", "-t", timeout_ms, title, body],
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            )
        except Exception:
            pass

    if cfg.get("reminders", {}).get("play_melody", True):
        player = notification_player()
        if player:
            try:
                melody = create_melody()
                subprocess.Popen(
                    player + [str(melody)],
                    stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                )
            except Exception:
                pass


def _tick_reminders_locked() -> dict[str, Any]:
    cfg = load_config()
    reminders = load_reminders()
    if not reminders:
        return result(True, "no reminders due", fired=0)
    now = int(time.time())
    fired_count = 0
    changed = False
    for entry in reminders:
        if entry.get("fired"):
            continue
        due = int(entry.get("due", 0))
        if due <= 0 or due > now:
            continue
        # If the computer was asleep at the exact reminder point, firing after
        # wake is useful while the event is still upcoming or only just began.
        if now - due <= 12 * 3600:
            fire_reminder(entry, cfg)
            entry["fired"] = True
            entry["fired_at"] = now
            fired_count += 1
        else:
            entry["fired"] = True
            entry["missed"] = True
            entry["fired_at"] = now
        changed = True
    if changed:
        atomic_write_json(REMINDERS_FILE, reminders)
    return result(True, f"fired {fired_count} reminder(s)", fired=fired_count)


def tick_reminders() -> dict[str, Any]:
    ensure_dirs()
    # The systemd timer can overlap a manual --tick or a future UI fallback by
    # a few milliseconds. Serialize the read/fire/write transaction so the
    # same reminder cannot produce two notifications.
    with TICK_LOCK_FILE.open("a+") as lock:
        fcntl.flock(lock.fileno(), fcntl.LOCK_EX)
        return _tick_reminders_locked()


def clear_active_commands() -> dict[str, Any]:
    """Clear every Notes-owned active countdown and scheduled reminder.

    This intentionally does not delete GNOME Calendar events, notes.txt,
    Obsidian notes, or music state. The reminder lock serializes this with the
    systemd reminder tick so a due reminder cannot race the delete command.
    """
    ensure_dirs()
    with TICK_LOCK_FILE.open("a+") as lock:
        fcntl.flock(lock.fileno(), fcntl.LOCK_EX)
        reminders = load_reminders()
        reminder_count = len(reminders)
        had_countdown = False
        try:
            current = json.loads(COUNTDOWN_FILE.read_text(encoding="utf-8"))
            had_countdown = isinstance(current, dict) and bool(current)
        except Exception:
            had_countdown = False

        atomic_write_json(REMINDERS_FILE, [])
        atomic_write_json(COUNTDOWN_FILE, {})

    bits = []
    if had_countdown:
        bits.append("current countdown")
    if reminder_count:
        bits.append(f"{reminder_count} reminder" + ("" if reminder_count == 1 else "s"))
    if not bits:
        return result(True, "nothing active to delete", cleared_reminders=0, cleared_countdown=False)
    return result(
        True,
        "deleted " + " + ".join(bits),
        cleared_reminders=reminder_count,
        cleared_countdown=had_countdown,
    )


def set_countdown(event: CalEvent, occurrence: int) -> None:
    ensure_dirs()
    atomic_write_json(COUNTDOWN_FILE, {
        "kind": "calendar",
        "summary": event.summary,
        "target": event.start,
        "start": event.start,
        "start_iso": iso_local(event.start),
        "calendar": event.calendar,
        "event_uid": event.event_uid,
        "calendar_uid": event.calendar_uid,
        "occurrence": occurrence,
        "set_at": int(time.time()),
    })


def set_timer_countdown(summary: str, seconds: int, duration_label: str) -> dict[str, Any]:
    ensure_dirs()
    now = int(time.time())
    entry = {
        "kind": "timer",
        "summary": summary or "countdown",
        "target": now + seconds,
        "target_iso": iso_local(now + seconds),
        "duration_seconds": seconds,
        "duration_label": duration_label,
        "set_at": now,
    }
    atomic_write_json(COUNTDOWN_FILE, entry)
    return entry


def config_pear(cfg: dict[str, Any]) -> tuple[str, str]:
    p = cfg.get("pear", {})
    return str(p.get("base_url") or "http://127.0.0.1:26538").rstrip("/"), str(p.get("bearer_token") or "")


def pear_request(method: str, path: str, body: Any = None, timeout: float = 5.0) -> Any:
    cfg = load_config()
    base, token = config_pear(cfg)
    data = None
    headers = {"Accept": "application/json"}
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        headers["Content-Type"] = "application/json"
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(base + path, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read()
            if not raw:
                return None
            try:
                return json.loads(raw.decode("utf-8"))
            except Exception:
                return raw.decode("utf-8", "replace")
    except urllib.error.HTTPError as exc:
        detail = exc.read().decode("utf-8", "replace")[:300]
        if exc.code == 401:
            raise CommandError(
                "Pear API returned 401. Set API Server authorization to 'No authorization' "
                "or put its bearer token in ~/.config/ml4w-notes/integrations.json"
            ) from exc
        raise CommandError(f"Pear API HTTP {exc.code}: {detail or exc.reason}") from exc
    except urllib.error.URLError as exc:
        raise CommandError("Pear API is not reachable on port 26538") from exc


def ytm_bridge(*args: str, allow_failure: bool = False) -> dict[str, Any]:
    if not YTM_VENV_PY.is_file():
        raise CommandError(f"YTMusic virtualenv Python missing: {YTM_VENV_PY}")
    if not YTM_AUTH.is_file():
        raise CommandError(f"YTMusic browser auth missing: {YTM_AUTH}")
    cp = subprocess.run(
        [str(YTM_VENV_PY), str(YTM_BRIDGE), *args],
        capture_output=True, text=True, timeout=45, check=False,
    )
    text = cp.stdout.strip().splitlines()
    if not text:
        raise CommandError((cp.stderr or "ytmusicapi helper returned no data").strip()[:400])
    try:
        payload = json.loads(text[-1])
    except Exception as exc:
        raise CommandError("ytmusicapi helper returned invalid JSON") from exc
    if not payload.get("ok") and not allow_failure:
        raise CommandError(payload.get("error") or "ytmusicapi request failed")
    return payload


def song_label(song: dict[str, Any]) -> str:
    title = song.get("title") or "Unknown title"
    artist = song.get("artist") or ""
    return f"{title} — {artist}" if artist else title


def open_playlist_with_existing_widget_helper(playlist_id: str) -> None:
    """Use the exact playlist-opening path already used by the YTMusic widget.

    That helper opens the real YouTube Music playlist through MPRIS, waits for
    Pear/YouTube Music to materialize the queue, enables shuffle, advances once,
    and starts playback. Notes intentionally does not rebuild the playlist via
    Pear's REST queue API.
    """
    if not YTM_VENV_PY.is_file():
        raise CommandError(f"YTMusic virtualenv Python missing: {YTM_VENV_PY}")
    if not YTM_EXISTING_HELPER.is_file():
        raise CommandError(f"existing YTMusic helper missing: {YTM_EXISTING_HELPER}")
    cp = subprocess.run(
        [
            str(YTM_VENV_PY),
            str(YTM_EXISTING_HELPER),
            "pear-open-playlist",
            "--id", str(playlist_id),
            "--player", "YoutubeMusic",
            "--delay", "0.85",
        ],
        capture_output=True,
        text=True,
        timeout=30,
        check=False,
    )
    if cp.returncode != 0:
        detail = (cp.stderr or cp.stdout or "pear-open-playlist failed").strip()
        raise CommandError(detail[-500:])


def extract_queue_video_ids(queue: Any) -> list[str]:
    if not isinstance(queue, dict):
        return []
    out: list[str] = []
    for item in queue.get("items") or []:
        if not isinstance(item, dict):
            continue
        renderer = item.get("playlistPanelVideoRenderer")
        if not renderer:
            renderer = (((item.get("playlistPanelVideoWrapperRenderer") or {}).get("primaryRenderer") or {}).get("playlistPanelVideoRenderer"))
        if isinstance(renderer, dict) and renderer.get("videoId"):
            out.append(str(renderer["videoId"]))
    return out


def ensure_shuffle(on: bool) -> None:
    state = pear_request("GET", "/api/v1/shuffle") or {}
    current = bool(state.get("state")) if isinstance(state, dict) else False
    if current != on:
        pear_request("POST", "/api/v1/shuffle")


def queue_video_ids() -> list[str]:
    return extract_queue_video_ids(pear_request("GET", "/api/v1/queue") or {})


def wait_for_queue(predicate, timeout: float = 5.0) -> list[str]:
    # Pear's REST route acknowledges add/clear operations as soon as it sends
    # IPC to the renderer. The renderer then mutates YouTube Music's queue
    # asynchronously, so an immediate GET can still show the old queue. Poll
    # briefly instead of racing that renderer/network step.
    deadline = time.monotonic() + timeout
    last: list[str] = []
    while time.monotonic() < deadline:
        last = queue_video_ids()
        if predicate(last):
            return last
        time.sleep(0.12)
    return last


def play_video(video_id: str) -> None:
    before = queue_video_ids()
    before_count = sum(1 for x in before if x == video_id)
    pear_request("POST", "/api/v1/queue", {"videoId": video_id, "insertPosition": "INSERT_AFTER_CURRENT_VIDEO"})
    ids = wait_for_queue(
        lambda q: sum(1 for x in q if x == video_id) > before_count,
        timeout=6.0,
    )
    matches = [i for i, x in enumerate(ids) if x == video_id]
    if len(matches) <= before_count:
        raise CommandError("Pear accepted the song but it did not appear in the queue")
    pear_request("PATCH", "/api/v1/queue", {"index": matches[-1]})
    pear_request("POST", "/api/v1/play")


def play_playlist(tracks: list[dict[str, Any]], shuffle: bool) -> int:
    # Stable Pear releases do not yet have a released whole-playlist playback
    # route, so build the queue through the supported queue API and then use
    # Pear's real shuffle state. Queue mutation happens asynchronously in the
    # renderer, therefore each add is confirmed before the next one is sent;
    # this also preserves playlist order reliably.
    pear_request("DELETE", "/api/v1/queue")
    remaining = wait_for_queue(lambda q: len(q) == 0, timeout=4.0)
    if remaining:
        raise CommandError("Pear queue did not clear; try again after playback is ready")

    added = 0
    for track in tracks:
        video_id = track.get("videoId")
        if not video_id:
            continue
        expected_len = added + 1
        pear_request(
            "POST", "/api/v1/queue",
            {"videoId": video_id, "insertPosition": "INSERT_AT_END"},
            timeout=8,
        )
        ids = wait_for_queue(lambda q, n=expected_len: len(q) >= n, timeout=8.0)
        if len(ids) < expected_len:
            raise CommandError(
                f"Pear timed out while building the playlist queue at track #{expected_len}"
            )
        added += 1

    if added == 0:
        raise CommandError("playlist had no tracks Pear could queue")
    pear_request("PATCH", "/api/v1/queue", {"index": 0})
    ensure_shuffle(shuffle)
    pear_request("POST", "/api/v1/play")
    return added


def obsidian_vault(cfg: dict[str, Any]) -> Path:
    explicit = str(cfg.get("obsidian", {}).get("vault") or "").strip()
    if explicit:
        p = Path(os.path.expandvars(os.path.expanduser(explicit))).resolve()
        if p.is_dir():
            return p
        raise CommandError(f"configured Obsidian vault does not exist: {p}")

    candidates: list[tuple[bool, int, Path]] = []
    registry = XDG_CONFIG / "obsidian/obsidian.json"
    try:
        raw = json.loads(registry.read_text(encoding="utf-8"))
        for item in (raw.get("vaults") or {}).values():
            if not isinstance(item, dict) or not item.get("path"):
                continue
            p = Path(os.path.expanduser(str(item["path"]))).resolve()
            if p.is_dir():
                candidates.append((bool(item.get("open")), int(item.get("ts") or 0), p))
    except Exception:
        pass

    if candidates:
        candidates.sort(key=lambda x: (x[0], x[1]), reverse=True)
        return candidates[0][2]

    # Conservative fallback: only common top-level locations; never crawl the
    # whole home directory.
    for base in (HOME / "Documents", HOME / "Obsidian", HOME / "Notes"):
        if (base / ".obsidian").is_dir():
            return base.resolve()
        if base.is_dir():
            try:
                for child in base.iterdir():
                    if child.is_dir() and (child / ".obsidian").is_dir():
                        return child.resolve()
            except Exception:
                pass
    raise CommandError(
        "Obsidian vault was not auto-detected. Set obsidian.vault in "
        "~/.config/ml4w-notes/integrations.json"
    )


def safe_obsidian_note(vault: Path, note_name: str) -> Path:
    name = clean_name(note_name).strip().replace("\\", "/")
    if not name:
        raise CommandError("Obsidian note name is empty")
    rel = Path(name)
    if rel.is_absolute() or ".." in rel.parts:
        raise CommandError("Obsidian note name must stay inside the vault")
    target = (vault / rel).with_suffix(".md") if rel.suffix.lower() != ".md" else vault / rel
    target = target.resolve()
    try:
        target.relative_to(vault.resolve())
    except ValueError as exc:
        raise CommandError("Obsidian note path escaped the vault") from exc
    return target



def obsidian_new_push_note(
    vault: Path,
    note_name: str,
    with_timestamp: bool,
) -> Path:
    """Allocate a unique root-level .md file for a NEW push."""
    raw = clean_name(note_name).strip().replace("\\", "/")
    parts = [part.strip() for part in raw.split("/") if part.strip()]
    if not parts:
        raise CommandError("Obsidian note name is empty")

    base = " — ".join(parts)
    if base.lower().endswith(".md"):
        base = base[:-3].rstrip()

    base = re.sub(r'[\x00-\x1f<>:"|?*]+', " ", base)
    base = re.sub(r"\s+", " ", base).strip(" .")
    if not base:
        raise CommandError("Obsidian note name is empty after filename cleanup")

    if with_timestamp:
        stamp = datetime.now(local_zone()).strftime("%Y-%m-%d %H-%M-%S")
        stem = f"{base} — {stamp}"
    else:
        stem = base

    candidate = (vault / f"{stem}.md").resolve()
    try:
        candidate.relative_to(vault.resolve())
    except ValueError as exc:
        raise CommandError("Obsidian push path escaped the vault") from exc

    if not candidate.exists():
        return candidate

    for n in range(2, 1000):
        alternate = (vault / f"{stem} — {n}.md").resolve()
        if not alternate.exists():
            return alternate

    raise CommandError("could not allocate a unique Obsidian note filename")


def obsidian_merge_target(vault: Path, note_name: str) -> Path:
    """Resolve an EXISTING note for a merge push."""
    target = safe_obsidian_note(vault, note_name)
    if not target.is_file():
        raise CommandError(
            f'Obsidian merge target does not exist: {target.relative_to(vault)}'
        )
    return target


def command_like(line: str) -> bool:
    return bool(KNOWN_COMMAND_RE.search(line.strip()))


def extract_last_note_block(notes_text: str, current_command: str) -> str:
    lines = notes_text.splitlines()
    # Remove the current command at the bottom if it is already autosaved.
    while lines and not lines[-1].strip():
        lines.pop()
    if lines and lines[-1].strip() == current_command.strip():
        lines.pop()
    while lines and not lines[-1].strip():
        lines.pop()

    block: list[str] = []
    while lines:
        line = lines.pop()
        if not line.strip() or DIVIDER_RE.match(line):
            break
        if command_like(line):
            if block:
                break
            continue
        block.append(line)
    block.reverse()
    text = "\n".join(block).strip()
    if not text:
        raise CommandError("there is no previous note block to push")
    return text


def push_obsidian(
    note_name: str,
    content_mode: str,
    action: str,
    with_timestamp: bool,
    command_line: str,
) -> dict[str, Any]:
    cfg = load_config()
    vault = obsidian_vault(cfg)

    try:
        notes = NOTES_FILE.read_text(encoding="utf-8")
    except FileNotFoundError:
        notes = ""

    if content_mode == "all":
        lines = notes.splitlines()
        while lines and not lines[-1].strip():
            lines.pop()
        if lines and lines[-1].strip() == command_line.strip():
            lines.pop()
        payload = "\n".join(lines).rstrip()
        if not payload:
            raise CommandError("notes.txt is empty")
    else:
        payload = extract_last_note_block(notes, command_line)

    if action == "new":
        target = obsidian_new_push_note(vault, note_name, with_timestamp)
        target.parent.mkdir(parents=True, exist_ok=True)
        with target.open("x", encoding="utf-8") as f:
            f.write(payload.rstrip())
            f.write("\n")
        return result(True, f"pushed {content_mode}-new → {target.stem}", path=str(target), vault=str(vault), graphNode=True, timestamp=with_timestamp)

    if action != "merge":
        raise CommandError(f"invalid Obsidian push action: {action}")

    target = obsidian_merge_target(vault, note_name)
    if with_timestamp:
        stamp = datetime.now(local_zone()).strftime("%Y-%m-%d %H:%M:%S")
        inserted = f"## Quick Notes — {stamp}\n\n{payload.rstrip()}"
    else:
        inserted = payload.rstrip()

    with target.open("a", encoding="utf-8") as f:
        if target.stat().st_size > 0:
            f.write("\n\n")
        f.write(inserted)
        f.write("\n")

    return result(True, f"pushed {content_mode}-merge → {target.relative_to(vault)}", path=str(target), vault=str(vault), graphNode=False, timestamp=with_timestamp)


def weather_update_now() -> dict[str, Any]:
    """Force a fresh weather fetch in THIS backend process.

    This intentionally matches the execution model of YT/Obsidian/calendar:
      Quickshell NotesCommandService
        -> NotesCommandBackend.py --command ...
        -> integration work
        -> one JSON result on stdout

    No second Python child process, no special QML worker, and no qs IPC.
    """
    if not WEATHER_BACKEND.is_file():
        raise CommandError(f"weather backend was not found: {WEATHER_BACKEND}")

    try:
        spec = importlib.util.spec_from_file_location(
            "ml4w_notes_weather_backend",
            WEATHER_BACKEND,
        )
        if spec is None or spec.loader is None:
            raise RuntimeError("could not create WeatherBackend import spec")

        weather = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(weather)

        # Do the same force-fetch work as WeatherBackend.py --force, but in the
        # Notes backend process itself. For an explicit manual refresh we do NOT
        # turn a network failure into a stale-cache success.
        raw = weather.fetch_json(weather.api_url())
        payload = weather.build(raw)
        weather.write_cache(payload)
    except Exception as exc:
        raise CommandError(f"weather update failed: {exc}") from exc

    if not isinstance(payload, dict) or not payload.get("current"):
        raise CommandError("weather update returned no current conditions")

    # WeatherService already watches this local token file every second. This
    # updates the live bar/popup without IPC or another network request.
    token = {
        "token": time.time_ns(),
        "generated": payload.get("generated"),
    }
    atomic_write_json(WEATHER_RELOAD_SIGNAL, token)

    message = "weather updated now"
    temp = payload.get("current", {}).get("temp")
    try:
        if temp is not None:
            message += f" · {round(float(temp))}°"
    except Exception:
        pass

    return result(
        True,
        message,
        generated=payload.get("generated"),
    )


def parse_command(line: str) -> dict[str, Any]:
    raw = line.strip()
    if not raw:
        raise CommandError("empty command")

    # Force fresh DWD weather and signal the live widget through a file token.
    if re.fullmatch(r"(?:\(\)\s*)?/weather\s+update\s+now", raw, re.I):
        return {"kind": "weather_update_now"}

    # Clear the successful-command recall cache. "cash" is accepted exactly
    # as requested, with "cache" as a spelling alias.
    if re.fullmatch(r"(?:\(\)\s*)?/delete\s+(?:cash|cache)", raw, re.I):
        return {"kind": "delete_history"}

    # Clear every Notes-owned active/outstanding command state.
    if re.fullmatch(r"(?:\(\)\s*)?/delete", raw, re.I):
        return {"kind": "delete_all"}

    # Local named countdown. This shares the Notes bar slot with calendar
    # reminders/countdowns instead of creating another statusbar module.
    m = re.fullmatch(r"(.+?)/countdown\s+(\d+(?:\.\d+)?\s*[mhd])", raw, re.I)
    if m:
        seconds, label = parse_duration(m.group(2))
        return {
            "kind": "timer_countdown",
            "name": clean_name(m.group(1)),
            "duration_seconds": seconds,
            "duration_label": label,
        }

    # Obsidian
    m = re.fullmatch(
        r"(.+?)/obs/push\s+(all|last)-(new|merge)(/timestamp)?",
        raw,
        re.I,
    )
    if m:
        return {
            "kind": "obs_push",
            "name": clean_name(m.group(1)),
            "content_mode": m.group(2).lower(),
            "action": m.group(3).lower(),
            "timestamp": bool(m.group(4)),
        }

    # Legacy aliases preserve the previous behavior: *-new/timestamp.
    m = re.fullmatch(r"(.+?)/obs/push\s+(all|last)", raw, re.I)
    if m:
        return {
            "kind": "obs_push",
            "name": clean_name(m.group(1)),
            "content_mode": m.group(2).lower(),
            "action": "new",
            "timestamp": True,
            "legacy": True,
        }

    # YT recommendation and history with an intentionally empty name.
    if re.fullmatch(r"(?:\(\)\s*)?/yt", raw, re.I):
        return {"kind": "yt_recommend"}
    m = re.fullmatch(r"(?:\(\)\s*)?/yt/last/(random|\d+)", raw, re.I)
    if m:
        return {"kind": "yt_history", "which": m.group(1).lower()}
    if re.fullmatch(r"(?:\(\)\s*)?/yt/play\s+shuffle", raw, re.I):
        return {"kind": "yt_current_shuffle"}

    m = re.fullmatch(r"(.+?)/yt/search\s+play\s+(\d+)", raw, re.I)
    if m:
        return {"kind": "yt_search", "query": clean_name(m.group(1)), "index": int(m.group(2))}
    m = re.fullmatch(r"(.+?)/yt/playlist/play\s+(shuffle|\d+)", raw, re.I)
    if m:
        selector = m.group(2).lower()
        return {"kind": "yt_playlist", "name": clean_name(m.group(1)), "selector": selector}
    # Friendly alias requested by the user: name/yt/play shuffle.
    m = re.fullmatch(r"(.+?)/yt/play\s+shuffle", raw, re.I)
    if m:
        return {"kind": "yt_playlist", "name": clean_name(m.group(1)), "selector": "shuffle"}

    core, suffix_seconds, suffix_label = split_optional_reminder(raw)

    # Calendar move: next future matching event in the named calendar.
    m = re.fullmatch(
        r"(.+?)/move\s+(.+?)\s+day\s+(\d{1,2}\.\d{1,2}\.\d{4})",
        core,
        re.I,
    )
    if m:
        return {
            "kind": "calendar_move_day",
            "name": clean_name(m.group(1)),
            "calendar": m.group(2).strip(),
            "date": m.group(3),
        }

    m = re.fullmatch(
        r"(.+?)/move\s+(.+?)\s+time\s+"
        r"(\d{1,2}:\d{2})\s*(?:-\s*)?(\d{1,2}:\d{2})\s+"
        r"(\d{1,2}\.\d{1,2}\.\d{4})",
        core,
        re.I,
    )
    if m:
        return {
            "kind": "calendar_move_time",
            "name": clean_name(m.group(1)),
            "calendar": m.group(2).strip(),
            "start_time": m.group(3),
            "end_time": m.group(4),
            "date": m.group(5),
        }

    # Calendar delete. The optional date may be bare or parenthesized.
    #   NAME/delete Personal next
    #   NAME/delete Personal all
    #   NAME/delete Personal next 01.01.2029
    #   NAME/delete Personal all (01.01.2029)
    m = re.fullmatch(
        r"(.+?)/delete\s+(.+?)\s+(next|all)"
        r"(?:\s+\(?(\d{1,2}\.\d{1,2}\.\d{4})\)?)?",
        core,
        re.I,
    )
    if m:
        return {
            "kind": "calendar_delete",
            "name": clean_name(m.group(1)),
            "calendar": m.group(2).strip(),
            "selector": m.group(3).lower(),
            "date": m.group(4) or "",
        }

    # Existing calendar event -> dynamic statusbar countdown.
    m = re.fullmatch(r"(.+?)/calendar\s+add([123]?)\s+countdown", core, re.I)
    if m:
        occurrence = int(m.group(2) or "1")
        return {
            "kind": "calendar_countdown",
            "name": clean_name(m.group(1)),
            "occurrence": occurrence,
            "reminder_seconds": suffix_seconds,
            "reminder_label": suffix_label,
        }

    # Calendar creation, all day.
    m = re.fullmatch(r"(.+?)/add\s+(.+?)\s+day\s+(\d{1,2}\.\d{1,2}\.\d{4})", core, re.I)
    if m:
        return {
            "kind": "calendar_add_day",
            "name": clean_name(m.group(1)),
            "calendar": m.group(2).strip(),
            "date": m.group(3),
            "reminder_seconds": suffix_seconds,
            "reminder_label": suffix_label,
        }

    # Calendar creation, timed.
    m = re.fullmatch(
        r"(.+?)/add\s+(.+?)\s+time\s+(\d{1,2}:\d{2})\s*-\s*(\d{1,2}:\d{2})\s+(\d{1,2}\.\d{1,2}\.\d{4})",
        core, re.I,
    )
    if m:
        return {
            "kind": "calendar_add_time",
            "name": clean_name(m.group(1)),
            "calendar": m.group(2).strip(),
            "start_time": m.group(3),
            "end_time": m.group(4),
            "date": m.group(5),
            "reminder_seconds": suffix_seconds,
            "reminder_label": suffix_label,
        }

    # Existing matching event reminder.
    m = re.fullmatch(r"(.+?)/reminder\s+(\d+(?:\.\d+)?\s*[mhd])", raw, re.I)
    if m:
        seconds, label = parse_duration(m.group(2))
        return {"kind": "calendar_reminder", "name": clean_name(m.group(1)), "reminder_seconds": seconds, "reminder_label": label}

    raise CommandError("not a recognized Notes command")


def execute(parsed: dict[str, Any], original_line: str) -> dict[str, Any]:
    kind = parsed["kind"]

    if kind == "weather_update_now":
        return weather_update_now()

    if kind == "delete_history":
        # NotesPopup.qml owns command-history.json and clears it only after this
        # successful acknowledgement. This command is deliberately not re-added.
        return result(True, "command cache cleared")

    if kind == "delete_all":
        return clear_active_commands()

    if kind == "timer_countdown":
        entry = set_timer_countdown(
            parsed["name"], parsed["duration_seconds"], parsed["duration_label"]
        )
        return result(
            True,
            f"countdown {entry['summary']} · {parsed['duration_label']}",
            countdown=entry,
        )

    if kind == "obs_push":
        return push_obsidian(
            parsed["name"],
            parsed["content_mode"],
            parsed["action"],
            parsed["timestamp"],
            original_line,
        )

    if kind == "yt_search":
        data = ytm_bridge("search", parsed["query"], str(parsed["index"]))
        song = data["song"]
        play_video(song["videoId"])
        return result(True, f"playing search #{parsed['index']}: {song_label(song)}")

    if kind == "yt_history":
        data = ytm_bridge("history", parsed["which"])
        song = data["song"]
        play_video(song["videoId"])
        label = "random history" if parsed["which"] == "random" else f"history #{parsed['which']}"
        return result(True, f"playing {label}: {song_label(song)}")

    if kind == "yt_recommend":
        current_id = ""
        try:
            song_state = pear_request("GET", "/api/v1/song") or {}
            if isinstance(song_state, dict):
                current_id = str(song_state.get("videoId") or "")
        except Exception:
            pass
        args = ["recommend"]
        if current_id:
            args += ["--current-video-id", current_id]
        data = ytm_bridge(*args)
        song = data["song"]
        play_video(song["videoId"])
        return result(True, f"playing recommendation: {song_label(song)}")

    if kind == "yt_current_shuffle":
        ensure_shuffle(True)
        return result(True, "Pear shuffle is ON for the current queue")

    if kind == "yt_playlist":
        selector = parsed["selector"]

        # Shuffle uses the same proven playlist path as the existing YTMusic
        # popup: resolve only the private/library playlistId, then delegate to
        # ytmusic_data.py pear-open-playlist. This opens the *actual* playlist
        # in Pear/YouTube Music through MPRIS and lets YTM own its queue.
        if selector == "shuffle":
            data = ytm_bridge("playlist-info", parsed["name"])
            playlist = data["playlist"]
            open_playlist_with_existing_widget_helper(playlist["playlistId"])
            return result(True, f"playing {playlist['title']} · shuffle")

        # Numeric selection still resolves the playlist tracks so #1/#5 means
        # exactly the requested song. Playback of that one track uses the normal
        # Pear song path, while shuffle never manually reconstructs a playlist.
        data = ytm_bridge("playlist", parsed["name"])
        tracks = data["tracks"]
        title = data["playlist"]["title"]
        index = int(selector)
        if index < 1 or index > len(tracks):
            raise CommandError(f'playlist "{title}" has {len(tracks)} playable tracks; requested #{index}')
        song = tracks[index - 1]
        play_video(song["videoId"])
        return result(True, f"playing {title} #{index}: {song_label(song)}")

    cal = GnomeCalendar()

    if kind in {"calendar_move_day", "calendar_move_time"}:
        matches = cal.find_events_in_calendar(parsed["name"], parsed["calendar"])
        if not matches:
            raise CommandError(
                f'no future event matching "{parsed["name"]}" was found in '
                f'calendar "{parsed["calendar"]}"'
            )
        old_event = matches[0]
        zone = local_zone()
        event_date = parse_date_dmy(parsed["date"])

        if kind == "calendar_move_day":
            start = datetime(
                event_date.year, event_date.month, event_date.day, tzinfo=zone
            )
            end = start + timedelta(days=1)
            all_day = True
        else:
            sh, sm = parse_hm(parsed["start_time"])
            eh, em = parse_hm(parsed["end_time"])
            start = datetime(
                event_date.year, event_date.month, event_date.day,
                sh, sm, tzinfo=zone,
            )
            end = datetime(
                event_date.year, event_date.month, event_date.day,
                eh, em, tzinfo=zone,
            )
            if end <= start:
                raise CommandError("end time must be after start time on the same date")
            all_day = False

        moved = cal.move_event(old_event, start, end, all_day)
        state = migrate_notes_event_state(old_event, moved)
        kept = []
        if state["reminders"]:
            kept.append(
                f'{state["reminders"]} Notes reminder'
                + ("" if state["reminders"] == 1 else "s")
            )
        if state["countdowns"]:
            kept.append("countdown")
        suffix = f" · kept {' + '.join(kept)}" if kept else ""
        return result(
            True,
            f"moved {moved.summary} → {moved.calendar} · "
            f"{fmt_when(moved.start, moved.all_day)}{suffix}",
            event=moved.as_dict(),
            preservedState=state,
        )

    if kind == "calendar_delete":
        on_date = parse_date_dmy(parsed["date"]) if parsed.get("date") else None
        matches = cal.find_events_in_calendar(
            parsed["name"],
            parsed["calendar"],
            on_date=on_date,
        )
        if not matches:
            date_text = f" on {parsed['date']}" if parsed.get("date") else ""
            raise CommandError(
                f'no event matching "{parsed["name"]}" was found in '
                f'calendar "{parsed["calendar"]}"{date_text}'
            )

        selected = matches[:1] if parsed["selector"] == "next" else matches
        deleted: list[CalEvent] = []
        for event in selected:
            cal.delete_event(event)
            deleted.append(event)

        state = clear_notes_state_for_events(deleted)
        date_text = f" on {parsed['date']}" if parsed.get("date") else ""
        state_bits = []
        if state["reminders"]:
            state_bits.append(f'{state["reminders"]} reminder(s)')
        if state["countdowns"]:
            state_bits.append("countdown")
        suffix = f" · cleared {' + '.join(state_bits)}" if state_bits else ""
        return result(
            True,
            f'deleted {len(deleted)} × {parsed["name"]} from '
            f'{deleted[0].calendar}{date_text}{suffix}',
            deleted=len(deleted),
            events=[e.as_dict() for e in deleted],
            clearedState=state,
        )

    if kind == "calendar_reminder":
        event = cal.nth_event(parsed["name"], 1)
        r = schedule_reminder(event, parsed["reminder_seconds"], parsed["reminder_label"])
        return result(True, f"reminder {parsed['reminder_label']} before {event.summary} · {fmt_when(event.start)}", reminder=r)

    if kind == "calendar_countdown":
        event = cal.nth_event(parsed["name"], parsed["occurrence"])
        set_countdown(event, parsed["occurrence"])
        msg = f"countdown → {event.summary} #{parsed['occurrence']} · {fmt_when(event.start)}"
        extra: dict[str, Any] = {"countdown": event.as_dict()}
        if parsed.get("reminder_seconds"):
            extra["reminder"] = schedule_reminder(
                event, parsed["reminder_seconds"], parsed["reminder_label"]
            )
            msg += f" · reminder {parsed['reminder_label']} before"
        return result(True, msg, **extra)

    zone = local_zone()
    event_date = parse_date_dmy(parsed["date"])
    if kind == "calendar_add_day":
        start = datetime(event_date.year, event_date.month, event_date.day, tzinfo=zone)
        end = start + timedelta(days=1)
        event = cal.create_event(parsed["name"], parsed["calendar"], start, end, True)
    elif kind == "calendar_add_time":
        sh, sm = parse_hm(parsed["start_time"])
        eh, em = parse_hm(parsed["end_time"])
        start = datetime(event_date.year, event_date.month, event_date.day, sh, sm, tzinfo=zone)
        end = datetime(event_date.year, event_date.month, event_date.day, eh, em, tzinfo=zone)
        if end <= start:
            raise CommandError("end time must be after start time on the same date")
        event = cal.create_event(parsed["name"], parsed["calendar"], start, end, False)
    else:
        raise CommandError("unsupported command")

    msg = f"added {event.summary} → {event.calendar} · {fmt_when(event.start, event.all_day)}"
    extra = {"event": event.as_dict()}
    if parsed.get("reminder_seconds"):
        extra["reminder"] = schedule_reminder(
            event, parsed["reminder_seconds"], parsed["reminder_label"]
        )
        msg += f" · reminder {parsed['reminder_label']} before"
    return result(True, msg, **extra)


def doctor() -> dict[str, Any]:
    cfg = load_config()
    checks: dict[str, Any] = {
        "notes": {"path": str(NOTES_FILE), "exists": NOTES_FILE.exists(), "ok": NOTES_FILE.exists()},
        "ytmusic": {
            "auth": str(YTM_AUTH), "authExists": YTM_AUTH.exists(),
            "venvPython": str(YTM_VENV_PY), "venvExists": YTM_VENV_PY.exists(),
        },
        "pear": {},
        "calendar": {},
        "obsidian": {},
        "reminders": {
            "notifySend": bool(shutil.which("notify-send")),
            "audioPlayer": (notification_player() or [None])[0],
            "ok": bool(shutil.which("notify-send")) and notification_player() is not None,
        },
    }
    try:
        state = pear_request("GET", "/api/v1/song", timeout=2)
        checks["pear"] = {"ok": True, "song": state}
    except Exception as exc:
        checks["pear"] = {"ok": False, "error": str(exc)}
    try:
        cal = GnomeCalendar()
        checks["calendar"] = {"ok": True, "calendars": cal.list_names()}
    except Exception as exc:
        checks["calendar"] = {"ok": False, "error": str(exc)}
    try:
        vault = obsidian_vault(cfg)
        checks["obsidian"] = {"ok": True, "vault": str(vault)}
    except Exception as exc:
        checks["obsidian"] = {"ok": False, "error": str(exc)}
    if YTM_VENV_PY.exists() and YTM_AUTH.exists():
        try:
            y = ytm_bridge("doctor", allow_failure=True)
            checks["ytmusic"]["ok"] = bool(y.get("ok"))
            if "historyEntries" in y:
                checks["ytmusic"]["historyEntries"] = y.get("historyEntries")
            if "libraryPlaylists" in y:
                checks["ytmusic"]["libraryPlaylists"] = y.get("libraryPlaylists")
            if y.get("error"):
                checks["ytmusic"]["error"] = y.get("error")
        except Exception as exc:
            checks["ytmusic"]["ok"] = False
            checks["ytmusic"]["error"] = str(exc) or exc.__class__.__name__
    else:
        checks["ytmusic"]["ok"] = False
        checks["ytmusic"]["error"] = "YTMusic auth file or virtualenv is missing"
    return checks


def main() -> int:
    p = argparse.ArgumentParser()
    p.add_argument("--command")
    p.add_argument("--parse")
    p.add_argument("--tick", action="store_true")
    p.add_argument("--doctor", action="store_true")
    p.add_argument("--list-calendars", action="store_true")
    args = p.parse_args()

    ensure_dirs()
    try:
        if args.parse is not None:
            emit({"ok": True, "parsed": parse_command(args.parse)})
            return 0
        if args.tick:
            emit(tick_reminders())
            return 0
        if args.doctor:
            checks = doctor()
            required = ("notes", "ytmusic", "pear", "calendar", "obsidian", "reminders")
            overall = all(bool(checks.get(k, {}).get("ok")) for k in required)
            emit({"ok": overall, "checks": checks})
            return 0
        if args.list_calendars:
            emit({"ok": True, "calendars": GnomeCalendar().list_names()})
            return 0
        if args.command is None:
            raise CommandError("use --command, --parse, --tick or --doctor")
        parsed = parse_command(args.command)
        emit(execute(parsed, args.command))
        return 0
    except CommandError as exc:
        emit(result(False, str(exc)))
        return 2
    except Exception as exc:
        emit(result(False, f"integration error: {exc}"))
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
