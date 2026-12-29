#!/usr/bin/env python3
"""Pull OpenHOYI Tencent Cloud TDEM (RUM 2.0) events into local JSONL and summarize for AI analysis.

Zero third-party dependencies (Python 3 standard library only).

Credentials (required only when pulling from Tencent Cloud):
  TENCENTCLOUD_SECRET_ID   CAM sub-account SecretId (QcloudRUMReadOnlyAccess)
  TENCENTCLOUD_SECRET_KEY  CAM sub-account SecretKey
  TENCENTCLOUD_TOKEN       Optional STS session token

By default, any credential missing from environment variables is loaded from
`~/.config/openhoyi/rum-readonly.env` (if present). Environment variables always take priority.

Examples:
  # Pull last 7 days incrementally via TDEM (RUM 2.0) OpenAPI and print Markdown summary
  python3 scripts/rum_pull_for_ai.py --days 7 --summary

  # Pull from a custom env file and save summary to disk
  python3 scripts/rum_pull_for_ai.py --days 30 --env-file ~/.config/openhoyi/rum-readonly.env --summary --summary-out local_analytics/summary.md

  # Offline summary from an existing JSONL file (no credentials or network required)
  python3 scripts/rum_pull_for_ai.py --input local_analytics/rum_events.jsonl --summary
"""
from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from datetime import datetime, timedelta, timezone
import hashlib
import hmac
import json
import os
from pathlib import Path
import statistics
import sys
import time
from typing import Any
from urllib import error as urllib_error
from urllib import request as urllib_request

DEFAULT_ENDPOINT = "rum.tencentcloudapi.com"
DEFAULT_SERVICE = "rum"
DEFAULT_VERSION = "2021-06-22"
DEFAULT_REGION = "ap-guangzhou"
DEFAULT_INSTANCE_ID = "rum-FMtRSvz8pUGJ"
DEFAULT_APP_ID = "app-JCN5YQkPLKQN"
DEFAULT_PROJECT_KEY = "efcNGgRhLVyv"
DEFAULT_APP_NAME = "OpenHOYI"
DEFAULT_CATEGORY = "custom"
DEFAULT_PAGE_SIZE = 100
DEFAULT_ENV_FILE = Path.home() / ".config" / "openhoyi" / "rum-readonly.env"
DEFAULT_OUTPUT_PATH = Path("local_analytics/rum_events.jsonl")

CORE_EVENTS = (
    "app_open",
    "machine_connected",
    "machine_unresponsive",
    "scale_connected",
    "printer_used",
    "preheat_action",
    "brew_started",
    "brew_finished",
    "brew_note_saved",
    "bean_action",
    "recipe_imported",
    "share_exported",
    "ai_used",
    "doucang_sync",
    "backup_action",
)


def _hmac_sha256(key: bytes, msg: str) -> bytes:
    return hmac.new(key, msg.encode("utf-8"), hashlib.sha256).digest()


def build_tc3_headers(
    *,
    secret_id: str,
    secret_key: str,
    action: str,
    payload_bytes: bytes,
    timestamp: int,
    region: str = DEFAULT_REGION,
    service: str = DEFAULT_SERVICE,
    host: str = DEFAULT_ENDPOINT,
    version: str = DEFAULT_VERSION,
    token: str | None = None,
) -> dict[str, str]:
    """Build standard Tencent Cloud API v3 (TC3-HMAC-SHA256) request headers."""
    algorithm = "TC3-HMAC-SHA256"
    content_type = "application/json; charset=utf-8"
    utc_date = datetime.fromtimestamp(timestamp, tz=timezone.utc).strftime("%Y-%m-%d")

    canonical_uri = "/"
    canonical_querystring = ""
    canonical_headers = (
        f"content-type:{content_type}\n"
        f"host:{host}\n"
        f"x-tc-action:{action.lower()}\n"
    )
    signed_headers = "content-type;host;x-tc-action"
    hashed_request_payload = hashlib.sha256(payload_bytes).hexdigest()
    canonical_request = (
        f"POST\n"
        f"{canonical_uri}\n"
        f"{canonical_querystring}\n"
        f"{canonical_headers}\n"
        f"{signed_headers}\n"
        f"{hashed_request_payload}"
    )

    credential_scope = f"{utc_date}/{service}/tc3_request"
    hashed_canonical_request = hashlib.sha256(canonical_request.encode("utf-8")).hexdigest()
    string_to_sign = (
        f"{algorithm}\n"
        f"{timestamp}\n"
        f"{credential_scope}\n"
        f"{hashed_canonical_request}"
    )

    secret_date = _hmac_sha256(("TC3" + secret_key).encode("utf-8"), utc_date)
    secret_service = _hmac_sha256(secret_date, service)
    secret_signing = _hmac_sha256(secret_service, "tc3_request")
    signature = hmac.new(secret_signing, string_to_sign.encode("utf-8"), hashlib.sha256).hexdigest()

    authorization = (
        f"{algorithm} "
        f"Credential={secret_id}/{credential_scope}, "
        f"SignedHeaders={signed_headers}, "
        f"Signature={signature}"
    )

    headers = {
        "Authorization": authorization,
        "Content-Type": content_type,
        "Host": host,
        "X-TC-Action": action,
        "X-TC-Timestamp": str(timestamp),
        "X-TC-Version": version,
        "X-TC-Region": region,
    }
    if token:
        headers["X-TC-Token"] = token
    return headers


def parse_env_file(path: Path) -> dict[str, str]:
    """Parse KEY=VAL or `export KEY=VAL` lines from a local env file."""
    parsed: dict[str, str] = {}
    if not path.is_file():
        return parsed
    for raw_line in path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        if line.startswith("export ") or line.startswith("export\t"):
            line = line[6:].strip()
        if "=" not in line:
            continue
        key, val = line.split("=", 1)
        key = key.strip()
        if not key:
            continue
        val = val.strip()
        if len(val) >= 2 and val[0] == val[-1] and val[0] in ("'", '"'):
            val = val[1:-1]
        elif " #" in val:
            val = val.split(" #", 1)[0].rstrip()
        parsed[key] = val
    return parsed


def load_credentials(
    *,
    env: dict[str, str] | os._Environ[str] | None = None,
    env_file: Path | None = None,
    default_env_file: Path = DEFAULT_ENV_FILE,
) -> tuple[str, str, str | None]:
    """Resolve Tencent Cloud credentials with environment variables taking precedence over env file."""
    source_env = os.environ if env is None else env
    file_values: dict[str, str] = {}
    if env_file is not None:
        expanded = env_file.expanduser()
        if not expanded.is_file():
            raise FileNotFoundError(f"Env file not found: {expanded}")
        file_values = parse_env_file(expanded)
    else:
        expanded_default = default_env_file.expanduser()
        if expanded_default.is_file():
            file_values = parse_env_file(expanded_default)

    def pick(name: str) -> str:
        env_val = str(source_env.get(name, "")).strip()
        if env_val:
            return env_val
        return str(file_values.get(name, "")).strip()

    secret_id = pick("TENCENTCLOUD_SECRET_ID")
    secret_key = pick("TENCENTCLOUD_SECRET_KEY")
    token = pick("TENCENTCLOUD_TOKEN") or None
    return secret_id, secret_key, token


class RumApiError(RuntimeError):
    """Raised when Tencent Cloud RUM/TDEM API returns an error payload or HTTP failure."""


class TencentRumClient:
    """Minimal stdlib-only client for Tencent Cloud TDEM (RUM 2.0) API v3."""

    def __init__(
        self,
        secret_id: str,
        secret_key: str,
        *,
        region: str = DEFAULT_REGION,
        endpoint: str = DEFAULT_ENDPOINT,
        token: str | None = None,
        timeout_sec: float = 30.0,
    ) -> None:
        self.secret_id = secret_id
        self.secret_key = secret_key
        self.region = region
        self.endpoint = endpoint
        self.token = token
        self.timeout_sec = timeout_sec

    def call(self, action: str, params: dict[str, Any]) -> dict[str, Any]:
        payload_bytes = json.dumps(params, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        timestamp = int(time.time())
        headers = build_tc3_headers(
            secret_id=self.secret_id,
            secret_key=self.secret_key,
            action=action,
            payload_bytes=payload_bytes,
            timestamp=timestamp,
            region=self.region,
            host=self.endpoint,
            token=self.token,
        )
        req = urllib_request.Request(
            url=f"https://{self.endpoint}/",
            data=payload_bytes,
            headers=headers,
            method="POST",
        )
        try:
            with urllib_request.urlopen(req, timeout=self.timeout_sec) as resp:
                raw = resp.read().decode("utf-8", errors="replace")
        except urllib_error.HTTPError as exc:
            detail = exc.read().decode("utf-8", errors="replace") if exc.fp else str(exc)
            raise RumApiError(f"HTTP {exc.code} calling {action}: {detail[:500]}") from exc
        except urllib_error.URLError as exc:
            raise RumApiError(f"Network error calling {action}: {exc.reason}") from exc

        try:
            body = json.loads(raw)
        except json.JSONDecodeError as exc:
            raise RumApiError(f"Invalid JSON from {action}: {raw[:300]}") from exc

        response = body.get("Response")
        if not isinstance(response, dict):
            raise RumApiError(f"Unexpected response envelope from {action}: {raw[:300]}")
        if "Error" in response:
            err = response["Error"]
            code = err.get("Code", "Unknown")
            msg = err.get("Message", "")
            req_id = response.get("RequestId", "")
            raise RumApiError(f"Tencent Cloud RUM API error [{code}]: {msg} (RequestId={req_id})")
        return response

    def fetch_tdem_summary(
        self,
        *,
        app_id: str = DEFAULT_APP_ID,
        start_ms: int,
        end_ms: int,
        category: str = DEFAULT_CATEGORY,
    ) -> dict[str, Any]:
        """Call DescribeTDEMEventSearchSummary for stability & aggregate overview."""
        return self.call(
            "DescribeTDEMEventSearchSummary",
            {
                "AppId": app_id,
                "StartTime": int(start_ms),
                "EndTime": int(end_ms),
                "Category": category,
            },
        )

    def fetch_tdem_events_page(
        self,
        *,
        app_id: str = DEFAULT_APP_ID,
        start_ms: int,
        end_ms: int,
        category: str = DEFAULT_CATEGORY,
        page_size: int = DEFAULT_PAGE_SIZE,
        page: int = 1,
    ) -> tuple[list[dict[str, Any]], int]:
        """Call DescribeTDEMEventSearch for one 1-based page. Returns (events, total)."""
        resp = self.call(
            "DescribeTDEMEventSearch",
            {
                "AppId": app_id,
                "StartTime": int(start_ms),
                "EndTime": int(end_ms),
                "Category": category,
                "PageSize": int(page_size),
                "Page": int(page),
            },
        )
        raw_events = resp.get("Events") or []
        events = [item for item in raw_events if isinstance(item, dict)] if isinstance(raw_events, list) else []
        total_raw = resp.get("Total")
        total = int(total_raw) if isinstance(total_raw, (int, float)) or (isinstance(total_raw, str) and total_raw.isdigit()) else len(events)
        return events, total


def extract_tdem_stability(summary_resp: dict[str, Any] | None) -> dict[str, Any] | None:
    """Parse DescribeTDEMEventSearchSummary response into a flat stability/overview dict."""
    if not isinstance(summary_resp, dict):
        return None
    category_counts: dict[str, int] = {}
    raw_counts = summary_resp.get("CategoryCounts")
    if isinstance(raw_counts, list):
        for item in raw_counts:
            if not isinstance(item, dict):
                continue
            key = str(item.get("Key", "")).strip()
            if not key:
                continue
            val = item.get("Value", 0)
            try:
                category_counts[key] = int(val)
            except (TypeError, ValueError):
                continue
    elif isinstance(raw_counts, dict):
        for k, v in raw_counts.items():
            try:
                category_counts[str(k)] = int(v)
            except (TypeError, ValueError):
                continue

    def opt_int(field: str) -> int | None:
        raw = summary_resp.get(field)
        if raw is None or raw == "":
            return None
        try:
            return int(raw)
        except (TypeError, ValueError):
            return None

    return {
        "category_counts": category_counts,
        "crash": category_counts.get("crash", 0),
        "anr": category_counts.get("anr", 0),
        "no_response": category_counts.get("no_response", 0),
        "custom": category_counts.get("custom", 0),
        "total": opt_int("Total"),
        "visitors": opt_int("Visitors"),
        "users": opt_int("Users"),
    }


def _maybe_parse_json(value: Any) -> Any:
    if not isinstance(value, str):
        return value
    stripped = value.strip()
    if not stripped or stripped[0] not in ("{", "["):
        return value
    try:
        return json.loads(stripped)
    except json.JSONDecodeError:
        return value


def _parse_kv_list_or_dict(source: Any) -> dict[str, Any]:
    """Convert TDEM `[{"Key": k, "Value": v}]` lists or dicts into a plain dict."""
    parsed = _maybe_parse_json(source)
    out: dict[str, Any] = {}
    if isinstance(parsed, dict):
        for k, v in parsed.items():
            if v is not None:
                out[str(k)] = v
    elif isinstance(parsed, list):
        for item in parsed:
            if not isinstance(item, dict):
                continue
            key = item.get("Key") if "Key" in item else item.get("key")
            val = item.get("Value") if "Value" in item else item.get("value")
            if key is not None and str(key).strip() and val is not None:
                out[str(key).strip()] = val
    return out


def _merge_kv(target: dict[str, Any], source: Any) -> None:
    for k, v in _parse_kv_list_or_dict(source).items():
        if v is not None:
            target[k] = v


def _parse_timestamp_ms(record: dict[str, Any]) -> int:
    for key in (
        "timestamp_ms",
        "Timestamp",
        "timestamp",
        "time",
        "ts",
        "client_time",
        "report_time",
        "create_time",
    ):
        raw = record.get(key)
        if raw is None or raw == "":
            continue
        if isinstance(raw, (int, float)):
            val = int(raw)
            return val * 1000 if 0 < val < 10_000_000_000 else val
        if isinstance(raw, str):
            text = raw.strip()
            if text.isdigit():
                val = int(text)
                return val * 1000 if 0 < val < 10_000_000_000 else val
            try:
                iso = text.replace("Z", "+00:00")
                return int(datetime.fromisoformat(iso).timestamp() * 1000)
            except ValueError:
                continue
    return 0


def normalize_event(raw: dict[str, Any], *, tz_offset_hours: int = 8) -> dict[str, Any]:
    """Normalize a raw TDEM (RUM 2.0) or legacy RUM record into a flat, deduplicable record."""
    if "event_name" in raw and "tags" in raw and "properties" in raw and "uid" in raw:
        # Already normalized JSONL record; recompute date in requested tz_offset_hours.
        ts_ms = _parse_timestamp_ms(raw)
        tz = timezone(timedelta(hours=tz_offset_hours))
        date_str = (
            datetime.fromtimestamp(ts_ms / 1000.0, tz=tz).strftime("%Y-%m-%d")
            if ts_ms > 0
            else (raw.get("date") or "unknown")
        )
        tags = {str(k): str(v) for k, v in _parse_kv_list_or_dict(raw.get("tags")).items()}
        props = _parse_kv_list_or_dict(raw.get("properties"))
        env_val = str(raw.get("env") or raw.get("environment") or tags.get("environment") or tags.get("env") or "").strip()
        event_id = str(raw.get("event_id") or "").strip()
        if not event_id and str(raw.get("uid", "")).startswith("id:"):
            event_id = str(raw["uid"])[3:]
        return {
            **raw,
            "event_id": event_id,
            "timestamp_ms": ts_ms,
            "date": date_str,
            "env": env_val,
            "tags": tags,
            "properties": props,
        }

    tags: dict[str, str] = {}
    properties: dict[str, Any] = {}

    nested_containers = []
    for key in ("payload", "content", "custom", "custom_data", "data", "event"):
        parsed = _maybe_parse_json(raw.get(key))
        if isinstance(parsed, dict):
            nested_containers.append(parsed)

    raw_tags: dict[str, Any] = {}
    _merge_kv(raw_tags, raw.get("Tags"))
    _merge_kv(raw_tags, raw.get("tags"))
    for box in nested_containers:
        _merge_kv(raw_tags, box.get("Tags"))
        _merge_kv(raw_tags, box.get("tags"))
    for k, v in raw_tags.items():
        tags[k] = str(v)

    _merge_kv(properties, raw.get("EventProperties"))
    _merge_kv(properties, raw.get("properties"))
    _merge_kv(properties, raw.get("props"))
    _merge_kv(properties, raw.get("ext"))
    for box in nested_containers:
        _merge_kv(properties, box.get("EventProperties"))
        _merge_kv(properties, box.get("properties"))
        _merge_kv(properties, box.get("props"))
        _merge_kv(properties, box.get("attributes"))

    for ext_key in ("ext1", "ext2", "ext3"):
        parsed_ext = _maybe_parse_json(raw.get(ext_key))
        if isinstance(parsed_ext, dict):
            _merge_kv(properties, parsed_ext)

    event_name = ""
    for candidate in (
        raw.get("EventName"),
        raw.get("event_name"),
        raw.get("name"),
        *(box.get("EventName") or box.get("event_name") or box.get("name") for box in nested_containers),
        raw.get("type"),
    ):
        if isinstance(candidate, str) and candidate.strip():
            event_name = candidate.strip()
            break
    if not event_name:
        event_name = "unknown"

    def pick_meta(*keys: str) -> str:
        for key in keys:
            for source in (tags, properties, raw, *nested_containers):
                val = source.get(key)
                if val is not None and str(val).strip():
                    return str(val).strip()
        return ""

    device_id = pick_meta("device_id", "DeviceId", "UserId", "user_id", "uin", "aid", "client_id")
    app_version = pick_meta("app_version", "AppVersion", "version")
    env = pick_meta("environment", "env")
    build_channel = pick_meta("build_channel", "environment", "env")
    form_factor = pick_meta("form_factor")
    ui_style = pick_meta("ui_style")
    theme_mode = pick_meta("theme_mode")
    session_id = pick_meta("SessionId", "session_id")
    device_type = pick_meta("DeviceType", "device_type")
    province = pick_meta("Province", "province")
    city = pick_meta("City", "city")

    ts_ms = _parse_timestamp_ms(raw)
    if ts_ms == 0:
        for box in nested_containers:
            ts_ms = _parse_timestamp_ms(box)
            if ts_ms > 0:
                break
    tz = timezone(timedelta(hours=tz_offset_hours))
    date_str = (
        datetime.fromtimestamp(ts_ms / 1000.0, tz=tz).strftime("%Y-%m-%d")
        if ts_ms > 0
        else "unknown"
    )

    explicit_id = raw.get("EventId") or raw.get("event_id") or raw.get("id") or raw.get("log_id")
    event_id_str = str(explicit_id).strip() if explicit_id is not None and str(explicit_id).strip() else ""
    if event_id_str:
        uid = f"id:{event_id_str}"
    else:
        canonical = json.dumps(
            {
                "ts": ts_ms,
                "event": event_name,
                "device_id": device_id,
                "tags": tags,
                "properties": properties,
            },
            sort_keys=True,
            ensure_ascii=False,
            separators=(",", ":"),
        )
        uid = "sha:" + hashlib.sha256(canonical.encode("utf-8")).hexdigest()[:24]

    return {
        "uid": uid,
        "event_id": event_id_str,
        "timestamp_ms": ts_ms,
        "date": date_str,
        "event_name": event_name,
        "device_id": device_id,
        "session_id": session_id,
        "app_version": app_version,
        "build_channel": build_channel,
        "env": env,
        "form_factor": form_factor,
        "ui_style": ui_style,
        "theme_mode": theme_mode,
        "device_type": device_type,
        "province": province,
        "city": city,
        "tags": tags,
        "properties": properties,
    }


def _dedupe_key(event: dict[str, Any]) -> str:
    event_id = str(event.get("event_id") or "").strip()
    if event_id:
        return f"id:{event_id}"
    return str(event.get("uid") or "")


def load_jsonl_events(path: Path, *, tz_offset_hours: int = 8) -> list[dict[str, Any]]:
    if not path.is_file():
        return []
    events: list[dict[str, Any]] = []
    with path.open("r", encoding="utf-8") as handle:
        for line in handle:
            stripped = line.strip()
            if not stripped:
                continue
            try:
                obj = json.loads(stripped)
            except json.JSONDecodeError:
                continue
            if isinstance(obj, dict):
                events.append(normalize_event(obj, tz_offset_hours=tz_offset_hours))
    return events


def merge_deduplicated_jsonl(
    path: Path,
    incoming_raw: list[dict[str, Any]],
    *,
    tz_offset_hours: int = 8,
) -> tuple[int, int]:
    """Incrementally merge & deduplicate by EventId/uid, sort by Timestamp, and write JSONL.

    Returns (added_count, total_count).
    """
    existing = load_jsonl_events(path, tz_offset_hours=tz_offset_hours)
    by_key: dict[str, dict[str, Any]] = {}
    for ev in existing:
        key = _dedupe_key(ev)
        if key and key not in by_key:
            by_key[key] = ev

    initial_count = len(by_key)
    added = 0
    for raw in incoming_raw:
        norm = normalize_event(raw, tz_offset_hours=tz_offset_hours)
        key = _dedupe_key(norm)
        if not key or key in by_key:
            continue
        by_key[key] = norm
        added += 1

    if added > 0 or (existing and len(by_key) != len(existing)):
        ordered = sorted(
            by_key.values(),
            key=lambda item: (item["timestamp_ms"], _dedupe_key(item)),
        )
        path.parent.mkdir(parents=True, exist_ok=True)
        tmp_path = path.with_suffix(path.suffix + ".tmp")
        with tmp_path.open("w", encoding="utf-8") as handle:
            for item in ordered:
                handle.write(json.dumps(item, ensure_ascii=False, separators=(",", ":")) + "\n")
        tmp_path.replace(path)

    return added, initial_count + added


# Backward-compatible alias
append_deduplicated_jsonl = merge_deduplicated_jsonl


def _attr(event: dict[str, Any], key: str, default: str = "") -> str:
    props = event.get("properties") or {}
    tags = event.get("tags") or {}
    if key in props and props[key] is not None and str(props[key]).strip() != "":
        return str(props[key]).strip()
    if key in tags and tags[key] is not None and str(tags[key]).strip() != "":
        return str(tags[key]).strip()
    val = event.get(key)
    if val is not None and str(val).strip() != "":
        return str(val).strip()
    return default


def _attr_float(event: dict[str, Any], key: str) -> float | None:
    raw = _attr(event, key)
    if not raw:
        return None
    try:
        return float(raw)
    except ValueError:
        return None


def _attr_bool(event: dict[str, Any], key: str) -> bool | None:
    raw = _attr(event, key).lower()
    if raw in ("true", "1", "yes"):
        return True
    if raw in ("false", "0", "no"):
        return False
    return None


def _fmt_pct(part: int, whole: int) -> str:
    if whole <= 0:
        return "0.0%"
    return f"{(part * 100.0) / whole:.1f}%"


DEV_BUILD_CHANNELS = frozenset({"debug_forced", "mock_forced", "debug", "mock", "development"})
DEV_ENVS = frozenset({"development", "debug", "test", "local"})


def is_dev_or_mock_event(event: dict[str, Any]) -> bool:
    """Return True if an event came from debug_forced/mock_forced or development environment."""
    channel = _attr(event, "build_channel").lower()
    if channel in DEV_BUILD_CHANNELS:
        return True
    environment = _attr(event, "environment").lower()
    if environment in DEV_ENVS:
        return True
    env = _attr(event, "env").lower()
    return env in DEV_ENVS


def generate_markdown_summary(
    events: list[dict[str, Any]],
    *,
    tz_offset_hours: int = 8,
    now_ms: int | None = None,
    include_dev: bool = False,
    tdem_summary: dict[str, Any] | None = None,
) -> str:
    """Generate a structured Markdown analytics digest for human or local AI reading."""
    all_normalized = [normalize_event(ev, tz_offset_hours=tz_offset_hours) for ev in events]
    excluded_dev_count = 0
    if include_dev:
        normalized = all_normalized
    else:
        normalized = []
        for ev in all_normalized:
            if is_dev_or_mock_event(ev):
                excluded_dev_count += 1
            else:
                normalized.append(ev)

    stability = extract_tdem_stability(tdem_summary)

    if not normalized:
        lines = ["# OpenHOYI RUM 埋点分析摘要", ""]
        if stability is not None:
            lines.extend(_render_stability_section(stability))
        if excluded_dev_count > 0:
            lines.append(
                f"暂无正式环境事件数据（已默认排除 **{excluded_dev_count}** 条联调测试事件 "
                "`debug_forced` / `mock_forced` / `development`，如需查看联调数据请加 `--include-dev`）。"
            )
        else:
            lines.append("暂无事件数据。")
        lines.append("")
        return "\n".join(lines)

    valid_ts = [ev["timestamp_ms"] for ev in normalized if ev["timestamp_ms"] > 0]
    ref_now_ms = now_ms if now_ms is not None else (max(valid_ts) if valid_ts else int(time.time() * 1000))
    window_30d_start = ref_now_ms - 30 * 86_400_000

    all_devices = {ev["device_id"] for ev in normalized if ev["device_id"]}
    rolling_30d_devices = {
        ev["device_id"]
        for ev in normalized
        if ev["device_id"] and ev["timestamp_ms"] >= window_30d_start
    }

    dau_by_day: dict[str, set[str]] = defaultdict(set)
    events_by_day: Counter[str] = Counter()
    valid_cups_by_day: Counter[str] = Counter()
    purge_by_day: Counter[str] = Counter()
    mau_by_month: dict[str, set[str]] = defaultdict(set)

    device_form_factor: dict[str, str] = {}
    device_ui_style: dict[str, str] = {}
    device_theme_mode: dict[str, str] = {}
    device_app_version: dict[str, str] = {}

    event_pv: Counter[str] = Counter()
    event_uv: dict[str, set[str]] = defaultdict(set)

    # Peripheral & brew counters
    machine_fw_devices: dict[str, set[str]] = defaultdict(set)
    machine_first_pair = 0
    unresponsive_actions: Counter[str] = Counter()
    unresponsive_phases: Counter[str] = Counter()

    scale_brand_devices: dict[str, set[str]] = defaultdict(set)
    scale_tier_devices: dict[str, set[str]] = defaultdict(set)
    scale_auto_reconnect: Counter[str] = Counter()

    printer_type_result: Counter[tuple[str, str]] = Counter()
    preheat_actions: Counter[str] = Counter()

    brew_start_trigger: Counter[str] = Counter()
    brew_start_recipe: Counter[str] = Counter()
    brew_start_stop_strategy: Counter[str] = Counter()
    brew_start_with_scale = 0
    brew_start_with_bean = 0
    brew_start_total = 0

    brew_outcomes: Counter[str] = Counter()
    brew_stop_reasons: Counter[str] = Counter()
    valid_cup_durations: list[float] = []
    purge_durations: list[float] = []

    for ev in sorted(normalized, key=lambda item: item["timestamp_ms"]):
        day = ev["date"]
        dev = ev["device_id"]
        name = ev["event_name"]

        events_by_day[day] += 1
        event_pv[name] += 1
        if dev:
            dau_by_day[day].add(dev)
            event_uv[name].add(dev)
            if len(day) >= 7 and day != "unknown":
                mau_by_month[day[:7]].add(dev)
            if ev["form_factor"]:
                device_form_factor[dev] = ev["form_factor"]
            if ev["ui_style"]:
                device_ui_style[dev] = ev["ui_style"]
            if ev["theme_mode"]:
                device_theme_mode[dev] = ev["theme_mode"]
            if ev["app_version"]:
                device_app_version[dev] = ev["app_version"]

        if name == "machine_connected":
            fw = _attr(ev, "firmware_version", "unknown")
            if dev:
                machine_fw_devices[fw].add(dev)
            if _attr_bool(ev, "is_first_pair") is True:
                machine_first_pair += 1
        elif name == "machine_unresponsive":
            unresponsive_actions[_attr(ev, "action", "unknown")] += 1
            unresponsive_phases[_attr(ev, "machine_phase", "unknown")] += 1
        elif name == "scale_connected":
            brand = _attr(ev, "brand_family", "other")
            tier = _attr(ev, "capability_tier", "unknown")
            if dev:
                scale_brand_devices[brand].add(dev)
                scale_tier_devices[tier].add(dev)
            auto_rec = _attr(ev, "is_auto_reconnect", "unknown").lower()
            scale_auto_reconnect[auto_rec] += 1
        elif name == "printer_used":
            printer_type_result[(_attr(ev, "printer_type", "unknown"), _attr(ev, "result", "unknown"))] += 1
        elif name == "preheat_action":
            preheat_actions[_attr(ev, "action", "unknown")] += 1
        elif name == "brew_started":
            brew_start_total += 1
            brew_start_trigger[_attr(ev, "trigger_source", "unknown")] += 1
            brew_start_recipe[_attr(ev, "recipe_type", "unknown")] += 1
            brew_start_stop_strategy[_attr(ev, "stop_strategy", "unknown")] += 1
            if _attr_bool(ev, "has_scale") is True:
                brew_start_with_scale += 1
            if _attr_bool(ev, "has_bean") is True:
                brew_start_with_bean += 1
        elif name == "brew_finished":
            outcome = _attr(ev, "outcome", "unknown")
            brew_outcomes[outcome] += 1
            brew_stop_reasons[_attr(ev, "actual_stop_reason", "unknown")] += 1
            dur = _attr_float(ev, "duration_sec")
            if outcome == "valid_cup":
                valid_cups_by_day[day] += 1
                if dur is not None:
                    valid_cup_durations.append(dur)
            elif outcome == "purge_flush":
                purge_by_day[day] += 1
                if dur is not None:
                    purge_durations.append(dur)

    min_date = min(events_by_day.keys())
    max_date = max(events_by_day.keys())
    avg_dau = (
        sum(len(devs) for devs in dau_by_day.values()) / len(dau_by_day)
        if dau_by_day
        else 0.0
    )

    lines: list[str] = []
    lines.append("# OpenHOYI RUM 埋点分析摘要")
    lines.append("")
    lines.append(f"- 时间范围：`{min_date}` ~ `{max_date}`（时区 UTC{tz_offset_hours:+d}）")
    lines.append(f"- 事件总数：**{len(normalized)}** 条")
    if include_dev:
        dev_in_scope = sum(1 for ev in normalized if is_dev_or_mock_event(ev))
        lines.append(f"- 联调模式（`--include-dev`）：已包含 **{dev_in_scope}** 条 `debug_forced` / `mock_forced` / `development` 测试事件")
    elif excluded_dev_count > 0:
        lines.append(
            f"- 过滤提示：已默认排除 **{excluded_dev_count}** 条联调测试事件（`debug_forced` / `mock_forced` / `development`），"
            "加 `--include-dev` 可纳入联调验收统计"
        )
    lines.append(f"- 覆盖总去重设备（UV）：**{len(all_devices)}**")
    lines.append(f"- 近 30 天滚动 MAU：**{len(rolling_30d_devices)}**")
    lines.append(f"- 日均活跃设备（平均 DAU）：**{avg_dau:.1f}**")
    lines.append("")

    if stability is not None:
        lines.extend(_render_stability_section(stability))

    # Natural month MAU
    lines.append("## 1. 自然月 MAU")
    lines.append("")
    if mau_by_month:
        lines.append("| 月份 | MAU（去重设备数） |")
        lines.append("| --- | ---: |")
        for month in sorted(mau_by_month.keys()):
            lines.append(f"| {month} | {len(mau_by_month[month])} |")
    else:
        lines.append("暂无带日期的设备数据。")
    lines.append("")

    # Daily DAU
    lines.append("## 2. 按天 DAU 与冲煮概览")
    lines.append("")
    lines.append("| 日期 | DAU | 总事件数 | 有效成杯 (`valid_cup`) | 空放冲洗 (`purge_flush`) |")
    lines.append("| --- | ---: | ---: | ---: | ---: |")
    for day in sorted(events_by_day.keys()):
        lines.append(
            f"| {day} | {len(dau_by_day[day])} | {events_by_day[day]} | "
            f"{valid_cups_by_day[day]} | {purge_by_day[day]} |"
        )
    lines.append("")

    # Device / UI demographics
    lines.append("## 3. 设备形态、界面风格与版本分布（按设备去重）")
    lines.append("")

    def add_distribution(title: str, mapping: dict[str, str]) -> None:
        counts = Counter(mapping.values())
        total = sum(counts.values())
        lines.append(f"### {title}")
        if not counts:
            lines.append("- 暂无数据")
        else:
            for k, v in counts.most_common():
                lines.append(f"- `{k}`: {v} ({_fmt_pct(v, total)})")
        lines.append("")

    add_distribution("设备形态 (`form_factor`)", device_form_factor)
    add_distribution("界面风格 (`ui_style`)", device_ui_style)
    add_distribution("主题模式 (`theme_mode`)", device_theme_mode)
    add_distribution("应用版本 (`app_version`)", device_app_version)

    # Peripherals
    lines.append("## 4. 外设生态与稳定性")
    lines.append("")
    lines.append(f"- 咖啡机连接：累计 {event_pv['machine_connected']} 次（UV {len(event_uv['machine_connected'])}），首次配对 {machine_first_pair} 次")
    if machine_fw_devices:
        fw_parts = [f"`{fw}`={len(devs)}台" for fw, devs in sorted(machine_fw_devices.items(), key=lambda x: -len(x[1]))]
        lines.append(f"  - 固件分布：{', '.join(fw_parts)}")
    if unresponsive_actions:
        lines.append(
            f"- 蓝牙无响应自救 (`machine_unresponsive`)："
            f"shown={unresponsive_actions['shown']}, "
            f"retry_clicked={unresponsive_actions['retry_clicked']}, "
            f"recovered={unresponsive_actions['recovered']} "
            f"（阶段：{dict(unresponsive_phases)}）"
        )
    else:
        lines.append("- 蓝牙无响应自救 (`machine_unresponsive`)：0 次")

    lines.append(f"- 电子秤连接：累计 {event_pv['scale_connected']} 次（UV {len(event_uv['scale_connected'])}）")
    if scale_brand_devices:
        brand_parts = [f"`{b}`={len(devs)}台" for b, devs in sorted(scale_brand_devices.items(), key=lambda x: -len(x[1]))]
        lines.append(f"  - 品牌分布：{', '.join(brand_parts)}")
    if scale_tier_devices:
        tier_parts = [f"`{t}`={len(devs)}台" for t, devs in sorted(scale_tier_devices.items(), key=lambda x: -len(x[1]))]
        lines.append(f"  - 能力档位：{', '.join(tier_parts)}")
    if printer_type_result:
        printer_parts = [f"`{pt}/{res}`={cnt}" for (pt, res), cnt in printer_type_result.most_common()]
        lines.append(f"- 打印机出纸 (`printer_used`)：{', '.join(printer_parts)}")
    lines.append("")

    # Brew funnel
    lines.append("## 5. 冲煮闭环（有效成杯 vs 空放冲洗）")
    lines.append("")
    if preheat_actions:
        lines.append(f"- 预热操作 (`preheat_action`)：{dict(preheat_actions)}")
    if brew_start_total > 0:
        lines.append(
            f"- 开始萃取 (`brew_started`)：{brew_start_total} 次，"
            f"挂秤率 {_fmt_pct(brew_start_with_scale, brew_start_total)}，"
            f"挂豆率 {_fmt_pct(brew_start_with_bean, brew_start_total)}"
        )
        lines.append(f"  - 触发源：{dict(brew_start_trigger)}")
        lines.append(f"  - 配方类型：{dict(brew_start_recipe)}")
        lines.append(f"  - 停机策略：{dict(brew_start_stop_strategy)}")
    total_finished = sum(brew_outcomes.values())
    if total_finished > 0:
        valid_n = brew_outcomes["valid_cup"]
        purge_n = brew_outcomes["purge_flush"]
        early_n = brew_outcomes["manual_early_stop"]
        abort_n = brew_outcomes["aborted"]
        lines.append(
            f"- 萃取结束 (`brew_finished`)：共 {total_finished} 次 — "
            f"**有效成杯 {valid_n} ({_fmt_pct(valid_n, total_finished)})**、"
            f"空放冲洗 (<12s) {purge_n} ({_fmt_pct(purge_n, total_finished)})、"
            f"手动提前停 {early_n} ({_fmt_pct(early_n, total_finished)})、"
            f"异常中断 {abort_n} ({_fmt_pct(abort_n, total_finished)})"
        )
        if valid_cup_durations:
            lines.append(
                f"  - 有效成杯时长：均值 {statistics.mean(valid_cup_durations):.1f}s，"
                f"中位数 {statistics.median(valid_cup_durations):.1f}s"
            )
        if purge_durations:
            lines.append(f"  - 空放冲洗时长：均值 {statistics.mean(purge_durations):.1f}s")
        lines.append(f"  - 停机原因分布：{dict(brew_stop_reasons)}")
    lines.append("")

    # 15 core events PV/UV ranking
    lines.append("## 6. 首期 15 个核心事件 PV / UV 排行")
    lines.append("")
    lines.append("| 排名 | 事件名 | PV（次数） | UV（设备数） | 渗透率（UV / 总设备） |")
    lines.append("| ---: | --- | ---: | ---: | ---: |")
    ordered_core = sorted(
        CORE_EVENTS,
        key=lambda ev_name: (-len(event_uv[ev_name]), -event_pv[ev_name], ev_name),
    )
    for idx, ev_name in enumerate(ordered_core, start=1):
        uv_count = len(event_uv[ev_name])
        pv_count = event_pv[ev_name]
        lines.append(
            f"| {idx} | `{ev_name}` | {pv_count} | {uv_count} | {_fmt_pct(uv_count, len(all_devices))} |"
        )

    other_events = sorted(set(event_pv.keys()) - set(CORE_EVENTS))
    if other_events:
        lines.append("")
        lines.append("### 其他原始事件")
        for ev_name in other_events:
            lines.append(f"- `{ev_name}`: PV={event_pv[ev_name]}, UV={len(event_uv[ev_name])}")

    lines.append("")
    return "\n".join(lines)


def _render_stability_section(stability: dict[str, Any]) -> list[str]:
    lines = [
        "## 0. TDEM 稳定性概览（本次拉取窗口）",
        "",
        f"- 崩溃 (`crash`)：**{stability['crash']}**",
        f"- 卡死 (`anr`)：**{stability['anr']}**",
        f"- 无响应 (`no_response`)：**{stability['no_response']}**",
    ]
    extras: list[str] = []
    if stability.get("custom") is not None:
        extras.append(f"custom={stability['custom']}")
    if stability.get("total") is not None:
        extras.append(f"Total={stability['total']}")
    if stability.get("visitors") is not None:
        extras.append(f"Visitors={stability['visitors']}")
    if stability.get("users") is not None:
        extras.append(f"Users={stability['users']}")
    if extras:
        lines.append(f"- 窗口汇总：{', '.join(extras)}")
    lines.append("")
    return lines


def _parse_time_arg(value: str, *, tz_offset_hours: int = 8) -> int:
    text = value.strip()
    if text.isdigit():
        num = int(text)
        return num * 1000 if num < 10_000_000_000 else num
    tz = timezone(timedelta(hours=tz_offset_hours))
    dt = datetime.fromisoformat(text.replace("Z", "+00:00"))
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=tz)
    return int(dt.timestamp() * 1000)


def pull_tdem_events_range(
    client: TencentRumClient,
    *,
    app_id: str = DEFAULT_APP_ID,
    start_ms: int,
    end_ms: int,
    category: str = DEFAULT_CATEGORY,
    page_size: int = DEFAULT_PAGE_SIZE,
    max_pages: int = 500,
    sleep_sec: float = 0.05,
) -> list[dict[str, Any]]:
    """Auto-paginate DescribeTDEMEventSearch across all pages for [start_ms, end_ms]."""
    collected: list[dict[str, Any]] = []
    size = min(100, max(1, int(page_size)))
    for page in range(1, max_pages + 1):
        batch, total = client.fetch_tdem_events_page(
            app_id=app_id,
            start_ms=start_ms,
            end_ms=end_ms,
            category=category,
            page_size=size,
            page=page,
        )
        if not batch:
            break
        collected.extend(batch)
        if len(collected) >= total or len(batch) < size:
            break
        if sleep_sec > 0:
            time.sleep(sleep_sec)
    return collected


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Pull Tencent Cloud TDEM (RUM 2.0) events for OpenHOYI and generate Markdown summaries for AI."
    )
    parser.add_argument("--input", type=Path, help="Analyze an existing JSONL file offline (skips API pull).")
    parser.add_argument(
        "--output",
        type=Path,
        default=DEFAULT_OUTPUT_PATH,
        help=f"Local JSONL file for incremental storage (default: {DEFAULT_OUTPUT_PATH}).",
    )
    parser.add_argument(
        "--env-file",
        type=Path,
        default=None,
        help=f"Optional env file for CAM credentials (auto-checks {DEFAULT_ENV_FILE} when omitted; env vars win).",
    )
    parser.add_argument("--app-id", default=DEFAULT_APP_ID, help=f"TDEM AppId (default: {DEFAULT_APP_ID}).")
    parser.add_argument("--category", default=DEFAULT_CATEGORY, help=f"TDEM event category (default: {DEFAULT_CATEGORY}).")
    parser.add_argument("--page-size", type=int, default=DEFAULT_PAGE_SIZE, help=f"Page size per API call, max 100 (default: {DEFAULT_PAGE_SIZE}).")
    parser.add_argument("--days", type=int, default=7, help="Pull the last N days when --start is not set (default: 7).")
    parser.add_argument("--start", type=str, help="Start time (ISO-8601 or unix ms/sec).")
    parser.add_argument("--end", type=str, help="End time (ISO-8601 or unix ms/sec). Defaults to now.")
    parser.add_argument("--since-last", action="store_true", help="Start from the latest timestamp already in --output (with 5-min overlap).")
    parser.add_argument("--region", default=DEFAULT_REGION, help=f"Tencent Cloud region (default: {DEFAULT_REGION}).")
    parser.add_argument("--endpoint", default=DEFAULT_ENDPOINT, help=f"RUM API endpoint (default: {DEFAULT_ENDPOINT}).")
    parser.add_argument("--tz-offset", type=int, default=8, help="Timezone offset hours for daily grouping (default: 8, Beijing Time).")
    parser.add_argument("--summary", action="store_true", help="Print Markdown analytics summary to stdout.")
    parser.add_argument(
        "--include-dev",
        action="store_true",
        help="Include debug_forced/mock_forced/development events in --summary (excluded by default).",
    )
    parser.add_argument("--summary-out", type=Path, help="Optional file path to save the Markdown summary.")
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)

    if args.input:
        events = load_jsonl_events(args.input, tz_offset_hours=args.tz_offset)
        if not args.summary and not args.summary_out:
            args.summary = True
        summary = generate_markdown_summary(
            events,
            tz_offset_hours=args.tz_offset,
            include_dev=args.include_dev,
        )
        if args.summary_out:
            args.summary_out.parent.mkdir(parents=True, exist_ok=True)
            args.summary_out.write_text(summary, encoding="utf-8")
        if args.summary:
            print(summary)
        return 0

    try:
        secret_id, secret_key, token = load_credentials(env_file=args.env_file)
    except FileNotFoundError as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 2

    if not secret_id or not secret_key:
        print(
            "Error: TENCENTCLOUD_SECRET_ID and TENCENTCLOUD_SECRET_KEY are required "
            f"(set via env vars or {args.env_file or DEFAULT_ENV_FILE}, or pass --input <path.jsonl> --summary).",
            file=sys.stderr,
        )
        return 2

    now_ms = int(time.time() * 1000)
    end_ms = _parse_time_arg(args.end, tz_offset_hours=args.tz_offset) if args.end else now_ms
    if args.start:
        start_ms = _parse_time_arg(args.start, tz_offset_hours=args.tz_offset)
    elif args.since_last:
        existing = load_jsonl_events(args.output, tz_offset_hours=args.tz_offset)
        last_ts = max((ev["timestamp_ms"] for ev in existing), default=0)
        start_ms = max(0, last_ts - 300_000) if last_ts > 0 else end_ms - max(1, args.days) * 86_400_000
    else:
        start_ms = end_ms - max(1, args.days) * 86_400_000

    if start_ms >= end_ms:
        print("Error: start time must be earlier than end time.", file=sys.stderr)
        return 2

    client = TencentRumClient(
        secret_id=secret_id,
        secret_key=secret_key,
        region=args.region,
        endpoint=args.endpoint,
        token=token,
    )

    tdem_summary_resp: dict[str, Any] | None = None
    if args.summary or args.summary_out:
        tdem_summary_resp = client.fetch_tdem_summary(
            app_id=args.app_id,
            start_ms=start_ms,
            end_ms=end_ms,
            category=args.category,
        )

    raw_records = pull_tdem_events_range(
        client,
        app_id=args.app_id,
        start_ms=start_ms,
        end_ms=end_ms,
        category=args.category,
        page_size=args.page_size,
    )
    added, total = merge_deduplicated_jsonl(
        args.output,
        raw_records,
        tz_offset_hours=args.tz_offset,
    )
    print(
        f"Pulled {len(raw_records)} raw TDEM event(s) from {args.app_id}; "
        f"merged {added} new unique event(s) (total {total} in {args.output}).",
        file=sys.stderr,
    )

    if args.summary or args.summary_out:
        events = load_jsonl_events(args.output, tz_offset_hours=args.tz_offset)
        summary = generate_markdown_summary(
            events,
            tz_offset_hours=args.tz_offset,
            now_ms=end_ms,
            include_dev=args.include_dev,
            tdem_summary=tdem_summary_resp,
        )
        if args.summary_out:
            args.summary_out.parent.mkdir(parents=True, exist_ok=True)
            args.summary_out.write_text(summary, encoding="utf-8")
        if args.summary:
            print(summary)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
