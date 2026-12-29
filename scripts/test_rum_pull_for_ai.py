#!/usr/bin/env python3
"""Unit tests for scripts/rum_pull_for_ai.py (TC3 signing, project matching, dedupe, summary)."""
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


class RumPullForAiTest(unittest.TestCase):
    def test_tc3_signature_matches_reference_algorithm(self):
        secret_id = "AKIDTestExampleId"
        secret_key = "TestExampleSecretKey"
        payload = b'{"Limit":100,"Offset":0}'
        timestamp = 1735401600  # 2024-12-28T16:00:00Z -> date 2024-12-28
        headers = rum.build_tc3_headers(
            secret_id=secret_id,
            secret_key=secret_key,
            action="DescribeProjects",
            payload_bytes=payload,
            timestamp=timestamp,
            region="ap-guangzhou",
        )
        self.assertEqual(headers["Host"], "rum.tencentcloudapi.com")
        self.assertEqual(headers["X-TC-Action"], "DescribeProjects")
        self.assertEqual(headers["X-TC-Version"], "2021-06-22")
        self.assertEqual(headers["X-TC-Region"], "ap-guangzhou")
        self.assertEqual(headers["X-TC-Timestamp"], str(timestamp))

        # Recompute expected TC3-HMAC-SHA256 independently.
        hashed_payload = hashlib.sha256(payload).hexdigest()
        canonical_req = (
            "POST\n/\n\n"
            "content-type:application/json; charset=utf-8\n"
            "host:rum.tencentcloudapi.com\n"
            "x-tc-action:describeprojects\n\n"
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

    def test_project_id_resolution_priority(self):
        projects = [
            {"ID": 1001, "Key": "otherKey", "InstanceID": "rum-other", "Name": "OtherApp"},
            {"ID": 2002, "Key": "efcNGgRhLVyv", "InstanceID": "rum-FMtRSvz8pUGJ", "Name": "OpenHOYI"},
        ]
        self.assertEqual(rum.match_project_id(projects), 2002)

        by_instance = [
            {"ID": 3003, "Key": "differentKey", "InstanceID": "rum-FMtRSvz8pUGJ", "Name": "OpenHOYI"},
        ]
        self.assertEqual(rum.match_project_id(by_instance), 3003)

    def test_extract_log_records_supports_nested_json_string(self):
        raw_result = json.dumps({
            "results": [
                {"name": "machine_connected", "timestamp": 1735401600000, "tags": {"device_id": "oh_1"}}
            ]
        })
        records = rum.extract_log_records(raw_result)
        self.assertEqual(len(records), 1)
        self.assertEqual(records[0]["name"], "machine_connected")

    def test_incremental_dedupe_and_offline_summary(self):
        day1_ms = 1735344000000  # 2024-12-28 08:00:00 UTC+8
        day2_ms = 1735430400000  # 2024-12-29 08:00:00 UTC+8
        batch1 = [
            {
                "name": "machine_connected",
                "timestamp": day1_ms,
                "tags": {
                    "device_id": "oh_dev_a",
                    "app_version": "0.2.0",
                    "build_channel": "release",
                    "form_factor": "tablet",
                    "ui_style": "studio",
                    "theme_mode": "dark",
                },
                "properties": {"firmware_version": "1.1.3", "is_first_pair": True},
            },
            {
                "name": "scale_connected",
                "timestamp": day1_ms + 5000,
                "tags": {
                    "device_id": "oh_dev_a",
                    "app_version": "0.2.0",
                    "form_factor": "tablet",
                    "ui_style": "studio",
                    "theme_mode": "dark",
                },
                "properties": {
                    "brand_family": "bookoo",
                    "model": "MiniScale",
                    "capability_tier": "stop_by_weight",
                    "is_auto_reconnect": False,
                },
            },
            {
                "name": "brew_finished",
                "timestamp": day1_ms + 30000,
                "tags": {"device_id": "oh_dev_a", "form_factor": "tablet"},
                "properties": {
                    "outcome": "valid_cup",
                    "actual_stop_reason": "auto_weight",
                    "duration_sec": 28.5,
                    "reached_target_weight": True,
                    "step_count": 3,
                },
            },
            {
                "name": "brew_finished",
                "timestamp": day1_ms + 60000,
                "tags": {"device_id": "oh_dev_a", "form_factor": "tablet"},
                "properties": {
                    "outcome": "purge_flush",
                    "actual_stop_reason": "manual_or_lever",
                    "duration_sec": 6.0,
                    "reached_target_weight": False,
                    "step_count": 1,
                },
            },
        ]
        batch2 = [
            batch1[0],  # exact duplicate must be skipped
            {
                "name": "ai_used",
                "timestamp": day2_ms,
                "tags": {
                    "device_id": "oh_dev_b",
                    "app_version": "0.2.0",
                    "form_factor": "phone_portrait",
                    "ui_style": "classic",
                    "theme_mode": "light",
                },
                "properties": {"scene": "cup_review", "result": "success"},
            },
        ]

        with tempfile.TemporaryDirectory() as tmp:
            jsonl_path = Path(tmp) / "rum_events.jsonl"
            added1, total1 = rum.append_deduplicated_jsonl(jsonl_path, batch1)
            self.assertEqual((added1, total1), (4, 4))

            added2, total2 = rum.append_deduplicated_jsonl(jsonl_path, batch2)
            self.assertEqual((added2, total2), (1, 5))

            loaded = rum.load_jsonl_events(jsonl_path)
            self.assertEqual(len(loaded), 5)

            summary = rum.generate_markdown_summary(loaded, now_ms=day2_ms + 1000)
            self.assertIn("覆盖总去重设备（UV）：**2**", summary)
            self.assertIn("近 30 天滚动 MAU：**2**", summary)
            self.assertIn("`tablet`: 1 (50.0%)", summary)
            self.assertIn("`phone_portrait`: 1 (50.0%)", summary)
            self.assertIn("`bookoo`=1台", summary)
            self.assertIn("有效成杯 1 (50.0%)", summary)
            self.assertIn("空放冲洗 (<12s) 1 (50.0%)", summary)
            self.assertIn("| 1 | `brew_finished` | 2 | 1 | 50.0% |", summary)
            self.assertIn("`app_open`", summary)
            self.assertIn("`ai_used`", summary)

    def test_app_open_counts_browse_only_user_in_dau_mau_and_ranking(self):
        ts = 1735344000000
        events = [
            {
                "name": "app_open",
                "timestamp": ts,
                "tags": {
                    "device_id": "oh_browser_only",
                    "app_version": "0.2.0",
                    "build_channel": "release",
                    "form_factor": "phone_portrait",
                    "ui_style": "studio",
                    "theme_mode": "light",
                },
                "properties": {"launch_type": "cold"},
            }
        ]
        summary = rum.generate_markdown_summary(events, now_ms=ts + 1000)
        self.assertIn("覆盖总去重设备（UV）：**1**", summary)
        self.assertIn("近 30 天滚动 MAU：**1**", summary)
        self.assertIn("| 1 | `app_open` | 1 | 1 | 100.0% |", summary)

    def test_summary_excludes_dev_and_mock_events_by_default_and_includes_with_flag(self):
        ts = 1735344000000
        events = [
            {
                "name": "machine_connected",
                "timestamp": ts,
                "tags": {
                    "device_id": "oh_prod_1",
                    "build_channel": "release",
                    "form_factor": "tablet",
                },
                "properties": {"firmware_version": "1.1.3", "is_first_pair": True},
            },
            {
                "name": "machine_connected",
                "timestamp": ts + 1000,
                "tags": {
                    "device_id": "oh_qa_mock",
                    "build_channel": "mock_forced",
                    "form_factor": "tablet",
                },
                "properties": {"firmware_version": "mock", "is_first_pair": True},
            },
            {
                "name": "ai_used",
                "timestamp": ts + 2000,
                "tags": {
                    "device_id": "oh_dev_debug",
                    "build_channel": "debug_forced",
                    "form_factor": "phone_portrait",
                },
                "properties": {"scene": "free_chat", "result": "success"},
            },
            {
                "name": "backup_action",
                "timestamp": ts + 3000,
                "env": "development",
                "tags": {
                    "device_id": "oh_dev_env",
                    "form_factor": "phone_portrait",
                },
                "properties": {"action": "export", "result": "success"},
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

        # Only dev/mock events present -> clear message when excluded.
        dev_only = rum.generate_markdown_summary(events[1:], now_ms=ts + 10_000, include_dev=False)
        self.assertIn("暂无正式环境事件数据", dev_only)
        self.assertIn("已默认排除 **3** 条联调测试事件", dev_only)


if __name__ == "__main__":
    unittest.main()
