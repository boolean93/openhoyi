"""Offline unit tests for scripts/r2_sync.py."""
from __future__ import annotations

import datetime as dt
import hashlib
import json
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT / "scripts") not in sys.path:
    sys.path.insert(0, str(ROOT / "scripts"))

import r2_sync  # noqa: E402


def sample_index_bytes(
    *,
    version_code: int = 260,
    apk_file: str = "OpenHOYI-0.2.0-dev.260.apk",
    apk_bytes: bytes = b"fake-apk-payload",
) -> bytes:
    tag = f"dev-{version_code}"
    prefix = f"https://github.com/boolean93/openhoyi/releases/download/{tag}/"
    doc = {
        "schemaVersion": 1,
        "channel": "develop-test",
        "repository": "boolean93/openhoyi",
        "packageName": "io.openhoyi.mobile",
        "versionCode": version_code,
        "versionName": f"0.2.0-dev.{version_code}",
        "apkFile": apk_file,
        "apkSize": len(apk_bytes),
        "apkSha256": hashlib.sha256(apk_bytes).hexdigest(),
        "signerCertificateSha256": "a" * 64,
        "declaredSourceCommit": "b" * 40,
        "sourceCommitVerified": False,
        "releaseTag": tag,
        "publishedAt": "2026-12-10T10:00:00Z",
        "releaseUrl": f"https://github.com/boolean93/openhoyi/releases/tag/{tag}",
        "downloadUrl": prefix + apk_file,
        "distributionUrl": prefix + "distribution.json",
        "checksumsUrl": prefix + "SHA256SUMS.txt",
    }
    return (json.dumps(doc, indent=2) + "\n").encode("utf-8")


class FakeR2Client:
    def __init__(self, initial: dict[str, tuple[bytes, str | None, str | None]] | None = None):
        # key -> (bytes, sha256_meta_or_none, md5_etag_or_none)
        self.objects: dict[str, tuple[bytes, str | None, str | None]] = dict(initial or {})
        self.events: list[tuple[str, str]] = []

    def head_object(self, key: str) -> r2_sync.ObjectMeta | None:
        self.events.append(("HEAD", key))
        item = self.objects.get(key)
        if item is None:
            return None
        data, sha, md5 = item
        return r2_sync.ObjectMeta(size=len(data), etag=md5, sha256=sha)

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
        self.events.append(("PUT", key))
        self.objects[key] = (data, None, md5_hex)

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
        raw = file_path.read_bytes()
        assert len(raw) == size
        self.events.append(("PUT", key))
        self.objects[key] = (raw, None, md5_hex)

    def list_keys(self, prefix: str) -> list[str]:
        self.events.append(("LIST", prefix))
        return sorted(k for k in self.objects if k.startswith(prefix))

    def delete_object(self, key: str) -> None:
        self.events.append(("DELETE", key))
        self.objects.pop(key, None)


class R2SyncTest(unittest.TestCase):
    def test_load_r2_config_prefers_rest_and_validates_both_modes(self):
        self.assertIsNone(r2_sync.load_r2_config({}))
        with self.assertRaises(r2_sync.SyncError):
            r2_sync.load_r2_config({"R2_BUCKET": "openhoyi-dist"})
        with self.assertRaises(r2_sync.SyncError):
            r2_sync.load_r2_config({"R2_ACCOUNT_ID": "not-hex", "R2_BUCKET": "openhoyi-dist", "R2_API_TOKEN": "tok"})
        with self.assertRaises(r2_sync.SyncError):
            r2_sync.load_r2_config({
                "R2_ENDPOINT": "http://insecure.example.com",
                "R2_BUCKET": "openhoyi-dist",
                "R2_ACCESS_KEY_ID": "ak",
                "R2_SECRET_ACCESS_KEY": "sk",
            })

        rest_cfg = r2_sync.load_r2_config({
            "R2_ACCOUNT_ID": "a" * 32,
            "R2_BUCKET": "openhoyi-dist",
            "R2_API_TOKEN": "tok123",
            "R2_ENDPOINT": "https://acct.r2.cloudflarestorage.com/",
            "R2_ACCESS_KEY_ID": "ak",
            "R2_SECRET_ACCESS_KEY": "sk",
        })
        self.assertIsInstance(rest_cfg, r2_sync.RestR2Config)
        self.assertEqual(rest_cfg.bucket, "openhoyi-dist")

        s3_cfg = r2_sync.load_r2_config({
            "R2_ENDPOINT": "https://acct.r2.cloudflarestorage.com/",
            "R2_BUCKET": "openhoyi-dist",
            "R2_ACCESS_KEY_ID": "ak",
            "R2_SECRET_ACCESS_KEY": "sk",
        })
        self.assertIsInstance(s3_cfg, r2_sync.S3R2Config)
        self.assertEqual(s3_cfg.endpoint, "https://acct.r2.cloudflarestorage.com")

    def test_parse_verified_index_enforces_canonical_url_and_tag(self):
        apk_bytes = b"apk-v260"
        idx = r2_sync.parse_verified_index(sample_index_bytes(version_code=260, apk_bytes=apk_bytes))
        self.assertEqual(idx.apk_key, "boolean93/openhoyi/releases/download/dev-260/OpenHOYI-0.2.0-dev.260.apk")
        self.assertEqual(idx.index_key, "boolean93.github.io/openhoyi/updates/dev.json")

        bad = json.loads(sample_index_bytes(version_code=260, apk_bytes=apk_bytes))
        bad["downloadUrl"] = "https://evil.example.com/a.apk"
        with self.assertRaises(r2_sync.SyncError):
            r2_sync.parse_verified_index(json.dumps(bad).encode("utf-8"))

    def test_sigv4_headers_deterministic_format(self):
        headers = r2_sync.build_sigv4_headers(
            method="GET",
            host="acct.r2.cloudflarestorage.com",
            canonical_uri="/openhoyi-dist",
            query_params={"list-type": "2", "prefix": "boolean93/openhoyi/"},
            extra_headers=None,
            payload_sha256=hashlib.sha256(b"").hexdigest(),
            access_key_id="AKIDEXAMPLE",
            secret_access_key="SECRETEXAMPLE",
            region="auto",
            now=dt.datetime(2026, 12, 10, 12, 0, 0, tzinfo=dt.timezone.utc),
        )
        self.assertEqual(headers["x-amz-date"], "20261210T120000Z")
        self.assertIn("Credential=AKIDEXAMPLE/20261210/auto/s3/aws4_request", headers["authorization"])
        self.assertIn("SignedHeaders=host;x-amz-content-sha256;x-amz-date", headers["authorization"])

    def test_sync_uploads_apk_before_index_and_prunes_old_releases(self):
        apk_bytes = b"verified-apk-bytes-260"
        raw_index = sample_index_bytes(version_code=260, apk_bytes=apk_bytes)
        index = r2_sync.parse_verified_index(raw_index)

        initial = {
            "boolean93/openhoyi/releases/download/dev-257/OpenHOYI-0.2.0-dev.257.apk": (b"old", None, "0" * 32),
            "boolean93/openhoyi/releases/download/dev-258/OpenHOYI-0.2.0-dev.258.apk": (b"old", None, "0" * 32),
            "boolean93/openhoyi/releases/download/dev-259/OpenHOYI-0.2.0-dev.259.apk": (b"old", None, "0" * 32),
        }
        client = FakeR2Client(initial)

        with tempfile.TemporaryDirectory() as tmp:
            repo_root = Path(tmp)
            qr1 = repo_root / "site/assets/community/wechat-group.png"
            qr2 = repo_root / "site/assets/sponsor/wechat-pay.png"
            qr1.parent.mkdir(parents=True)
            qr2.parent.mkdir(parents=True)
            qr1.write_bytes(b"png-group")
            qr2.write_bytes(b"png-pay")

            def fake_download(url, dest, *, expected_size, expected_sha256):
                self.assertEqual(url, index.download_url)
                self.assertEqual(expected_size, len(apk_bytes))
                self.assertEqual(expected_sha256, hashlib.sha256(apk_bytes).hexdigest())
                dest.write_bytes(apk_bytes)
                return hashlib.md5(apk_bytes).hexdigest()

            summary = r2_sync.sync_release_to_r2(
                client,
                index,
                repo_root=repo_root,
                keep_releases=2,
                apk_downloader=fake_download,
            )

        self.assertTrue(summary["apkUploaded"])
        self.assertTrue(summary["indexUploaded"])
        self.assertEqual(len(summary["assetsUploaded"]), 2)
        self.assertEqual(
            summary["prunedKeys"],
            [
                "boolean93/openhoyi/releases/download/dev-257/OpenHOYI-0.2.0-dev.257.apk",
                "boolean93/openhoyi/releases/download/dev-258/OpenHOYI-0.2.0-dev.258.apk",
            ],
        )

        put_keys = [key for op, key in client.events if op == "PUT"]
        self.assertLess(put_keys.index(index.apk_key), put_keys.index(index.index_key))
        self.assertIn(index.apk_key, client.objects)
        self.assertIn("boolean93/openhoyi/releases/download/dev-259/OpenHOYI-0.2.0-dev.259.apk", client.objects)

    def test_sync_is_idempotent_with_rest_etag_metadata(self):
        apk_bytes = b"same-apk"
        raw_index = sample_index_bytes(version_code=260, apk_bytes=apk_bytes)
        index = r2_sync.parse_verified_index(raw_index)
        client = FakeR2Client({
            index.apk_key: (apk_bytes, None, hashlib.md5(apk_bytes).hexdigest()),
            index.index_key: (raw_index, None, index.raw_md5),
        })

        def fail_if_downloaded(*_args, **_kwargs):
            raise AssertionError("Should not re-download already verified APK")

        with tempfile.TemporaryDirectory() as tmp:
            summary = r2_sync.sync_release_to_r2(
                client,
                index,
                repo_root=Path(tmp),
                keep_releases=20,
                apk_downloader=fail_if_downloaded,
            )

        self.assertFalse(summary["apkUploaded"])
        self.assertFalse(summary["indexUploaded"])
        self.assertEqual([e for e in client.events if e[0] == "PUT"], [])

    def test_select_stale_release_keys_never_prunes_current_tag(self):
        keys = [
            "boolean93/openhoyi/releases/download/dev-9/a.apk",
            "boolean93/openhoyi/releases/download/dev-10/a.apk",
            "boolean93/openhoyi/releases/download/dev-100/a.apk",
            "boolean93/openhoyi/releases/download/v1.0.0/a.apk",
        ]
        stale = r2_sync.select_stale_release_keys(keys, current_tag="dev-9", keep_releases=1)
        self.assertEqual(stale, ["boolean93/openhoyi/releases/download/dev-10/a.apk"])

    def test_product_pages_workflow_wires_r2_sync_after_verify_public(self):
        workflow = (ROOT / ".github" / "workflows" / "product-pages.yml").read_text(encoding="utf-8")
        self.assertIn("test_r2_sync.py", workflow)
        self.assertIn("python3 scripts/r2_sync.py --skip-if-unconfigured", workflow)
        r2_step = workflow.split("- name: Sync verified release assets to Cloudflare R2", 1)[1]
        self.assertIn("steps.gate.outputs.needed == 'true' || github.event_name == 'workflow_dispatch'", r2_step)
        self.assertIn("R2_API_TOKEN", workflow)
        self.assertIn("R2_ACCOUNT_ID", workflow)
        self.assertLess(workflow.index("verify-public"), workflow.index("scripts/r2_sync.py"))
        self.assertNotIn("HOYI_RELEASE_KEYSTORE", workflow)
        validate = workflow.split("  validate:", 1)[1].split("  deploy:", 1)[0]
        self.assertNotIn("R2_API_TOKEN", validate)
        self.assertNotIn("R2_SECRET_ACCESS_KEY", validate)


if __name__ == "__main__":
    unittest.main()
