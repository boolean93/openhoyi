"""Representative regressions for the fail-closed fast PR scope classifier."""
import importlib.util
import os
import pathlib
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

SPEC = importlib.util.spec_from_file_location(
    "pr_verify_scope", pathlib.Path(__file__).with_name("pr_verify_scope.py"))
scope = importlib.util.module_from_spec(SPEC)
sys.modules["pr_verify_scope"] = scope
SPEC.loader.exec_module(scope)


def git(root, *args):
    return subprocess.run(["git", *args], cwd=root, text=True,
                          capture_output=True, check=True).stdout.strip()


def init_repo(root):
    git(root, "init", "-q")
    git(root, "config", "user.name", "Fixture")
    git(root, "config", "user.email", "fixture@example.invalid")
    git(root, "config", "commit.gpgSign", "false")


def commit(root, message="fixture"):
    git(root, "add", "-A")
    git(root, "commit", "-qm", message)
    return git(root, "rev-parse", "HEAD")


class ClassifyPathsTests(unittest.TestCase):
    def test_strict_docs_and_site_allowlists(self):
        cases = [
            (["docs/a.md"], "fast", False, True),
            (["README.md", "AGENTS.md"], "fast", False, True),
            (["site/index.html"], "fast", True, False),
            (["scripts/test_product_pages.py"], "fast", True, False),
            (["docs/a.md", "site/index.html"], "fast", True, True),
        ]
        for paths, mode, site, docs in cases:
            with self.subTest(paths=paths):
                result = scope.classify_paths(paths)
                self.assertEqual((result.mode, result.site, result.docs), (mode, site, docs))

    def test_unknown_or_empty_paths_fall_back_to_full(self):
        for paths in ([], ["app/Main.kt"], [".github/workflows/verify.yml"],
                      ["scripts/other.py"], ["README.md", "app/Main.kt"],
                      ["docs/a.md", "gradle/libs.versions.toml"]):
            with self.subTest(paths=paths):
                result = scope.classify_paths(paths)
                self.assertEqual(result.mode, "full")
                self.assertTrue(result.reason)

    def test_docs_allowlist_is_markdown_only_and_skips_release_records(self):
        for paths in (["docs/a.md"],
                      ["docs/archive/2026-10-08-design-exploration/README.md"],
                      ["docs/releases.md"]):
            with self.subTest(paths=paths):
                result = scope.classify_paths(paths)
                self.assertEqual((result.mode, result.docs), ("fast", True))
        for paths in (["docs/releases/v1.2.3.json"],
                      ["docs/releases/notes.md"],
                      ["docs/releases/2026-11-07-release.md", "docs/a.md"],
                      ["docs/manifest.json"],
                      ["docs/gallery.html"],
                      ["docs/check_links.py"],
                      ["docs/run.sh"]):
            with self.subTest(paths=paths):
                result = scope.classify_paths(paths)
                self.assertEqual(result.mode, "full")
                self.assertTrue(result.reason)

    def test_noncanonical_paths_are_unknown_not_rewritten(self):
        for path in (" docs/a.md", "docs/a.md ", "\tdocs/a.md",
                     "docs\\a.md", "\\docs\\a.md", "./docs/a.md",
                     "/docs/a.md", "docs/a.md\n", "docs/../docs/a.md",
                     "docs//a.md", "docs/\udcff.md"):
            with self.subTest(path=path):
                result = scope.classify_paths(["docs/a.md", path])
                self.assertEqual(result.mode, "full")
                self.assertIn(path, result.reason)
        self.assertEqual(scope.normalize_path("docs\\a.md"), "")
        self.assertEqual(scope.normalize_path(" docs/a.md"), "")
        self.assertEqual(scope.normalize_path("docs/a.md"), "docs/a.md")

    def test_release_config_and_mock_and_app_impact_classification(self):
        # Regular Kotlin UI change runs full verify + mock, but skips disposable R8 release fixture.
        ui = scope.classify_paths(["mobile/src/main/kotlin/io/openhoyi/mobile/HomeScreen.kt"])
        self.assertEqual((ui.mode, ui.release_config, ui.run_mock), ("full", False, True))
        # Gradle / proguard / release script change enables disposable R8 release fixture.
        for path in ("mobile/build.gradle.kts", "mobile/proguard-rules.pro",
                     "gradle/libs.versions.toml", "scripts/develop_release.py",
                     ".github/workflows/verify.yml"):
            with self.subTest(path=path):
                res = scope.classify_paths([path])
                self.assertEqual((res.mode, res.release_config), ("full", True))
        # AndroidTest-only change still runs mock emulator, but does not impact release APK.
        test_only = scope.classify_paths(["mobile/src/androidTest/kotlin/io/openhoyi/mobile/Checks.kt"])
        self.assertEqual((test_only.mode, test_only.release_config, test_only.run_mock), ("full", False, True))
        self.assertTrue(scope.is_non_app_release_path("mobile/src/androidTest/kotlin/io/openhoyi/mobile/Checks.kt"))
        self.assertTrue(scope.is_non_app_release_path("docs/ble-protocol.md"))
        self.assertTrue(scope.is_non_app_release_path("site/index.html"))
        # Distribution/Pages-only sync scripts & Cloudflare Worker mirror do not affect APK or Mock AVD.
        for path in ("scripts/cnb_sync.py", "scripts/test_cnb_sync.py",
                     "scripts/r2_sync.py", "scripts/test_r2_sync.py",
                     "scripts/release_update_index.py", "scripts/test_release_update_index.py",
                     "infra/cloudflare-worker/github-proxy.js"):
            with self.subTest(path=path):
                res = scope.classify_paths([path])
                self.assertEqual((res.release_config, res.run_mock), (False, False))
                self.assertTrue(scope.is_non_app_release_path(path))
        # Curve-import prompt docs are shipped as release attachments, so they DO impact releases.
        self.assertFalse(scope.is_non_app_release_path("docs/curve-import/contract.json"))
        self.assertFalse(scope.is_non_app_release_path("mobile/src/main/kotlin/App.kt"))


class ClassifyDiffTests(unittest.TestCase):
    def test_docs_rename_and_delete_are_fast(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            init_repo(root)
            (root / "docs").mkdir()
            (root / "docs/a.md").write_text("a\n", encoding="utf-8")
            base = commit(root)
            git(root, "mv", "docs/a.md", "docs/b.md")
            head = commit(root)
            result = scope.classify_pr(base, head, root)
            self.assertEqual((result.mode, result.docs), ("fast", True))
            git(root, "rm", "-q", "docs/b.md")
            deleted = commit(root)
            result = scope.classify_pr(head, deleted, root)
            self.assertEqual((result.mode, result.docs), ("fast", True))

    def test_rename_out_of_fast_allowlist_is_full(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            init_repo(root)
            (root / "docs").mkdir()
            (root / "app").mkdir()
            (root / "docs/a.md").write_text("a\n", encoding="utf-8")
            (root / "app/Main.kt").write_text("// main\n", encoding="utf-8")
            base = commit(root)
            git(root, "mv", "docs/a.md", "app/notes.md")
            head = commit(root)
            result = scope.classify_pr(base, head, root)
            self.assertEqual(result.mode, "full")
            self.assertIn("app/notes.md", result.reason)

    def test_noncanonical_git_paths_stay_full(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            init_repo(root)
            (root / "docs").mkdir()
            (root / "docs/ok.md").write_text("ok\n", encoding="utf-8")
            base = commit(root)
            (root / "docs/back\\slash.md").write_text("x\n", encoding="utf-8")
            (root / " docs").mkdir()
            (root / " docs/lead.md").write_text("x\n", encoding="utf-8")
            head = commit(root)
            result = scope.classify_pr(base, head, root)
            self.assertEqual(result.mode, "full")
            self.assertIn("docs/back\\slash.md", result.reason)
            self.assertIn(" docs/lead.md", result.reason)

    def test_missing_commit_falls_back_to_full(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            init_repo(root)
            (root / "docs").mkdir()
            (root / "docs/a.md").write_text("a\n", encoding="utf-8")
            commit(root)
            result = scope.classify_pr("0" * 40, git(root, "rev-parse", "HEAD"), root)
            self.assertEqual(result.mode, "full")
            self.assertIn("unavailable", result.reason)

    def test_shallow_clone_falls_back_to_full(self):
        with tempfile.TemporaryDirectory() as temp:
            source = pathlib.Path(temp) / "source"
            source.mkdir()
            init_repo(source)
            (source / "docs").mkdir()
            (source / "docs/a.md").write_text("a\n", encoding="utf-8")
            base = commit(source)
            (source / "docs/a.md").write_text("b\n", encoding="utf-8")
            head = commit(source)
            clone = pathlib.Path(temp) / "clone"
            subprocess.run(["git", "clone", "-q", "--depth", "1",
                            source.as_uri(), str(clone)], check=True)
            result = scope.classify_pr(base, head, clone)
            self.assertEqual(result.mode, "full")
            self.assertIn("shallow", result.reason)


class DocsCheckTests(unittest.TestCase):
    def test_changed_markdown_is_utf8_and_has_no_conflict_markers(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            init_repo(root)
            (root / "docs").mkdir()
            (root / "docs/a.md").write_text("ok\n", encoding="utf-8")
            base = commit(root)
            (root / "docs/a.md").write_text("ok\nmore\n", encoding="utf-8")
            (root / "docs/b.md").write_text("new\n", encoding="utf-8")
            head = commit(root)
            self.assertEqual(scope.check_changed_docs(base, head, root), 2)

            for content, expected in (
                ("<<<<<<< HEAD\nbad\n", "conflict marker"),
                ("\ufeffok\n", None),
            ):
                (root / "docs/b.md").write_text(content, encoding="utf-8")
                bad = commit(root)
                if expected is None:
                    scope.check_changed_docs(base, bad, root)
                else:
                    with self.subTest(content=content), self.assertRaises(scope.ScopeError) as error:
                        scope.check_changed_docs(base, bad, root)
                    self.assertIn(expected, str(error.exception))

    def test_invalid_utf8_is_rejected(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            init_repo(root)
            (root / "docs").mkdir()
            (root / "docs/a.md").write_text("ok\n", encoding="utf-8")
            base = commit(root)
            (root / "docs/a.md").write_bytes(b"bad \xff\n")
            head = commit(root)
            with self.assertRaises(scope.ScopeError) as error:
                scope.check_changed_docs(base, head, root)
            self.assertIn("UTF-8", str(error.exception))


class ClassifyCommandTests(unittest.TestCase):
    def test_non_develop_push_stays_full_while_develop_docs_push_is_fast(self):
        import json
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            init_repo(root)
            (root / "docs").mkdir()
            (root / "docs/a.md").write_text("a\n", encoding="utf-8")
            base = commit(root)
            (root / "docs/a.md").write_text("b\n", encoding="utf-8")
            head = commit(root)
            # Without a develop push event payload, push stays conservatively full.
            output = pathlib.Path(temp) / "github-output"
            with mock.patch.dict(os.environ, {
                    "GITHUB_OUTPUT": str(output),
                    "GITHUB_EVENT_NAME": "push", "GITHUB_EVENT_PATH": "", "GITHUB_REF": "refs/heads/main"}):
                code = scope.main(["classify", "--base", base, "--head", head,
                                   "--root", str(root)])
            self.assertEqual(code, 0)
            text = output.read_text(encoding="utf-8")
            self.assertIn("mode=full", text)
            self.assertIn("release_config=true", text)
            self.assertIn("run_mock=true", text)

            # A docs-only push to develop uses fast-docs and skips emulator runs.
            event_file = pathlib.Path(temp) / "push-develop.json"
            event_file.write_text(json.dumps({
                "ref": "refs/heads/develop", "deleted": False,
                "before": base, "after": head,
            }), encoding="utf-8")
            dev_output = pathlib.Path(temp) / "dev-output"
            with mock.patch.dict(os.environ, {
                    "GITHUB_OUTPUT": str(dev_output),
                    "GITHUB_EVENT_NAME": "push", "GITHUB_EVENT_PATH": str(event_file),
                    "GITHUB_REF": "refs/heads/develop"}):
                code = scope.main(["classify", "--root", str(root)])
            self.assertEqual(code, 0)
            dev_text = dev_output.read_text(encoding="utf-8")
            self.assertIn("mode=fast", dev_text)
            self.assertIn("docs=true", dev_text)
            self.assertIn("release_config=false", dev_text)
            self.assertIn("run_mock=false", dev_text)
            self.assertFalse(scope.has_app_release_impact(base, head, root))

    def test_reason_output_clears_crlf_and_control_characters(self):
        with tempfile.TemporaryDirectory() as temp:
            output = pathlib.Path(temp) / "github-output"
            with mock.patch.dict(os.environ, {"GITHUB_OUTPUT": str(output)}):
                scope._write_scope(scope.Scope("full", reason="line1\r\nline2\x00"))
            lines = output.read_text(encoding="utf-8").splitlines()
            self.assertEqual(len(lines), 8)
            self.assertTrue(lines[-1].startswith("reason="))
            self.assertNotIn("\x00", lines[-1])
            self.assertIn("line1", lines[-1])
            self.assertIn("line2", lines[-1])


if __name__ == "__main__":
    unittest.main()
