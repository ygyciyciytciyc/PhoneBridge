#!/usr/bin/env python3
"""ML4W Quickshell weather backend for the configured location.

Data source: DWD ICON via Open-Meteo.
- no API key
- no third-party Python packages
- no tracking/ads/webview

The bar displays 36 five-minute-width columns over three hours. The underlying
ICON-D2 precipitation forecast is native 15-minute data, so each native interval
is represented by three adjacent visual columns rather than pretending the model
has five-minute forecast skill.
"""

from __future__ import annotations

import argparse
import json
import math
import os
import tempfile
import time
import urllib.parse
import urllib.request
from bisect import bisect_left
from datetime import datetime, timedelta
from pathlib import Path
from zoneinfo import ZoneInfo

LATITUDE = float(os.environ.get("PHONEBRIDGE_WEATHER_LATITUDE", "52.5200"))
LONGITUDE = float(os.environ.get("PHONEBRIDGE_WEATHER_LONGITUDE", "13.4050"))
LOCATION = os.environ.get("PHONEBRIDGE_WEATHER_LOCATION", "Berlin")
TIMEZONE = os.environ.get("PHONEBRIDGE_WEATHER_TIMEZONE", "Europe/Berlin")
API = "https://api.open-meteo.com/v1/dwd-icon"
CACHE_TTL_SECONDS = 5 * 60
STALE_CACHE_SECONDS = 6 * 60 * 60
CACHE_PATH = Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache")) / "ml4w-weather" / "forecast.json"

CURRENT = [
    "temperature_2m", "apparent_temperature", "relative_humidity_2m",
    "precipitation", "rain", "weather_code", "cloud_cover", "pressure_msl",
    "wind_speed_10m", "wind_direction_10m", "wind_gusts_10m", "is_day",
]
MINUTELY = [
    "temperature_2m", "precipitation", "rain", "showers",
]
HOURLY = [
    "temperature_2m", "apparent_temperature", "precipitation_probability",
    "precipitation", "weather_code", "relative_humidity_2m", "pressure_msl",
    "wind_speed_10m", "wind_gusts_10m",
]
DAILY = [
    "weather_code", "temperature_2m_max", "temperature_2m_min",
    "apparent_temperature_max", "apparent_temperature_min",
    "precipitation_sum", "precipitation_probability_max", "sunrise", "sunset",
    "wind_gusts_10m_max", "uv_index_max",
]


def api_url() -> str:
    params = {
        "latitude": f"{LATITUDE:.4f}",
        "longitude": f"{LONGITUDE:.4f}",
        "timezone": TIMEZONE,
        "forecast_days": "7",
        "forecast_hours": "48",
        "forecast_minutely_15": "20",
        "current": ",".join(CURRENT),
        "minutely_15": ",".join(MINUTELY),
        "hourly": ",".join(HOURLY),
        "daily": ",".join(DAILY),
        "temperature_unit": "celsius",
        "wind_speed_unit": "kmh",
        "precipitation_unit": "mm",
    }
    return API + "?" + urllib.parse.urlencode(params, safe=",")


def fetch_json(url: str, timeout: int = 12) -> dict:
    req = urllib.request.Request(
        url,
        headers={"User-Agent": "ml4w-quickshell-weather/2.0 local-desktop-widget"},
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.load(resp)


def read_cache(max_age: int) -> dict | None:
    try:
        if time.time() - CACHE_PATH.stat().st_mtime > max_age:
            return None
        return json.loads(CACHE_PATH.read_text(encoding="utf-8"))
    except (OSError, ValueError, json.JSONDecodeError):
        return None


def write_cache(data: dict) -> None:
    CACHE_PATH.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp = tempfile.mkstemp(prefix="weather-", suffix=".json", dir=CACHE_PATH.parent)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, separators=(",", ":"))
        os.replace(tmp, CACHE_PATH)
    finally:
        try:
            os.unlink(tmp)
        except FileNotFoundError:
            pass


def num(value, default=0.0) -> float:
    try:
        v = float(value)
        return v if math.isfinite(v) else default
    except (TypeError, ValueError):
        return default


def at(values, i, default=0.0):
    try:
        return values[i]
    except (TypeError, IndexError):
        return default


def local_dt(text: str) -> datetime:
    return datetime.fromisoformat(text)


def timed_series(raw: dict, block_name: str, key: str) -> tuple[list[datetime], list[float]]:
    block = raw.get(block_name, {})
    times = [local_dt(x) for x in block.get("time", [])]
    values = [num(x) for x in block.get(key, [])]
    n = min(len(times), len(values))
    return times[:n], values[:n]


def linear_at(times: list[datetime], values: list[float], target: datetime) -> float:
    if not times or not values:
        return 0.0
    i = bisect_left(times, target)
    if i <= 0:
        return values[0]
    if i >= len(times):
        return values[-1]
    ta, tb = times[i - 1], times[i]
    va, vb = values[i - 1], values[i]
    span = max(1.0, (tb - ta).total_seconds())
    f = max(0.0, min(1.0, (target - ta).total_seconds() / span))
    return va + (vb - va) * f


def forward_interval_at(times: list[datetime], values: list[float], target: datetime) -> float:
    """Value of the native forecast interval at/after target."""
    if not times or not values:
        return 0.0
    i = bisect_left(times, target)
    if i < 0:
        i = 0
    if i >= len(values):
        i = len(values) - 1
    return values[i]


def icon_for(code: int, is_day: bool = True) -> tuple[str, str]:
    if code == 0:
        return ("Clear", "☀" if is_day else "☾")
    if code in (1, 2):
        return ("Partly cloudy", "◒")
    if code == 3:
        return ("Overcast", "☁")
    if code in (45, 48):
        return ("Fog", "≋")
    if code in (51, 53, 55, 56, 57):
        return ("Drizzle", "☂")
    if code in (61, 63, 65, 66, 67):
        return ("Rain", "☂")
    if code in (71, 73, 75, 77):
        return ("Snow", "❄")
    if code in (80, 81, 82):
        return ("Showers", "☔")
    if code in (85, 86):
        return ("Snow showers", "❄")
    if code in (95, 96, 99):
        return ("Thunderstorm", "ϟ")
    return ("Weather", "•")


def compass(deg: float) -> str:
    dirs = ["N", "NE", "E", "SE", "S", "SW", "W", "NW"]
    return dirs[int((deg + 22.5) // 45) % 8]


def build(raw: dict) -> dict:
    tz = ZoneInfo(TIMEZONE)
    now_aware = datetime.now(tz)
    now = now_aware.replace(tzinfo=None, second=0, microsecond=0)

    p_times, p_vals = timed_series(raw, "minutely_15", "precipitation")
    r_times, r_vals = timed_series(raw, "minutely_15", "rain")
    t_times, t_vals = timed_series(raw, "minutely_15", "temperature_2m")
    hp_times, hp_vals = timed_series(raw, "hourly", "precipitation_probability")

    # 36 visual buckets x 5 minutes = exactly 3 hours.
    strip = []
    for i in range(36):
        minutes = i * 5
        target = now + timedelta(minutes=minutes)
        precip_15 = max(0.0, forward_interval_at(p_times, p_vals, target))
        rain_15 = max(0.0, forward_interval_at(r_times, r_vals, target))
        strip.append({
            "m": minutes,
            "rate": round(precip_15 * 4.0, 2),  # mm/15m -> mm/h intensity equivalent
            "rain15": round(rain_15, 2),
            "temp": round(linear_at(t_times, t_vals, target), 1),
            "pop": int(round(max(0.0, min(100.0, linear_at(hp_times, hp_vals, target))))),
        })

    temp_anchors = []
    for minutes in (0, 60, 120, 180):
        target = now + timedelta(minutes=minutes)
        temp_anchors.append({
            "m": minutes,
            "temp": round(linear_at(t_times, t_vals, target), 1),
        })

    end = now + timedelta(hours=3)
    rain_3h = 0.0
    peak_rate = 0.0
    for ts, amount in zip(p_times, p_vals):
        if now < ts <= end:
            amount = max(0.0, amount)
            rain_3h += amount
            peak_rate = max(peak_rate, amount * 4.0)

    first_rain_min = None
    for point in strip:
        if point["rate"] >= 0.1:
            first_rain_min = point["m"]
            break

    current = raw.get("current", {})
    code = int(num(current.get("weather_code"), 0))
    is_day = bool(int(num(current.get("is_day"), 1)))
    summary, symbol = icon_for(code, is_day)
    pop_now = int(round(max(0.0, min(100.0, linear_at(hp_times, hp_vals, now)))))

    daily_raw = raw.get("daily", {})
    daily = []
    daily_times = daily_raw.get("time", [])
    for i, date in enumerate(daily_times[:7]):
        dcode = int(num(at(daily_raw.get("weather_code", []), i), 0))
        dtext, dsymbol = icon_for(dcode, True)
        daily.append({
            "date": date,
            "code": dcode,
            "summary": dtext,
            "symbol": dsymbol,
            "min": round(num(at(daily_raw.get("temperature_2m_min", []), i)), 1),
            "max": round(num(at(daily_raw.get("temperature_2m_max", []), i)), 1),
            "feels_min": round(num(at(daily_raw.get("apparent_temperature_min", []), i)), 1),
            "feels_max": round(num(at(daily_raw.get("apparent_temperature_max", []), i)), 1),
            "rain": round(num(at(daily_raw.get("precipitation_sum", []), i)), 1),
            "pop": int(round(num(at(daily_raw.get("precipitation_probability_max", []), i)))),
            "sunrise": str(at(daily_raw.get("sunrise", []), i, "")),
            "sunset": str(at(daily_raw.get("sunset", []), i, "")),
            "gust": round(num(at(daily_raw.get("wind_gusts_10m_max", []), i)), 1),
            "uv": round(num(at(daily_raw.get("uv_index_max", []), i)), 1),
        })

    hourly_raw = raw.get("hourly", {})
    h_times = [local_dt(x) for x in hourly_raw.get("time", [])]
    start = max(0, bisect_left(h_times, now))
    hourly = []
    for i in range(start, min(start + 16, len(h_times))):
        hcode = int(num(at(hourly_raw.get("weather_code", []), i), 0))
        htext, hsymbol = icon_for(hcode, True)
        hourly.append({
            "time": h_times[i].isoformat(timespec="minutes"),
            "temp": round(num(at(hourly_raw.get("temperature_2m", []), i)), 1),
            "feels": round(num(at(hourly_raw.get("apparent_temperature", []), i)), 1),
            "pop": int(round(num(at(hourly_raw.get("precipitation_probability", []), i)))),
            "precip": round(num(at(hourly_raw.get("precipitation", []), i)), 1),
            "code": hcode,
            "summary": htext,
            "symbol": hsymbol,
            "humidity": int(round(num(at(hourly_raw.get("relative_humidity_2m", []), i)))),
            "wind": round(num(at(hourly_raw.get("wind_speed_10m", []), i)), 1),
            "gust": round(num(at(hourly_raw.get("wind_gusts_10m", []), i)), 1),
        })

    today = daily[0] if daily else {
        "min": 0, "max": 0, "sunrise": "", "sunset": "", "uv": 0,
    }

    return {
        "location": LOCATION,
        "latitude": LATITUDE,
        "longitude": LONGITUDE,
        "timezone": TIMEZONE,
        "generated": now_aware.isoformat(timespec="seconds"),
        "source": "DWD ICON-D2 via Open-Meteo",
        "current": {
            "temp": round(num(current.get("temperature_2m")), 1),
            "feels": round(num(current.get("apparent_temperature")), 1),
            "humidity": int(round(num(current.get("relative_humidity_2m")))),
            "pressure": int(round(num(current.get("pressure_msl")))),
            "wind": round(num(current.get("wind_speed_10m")), 1),
            "wind_dir": compass(num(current.get("wind_direction_10m"))),
            "gust": round(num(current.get("wind_gusts_10m")), 1),
            "cloud": int(round(num(current.get("cloud_cover")))),
            "precipitation": round(num(current.get("precipitation")), 2),
            "rain": round(num(current.get("rain")), 2),
            "pop": pop_now,
            "code": code,
            "summary": summary,
            "symbol": symbol,
            "is_day": is_day,
            "min": today["min"],
            "max": today["max"],
            "sunrise": today["sunrise"],
            "sunset": today["sunset"],
            "uv": today["uv"],
        },
        "next3h": {
            "rain": round(rain_3h, 2),
            "peak_rate": round(peak_rate, 2),
            "max_pop": max((x["pop"] for x in strip), default=0),
            "first_rain_min": first_rain_min,
        },
        "strip": strip,
        "temp_anchors": temp_anchors,
        "hourly": hourly,
        "daily": daily,
    }


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--force", action="store_true", help="ignore fresh cache")
    ap.add_argument("--pretty", action="store_true")
    ap.add_argument("--url", action="store_true", help="print API URL")
    args = ap.parse_args()

    if args.url:
        print(api_url())
        return 0

    if not args.force:
        cached = read_cache(CACHE_TTL_SECONDS)
        if cached is not None:
            print(json.dumps(cached, ensure_ascii=False, indent=2 if args.pretty else None))
            return 0

    try:
        raw = fetch_json(api_url())
        data = build(raw)
        write_cache(data)
    except Exception as exc:
        cached = read_cache(STALE_CACHE_SECONDS)
        if cached is None:
            print(json.dumps({"error": str(exc), "location": LOCATION}, ensure_ascii=False))
            return 2
        cached["stale"] = True
        cached["error"] = str(exc)
        data = cached

    print(json.dumps(data, ensure_ascii=False, indent=2 if args.pretty else None))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
