#!/usr/bin/env python3
"""Sync verified OpenHOYI release artifacts to Cloudflare R2 (pure stdlib).

Supports two authentication/transport modes:
  1. Cloudflare v4 REST API (preferred; uses api.cloudflare.com, immune to new-account
     *.r2.cloudflarestorage.com TLS provisioning delays):
       R2_ACCOUNT_ID, R2_BUCKET, R2_API_TOKEN
  2. S3-compatible SigV4 API (fallback):
       R2_ENDPOINT, R2_BUCKET, R2_ACCESS_KEY_ID, R2_SECRET_ACCESS_KEY

Maintains exact path parity with openhoyi.ios.dog:
  - APK:    boolean93/openhoyi/releases/download/<releaseTag>/<apkFile>
  - Index:  boolean93.github.io/openhoyi/updates/dev.json
  - Assets: boolean93.github.io/openhoyi/assets/community/wechat-group.png
            boolean93.github.io/openhoyi/assets/sponsor/wechat-pay.png

Upload ordering invariant: APK (and QR assets) are verified and stored in R2
BEFORE updates/dev.json is updated, so clients never observe a newer index
pointing to a missing APK.
"""
from __future__ import annotations

import argparse
import datetime as dt
import hashlib
import hmac
import http.client
import json
import os
import re
import ssl
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from pathlib import Path
from typing import BinaryIO

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_INDEX_PATH = ROOT / "site" / "updates" / "dev.json"
DEFAULT_PUBLIC_INDEX_URL = "https://boolean93.github.io/openhoyi/updates/dev.json"
REPO = "boolean93/openhoyi"
PAGES_HOST = "boolean93.github.io"
PAGES_PREFIX = f"{PAGES_HOST}/openhoyi"
RELEASE_PREFIX = f"{REPO}/releases/download/"
STATIC_SITE_ASSETS = (
    ("site/assets/community/wechat-group.png", f"{PAGES_PREFIX}/assets/community/wechat-group.png", "image/png"),
    ("site/assets/sponsor/wechat-pay.png", f"{PAGES_PREFIX}/assets/sponsor/wechat-pay.png", "image/png"),
)
DEFAULT_KEEP_RELEASES = 20
MAX_INDEX_BYTES = 64 * 1024
MAX_APK_BYTES = 256 * 1024 * 1024
DEV_TAG_RE = re.compile(r"^dev-([1-9][0-9]*)$")
APK_FILE_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]*\.apk$")
HEX32_RE = re.compile(r"^[0-9a-f]{32}$")
HEX64_RE = re.compile(r"^[0-9a-f]{64}$")


class SyncError(RuntimeError):
    """Raised when release validation or R2 sync fails."""


@dataclass(frozen=True)
class RestR2Config:
    account_id: str
    bucket: str
    api_token: str
    api_host: str = "api.cloudflare.com"


@dataclass(frozen=True)
class S3R2Config:
    endpoint: str
    bucket: str
    access_key_id: str
    secret_access_key: str
    region: str = "auto"


def load_r2_config(env: dict[str, str] | None = None) -> RestR2Config | S3R2Config | None:
    source = os.environ if env is None else env
    bucket = source.get("R2_BUCKET", "").strip()
    account_id = source.get("R2_ACCOUNT_ID", "").strip()
    api_token = source.get("R2_API_TOKEN", "").strip()
    endpoint = source.get("R2_ENDPOINT", "").strip().rstrip("/")
    access_key = source.get("R2_ACCESS_KEY_ID", "").strip()
    secret_key = source.get("R2_SECRET_ACCESS_KEY", "").strip()

    if account_id or api_token:
        missing = [
            name
            for name, value in (
                ("R2_ACCOUNT_ID", account_id),
                ("R2_BUCKET", bucket),
                ("R2_API_TOKEN", api_token),
            )
            if not value
        ]
        if missing:
            raise SyncError(f"Incomplete Cloudflare R2 REST configuration; missing: {', '.join(missing)}")
        if not HEX32_RE.fullmatch(account_id.lower()):
            raise SyncError("R2_ACCOUNT_ID must be a 32-character hex Cloudflare account ID")
        return RestR2Config(account_id=account_id.lower(), bucket=bucket, api_token=api_token)

    if any((endpoint, bucket, access_key, secret_key)):
        missing = [
            name
            for name, value in (
                ("R2_ENDPOINT", endpoint),
                ("R2_BUCKET", bucket),
                ("R2_ACCESS_KEY_ID", access_key),
                ("R2_SECRET_ACCESS_KEY", secret_key),
            )
            if not value
        ]
        if missing:
            raise SyncError(f"Incomplete R2 S3 configuration; missing: {', '.join(missing)}")
        parsed = urllib.parse.urlsplit(endpoint)
        if parsed.scheme != "https" or not parsed.netloc:
            raise SyncError(f"R2_ENDPOINT must be an https URL, got: {endpoint!r}")
        return S3R2Config(
            endpoint=endpoint,
            bucket=bucket,
            access_key_id=access_key,
            secret_access_key=secret_key,
        )

    return None


@dataclass(frozen=True)
class ObjectMeta:
    size: int
    etag: str | None = None
    sha256: str | None = None


@dataclass(frozen=True)
class VerifiedReleaseIndex:
    raw_bytes: bytes
    raw_sha256: str
    raw_md5: str
    version_code: int
    version_name: str
    release_tag: str
    apk_file: str
    apk_size: int
    apk_sha256: str
    download_url: str

    @property
    def apk_key(self) -> str:
        return f"{RELEASE_PREFIX}{self.release_tag}/{self.apk_file}"

    @property
    def index_key(self) -> str:
        return f"{PAGES_PREFIX}/updates/dev.json"


def parse_verified_index(raw: bytes) -> VerifiedReleaseIndex:
    if not raw or len(raw) > MAX_INDEX_BYTES:
        raise SyncError(f"Update index size out of bounds: {len(raw)} bytes")
    try:
        data = json.loads(raw.decode("utf-8"))
    except Exception as exc:
        raise SyncError(f"Invalid update index JSON: {exc}") from exc
    if not isinstance(data, dict):
        raise SyncError("Update index root must be a JSON object")
    if data.get("schemaVersion") != 1 or data.get("channel") != "develop-test":
        raise SyncError("Unexpected update index schemaVersion or channel")
    if data.get("repository") != REPO or data.get("packageName") != "io.openhoyi.mobile":
        raise SyncError("Unexpected update index repository or packageName")

    version_code = data.get("versionCode")
    if not isinstance(version_code, int) or isinstance(version_code, bool) or version_code <= 0:
        raise SyncError(f"Invalid versionCode: {version_code!r}")
    release_tag = data.get("releaseTag")
    expected_tag = f"dev-{version_code}"
    if release_tag != expected_tag:
        raise SyncError(f"releaseTag {release_tag!r} does not match {expected_tag!r}")
    apk_file = data.get("apkFile")
    if not isinstance(apk_file, str) or not APK_FILE_RE.fullmatch(apk_file):
        raise SyncError(f"Invalid apkFile: {apk_file!r}")
    apk_size = data.get("apkSize")
    if not isinstance(apk_size, int) or isinstance(apk_size, bool) or not (1 <= apk_size <= MAX_APK_BYTES):
        raise SyncError(f"Invalid apkSize: {apk_size!r}")
    apk_sha256 = data.get("apkSha256")
    if not isinstance(apk_sha256, str) or not HEX64_RE.fullmatch(apk_sha256):
        raise SyncError(f"Invalid apkSha256: {apk_sha256!r}")
    expected_url = f"https://github.com/{RELEASE_PREFIX}{release_tag}/{apk_file}"
    download_url = data.get("downloadUrl")
    if download_url != expected_url:
        raise SyncError(f"Unexpected downloadUrl: {download_url!r} (expected {expected_url!r})")
    version_name = data.get("versionName")
    if not isinstance(version_name, str) or not version_name.strip():
        raise SyncError(f"Invalid versionName: {version_name!r}")

    return VerifiedReleaseIndex(
        raw_bytes=raw,
        raw_sha256=hashlib.sha256(raw).hexdigest(),
        raw_md5=hashlib.md5(raw).hexdigest(),
        version_code=version_code,
        version_name=version_name,
        release_tag=release_tag,
        apk_file=apk_file,
        apk_size=apk_size,
        apk_sha256=apk_sha256,
        download_url=download_url,
    )


def _hmac_sha256(key: bytes, msg: str) -> bytes:
    return hmac.new(key, msg.encode("utf-8"), hashlib.sha256).digest()


def _uri_encode(value: str, *, encode_slash: bool = True) -> str:
    safe = "-_.~" if encode_slash else "-_.~/"
    return urllib.parse.quote(value, safe=safe)


def build_sigv4_headers(
    *,
    method: str,
    host: str,
    canonical_uri: str,
    query_params: dict[str, str] | None,
    extra_headers: dict[str, str] | None,
    payload_sha256: str,
    access_key_id: str,
    secret_access_key: str,
    region: str = "auto",
    service: str = "s3",
    now: dt.datetime | None = None,
) -> dict[str, str]:
    timestamp = (now or dt.datetime.now(dt.timezone.utc)).astimezone(dt.timezone.utc)
    amz_date = timestamp.strftime("%Y%m%dT%H%M%SZ")
    date_stamp = timestamp.strftime("%Y%m%d")

    headers_lower: dict[str, str] = {
        "host": host,
        "x-amz-content-sha256": payload_sha256,
        "x-amz-date": amz_date,
    }
    if extra_headers:
        for k, v in extra_headers.items():
            headers_lower[k.lower().strip()] = " ".join(str(v).strip().split())

    sorted_header_keys = sorted(headers_lower.keys())
    canonical_headers = "".join(f"{k}:{headers_lower[k]}\n" for k in sorted_header_keys)
    signed_headers = ";".join(sorted_header_keys)

    encoded_query_items = []
    if query_params:
        for k in sorted(query_params.keys()):
            encoded_query_items.append(f"{_uri_encode(k)}={_uri_encode(query_params[k])}")
    canonical_querystring = "&".join(encoded_query_items)

    canonical_request = "\n".join(
        (
            method.upper(),
            _uri_encode(canonical_uri, encode_slash=False),
            canonical_querystring,
            canonical_headers,
            signed_headers,
            payload_sha256,
        )
    )
    credential_scope = f"{date_stamp}/{region}/{service}/aws4_request"
    string_to_sign = "\n".join(
        (
            "AWS4-HMAC-SHA256",
            amz_date,
            credential_scope,
            hashlib.sha256(canonical_request.encode("utf-8")).hexdigest(),
        )
    )
    k_date = _hmac_sha256(("AWS4" + secret_access_key).encode("utf-8"), date_stamp)
    k_region = _hmac_sha256(k_date, region)
    k_service = _hmac_sha256(k_region, service)
    k_signing = _hmac_sha256(k_service, "aws4_request")
    signature = hmac.new(k_signing, string_to_sign.encode("utf-8"), hashlib.sha256).hexdigest()

    out = {k: v for k, v in headers_lower.items() if k != "host"}
    out["authorization"] = (
        f"AWS4-HMAC-SHA256 Credential={access_key_id}/{credential_scope}, "
        f"SignedHeaders={signed_headers}, Signature={signature}"
    )
    return out


class CloudflareRestR2Client:
    """Cloudflare v4 REST API client for R2 objects (max 300 MB per object)."""

    def __init__(self, config: RestR2Config, *, timeout: int = 180):
        self.config = config
        self.timeout = timeout
        self.base_path = f"/client/v4/accounts/{config.account_id}/r2/buckets/{config.bucket}/objects"
        self.ssl_context = ssl.create_default_context()

    def _request_json(
        self,
        method: str,
        path: str,
        *,
        headers: dict[str, str] | None = None,
        body: bytes | BinaryIO | None = None,
        content_length: int | None = None,
    ) -> dict[str, object]:
        max_attempts = 3
        last_error: Exception | None = None
        for attempt in range(1, max_attempts + 1):
            if hasattr(body, "seek"):
                body.seek(0)
            conn = http.client.HTTPSConnection(self.config.api_host, timeout=self.timeout, context=self.ssl_context)
            try:
                req_headers = {"Authorization": f"Bearer {self.config.api_token}"}
                if headers:
                    req_headers.update(headers)
                if content_length is not None:
                    req_headers["Content-Length"] = str(content_length)
                elif isinstance(body, (bytes, bytearray)):
                    req_headers["Content-Length"] = str(len(body))

                conn.putrequest(method.upper(), path, skip_host=False, skip_accept_encoding=True)
                for k, v in req_headers.items():
                    conn.putheader(k, v)
                conn.endheaders()
                if isinstance(body, (bytes, bytearray)):
                    if body:
                        conn.send(body)
                elif body is not None:
                    while True:
                        chunk = body.read(256 * 1024)
                        if not chunk:
                            break
                        conn.send(chunk)
                resp = conn.getresponse()
                resp_body = resp.read()
                if resp.status in (429, 500, 502, 503, 504) and attempt < max_attempts:
                    time.sleep(2 * attempt)
                    continue
                if resp.status not in (200, 201):
                    raise SyncError(f"Cloudflare R2 REST {method} {path} failed with HTTP {resp.status}: {resp_body[:300]!r}")
                parsed = json.loads(resp_body.decode("utf-8"))
                if not parsed.get("success"):
                    raise SyncError(f"Cloudflare R2 REST {method} {path} returned error: {parsed.get('errors')!r}")
                return parsed
            except (OSError, http.client.HTTPException) as exc:
                last_error = exc
                if attempt < max_attempts:
                    time.sleep(2 * attempt)
                    continue
                raise SyncError(f"Cloudflare R2 REST {method} {path} failed after {max_attempts} attempts: {exc}") from exc
            finally:
                conn.close()
        raise SyncError(f"Cloudflare R2 REST {method} {path} failed: {last_error}")

    def head_object(self, key: str) -> ObjectMeta | None:
        qs = urllib.parse.urlencode({"prefix": key, "per_page": "20"})
        payload = self._request_json("GET", f"{self.base_path}?{qs}")
        for item in payload.get("result") or []:
            if item.get("key") == key:
                size = int(item["size"])
                etag = str(item.get("etag", "")).strip('"').lower() or None
                custom = item.get("custom_metadata") or {}
                sha = custom.get("sha256") if isinstance(custom, dict) else None
                return ObjectMeta(size=size, etag=etag, sha256=sha)
        return None

    def _verify_put_result(self, key: str, result: object, *, expected_size: int, expected_md5: str) -> None:
        if not isinstance(result, dict):
            raise SyncError(f"Unexpected R2 REST PUT result for {key}")
        actual_size = int(result.get("size", -1))
        actual_etag = str(result.get("etag", "")).strip('"').lower()
        if actual_size != expected_size:
            raise SyncError(f"R2 REST PUT size mismatch for {key}: got {actual_size}, expected {expected_size}")
        if actual_etag and actual_etag != expected_md5:
            raise SyncError(f"R2 REST PUT etag mismatch for {key}: got {actual_etag}, expected {expected_md5}")

    def put_bytes(
        self,
        key: str,
        data: bytes,
        *,
        content_type: str,
        cache_control: str,
        sha256_hex: str,
        md5_hex: str,
    ) -> None:
        encoded_key = _uri_encode(key.lstrip("/"), encode_slash=False)
        payload = self._request_json(
            "PUT",
            f"{self.base_path}/{encoded_key}",
            headers={"Content-Type": content_type, "Cache-Control": cache_control},
            body=data,
            content_length=len(data),
        )
        self._verify_put_result(key, payload.get("result"), expected_size=len(data), expected_md5=md5_hex)

    def put_file(
        self,
        key: str,
        file_path: Path,
        *,
        size: int,
        content_type: str,
        cache_control: str,
        sha256_hex: str,
        md5_hex: str,
    ) -> None:
        encoded_key = _uri_encode(key.lstrip("/"), encode_slash=False)
        with file_path.open("rb") as fh:
            payload = self._request_json(
                "PUT",
                f"{self.base_path}/{encoded_key}",
                headers={"Content-Type": content_type, "Cache-Control": cache_control},
                body=fh,
                content_length=size,
            )
        self._verify_put_result(key, payload.get("result"), expected_size=size, expected_md5=md5_hex)

    def list_keys(self, prefix: str) -> list[str]:
        keys: list[str] = []
        cursor: str | None = None
        while True:
            params = {"prefix": prefix, "per_page": "1000"}
            if cursor:
                params["cursor"] = cursor
            payload = self._request_json("GET", f"{self.base_path}?{urllib.parse.urlencode(params)}")
            for item in payload.get("result") or []:
                key = item.get("key")
                if isinstance(key, str) and key:
                    keys.append(key)
            info = payload.get("result_info") or {}
            is_truncated = bool(info.get("is_truncated")) if isinstance(info, dict) else False
            cursor = info.get("cursor") if isinstance(info, dict) else None
            if not is_truncated or not cursor:
                break
        return keys

    def delete_object(self, key: str) -> None:
        encoded_key = _uri_encode(key.lstrip("/"), encode_slash=False)
        self._request_json("DELETE", f"{self.base_path}/{encoded_key}")


class S3R2Client:
    """Minimal dependency-free S3-compatible client for Cloudflare R2."""

    def __init__(self, config: S3R2Config, *, timeout: int = 120):
        self.config = config
        self.timeout = timeout
        parsed = urllib.parse.urlsplit(config.endpoint)
        self.host = parsed.netloc
        self.ssl_context = ssl.create_default_context()

    def _request(
        self,
        method: str,
        path: str,
        *,
        query: dict[str, str] | None = None,
        extra_headers: dict[str, str] | None = None,
        body: bytes | BinaryIO | None = None,
        content_length: int | None = None,
        payload_sha256: str | None = None,
    ) -> tuple[int, dict[str, str], bytes]:
        if payload_sha256 is None:
            if isinstance(body, (bytes, bytearray)):
                payload_sha256 = hashlib.sha256(body).hexdigest()
            elif body is None:
                payload_sha256 = hashlib.sha256(b"").hexdigest()
            else:
                payload_sha256 = "UNSIGNED-PAYLOAD"

        headers_in = dict(extra_headers or {})
        if content_length is not None:
            headers_in["content-length"] = str(content_length)
        elif isinstance(body, (bytes, bytearray)):
            headers_in["content-length"] = str(len(body))

        signed_headers = build_sigv4_headers(
            method=method,
            host=self.host,
            canonical_uri=path,
            query_params=query,
            extra_headers=headers_in,
            payload_sha256=payload_sha256,
            access_key_id=self.config.access_key_id,
            secret_access_key=self.config.secret_access_key,
            region=self.config.region,
        )

        encoded_path = _uri_encode(path, encode_slash=False)
        if query:
            qs = "&".join(f"{_uri_encode(k)}={_uri_encode(query[k])}" for k in sorted(query.keys()))
            target = f"{encoded_path}?{qs}"
        else:
            target = encoded_path

        max_attempts = 3
        last_error: Exception | None = None
        for attempt in range(1, max_attempts + 1):
            if hasattr(body, "seek"):
                body.seek(0)
            conn = http.client.HTTPSConnection(self.host, timeout=self.timeout, context=self.ssl_context)
            try:
                conn.putrequest(method.upper(), target, skip_host=False, skip_accept_encoding=True)
                for k, v in signed_headers.items():
                    conn.putheader(k, v)
                conn.endheaders()
                if isinstance(body, (bytes, bytearray)):
                    if body:
                        conn.send(body)
                elif body is not None:
                    while True:
                        chunk = body.read(256 * 1024)
                        if not chunk:
                            break
                        conn.send(chunk)
                resp = conn.getresponse()
                resp_body = resp.read()
                resp_headers = {k.lower(): v for k, v in resp.getheaders()}
                if resp.status in (429, 500, 502, 503, 504) and attempt < max_attempts:
                    time.sleep(2 * attempt)
                    continue
                return resp.status, resp_headers, resp_body
            except (OSError, http.client.HTTPException) as exc:
                last_error = exc
                if attempt < max_attempts:
                    time.sleep(2 * attempt)
                    continue
                raise SyncError(f"R2 {method} {path} failed after {max_attempts} attempts: {exc}") from exc
            finally:
                conn.close()
        raise SyncError(f"R2 {method} {path} failed: {last_error}")

    def _object_path(self, key: str) -> str:
        return f"/{self.config.bucket}/{key.lstrip('/')}"

    def head_object(self, key: str) -> ObjectMeta | None:
        status, headers, _ = self._request("HEAD", self._object_path(key))
        if status == 404:
            return None
        if status != 200:
            raise SyncError(f"R2 HEAD {key} failed with HTTP {status}")
        return ObjectMeta(
            size=int(headers.get("content-length", -1)),
            etag=headers.get("etag", "").strip('"').lower() or None,
            sha256=headers.get("x-amz-meta-sha256"),
        )

    def put_bytes(
        self,
        key: str,
        data: bytes,
        *,
        content_type: str,
        cache_control: str,
        sha256_hex: str,
        md5_hex: str,
    ) -> None:
        status, _, body = self._request(
            "PUT",
            self._object_path(key),
            extra_headers={
                "content-type": content_type,
                "cache-control": cache_control,
                "x-amz-meta-sha256": sha256_hex,
            },
            body=data,
            content_length=len(data),
            payload_sha256=sha256_hex,
        )
        if status not in (200, 201):
            raise SyncError(f"R2 PUT {key} failed with HTTP {status}: {body[:300]!r}")

    def put_file(
        self,
        key: str,
        file_path: Path,
        *,
        size: int,
        content_type: str,
        cache_control: str,
        sha256_hex: str,
        md5_hex: str,
    ) -> None:
        with file_path.open("rb") as fh:
            status, _, body = self._request(
                "PUT",
                self._object_path(key),
                extra_headers={
                    "content-type": content_type,
                    "cache-control": cache_control,
                    "x-amz-meta-sha256": sha256_hex,
                },
                body=fh,
                content_length=size,
                payload_sha256=sha256_hex,
            )
        if status not in (200, 201):
            raise SyncError(f"R2 PUT {key} failed with HTTP {status}: {body[:300]!r}")

    def list_keys(self, prefix: str) -> list[str]:
        keys: list[str] = []
        continuation_token: str | None = None
        while True:
            query = {"list-type": "2", "prefix": prefix}
            if continuation_token:
                query["continuation-token"] = continuation_token
            status, _, body = self._request("GET", f"/{self.config.bucket}", query=query)
            if status != 200:
                raise SyncError(f"R2 LIST prefix={prefix} failed with HTTP {status}: {body[:300]!r}")
            root = ET.fromstring(body)
            ns = ""
            if root.tag.startswith("{"):
                ns = root.tag.split("}", 1)[0] + "}"
            for item in root.findall(f"{ns}Contents"):
                key_el = item.find(f"{ns}Key")
                if key_el is not None and key_el.text:
                    keys.append(key_el.text)
            is_truncated = root.findtext(f"{ns}IsTruncated", default="false").lower() == "true"
            continuation_token = root.findtext(f"{ns}NextContinuationToken")
            if not is_truncated or not continuation_token:
                break
        return keys

    def delete_object(self, key: str) -> None:
        status, _, body = self._request("DELETE", self._object_path(key))
        if status not in (200, 204, 404):
            raise SyncError(f"R2 DELETE {key} failed with HTTP {status}: {body[:300]!r}")


def create_r2_client(config: RestR2Config | S3R2Config) -> CloudflareRestR2Client | S3R2Client:
    if isinstance(config, RestR2Config):
        return CloudflareRestR2Client(config)
    return S3R2Client(config)


def select_stale_release_keys(keys: list[str], *, current_tag: str, keep_releases: int) -> list[str]:
    """Return R2 keys belonging to dev-N releases older than the newest `keep_releases`."""
    if keep_releases < 1:
        raise SyncError("keep_releases must be >= 1")
    by_code: dict[int, list[str]] = {}
    for key in keys:
        if not key.startswith(RELEASE_PREFIX):
            continue
        rest = key[len(RELEASE_PREFIX):]
        parts = rest.split("/", 1)
        if len(parts) != 2:
            continue
        tag = parts[0]
        match = DEV_TAG_RE.fullmatch(tag)
        if not match:
            continue
        code = int(match.group(1))
        by_code.setdefault(code, []).append(key)

    sorted_codes = sorted(by_code.keys(), reverse=True)
    keep_codes = set(sorted_codes[:keep_releases])
    current_match = DEV_TAG_RE.fullmatch(current_tag)
    if current_match:
        keep_codes.add(int(current_match.group(1)))

    stale: list[str] = []
    for code in sorted(by_code.keys()):
        if code not in keep_codes:
            stale.extend(sorted(by_code[code]))
    return stale


def download_and_verify_apk(url: str, dest: Path, *, expected_size: int, expected_sha256: str) -> str:
    """Download APK, verify exact size and SHA-256, and return its MD5 hex for upload ETag checks."""
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": "OpenHOYI-R2-Sync/1.0",
            "Accept": "application/octet-stream",
            "Accept-Encoding": "identity",
        },
    )
    sha_hasher = hashlib.sha256()
    md5_hasher = hashlib.md5()
    received = 0
    with urllib.request.urlopen(req, timeout=180) as resp, dest.open("wb") as out:
        if resp.status != 200:
            raise SyncError(f"APK download returned HTTP {resp.status}")
        while True:
            chunk = resp.read(256 * 1024)
            if not chunk:
                break
            received += len(chunk)
            if received > expected_size:
                raise SyncError(f"APK download exceeded expected size {expected_size}")
            sha_hasher.update(chunk)
            md5_hasher.update(chunk)
            out.write(chunk)
    if received != expected_size:
        raise SyncError(f"APK size mismatch: got {received}, expected {expected_size}")
    actual_sha = sha_hasher.hexdigest()
    if actual_sha != expected_sha256:
        raise SyncError(f"APK SHA-256 mismatch: got {actual_sha}, expected {expected_sha256}")
    return md5_hasher.hexdigest()


def fetch_public_index(url: str) -> bytes:
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": "OpenHOYI-R2-Sync/1.0",
            "Accept": "application/json",
            "Cache-Control": "no-cache",
        },
    )
    with urllib.request.urlopen(req, timeout=30) as resp:
        if resp.status != 200:
            raise SyncError(f"Failed to fetch index {url}: HTTP {resp.status}")
        data = resp.read(MAX_INDEX_BYTES + 1)
    if len(data) > MAX_INDEX_BYTES:
        raise SyncError("Remote index exceeds maximum allowed size")
    return data


def _object_matches(
    meta: ObjectMeta | None,
    *,
    expected_size: int,
    expected_sha256: str | None = None,
    expected_md5: str | None = None,
) -> bool:
    if meta is None or meta.size != expected_size:
        return False
    if expected_sha256 and meta.sha256:
        return meta.sha256 == expected_sha256
    if expected_md5 and meta.etag:
        return meta.etag == expected_md5
    return False


def sync_release_to_r2(
    client,
    index: VerifiedReleaseIndex,
    *,
    repo_root: Path = ROOT,
    keep_releases: int = DEFAULT_KEEP_RELEASES,
    apk_downloader=download_and_verify_apk,
) -> dict[str, object]:
    summary: dict[str, object] = {
        "releaseTag": index.release_tag,
        "versionCode": index.version_code,
        "apkKey": index.apk_key,
        "apkUploaded": False,
        "indexUploaded": False,
        "assetsUploaded": [],
        "prunedKeys": [],
    }

    existing_index = client.head_object(index.index_key)
    index_already_synced = _object_matches(
        existing_index,
        expected_size=len(index.raw_bytes),
        expected_sha256=index.raw_sha256,
        expected_md5=index.raw_md5,
    )

    # 1. Ensure APK is present and verified in R2 BEFORE updating dev.json.
    existing_apk = client.head_object(index.apk_key)
    apk_already_synced = _object_matches(
        existing_apk,
        expected_size=index.apk_size,
        expected_sha256=index.apk_sha256,
    ) or (
        index_already_synced
        and existing_apk is not None
        and existing_apk.size == index.apk_size
    )

    if not apk_already_synced:
        with tempfile.TemporaryDirectory(prefix="openhoyi-r2-sync-") as tmp:
            apk_path = Path(tmp) / index.apk_file
            apk_md5 = apk_downloader(
                index.download_url,
                apk_path,
                expected_size=index.apk_size,
                expected_sha256=index.apk_sha256,
            )
            client.put_file(
                index.apk_key,
                apk_path,
                size=index.apk_size,
                content_type="application/vnd.android.package-archive",
                cache_control="public, max-age=31536000, immutable",
                sha256_hex=index.apk_sha256,
                md5_hex=apk_md5,
            )
        verified_head = client.head_object(index.apk_key)
        if not _object_matches(
            verified_head,
            expected_size=index.apk_size,
            expected_sha256=index.apk_sha256,
            expected_md5=apk_md5,
        ):
            raise SyncError(f"R2 post-upload verification failed for {index.apk_key}")
        summary["apkUploaded"] = True

    # 2. Sync static QR assets referenced by PagesQrAssetLoader.
    uploaded_assets: list[str] = []
    for rel_path, key, content_type in STATIC_SITE_ASSETS:
        local_file = repo_root / rel_path
        if not local_file.is_file():
            continue
        raw = local_file.read_bytes()
        sha = hashlib.sha256(raw).hexdigest()
        md5 = hashlib.md5(raw).hexdigest()
        existing_asset = client.head_object(key)
        if not _object_matches(existing_asset, expected_size=len(raw), expected_sha256=sha, expected_md5=md5):
            client.put_bytes(
                key,
                raw,
                content_type=content_type,
                cache_control="public, max-age=300",
                sha256_hex=sha,
                md5_hex=md5,
            )
            uploaded_assets.append(key)
    summary["assetsUploaded"] = uploaded_assets

    # 3. Only now publish updates/dev.json so index never leads APK availability.
    if not index_already_synced:
        client.put_bytes(
            index.index_key,
            index.raw_bytes,
            content_type="application/json; charset=utf-8",
            cache_control="public, max-age=60, must-revalidate",
            sha256_hex=index.raw_sha256,
            md5_hex=index.raw_md5,
        )
        summary["indexUploaded"] = True

    # 4. Prune old dev-N APKs to stay comfortably within R2's 10 GB free tier.
    existing_keys = client.list_keys(RELEASE_PREFIX)
    stale_keys = select_stale_release_keys(
        existing_keys,
        current_tag=index.release_tag,
        keep_releases=keep_releases,
    )
    for key in stale_keys:
        client.delete_object(key)
    summary["prunedKeys"] = stale_keys
    return summary


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Sync verified OpenHOYI release assets to Cloudflare R2.")
    parser.add_argument("--index-file", type=Path, default=None, help="Local verified updates/dev.json path")
    parser.add_argument(
        "--index-url",
        default=None,
        help=f"Remote public updates/dev.json URL (default fallback: {DEFAULT_PUBLIC_INDEX_URL})",
    )
    parser.add_argument("--keep-releases", type=int, default=DEFAULT_KEEP_RELEASES)
    parser.add_argument(
        "--skip-if-unconfigured",
        action="store_true",
        help="Exit 0 when R2 environment variables are not set (useful for forks).",
    )
    args = parser.parse_args(argv)

    config = load_r2_config()
    if config is None:
        if args.skip_if_unconfigured:
            print("R2 sync skipped: R2_* environment variables are not configured.")
            return 0
        raise SyncError("R2_* environment variables are not configured")

    if args.index_file is not None:
        raw_index = args.index_file.read_bytes()
    elif args.index_url is not None:
        raw_index = fetch_public_index(args.index_url)
    elif DEFAULT_INDEX_PATH.is_file():
        raw_index = DEFAULT_INDEX_PATH.read_bytes()
    else:
        raw_index = fetch_public_index(DEFAULT_PUBLIC_INDEX_URL)

    verified = parse_verified_index(raw_index)
    client = create_r2_client(config)
    summary = sync_release_to_r2(client, verified, keep_releases=args.keep_releases)
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except SyncError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)
