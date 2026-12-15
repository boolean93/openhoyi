#!/usr/bin/env python3
"""Sync verified OpenHOYI release artifacts to CNB (cnb.cool) for mainland China mirror (pure stdlib).

Required environment variables:
  - CNB_REPO:  Target public CNB repository slug, e.g. ``openhoyi/openhoyi``
  - CNB_TOKEN: Personal access token with ``repo-release:rw`` permission

Maintains two release channels on the public CNB mirror repo:
  1. Per-version release ``dev-<N>`` hosting ``OpenHOYI-0.2.0-dev.<N>.apk``
     (pruned to keep the newest ``--keep-releases``, default 20).
  2. Persistent release ``site-assets`` (never pruned by ``dev-N`` cleanup) hosting:
     - ``wechat-group.png``
     - ``wechat-pay.png``
     - ``dev.json`` (updated LAST so clients never observe a newer CNB index
       pointing to an APK that has not been uploaded yet)
"""
from __future__ import annotations

import argparse
import hashlib
import http.client
import json
import os
import re
import ssl
import sys
import tempfile
import time
import urllib.parse
from dataclasses import dataclass
from pathlib import Path
from typing import BinaryIO

SCRIPTS_DIR = Path(__file__).resolve().parent
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

from r2_sync import (  # noqa: E402
    DEFAULT_INDEX_PATH,
    DEFAULT_KEEP_RELEASES,
    DEFAULT_PUBLIC_INDEX_URL,
    DEV_TAG_RE,
    ROOT,
    SyncError,
    VerifiedReleaseIndex,
    download_and_verify_apk,
    fetch_public_index,
    parse_verified_index,
)

CNB_API_HOST = "api.cnb.cool"
CNB_WEB_HOST = "cnb.cool"
SITE_ASSETS_TAG = "site-assets"
INDEX_ASSET_NAME = "dev.json"
CNB_STATIC_QR_ASSETS = (
    ("site/assets/community/wechat-group.png", "wechat-group.png"),
    ("site/assets/sponsor/wechat-pay.png", "wechat-pay.png"),
)
REPO_SLUG_RE = re.compile(r"^[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)+$")
RETRYABLE_HTTP_STATUS = frozenset({429, 500, 502, 503, 504})


@dataclass(frozen=True)
class CnbConfig:
    repo: str
    token: str
    api_host: str = CNB_API_HOST
    target_commitish: str = "main"


@dataclass(frozen=True)
class CnbReleaseAsset:
    asset_id: str
    name: str
    size: int
    hash_algo: str | None = None
    hash_value: str | None = None


@dataclass(frozen=True)
class CnbRelease:
    release_id: str
    tag_name: str
    assets: tuple[CnbReleaseAsset, ...] = ()


@dataclass(frozen=True)
class CnbUploadTarget:
    upload_url: str
    verify_url: str


def load_cnb_config(env: dict[str, str] | None = None) -> CnbConfig | None:
    source = os.environ if env is None else env
    repo = source.get("CNB_REPO", "").strip().strip("/")
    token = source.get("CNB_TOKEN", "").strip()
    if not repo and not token:
        return None
    missing = [name for name, value in (("CNB_REPO", repo), ("CNB_TOKEN", token)) if not value]
    if missing:
        raise SyncError(f"Incomplete CNB configuration; missing: {', '.join(missing)}")
    if not REPO_SLUG_RE.fullmatch(repo) or ".." in repo.split("/"):
        raise SyncError(f"Invalid CNB_REPO slug: {repo!r}")
    return CnbConfig(repo=repo, token=token)


def _parse_release(payload: dict[str, object]) -> CnbRelease:
    release_id = str(payload.get("id") or "").strip()
    tag_name = str(payload.get("tag_name") or "").strip()
    if not release_id or not tag_name:
        raise SyncError("Malformed CNB release payload: missing id or tag_name")
    raw_assets = payload.get("assets") or []
    assets: list[CnbReleaseAsset] = []
    if isinstance(raw_assets, list):
        for item in raw_assets:
            if not isinstance(item, dict):
                continue
            asset_id = str(item.get("id") or "").strip()
            name = str(item.get("name") or "").strip()
            size = item.get("size")
            if not asset_id or not name or not isinstance(size, int) or isinstance(size, bool):
                continue
            hash_algo = item.get("hash_algo")
            hash_value = item.get("hash_value")
            assets.append(
                CnbReleaseAsset(
                    asset_id=asset_id,
                    name=name,
                    size=size,
                    hash_algo=str(hash_algo).lower() if isinstance(hash_algo, str) and hash_algo else None,
                    hash_value=str(hash_value).lower() if isinstance(hash_value, str) and hash_value else None,
                )
            )
    return CnbRelease(release_id=release_id, tag_name=tag_name, assets=tuple(assets))


def _asset_matches(
    asset: CnbReleaseAsset | None,
    *,
    expected_size: int,
    expected_sha256: str,
    expected_md5: str | None = None,
    require_hash_match: bool = False,
) -> bool:
    if asset is None or asset.size != expected_size:
        return False
    if asset.hash_algo == "sha256" and asset.hash_value:
        return asset.hash_value == expected_sha256.lower()
    if asset.hash_algo == "md5" and asset.hash_value and expected_md5:
        return asset.hash_value == expected_md5.lower()
    return not require_hash_match


def _resolve_verify_path(verify_url: str, *, expected_host: str) -> str:
    parsed = urllib.parse.urlsplit(verify_url)
    if parsed.scheme:
        if parsed.scheme != "https" or parsed.hostname != expected_host or parsed.port not in (None, 443):
            raise SyncError(f"Refusing CNB verify_url outside {expected_host}: {verify_url!r}")
        path = parsed.path or "/"
        query = parsed.query
    else:
        if not verify_url.startswith("/") or verify_url.startswith("//"):
            raise SyncError(f"Refusing relative CNB verify_url: {verify_url!r}")
        path = parsed.path
        query = parsed.query
    params = urllib.parse.parse_qsl(query, keep_blank_values=True)
    if not any(k == "ttl" for k, _ in params):
        params.append(("ttl", "0"))
    encoded_query = urllib.parse.urlencode(params)
    return f"{path}?{encoded_query}" if encoded_query else path


def select_stale_releases(
    releases: list[CnbRelease],
    *,
    current_tag: str,
    keep_releases: int = DEFAULT_KEEP_RELEASES,
) -> list[CnbRelease]:
    if keep_releases < 1:
        raise SyncError(f"keep_releases must be >= 1, got {keep_releases}")
    numbered: list[tuple[int, CnbRelease]] = []
    for release in releases:
        match = DEV_TAG_RE.fullmatch(release.tag_name)
        if not match:
            continue
        numbered.append((int(match.group(1)), release))
    numbered.sort(key=lambda item: item[0], reverse=True)
    kept_tags = {rel.tag_name for _, rel in numbered[:keep_releases]}
    kept_tags.add(current_tag)
    return [rel for _, rel in reversed(numbered) if rel.tag_name not in kept_tags]


class CnbReleaseClient:
    """Pure stdlib HTTPS client for CNB OpenAPI release management."""

    def __init__(self, config: CnbConfig, *, timeout: int = 180):
        self.config = config
        self.timeout = timeout
        self.ssl_context = ssl.create_default_context()

    def _api_request(
        self,
        method: str,
        path: str,
        *,
        json_body: dict[str, object] | None = None,
        allow_404: bool = False,
        expected_statuses: tuple[int, ...] = (200, 201, 204),
    ) -> tuple[int, bytes]:
        encoded_body = json.dumps(json_body).encode("utf-8") if json_body is not None else b""
        max_attempts = 3
        last_error: Exception | None = None
        for attempt in range(1, max_attempts + 1):
            conn = http.client.HTTPSConnection(self.config.api_host, timeout=self.timeout, context=self.ssl_context)
            try:
                headers = {
                    "Authorization": f"Bearer {self.config.token}",
                    "Accept": "application/json",
                    "User-Agent": "OpenHOYI-CNB-Sync/1.0",
                }
                if json_body is not None:
                    headers["Content-Type"] = "application/json"
                    headers["Content-Length"] = str(len(encoded_body))
                elif method.upper() in ("POST", "PUT", "PATCH"):
                    headers["Content-Length"] = "0"
                conn.request(method.upper(), path, body=encoded_body if encoded_body else None, headers=headers)
                resp = conn.getresponse()
                resp_body = resp.read()
                if resp.status == 404 and allow_404:
                    return 404, resp_body
                if resp.status in RETRYABLE_HTTP_STATUS and attempt < max_attempts:
                    time.sleep(2 * attempt)
                    continue
                if resp.status not in expected_statuses:
                    raise SyncError(
                        f"CNB API {method} {path} failed with HTTP {resp.status}: {resp_body[:300]!r}"
                    )
                return resp.status, resp_body
            except (OSError, http.client.HTTPException) as exc:
                last_error = exc
                if attempt < max_attempts:
                    time.sleep(2 * attempt)
                    continue
                raise SyncError(f"CNB API {method} {path} transport error: {exc}") from exc
            finally:
                conn.close()
        raise SyncError(f"CNB API {method} {path} exhausted retries: {last_error}")

    def get_release_by_tag(self, tag: str) -> CnbRelease | None:
        encoded_tag = urllib.parse.quote(tag, safe="")
        status, body = self._api_request(
            "GET",
            f"/{self.config.repo}/-/releases/tags/{encoded_tag}",
            allow_404=True,
            expected_statuses=(200,),
        )
        if status == 404:
            return None
        return _parse_release(json.loads(body.decode("utf-8")))

    def create_release(
        self,
        *,
        tag_name: str,
        name: str,
        body_text: str,
        prerelease: bool = True,
        make_latest: str = "true",
    ) -> CnbRelease:
        payload = {
            "tag_name": tag_name,
            "target_commitish": self.config.target_commitish,
            "name": name,
            "body": body_text,
            "draft": False,
            "prerelease": prerelease,
            "make_latest": make_latest,
        }
        _, body = self._api_request(
            "POST",
            f"/{self.config.repo}/-/releases",
            json_body=payload,
            expected_statuses=(200, 201),
        )
        return _parse_release(json.loads(body.decode("utf-8")))

    def request_asset_upload_url(self, release_id: str, *, asset_name: str, size: int) -> CnbUploadTarget:
        encoded_id = urllib.parse.quote(release_id, safe="")
        _, body = self._api_request(
            "POST",
            f"/{self.config.repo}/-/releases/{encoded_id}/asset-upload-url",
            json_body={
                "asset_name": asset_name,
                "size": size,
                "overwrite": True,
                "ttl": 0,
            },
            expected_statuses=(200, 201),
        )
        data = json.loads(body.decode("utf-8"))
        upload_url = data.get("upload_url")
        verify_url = data.get("verify_url")
        if not isinstance(upload_url, str) or not upload_url or not isinstance(verify_url, str) or not verify_url:
            raise SyncError("CNB asset-upload-url response missing upload_url or verify_url")
        return CnbUploadTarget(upload_url=upload_url, verify_url=verify_url)

    def put_presigned_file(
        self,
        upload_url: str,
        file_path: Path,
        *,
        size: int,
        content_type: str = "application/octet-stream",
    ) -> None:
        parsed = urllib.parse.urlsplit(upload_url)
        if parsed.scheme != "https" or not parsed.hostname:
            raise SyncError(f"Refusing non-HTTPS CNB upload_url: {upload_url!r}")
        path = parsed.path or "/"
        if parsed.query:
            path = f"{path}?{parsed.query}"
        max_attempts = 3
        last_error: Exception | None = None
        for attempt in range(1, max_attempts + 1):
            conn = http.client.HTTPSConnection(
                parsed.hostname,
                port=parsed.port or 443,
                timeout=self.timeout,
                context=self.ssl_context,
            )
            try:
                with file_path.open("rb") as fh:
                    # Never forward CNB Authorization header to pre-signed object storage URLs.
                    conn.putrequest("PUT", path, skip_host=False, skip_accept_encoding=True)
                    conn.putheader("Content-Type", content_type)
                    conn.putheader("Content-Length", str(size))
                    conn.putheader("User-Agent", "OpenHOYI-CNB-Sync/1.0")
                    conn.endheaders()
                    self._stream_file(conn, fh)
                resp = conn.getresponse()
                resp_body = resp.read()
                if resp.status in RETRYABLE_HTTP_STATUS and attempt < max_attempts:
                    time.sleep(2 * attempt)
                    continue
                if resp.status not in (200, 201, 204):
                    raise SyncError(
                        f"CNB pre-signed PUT failed with HTTP {resp.status}: {resp_body[:300]!r}"
                    )
                return
            except (OSError, http.client.HTTPException) as exc:
                last_error = exc
                if attempt < max_attempts:
                    time.sleep(2 * attempt)
                    continue
                raise SyncError(f"CNB pre-signed PUT transport error: {exc}") from exc
            finally:
                conn.close()
        raise SyncError(f"CNB pre-signed PUT exhausted retries: {last_error}")

    @staticmethod
    def _stream_file(conn: http.client.HTTPSConnection, fh: BinaryIO) -> None:
        while True:
            chunk = fh.read(256 * 1024)
            if not chunk:
                break
            conn.send(chunk)

    def confirm_asset_upload(self, verify_url: str) -> None:
        verify_path = _resolve_verify_path(verify_url, expected_host=self.config.api_host)
        self._api_request("POST", verify_path, expected_statuses=(200, 201, 204))

    def list_releases(self) -> list[CnbRelease]:
        releases: list[CnbRelease] = []
        page = 1
        page_size = 50
        while True:
            _, body = self._api_request(
                "GET",
                f"/{self.config.repo}/-/releases?page={page}&page_size={page_size}",
                expected_statuses=(200,),
            )
            items = json.loads(body.decode("utf-8"))
            if not isinstance(items, list) or not items:
                break
            for item in items:
                if isinstance(item, dict):
                    releases.append(_parse_release(item))
            if len(items) < page_size:
                break
            page += 1
            if page > 20:
                break
        return releases

    def delete_asset(self, release_id: str, asset_id: str) -> None:
        encoded_rel = urllib.parse.quote(release_id, safe="")
        encoded_asset = urllib.parse.quote(asset_id, safe="")
        self._api_request(
            "DELETE",
            f"/{self.config.repo}/-/releases/{encoded_rel}/assets/{encoded_asset}",
            allow_404=True,
            expected_statuses=(200, 204),
        )

    def delete_release(self, release_id: str) -> None:
        encoded_rel = urllib.parse.quote(release_id, safe="")
        self._api_request(
            "DELETE",
            f"/{self.config.repo}/-/releases/{encoded_rel}",
            allow_404=True,
            expected_statuses=(200, 204),
        )


def _upload_bytes_asset(
    client,
    release_id: str,
    *,
    tag_name: str,
    asset_name: str,
    data: bytes,
    content_type: str,
) -> None:
    expected_sha256 = hashlib.sha256(data).hexdigest()
    expected_md5 = hashlib.md5(data).hexdigest()
    with tempfile.TemporaryDirectory(prefix="openhoyi-cnb-asset-") as tmp:
        asset_path = Path(tmp) / asset_name
        asset_path.write_bytes(data)
        target = client.request_asset_upload_url(release_id, asset_name=asset_name, size=len(data))
        client.put_presigned_file(target.upload_url, asset_path, size=len(data), content_type=content_type)
        client.confirm_asset_upload(target.verify_url)
    verified_release = client.get_release_by_tag(tag_name)
    verified_asset = (
        next((a for a in verified_release.assets if a.name == asset_name), None)
        if verified_release is not None
        else None
    )
    if not _asset_matches(
        verified_asset,
        expected_size=len(data),
        expected_sha256=expected_sha256,
        expected_md5=expected_md5,
        require_hash_match=False,
    ):
        raise SyncError(f"CNB post-upload verification failed for {tag_name}/{asset_name}")


def sync_release_to_cnb(
    client,
    index: VerifiedReleaseIndex,
    *,
    repo_slug: str,
    repo_root: Path = ROOT,
    keep_releases: int = DEFAULT_KEEP_RELEASES,
    apk_downloader=download_and_verify_apk,
) -> dict[str, object]:
    summary: dict[str, object] = {
        "repo": repo_slug,
        "releaseTag": index.release_tag,
        "versionCode": index.version_code,
        "apkFile": index.apk_file,
        "downloadUrl": f"https://{CNB_WEB_HOST}/{repo_slug}/-/releases/download/{index.release_tag}/{index.apk_file}",
        "indexUrl": f"https://{CNB_WEB_HOST}/{repo_slug}/-/releases/download/{SITE_ASSETS_TAG}/{INDEX_ASSET_NAME}",
        "releaseCreated": False,
        "apkUploaded": False,
        "assetsUploaded": [],
        "indexUploaded": False,
        "prunedTags": [],
    }

    # 1. Ensure the versioned APK release is uploaded and verified BEFORE updating site-assets/dev.json.
    release = client.get_release_by_tag(index.release_tag)
    if release is None:
        release = client.create_release(
            tag_name=index.release_tag,
            name=f"OpenHOYI Develop 测试版 · {index.version_code}",
            body_text=(
                f"Mirror of https://github.com/boolean93/openhoyi/releases/tag/{index.release_tag}\n\n"
                f"APK: `{index.apk_file}`\n"
                f"SHA-256: `{index.apk_sha256}`\n"
            ),
            prerelease=True,
            make_latest="true",
        )
        summary["releaseCreated"] = True

    existing_asset = next((a for a in release.assets if a.name == index.apk_file), None)
    if not _asset_matches(existing_asset, expected_size=index.apk_size, expected_sha256=index.apk_sha256):
        with tempfile.TemporaryDirectory(prefix="openhoyi-cnb-sync-") as tmp:
            apk_path = Path(tmp) / index.apk_file
            apk_md5 = apk_downloader(
                index.download_url,
                apk_path,
                expected_size=index.apk_size,
                expected_sha256=index.apk_sha256,
            )
            upload_target = client.request_asset_upload_url(
                release.release_id,
                asset_name=index.apk_file,
                size=index.apk_size,
            )
            client.put_presigned_file(
                upload_target.upload_url,
                apk_path,
                size=index.apk_size,
                content_type="application/vnd.android.package-archive",
            )
            client.confirm_asset_upload(upload_target.verify_url)

        verified_release = client.get_release_by_tag(index.release_tag)
        verified_asset = (
            next((a for a in verified_release.assets if a.name == index.apk_file), None)
            if verified_release is not None
            else None
        )
        if not _asset_matches(
            verified_asset,
            expected_size=index.apk_size,
            expected_sha256=index.apk_sha256,
            expected_md5=apk_md5,
        ):
            raise SyncError(
                f"CNB post-upload verification failed for {repo_slug} {index.release_tag}/{index.apk_file}"
            )
        summary["apkUploaded"] = True

    # 2. Ensure persistent site-assets release exists for static QR PNGs and updates/dev.json.
    site_release = client.get_release_by_tag(SITE_ASSETS_TAG)
    if site_release is None:
        site_release = client.create_release(
            tag_name=SITE_ASSETS_TAG,
            name="OpenHOYI Site & Update Index Assets",
            body_text="Automated mirror of verified updates/dev.json and official QR assets.",
            prerelease=True,
            make_latest="false",
        )

    uploaded_assets: list[str] = []
    for rel_path, asset_name in CNB_STATIC_QR_ASSETS:
        local_file = repo_root / rel_path
        if not local_file.is_file():
            continue
        raw = local_file.read_bytes()
        sha = hashlib.sha256(raw).hexdigest()
        md5 = hashlib.md5(raw).hexdigest()
        existing_qr = next((a for a in site_release.assets if a.name == asset_name), None)
        if not _asset_matches(
            existing_qr,
            expected_size=len(raw),
            expected_sha256=sha,
            expected_md5=md5,
            require_hash_match=True,
        ):
            _upload_bytes_asset(
                client,
                site_release.release_id,
                tag_name=SITE_ASSETS_TAG,
                asset_name=asset_name,
                data=raw,
                content_type="image/png",
            )
            uploaded_assets.append(asset_name)
    summary["assetsUploaded"] = uploaded_assets

    # 3. Publish site-assets/dev.json LAST so CNB index never leads CNB APK availability.
    existing_index = next((a for a in site_release.assets if a.name == INDEX_ASSET_NAME), None)
    if not _asset_matches(
        existing_index,
        expected_size=len(index.raw_bytes),
        expected_sha256=index.raw_sha256,
        expected_md5=index.raw_md5,
        require_hash_match=True,
    ):
        _upload_bytes_asset(
            client,
            site_release.release_id,
            tag_name=SITE_ASSETS_TAG,
            asset_name=INDEX_ASSET_NAME,
            data=index.raw_bytes,
            content_type="application/json; charset=utf-8",
        )
        summary["indexUploaded"] = True

    # 4. Prune old dev-N releases beyond keep_releases (never touches site-assets or non-dev tags).
    all_releases = client.list_releases()
    stale = select_stale_releases(all_releases, current_tag=index.release_tag, keep_releases=keep_releases)
    pruned_tags: list[str] = []
    for old_release in stale:
        for asset in old_release.assets:
            client.delete_asset(old_release.release_id, asset.asset_id)
        client.delete_release(old_release.release_id)
        pruned_tags.append(old_release.tag_name)
    summary["prunedTags"] = pruned_tags
    return summary


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Sync verified OpenHOYI release artifacts to CNB (cnb.cool).")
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
        help="Exit 0 when CNB_REPO / CNB_TOKEN environment variables are not set.",
    )
    parser.add_argument(
        "--warn-on-error",
        action="store_true",
        help="Print a warning and exit 0 on sync error so primary R2/Pages publication is never blocked.",
    )
    args = parser.parse_args(argv)

    try:
        config = load_cnb_config()
        if config is None:
            if args.skip_if_unconfigured:
                print("CNB sync skipped: CNB_REPO / CNB_TOKEN environment variables are not configured.")
                return 0
            raise SyncError("CNB_REPO / CNB_TOKEN environment variables are not configured")

        if args.index_file is not None:
            raw_index = args.index_file.read_bytes()
        elif args.index_url is not None:
            raw_index = fetch_public_index(args.index_url)
        elif DEFAULT_INDEX_PATH.is_file():
            raw_index = DEFAULT_INDEX_PATH.read_bytes()
        else:
            raw_index = fetch_public_index(DEFAULT_PUBLIC_INDEX_URL)

        verified = parse_verified_index(raw_index)
        client = CnbReleaseClient(config)
        summary = sync_release_to_cnb(
            client,
            verified,
            repo_slug=config.repo,
            keep_releases=args.keep_releases,
        )
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 0
    except Exception as exc:
        if args.warn_on_error:
            print(f"WARNING: CNB mirror sync failed (non-blocking): {exc}", file=sys.stderr)
            return 0
        if isinstance(exc, SyncError):
            print(f"ERROR: {exc}", file=sys.stderr)
            return 1
        raise


if __name__ == "__main__":
    raise SystemExit(main())
