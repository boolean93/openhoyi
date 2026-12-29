#!/usr/bin/env python3
"""Unit tests for scripts/rum_pull_for_ai.py (TC3 signing, TDEM pagination, dedupe, env-file, summary)."""
from __future__ import annotations

import hashlib
import hmac
import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import rum_pull_for_ai as rum


class _FakeTdemClient(rum.TencentRumClient):
    """In-memory stub recording API calls without hitting the network."""

    def __init__(self, responses: list[dict]):
        super().__init__("AKIDFake", "FakeSecret")
        self._responses = list(responses)
        self.calls: list[tuple[str, dict]] = []

    def call(self, action: str, params: dict) -> dict:
        self.calls.append((action, params))
        if not self._responses:
            raise AssertionError(f"Unexpected extra call: {action} {params}")
        return self._responses.pop(0)


class RumPullForAiTest(unittest.TestCase):
    def test_tc3_signature_matches_reference_algorithm(self):
        secret_id = "AKIDTestExampleId"
        secret_key = "TestExampleSecretKey"
        payload = b'{"AppId":"app-JCN5YQkPLKQN","Category":"custom"}'
        timestamp = 1735401600  # 2024-12-28T16:00:00Z -> date 2024-12-28
        headers = rum.build_tc3_headers(
            secret_id=secret_id,
            secret_key=secret_key,
            action="DescribeTDEMEventSearch",
            payload_bytes=payload,
            timestamp=timestamp,
            region="ap-guangzhou",
        )
        self.assertEqual(headers["Host"], "rum.tencentcloudapi.com")
        self.assertEqual(headers["X-TC-Action"], "DescribeTDEMEventSearch")
        self.assertEqual(headers["X-TC-Version"], "2021-06-22")
        self.assertEqual(headers["X-TC-Region"], "ap-guangzhou")
        self.assertEqual(headers["X-TC-Timestamp"], str(timestamp))

        hashed_payload = hashlib.sha256(payload).hexdigest()
        canonical_req = (
            "POST\n/\n\n"
            "content-type:application/json; charset=utf-8\n"
            "host:rum.tencentcloudapi.com\n"
            "x-tc-action:describetdemeventsearch\n\n"
            "content-type;host;x-tc-action\n"
            + hashed_payload
        )
        scope = "2024-12-28/rum/tc3_request"
        string_to_sign = (
            "TC3-HMAC-SHA256\n"
            f"{timestamp}\n"
            f"{scope}\n"
            + hashlib.sha256(canonical_req.encode("utf-8")).hexdigest()
        )
        k_date = hmac.new(b"TC3" + secret_key.encode(), b"2024-12-28", hashlib.sha256).digest()
        k_service = hmac.new(k_date, b"rum", hashlib.sha256).digest()
        k_signing = hmac.new(k_service, b"tc3_request", hashlib.sha256).digest()
        expected_sig = hmac.new(k_signing, string_to_sign.encode(), hashlib.sha256).hexdigest()

        expected_auth = (
            f"TC3-HMAC-SHA256 Credential={secret_id}/{scope}, "
            f"SignedHeaders=content-type;host;x-tc-action, Signature={expected_sig}"
        )
        self.assertEqual(headers["Authorization"], expected_auth)

    def test_env_file_parsing_and_env_var_precedence(self):
        with tempfile.TemporaryDirectory() as tmp:
            env_path = Path(tmp) / "rum-readonly.env"
            env_path.write_text(
                "\n".join([
                    "# Readonly CAM credentials",
                    'export TENCENTCLOUD_SECRET_ID="AKIDFromFile"',
                    "TENCENTCLOUD_SECRET_KEY='KeyFromFile'",
                    "export TENCENTCLOUD_TOKEN=TokenFromFile # trailing comment",
                    "INVALID_LINE_WITHOUT_EQUALS",
                ]),
                encoding="utf-8",
            )

            # Empty env -> falls back to env file
            sid, skey, tok = rum.load_credentials(env={}, env_file=env_path)
            self.assertEqual((sid, skey, tok), ("AKIDFromFile", "KeyFromFile", "TokenFromFile"))

            # Env vars take strict precedence over env file
            sid2, skey2, tok2 = rum.load_credentials(
                env={"TENCENTCLOUD_SECRET_ID": "AKIDFromEnv"},
                env_file=env_path,
            )
            self.assertEqual((sid2, skey2, tok2), ("AKIDFromEnv", "KeyFromFile", "TokenFromFile"))

            # Default env file auto-detected when env_file is None
            sid3, skey3, tok3 = rum.load_credentials(env={}, env_file=None, default_env_file=env_path)
            self.assertEqual((sid3, skey3, tok3), ("AKIDFromFile", "KeyFromFile", "TokenFromFile"))

            # Missing explicit --env-file raises FileNotFoundError
            with self.assertRaises(FileNotFoundError):
                rum.load_credentials(env={}, env_file=Path(tmp) / "does-not-exist.env")

    def test_tdem_paginated_pull_fetches_all_pages(self):
        page1_events = [
            {"EventId": "ev-1", "EventName": "app_open", "Timestamp": 1735344000000},
            {"EventId": "ev-2", "EventName": "brew_started", "Timestamp": 1735344005000},
        ]
        page2_events = [
            {"EventId": "ev-3", "EventName": "brew_finished", "Timestamp": 1735344030000},
        ]
        client = _FakeTdemClient([
            {"Events": page1_events, "Total": 3, "Page": 1, "PageSize": 2},
            {"Events": page2_events, "Total": 3, "Page": 2, "PageSize": 2},
        ])
        pulled = rum.pull_tdem_events_range(
            client,
            app_id="app-JCN5YQkPLKQN",
            start_ms=1735340000000,
            end_ms=1735350000000,
            category="custom",
            page_size=2,
            sleep_sec=0.0,
        )
        self.assertEqual([e["EventId"] for e in pulled], ["ev-1", "ev-2", "ev-3"])
        self.assertEqual(len(client.calls), 2)
        self.assertEqual(client.calls[0][0], "DescribeTDEMEventSearch")
        self.assertEqual(client.calls[0][1]["Page"], 1)
        self.assertEqual(client.calls[0][1]["PageSize"], 2)
        self.assertEqual(client.calls[0][1]["AppId"], "app-JCN5YQkPLKQN")
        self.assertEqual(client.calls[1][1]["Page"], 2)

    def test_tdem_event_list_schema_parsing_dedupe_by_event_id_and_timestamp_sort(self):
        # 2024-12-28 17:00:00 UTC == 2024-12-29 01:00:00 UTC+8 (crosses UTC midnight!)
        ts_bjt_day2 = 1735405200000
        # 2024-12-28 15:00:00 UTC == 2024-12-28 23:00:00 UTC+8
        ts_bjt_day1 = 1735398000000

        raw_batch_1 = [
            {
                "EventId": "evt_later",
                "EventName": "brew_finished",
                "Timestamp": ts_bjt_day2,
                "SessionId": "sess_2",
                "UserId": "oh_dev_b",
                "DeviceId": "oh_dev_b",
                "AppVersion": "0.2.0-dev.332",
                "DeviceType": "Pixel 9",
                "Province": "Guangdong",
                "City": "Shenzhen",
                "EventProperties": [
                    {"Key": "outcome", "Value": "valid_cup"},
                    {"Key": "actual_stop_reason", "Value": "auto_weight"},
                    {"Key": "duration_sec", "Value": "24.5"},
                    {"Key": "reached_target_weight", "Value": "true"},
                    {"Key": "step_count", "Value": "2"},
                ],
                "Tags": [
                    {"Key": "build_channel", "Value": "release"},
                    {"Key": "environment", "Value": "production"},
                    {"Key": "form_factor", "Value": "phone_portrait"},
                    {"Key": "ui_style", "Value": "studio"},
                    {"Key": "theme_mode", "Value": "dark"},
                ],
            },
            {
                "EventId": "evt_earlier",
                "EventName": "machine_connected",
                "Timestamp": ts_bjt_day1,
                "SessionId": "sess_1",
                "DeviceId": "oh_dev_a",
                "AppVersion": "0.2.0-dev.332",
                "EventProperties": [
                    {"Key": "firmware_version", "Value": "1.1.5"},
                    {"Key": "is_first_pair", "Value": "true"},
                ],
                "Tags": [
                    {"Key": "build_channel", "Value": "release"},
                    {"Key": "environment", "Value": "production"},
                    {"Key": "form_factor", "Value": "tablet"},
                    {"Key": "ui_style", "Value": "classic"},
                    {"Key": "theme_mode", "Value": "light"},
                ],
            },
        ]
        # Second batch repeats evt_earlier (same EventId) and adds one new event in between
        raw_batch_2 = [
            raw_batch_1[1],
            {
                "EventId": "evt_middle",
                "EventName": "brew_started",
                "Timestamp": ts_bjt_day1 + 60_000,
                "DeviceId": "oh_dev_a",
                "AppVersion": "0.2.0-dev.332",
                "EventProperties": [
                    {"Key": "trigger_source", "Value": "screen_button"},
                    {"Key": "recipe_type", "Value": "custom_single"},
                    {"Key": "has_scale", "Value": "true"},
                    {"Key": "has_bean", "Value": "true"},
                    {"Key": "stop_strategy", "Value": "by_weight"},
                ],
                "Tags": [
                    {"Key": "build_channel", "Value": "release"},
                    {"Key": "environment", "Value": "production"},
                    {"Key": "form_factor", "Value": "tablet"},
                ],
            },
        ]

        with tempfile.TemporaryDirectory() as tmp:
            jsonl_path = Path(tmp) / "rum_events.jsonl"
            added1, total1 = rum.merge_deduplicated_jsonl(jsonl_path, raw_batch_1)
            self.assertEqual((added1, total1), (2, 2))

            added2, total2 = rum.merge_deduplicated_jsonl(jsonl_path, raw_batch_2)
            self.assertEqual((added2, total2), (1, 3))

            loaded = rum.load_jsonl_events(jsonl_path)
            # Must be sorted ascending by Timestamp and deduped by EventId
            self.assertEqual([ev["event_id"] for ev in loaded], ["evt_earlier", "evt_middle", "evt_later"])
            self.assertEqual([ev["timestamp_ms"] for ev in loaded], [ts_bjt_day1, ts_bjt_day1 + 60_000, ts_bjt_day2])
            # Beijing Time (UTC+8) dates
            self.assertEqual(loaded[0]["date"], "2024-12-28")
            self.assertEqual(loaded[2]["date"], "2024-12-29")
            self.assertEqual(loaded[2]["properties"]["outcome"], "valid_cup")
            self.assertEqual(loaded[2]["tags"]["form_factor"], "phone_portrait")

            tdem_summary = {
                "CategoryCounts": [
                    {"Key": "crash", "Value": 1},
                    {"Key": "anr", "Value": 0},
                    {"Key": "no_response", "Value": 2},
                    {"Key": "custom", "Value": 3},
                ],
                "Total": 6,
                "Visitors": 2,
                "Users": 2,
            }
            summary = rum.generate_markdown_summary(loaded, now_ms=ts_bjt_day2 + 1000, tdem_summary=tdem_summary)
            # Stability overview from DescribeTDEMEventSearchSummary
            self.assertIn("## 0. TDEM 稳定性概览", summary)
            self.assertIn("- 崩溃 (`crash`)：**1**", summary)
            self.assertIn("- 卡死 (`anr`)：**0**", summary)
            self.assertIn("- 无响应 (`no_response`)：**2**", summary)
            # Beijing Time DAU grouping
            self.assertIn("| 2024-12-28 | 1 | 2 | 0 | 0 |", summary)
            self.assertIn("| 2024-12-29 | 1 | 1 | 1 | 0 |", summary)
            self.assertIn("覆盖总去重设备（UV）：**2**", summary)
            self.assertIn("`0.2.0-dev.332`: 2 (100.0%)", summary)
            self.assertIn("`tablet`: 1 (50.0%)", summary)
            self.assertIn("`phone_portrait`: 1 (50.0%)", summary)

    def test_app_open_counts_browse_only_user_in_dau_mau_and_ranking(self):
        ts = 1735344000000
        events = [
            {
                "EventId": "ev_open_1",
                "EventName": "app_open",
                "Timestamp": ts,
                "DeviceId": "oh_browser_only",
                "AppVersion": "0.2.0-dev.332",
                "Tags": [
                    {"Key": "build_channel", "Value": "release"},
                    {"Key": "environment", "Value": "production"},
                    {"Key": "form_factor", "Value": "phone_portrait"},
                    {"Key": "ui_style", "Value": "studio"},
                    {"Key": "theme_mode", "Value": "light"},
                ],
                "EventProperties": [{"Key": "launch_type", "Value": "cold"}],
            }
        ]
        summary = rum.generate_markdown_summary(events, now_ms=ts + 1000)
        self.assertIn("覆盖总去重设备（UV）：**1**", summary)
        self.assertIn("近 30 天滚动 MAU：**1**", summary)
        self.assertIn("| 1 | `app_open` | 1 | 1 | 100.0% |", summary)

    def test_summary_excludes_mock_forced_debug_forced_and_development_by_default(self):
        ts = 1735344000000
        events = [
            {
                "EventId": "ev_prod",
                "EventName": "machine_connected",
                "Timestamp": ts,
                "DeviceId": "oh_prod_1",
                "Tags": [
                    {"Key": "build_channel", "Value": "release"},
                    {"Key": "environment", "Value": "production"},
                    {"Key": "form_factor", "Value": "tablet"},
                ],
                "EventProperties": [{"Key": "firmware_version", "Value": "1.1.3"}],
            },
            {
                "EventId": "ev_mock",
                "EventName": "machine_connected",
                "Timestamp": ts + 1000,
                "DeviceId": "oh_qa_mock",
                "Tags": [
                    {"Key": "build_channel", "Value": "mock_forced"},
                    {"Key": "environment", "Value": "development"},
                    {"Key": "form_factor", "Value": "tablet"},
                ],
                "EventProperties": [{"Key": "firmware_version", "Value": "mock"}],
            },
            {
                "EventId": "ev_debug",
                "EventName": "ai_used",
                "Timestamp": ts + 2000,
                "DeviceId": "oh_dev_debug",
                "Tags": [
                    {"Key": "build_channel", "Value": "debug_forced"},
                    {"Key": "form_factor", "Value": "phone_portrait"},
                ],
                "EventProperties": [{"Key": "scene", "Value": "free_chat"}],
            },
            {
                "EventId": "ev_dev_tag",
                "EventName": "backup_action",
                "Timestamp": ts + 3000,
                "DeviceId": "oh_dev_env",
                "Tags": [
                    {"Key": "environment", "Value": "development"},
                    {"Key": "form_factor", "Value": "phone_portrait"},
                ],
                "EventProperties": [{"Key": "action", "Value": "export"}],
            },
        ]

        prod_only = rum.generate_markdown_summary(events, now_ms=ts + 10_000, include_dev=False)
        self.assertIn("事件总数：**1** 条", prod_only)
        self.assertIn("覆盖总去重设备（UV）：**1**", prod_only)
        self.assertIn("已默认排除 **3** 条联调测试事件", prod_only)

        with_dev = rum.generate_markdown_summary(events, now_ms=ts + 10_000, include_dev=True)
        self.assertIn("事件总数：**4** 条", with_dev)
        self.assertIn("覆盖总去重设备（UV）：**4**", with_dev)
        self.assertIn("已包含 **3** 条 `debug_forced` / `mock_forced` / `development` 测试事件", with_dev)

        dev_only = rum.generate_markdown_summary(events[1:], now_ms=ts + 10_000, include_dev=False)
        self.assertIn("暂无正式环境事件数据", dev_only)
        self.assertIn("已默认排除 **3** 条联调测试事件", dev_only)

    def test_offline_cli_input_mode_remains_compatible_with_legacy_jsonl(self):
        ts = 1735344000000
        legacy_record = {
            "name": "brew_finished",
            "timestamp": ts,
            "tags": {
                "device_id": "oh_legacy_1",
                "build_channel": "release",
                "form_factor": "tablet",
            },
            "properties": {
                "outcome": "valid_cup",
                "actual_stop_reason": "auto_weight",
                "duration_sec": 26.0,
                "reached_target_weight": True,
                "step_count": 2,
            },
        }
        with tempfile.TemporaryDirectory() as tmp:
            in_path = Path(tmp) / "legacy.jsonl"
            out_md = Path(tmp) / "summary.md"
            in_path.write_text(json.dumps(legacy_record) + "\n", encoding="utf-8")
            rc = rum.main(["--input", str(in_path), "--summary-out", str(out_md)])
            self.assertEqual(rc, 0)
            content = out_md.read_text(encoding="utf-8")
            self.assertIn("覆盖总去重设备（UV）：**1**", content)
            self.assertIn("有效成杯 1 (100.0%)", content)


if __name__ == "__main__":
    unittest.main()
