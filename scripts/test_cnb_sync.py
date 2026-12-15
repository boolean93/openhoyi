"""Offline unit tests for scripts/cnb_sync.py."""
from __future__ import annotations

import hashlib
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT / "scripts") not in sys.path:
    sys.path.insert(0, str(ROOT / "scripts"))

import cnb_sync  # noqa: E402
from test_r2_sync import sample_index_bytes  # noqa: E402


class FakeCnbClient:
    def __init__(self, releases: list[cnb_sync.CnbRelease] | None = None):
        self.releases: dict[str, cnb_sync.CnbRelease] = {r.tag_name: r for r in (releases or [])}
        self.events: list[tuple[str, str]] = []
        self.pending_upload: tuple[str, str, bytes] | None = None
        self.next_id = 100

    def get_release_by_tag(self, tag: str) -> cnb_sync.CnbRelease | None:
        self.events.append(("GET_TAG", tag))
        return self.releases.get(tag)

    def create_release(
        self,
        *,
        tag_name: str,
        name: str,
        body_text: str,
        prerelease: bool = True,
        make_latest: str = "true",
    ) -> cnb_sync.CnbRelease:
        self.events.append(("CREATE_RELEASE", tag_name))
        self.next_id += 1
        rel = cnb_sync.CnbRelease(release_id=str(self.next_id), tag_name=tag_name)
        self.releases[tag_name] = rel
        return rel

    def request_asset_upload_url(self, release_id: str, *, asset_name: str, size: int) -> cnb_sync.CnbUploadTarget:
        self.events.append(("UPLOAD_URL", f"{release_id}:{asset_name}:{size}"))
        return cnb_sync.CnbUploadTarget(
            upload_url=f"https://cos.ap-guangzhou.myqcloud.com/upload/{release_id}/{asset_name}?sig=1",
            verify_url=f"https://api.cnb.cool/openhoyi/openhoyi/-/releases/{release_id}/asset-upload-confirmation/tok/{asset_name}",
        )

    def put_presigned_file(
        self,
        upload_url: str,
        file_path: Path,
        *,
        size: int,
        content_type: str = "application/octet-stream",
    ) -> None:
        raw = file_path.read_bytes()
        assert len(raw) == size
        parts = upload_url.split("?", 1)[0].split("/")
        self.events.append(("PUT", parts[-1]))
        self.pending_upload = (parts[-2], parts[-1], raw)

    def confirm_asset_upload(self, verify_url: str) -> None:
        self.events.append(("CONFIRM", verify_url))
        assert self.pending_upload is not None
        release_id, asset_name, raw = self.pending_upload
        self.pending_upload = None
        for tag, rel in list(self.releases.items()):
            if rel.release_id == release_id:
                remaining = [a for a in rel.assets if a.name != asset_name]
                remaining.append(
                    cnb_sync.CnbReleaseAsset(
                        asset_id=f"asset-{release_id}-{asset_name}",
                        name=asset_name,
                        size=len(raw),
                        hash_algo="sha256",
                        hash_value=hashlib.sha256(raw).hexdigest(),
                    )
                )
                self.releases[tag] = cnb_sync.CnbRelease(
                    release_id=rel.release_id,
                    tag_name=rel.tag_name,
                    assets=tuple(remaining),
                )

    def list_releases(self) -> list[cnb_sync.CnbRelease]:
        self.events.append(("LIST", ""))
        return list(self.releases.values())

    def delete_asset(self, release_id: str, asset_id: str) -> None:
        self.events.append(("DELETE_ASSET", f"{release_id}:{asset_id}"))

    def delete_release(self, release_id: str) -> None:
        self.events.append(("DELETE_RELEASE", release_id))
        for tag, rel in list(self.releases.items()):
            if rel.release_id == release_id:
                del self.releases[tag]


class CnbSyncTest(unittest.TestCase):
    def test_load_cnb_config_validation(self):
        self.assertIsNone(cnb_sync.load_cnb_config({}))
        with self.assertRaises(cnb_sync.SyncError):
            cnb_sync.load_cnb_config({"CNB_REPO": "openhoyi/openhoyi"})
        with self.assertRaises(cnb_sync.SyncError):
            cnb_sync.load_cnb_config({"CNB_TOKEN": "tok"})
        for bad_repo in ("noslash", "openhoyi/../evil", "https://cnb.cool/a/b", "a/b?x=1"):
            with self.subTest(bad_repo=bad_repo), self.assertRaises(cnb_sync.SyncError):
                cnb_sync.load_cnb_config({"CNB_REPO": bad_repo, "CNB_TOKEN": "tok"})
        cfg = cnb_sync.load_cnb_config({"CNB_REPO": "/openhoyi/openhoyi/", "CNB_TOKEN": "tok123"})
        self.assertEqual(cfg, cnb_sync.CnbConfig(repo="openhoyi/openhoyi", token="tok123"))

    def test_resolve_verify_path_pins_api_host_and_ttl(self):
        self.assertEqual(
            cnb_sync._resolve_verify_path(
                "https://api.cnb.cool/openhoyi/openhoyi/-/releases/1/asset-upload-confirmation/tok/a.apk",
                expected_host="api.cnb.cool",
            ),
            "/openhoyi/openhoyi/-/releases/1/asset-upload-confirmation/tok/a.apk?ttl=0",
        )
        self.assertEqual(
            cnb_sync._resolve_verify_path(
                "/openhoyi/openhoyi/-/releases/1/asset-upload-confirmation/tok/a.apk?ttl=0",
                expected_host="api.cnb.cool",
            ),
            "/openhoyi/openhoyi/-/releases/1/asset-upload-confirmation/tok/a.apk?ttl=0",
        )
        for bad in (
            "http://api.cnb.cool/x",
            "https://evil.example/x",
            "https://api.cnb.cool:8443/x",
            "//evil.example/x",
        ):
            with self.subTest(bad=bad), self.assertRaises(cnb_sync.SyncError):
                cnb_sync._resolve_verify_path(bad, expected_host="api.cnb.cool")

    def test_sync_uploads_apk_then_qr_then_index_and_prunes_only_old_dev_releases(self):
        apk_bytes = b"verified-cnb-apk-281"
        index = cnb_sync.parse_verified_index(
            sample_index_bytes(version_code=281, apk_file="OpenHOYI-0.2.0-dev.281.apk", apk_bytes=apk_bytes)
        )
        initial = [
            cnb_sync.CnbRelease(
                "1", "dev-278", (cnb_sync.CnbReleaseAsset("a1", "OpenHOYI-0.2.0-dev.278.apk", 10),)
            ),
            cnb_sync.CnbRelease(
                "2", "dev-279", (cnb_sync.CnbReleaseAsset("a2", "OpenHOYI-0.2.0-dev.279.apk", 10),)
            ),
            cnb_sync.CnbRelease(
                "3", "dev-280", (cnb_sync.CnbReleaseAsset("a3", "OpenHOYI-0.2.0-dev.280.apk", 10),)
            ),
            cnb_sync.CnbRelease("4", "v1.0.0", ()),
        ]
        client = FakeCnbClient(initial)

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

            summary = cnb_sync.sync_release_to_cnb(
                client,
                index,
                repo_slug="openhoyi/openhoyi",
                repo_root=repo_root,
                keep_releases=2,
                apk_downloader=fake_download,
            )

        self.assertTrue(summary["releaseCreated"])
        self.assertTrue(summary["apkUploaded"])
        self.assertTrue(summary["indexUploaded"])
        self.assertEqual(summary["assetsUploaded"], ["wechat-group.png", "wechat-pay.png"])
        self.assertEqual(
            summary["downloadUrl"],
            "https://cnb.cool/openhoyi/openhoyi/-/releases/download/dev-281/OpenHOYI-0.2.0-dev.281.apk",
        )
        self.assertEqual(
            summary["indexUrl"],
            "https://cnb.cool/openhoyi/openhoyi/-/releases/download/site-assets/dev.json",
        )
        self.assertEqual(summary["prunedTags"], ["dev-278", "dev-279"])
        self.assertIn("dev-281", client.releases)
        self.assertIn("dev-280", client.releases)
        self.assertIn("site-assets", client.releases)
        self.assertIn("v1.0.0", client.releases)
        self.assertNotIn("dev-278", client.releases)
        self.assertNotIn("dev-279", client.releases)

        put_names = [name for op, name in client.events if op == "PUT"]
        self.assertEqual(
            put_names,
            ["OpenHOYI-0.2.0-dev.281.apk", "wechat-group.png", "wechat-pay.png", "dev.json"],
        )
        ops = [op for op, _ in client.events]
        self.assertLess(ops.index("DELETE_ASSET"), ops.index("DELETE_RELEASE"))

    def test_sync_is_idempotent_when_verified_apk_qr_and_index_match_hash(self):
        apk_bytes = b"already-synced-apk"
        raw_index = sample_index_bytes(version_code=281, apk_file="OpenHOYI-0.2.0-dev.281.apk", apk_bytes=apk_bytes)
        index = cnb_sync.parse_verified_index(raw_index)
        qr_bytes = b"same-qr"
        existing_dev = cnb_sync.CnbRelease(
            "10",
            "dev-281",
            (
                cnb_sync.CnbReleaseAsset(
                    "a10",
                    index.apk_file,
                    len(apk_bytes),
                    hash_algo="sha256",
                    hash_value=hashlib.sha256(apk_bytes).hexdigest(),
                ),
            ),
        )
        existing_site = cnb_sync.CnbRelease(
            "11",
            "site-assets",
            (
                cnb_sync.CnbReleaseAsset(
                    "q1",
                    "wechat-group.png",
                    len(qr_bytes),
                    hash_algo="sha256",
                    hash_value=hashlib.sha256(qr_bytes).hexdigest(),
                ),
                cnb_sync.CnbReleaseAsset(
                    "q2",
                    "wechat-pay.png",
                    len(qr_bytes),
                    hash_algo="sha256",
                    hash_value=hashlib.sha256(qr_bytes).hexdigest(),
                ),
                cnb_sync.CnbReleaseAsset(
                    "idx",
                    "dev.json",
                    len(raw_index),
                    hash_algo="sha256",
                    hash_value=index.raw_sha256,
                ),
            ),
        )
        client = FakeCnbClient([existing_dev, existing_site])

        def fail_if_downloaded(*_args, **_kwargs):
            raise AssertionError("Should not re-download already verified CNB asset")

        with tempfile.TemporaryDirectory() as tmp:
            repo_root = Path(tmp)
            for rel_path, _ in cnb_sync.CNB_STATIC_QR_ASSETS:
                target = repo_root / rel_path
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(qr_bytes)
            summary = cnb_sync.sync_release_to_cnb(
                client,
                index,
                repo_slug="openhoyi/openhoyi",
                repo_root=repo_root,
                keep_releases=20,
                apk_downloader=fail_if_downloaded,
            )
        self.assertFalse(summary["releaseCreated"])
        self.assertFalse(summary["apkUploaded"])
        self.assertFalse(summary["indexUploaded"])
        self.assertEqual(summary["assetsUploaded"], [])
        self.assertEqual([op for op, _ in client.events if op in ("CREATE_RELEASE", "PUT", "CONFIRM")], [])

    def test_mutable_index_always_uploads_when_remote_hash_is_absent_even_if_size_matches(self):
        apk_bytes = b"same-apk"
        raw_index = sample_index_bytes(version_code=281, apk_file="OpenHOYI-0.2.0-dev.281.apk", apk_bytes=apk_bytes)
        index = cnb_sync.parse_verified_index(raw_index)
        client = FakeCnbClient([
            cnb_sync.CnbRelease("10", "dev-281", (cnb_sync.CnbReleaseAsset("a10", index.apk_file, len(apk_bytes)),)),
            cnb_sync.CnbRelease("11", "site-assets", (cnb_sync.CnbReleaseAsset("idx", "dev.json", len(raw_index)),)),
        ])
        with tempfile.TemporaryDirectory() as tmp:
            summary = cnb_sync.sync_release_to_cnb(
                client,
                index,
                repo_slug="openhoyi/openhoyi",
                repo_root=Path(tmp),
                keep_releases=20,
            )
        self.assertFalse(summary["apkUploaded"])
        self.assertTrue(summary["indexUploaded"])
        self.assertEqual([name for op, name in client.events if op == "PUT"], ["dev.json"])

    def test_select_stale_releases_uses_numeric_order_and_protects_current_and_site_assets(self):
        releases = [
            cnb_sync.CnbRelease("1", "dev-9"),
            cnb_sync.CnbRelease("2", "dev-10"),
            cnb_sync.CnbRelease("3", "dev-100"),
            cnb_sync.CnbRelease("4", "site-assets"),
            cnb_sync.CnbRelease("5", "v1.0.0"),
        ]
        stale = cnb_sync.select_stale_releases(releases, current_tag="dev-9", keep_releases=1)
        self.assertEqual([r.tag_name for r in stale], ["dev-10"])

    def test_warn_on_error_returns_zero_without_blocking_primary_pipeline(self):
        with mock.patch.dict("os.environ", {"CNB_REPO": "openhoyi/openhoyi", "CNB_TOKEN": ""}, clear=False):
            self.assertEqual(cnb_sync.main(["--warn-on-error"]), 0)
            self.assertEqual(cnb_sync.main([]), 1)

    def test_product_pages_workflow_wires_cnb_sync_before_r2_sync_with_secret_isolation(self):
        workflow = (ROOT / ".github" / "workflows" / "product-pages.yml").read_text(encoding="utf-8")
        self.assertIn("test_cnb_sync.py", workflow)
        self.assertIn("python3 scripts/cnb_sync.py --skip-if-unconfigured --warn-on-error", workflow)
        self.assertIn("CNB_REPO", workflow)
        self.assertIn("CNB_TOKEN", workflow)
        self.assertLess(workflow.index("verify-public"), workflow.index("scripts/cnb_sync.py"))
        self.assertLess(workflow.index("scripts/cnb_sync.py"), workflow.index("scripts/r2_sync.py"))
        validate = workflow.split("  validate:", 1)[1].split("  deploy:", 1)[0]
        self.assertNotIn("CNB_TOKEN", validate)
        self.assertNotIn("CNB_REPO", validate)


if __name__ == "__main__":
    unittest.main()
