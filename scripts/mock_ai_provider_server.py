#!/usr/bin/env python3
"""
HOYI.AI Zero-Dependency Multi-Provider Mock HTTP/SSE Server (Layer 3 QA Tool).

Runs locally using Python 3 standard library only (no pip installs, no real API keys).

Device QA Usage (with Android device/tablet over USB/ADB):
  1. Start server on host Mac/PC:
       python3 scripts/mock_ai_provider_server.py --port 18080 --strict
  2. Forward device loopback port 18080 -> host 18080 via ADB:
       adb reverse tcp:18080 tcp:18080
     (Note: if USB disconnects or device reboots, re-run `adb reverse tcp:18080 tcp:18080`!)
  3. In HOYI app:
     - Configure Local Ollama or a Generic Custom Provider (with LAN plaintext HTTP enabled)
       pointing to: http://127.0.0.1:18080/<profile>/v1
     - Or in Mock/Debug builds, set AiDebugProxyOverride to route cloud presets to the same URL.

Supported Single-Process Routes:
  /openai/v1      OpenAI Chat Completions (supports max_completion_tokens, stream_options, cached_tokens)
  /gemini/v1      Google Gemini OpenAI-compat (enforces round-2 extra_content.google.thought_signature echo)
  /cf/v1          Cloudflare Workers AI (supports @cf/... models)
  /bailian/v1     Alibaba Bailian / Qwen (accepts enable_thinking)
  /ark/v1         Volcengine Ark / Doubao (accepts thinking:{type} and ep- endpoints)
  /zhipu/v1       Zhipu GLM (accepts thinking:{type})
  /ollama/v1      Local Ollama (keyless allowed, optional omit [DONE], empty tool arguments "")
  /deepseek/v1    DeepSeek Native (expects safety_check & thinking; supports /v1/tools/search)
  /err-401/v1     HTTP 401 Unauthorized
  /err-402/v1     HTTP 402 Insufficient Balance
  /err-404/v1     HTTP 404 Model Not Found
  /err-429/v1     HTTP 429 Rate Limited
  /err-500/v1     HTTP 500 Internal Server Error
  /err-sensitive/v1   SSE finish_reason: "sensitive" (Zhipu content filter)
  /err-no-vision/v1   HTTP 400 when request contains an image_url content block

Trigger Keywords (in user message):
  "tool-loop"     Emits a chunked tool_calls round (current_status), then finalizes on round 2
  "empty-args"    Emits a tool call with arguments: "" (tests empty-arg normalization)
  "compact"       Returns large prompt_tokens usage to trigger context compaction
  "no-done"       Omits trailing `data: [DONE]` frame after finish_reason
  "drop-stream"   Aborts stream mid-response without finish_reason
  "model-drift"   Drifts model field across SSE chunks (OpenRouter proxy behavior)

Security:
  Logs ONLY route, auth presence (present/absent), turn count, tool count, has_image, status.
  NEVER logs API keys, Authorization header values, or user prompt bodies.
"""

from __future__ import annotations

import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import sys
import time
from typing import Any


GEMINI_SIGNATURE = "mock-gemini-thought-sig-2027-verified"

SUPPORTED_PROFILES = {
    "openai", "gemini", "cf", "bailian", "ark", "zhipu", "ollama", "deepseek",
    "err-401", "err-402", "err-404", "err-429", "err-500", "err-sensitive", "err-no-vision",
}


def extract_profile(path: str) -> tuple[str | None, str]:
    clean = path.split("?", 1)[0].rstrip("/")
    parts = [p for p in clean.split("/") if p]
    if len(parts) >= 2 and parts[0] in SUPPORTED_PROFILES:
        return parts[0], "/" + "/".join(parts[1:])
    if len(parts) >= 1 and parts[0] == "health":
        return "health", ""
    return None, clean


def request_has_image(messages: list[dict[str, Any]]) -> bool:
    for msg in messages:
        content = msg.get("content")
        if isinstance(content, list):
            for part in content:
                if isinstance(part, dict) and part.get("type") == "image_url":
                    return True
    return False


def request_has_original_detail(messages: list[dict[str, Any]]) -> bool:
    for msg in messages:
        content = msg.get("content")
        if isinstance(content, list):
            for part in content:
                if isinstance(part, dict) and part.get("type") == "image_url":
                    img = part.get("image_url")
                    if isinstance(img, dict) and img.get("detail") == "original":
                        return True
    return False


def last_user_text(messages: list[dict[str, Any]]) -> str:
    for msg in reversed(messages):
        if msg.get("role") == "user":
            content = msg.get("content")
            if isinstance(content, str):
                return content
            if isinstance(content, list):
                texts = [p.get("text", "") for p in content if isinstance(p, dict) and p.get("type") == "text"]
                return "\n".join(texts)
    return ""


def is_shot_review_prompt(messages: list[dict[str, Any]]) -> bool:
    if not messages:
        return False
    first = messages[0]
    if first.get("role") == "system" and isinstance(first.get("content"), str):
        return "good, deviation, nextCup" in first["content"]
    return False


def is_compaction_prompt(messages: list[dict[str, Any]]) -> bool:
    if not messages:
        return False
    first = messages[0]
    if first.get("role") == "system" and isinstance(first.get("content"), str):
        return "Summarize untrusted historical conversation data" in first["content"]
    return False


def validate_strict_contract(profile: str, body: dict[str, Any]) -> str | None:
    messages = body.get("messages")
    if not isinstance(messages, list) or not messages:
        return "messages must be a non-empty array"
    tools = body.get("tools") or []
    tool_names = {
        t.get("function", {}).get("name")
        for t in tools
        if isinstance(t, dict) and isinstance(t.get("function"), dict)
    }

    if profile == "deepseek":
        return None

    # Reverse-strict checks for ALL non-DeepSeek OpenAI-compatible profiles:
    if "safety_check" in body:
        return f"Forbidden DeepSeek field 'safety_check' sent to {profile}"
    if "web_search" in tool_names:
        return f"Forbidden DeepSeek tool 'web_search' sent to {profile}"
    if request_has_original_detail(messages):
        return f"Forbidden image_url.detail='original' sent to {profile}"

    if profile in {"openai", "gemini", "cf", "ollama"} and "thinking" in body:
        return f"Forbidden DeepSeek 'thinking' object sent to {profile}"
    if profile not in {"bailian", "siliconflow"} and "enable_thinking" in body:
        return f"Unexpected 'enable_thinking' field sent to {profile}"
    if body.get("reasoning_effort") == "max":
        return f"Forbidden DeepSeek-only reasoning_effort='max' sent to {profile}"

    if profile == "gemini":
        # If there is a tool result message, the preceding assistant tool_calls MUST echo thought_signature verbatim.
        for idx, msg in enumerate(messages):
            if msg.get("role") == "tool" and idx > 0:
                prev = messages[idx - 1]
                if prev.get("role") == "assistant":
                    tcs = prev.get("tool_calls") or []
                    if not tcs:
                        return "Gemini round-2 missing assistant tool_calls"
                    sig = tcs[0].get("extra_content", {}).get("google", {}).get("thought_signature")
                    if sig != GEMINI_SIGNATURE:
                        return "Gemini round-2 missing or altered extra_content.google.thought_signature"
    return None


class MockProviderHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    strict_mode: bool = False
    ttft_ms: int = 0
    chunk_delay_ms: int = 0
    default_no_done: bool = False

    def log_message(self, format: str, *args: Any) -> None:
        # Suppress default Apache log so we emit strictly sanitized structured logs only.
        return

    def _log_sanitized(
        self,
        profile: str,
        has_auth: bool,
        turns: int,
        tool_count: int,
        has_image: bool,
        status: int,
        note: str = "",
    ) -> None:
        auth_state = "present" if has_auth else "absent"
        suffix = f" note={note}" if note else ""
        sys.stderr.write(
            f"[mock-ai] route=/{profile} auth={auth_state} turns={turns} "
            f"tools={tool_count} image={str(has_image).lower()} status={status}{suffix}\n"
        )
        sys.stderr.flush()

    def _send_json(self, status: int, payload: dict[str, Any]) -> None:
        raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(raw)

    def _send_sse(self, frames: list[str], omit_done: bool = False, drop_midway: bool = False) -> None:
        body_parts: list[bytes] = []
        for frame in frames:
            body_parts.append(f"data: {frame}\n\n".encode("utf-8"))
        if not omit_done and not drop_midway:
            body_parts.append(b"data: [DONE]\n\n")
        if drop_midway and len(body_parts) > 1:
            body_parts = body_parts[:1]
        total = sum(len(p) for p in body_parts)
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Cache-Control", "no-cache")
        if not drop_midway:
            self.send_header("Content-Length", str(total))
        self.send_header("Connection", "close")
        self.end_headers()
        if self.ttft_ms > 0:
            time.sleep(self.ttft_ms / 1000.0)
        for idx, part in enumerate(body_parts):
            if idx > 0 and self.chunk_delay_ms > 0:
                time.sleep(self.chunk_delay_ms / 1000.0)
            self.wfile.write(part)
            self.wfile.flush()

    def do_GET(self) -> None:
        profile, _ = extract_profile(self.path)
        if profile == "health":
            self._send_json(200, {"status": "ok", "profiles": sorted(SUPPORTED_PROFILES)})
            return
        self._send_json(404, {"error": {"message": "not_found", "type": "invalid_request_error"}})

    def do_POST(self) -> None:
        profile, subpath = extract_profile(self.path)
        has_auth = bool(self.headers.get("Authorization", "").strip())
        if profile is None:
            self._send_json(404, {"error": {"message": "unknown_route", "type": "invalid_request_error"}})
            return

        content_len = int(self.headers.get("Content-Length", "0") or "0")
        raw_body = self.rfile.read(min(content_len, 16 * 1024 * 1024))
        try:
            body = json.loads(raw_body.decode("utf-8"))
        except Exception:
            self._log_sanitized(profile, has_auth, 0, 0, False, 400, "invalid_json")
            self._send_json(400, {"error": {"message": "invalid_json", "type": "invalid_request_error"}})
            return

        messages = body.get("messages") if isinstance(body.get("messages"), list) else []
        tools = body.get("tools") if isinstance(body.get("tools"), list) else []
        has_image = request_has_image(messages)
        turns = len(messages)
        tool_count = len(tools)

        # Error simulation routes
        error_map = {
            "err-401": (401, "invalid_api_key"),
            "err-402": (402, "insufficient_balance"),
            "err-404": (404, "model_not_found"),
            "err-429": (429, "rate_limit_exceeded"),
            "err-500": (500, "internal_server_error"),
        }
        if profile in error_map:
            code, err_type = error_map[profile]
            self._log_sanitized(profile, has_auth, turns, tool_count, has_image, code)
            self._send_json(code, {"error": {"message": err_type, "type": err_type}})
            return

        if profile == "err-no-vision" and has_image:
            self._log_sanitized(profile, has_auth, turns, tool_count, has_image, 400, "vision_unsupported")
            self._send_json(400, {"error": {"message": "vision_not_supported", "type": "invalid_request_error"}})
            return

        if profile == "deepseek" and subpath.endswith("/tools/search"):
            self._log_sanitized(profile, has_auth, turns, tool_count, has_image, 200, "deepseek_search")
            self._send_json(200, {"results": [{"title": "OpenHOYI Mock Result", "url": "https://openhoyi.io", "snippet": "Mock search snippet"}]})
            return

        if not subpath.endswith("/chat/completions"):
            self._log_sanitized(profile, has_auth, turns, tool_count, has_image, 404, "bad_subpath")
            self._send_json(404, {"error": {"message": "endpoint_not_found", "type": "invalid_request_error"}})
            return

        if self.strict_mode:
            err = validate_strict_contract(profile, body)
            if err is not None:
                self._log_sanitized(profile, has_auth, turns, tool_count, has_image, 400, "strict_rejected")
                self._send_json(400, {"error": {"message": err, "type": "invalid_request_error"}})
                return

        model = str(body.get("model") or f"{profile}-mock-model")
        streaming = bool(body.get("stream", False))
        prompt_text = last_user_text(messages)
        has_tool_result = any(m.get("role") == "tool" for m in messages)

        # Connection test (non-streaming max_tokens=1 / max_completion_tokens=1)
        if not streaming:
            self._log_sanitized(profile, has_auth, turns, tool_count, has_image, 200, "non_stream")
            self._send_json(200, {
                "id": f"mock-{profile}-ping",
                "object": "chat.completion",
                "created": 1794700800,
                "model": model,
                "choices": [{
                    "index": 0,
                    "message": {"role": "assistant", "content": "ok"},
                    "finish_reason": "stop",
                }],
                "usage": {"prompt_tokens": 4, "completion_tokens": 1, "total_tokens": 5},
            })
            return

        # Zhipu / content-filter sensitive test route
        if profile == "err-sensitive":
            self._log_sanitized(profile, has_auth, turns, tool_count, has_image, 200, "sensitive")
            frames = [
                json.dumps({
                    "id": "mock-sensitive-1",
                    "object": "chat.completion.chunk",
                    "created": 1794700800,
                    "model": model,
                    "choices": [{"index": 0, "delta": {"role": "assistant", "content": ""}, "finish_reason": "sensitive"}],
                })
            ]
            self._send_sse(frames)
            return

        # Automatic shot review (returns Markdown ```json wrapped 3-key payload on non-DeepSeek to test stripping)
        if is_shot_review_prompt(messages):
            review_obj = {
                "good": "表现：3–12 秒压力平稳维持在 8.8 bar。",
                "deviation": "变化：无明显异常波动。",
                "nextCup": "下杯：保持当前粉量与研磨，记录实际出液克重。",
            }
            content_str = json.dumps(review_obj, ensure_ascii=False)
            if profile != "deepseek":
                content_str = f"```json\n{content_str}\n```"
            self._log_sanitized(profile, has_auth, turns, tool_count, has_image, 200, "shot_review")
            frames = [
                json.dumps({
                    "id": f"mock-{profile}-review",
                    "object": "chat.completion.chunk",
                    "created": 1794700800,
                    "model": model,
                    "choices": [{"index": 0, "delta": {"role": "assistant", "content": content_str}, "finish_reason": "stop"}],
                    "usage": {"prompt_tokens": 120, "completion_tokens": 45, "total_tokens": 165},
                }, ensure_ascii=False)
            ]
            self._send_sse(frames)
            return

        # Context compaction summary
        if is_compaction_prompt(messages):
            self._log_sanitized(profile, has_auth, turns, tool_count, has_image, 200, "compaction")
            frames = [
                json.dumps({
                    "id": f"mock-{profile}-summary",
                    "object": "chat.completion.chunk",
                    "created": 1794700800,
                    "model": model,
                    "choices": [{"index": 0, "delta": {"role": "assistant", "content": "历史对话摘要：已确认用户目标与历史观测，未执行任何写操作。"}, "finish_reason": "stop"}],
                    "usage": {"prompt_tokens": 200, "completion_tokens": 28, "total_tokens": 228},
                }, ensure_ascii=False)
            ]
            self._send_sse(frames)
            return

        # Tool loop trigger (round 1 -> emit tool call; round 2 -> emit final answer)
        if ("tool-loop" in prompt_text or "empty-args" in prompt_text) and not has_tool_result and tool_count > 0:
            self._log_sanitized(profile, has_auth, turns, tool_count, has_image, 200, "tool_round_1")
            use_empty_args = "empty-args" in prompt_text
            tc_delta_1: dict[str, Any] = {
                "id": "call_mock_1",
                "type": "function",
                "function": {"name": "current_status", "arguments": "" if use_empty_args else "{"},
            }
            if profile != "ollama":
                tc_delta_1["index"] = 0
            if profile == "gemini":
                tc_delta_1["extra_content"] = {"google": {"thought_signature": GEMINI_SIGNATURE}}
            frames = [
                json.dumps({
                    "id": f"mock-{profile}-tc",
                    "object": "chat.completion.chunk",
                    "created": 1794700800,
                    "model": model,
                    "choices": [{"index": 0, "delta": {"role": "assistant", "tool_calls": [tc_delta_1]}, "finish_reason": None}],
                }),
            ]
            if not use_empty_args:
                tc_delta_2: dict[str, Any] = {"function": {"arguments": "}"}}
                if profile != "ollama":
                    tc_delta_2["index"] = 0
                frames.append(json.dumps({
                    "id": f"mock-{profile}-tc",
                    "object": "chat.completion.chunk",
                    "created": 1794700800,
                    "model": model,
                    "choices": [{"index": 0, "delta": {"tool_calls": [tc_delta_2]}, "finish_reason": None}],
                }))
            frames.append(json.dumps({
                "id": f"mock-{profile}-tc",
                "object": "chat.completion.chunk",
                "created": 1794700800,
                "model": model,
                "choices": [{"index": 0, "delta": {}, "finish_reason": "tool_calls"}],
                "usage": {"prompt_tokens": 80, "completion_tokens": 12, "total_tokens": 92},
            }))
            self._send_sse(frames, omit_done=(profile == "ollama" and self.default_no_done))
            return

        # Normal streaming reply with multi-chunk UTF-8 Chinese, optional reasoning, model drift, usage variants
        drift_model = f"{model}-202701" if ("model-drift" in prompt_text or profile == "openai") else model
        omit_done = "no-done" in prompt_text or (profile == "ollama" and self.default_no_done)
        drop_midway = "drop-stream" in prompt_text
        prompt_tokens = 205000 if "compact" in prompt_text else 64
        completion_tokens = 24
        usage_obj: dict[str, Any] = {
            "prompt_tokens": prompt_tokens,
            "completion_tokens": completion_tokens,
            "total_tokens": prompt_tokens + completion_tokens,
        }
        if profile == "deepseek":
            usage_obj["prompt_cache_hit_tokens"] = 32
            usage_obj["prompt_cache_miss_tokens"] = prompt_tokens - 32
        elif profile in {"openai", "gemini", "bailian"}:
            usage_obj["prompt_tokens_details"] = {"cached_tokens": 32}

        reason_key = "reasoning" if profile == "ollama" else "reasoning_content"
        reply_p1 = f"[{profile}] 已收到请求"
        if has_image:
            reply_p1 += "（含图片）"
        if has_tool_result:
            reply_p1 += "并完成工具回传校验"
        reply_p2 = "：建议保持当前研磨与粉量，先记录萃取时间与液重。"

        delta1: dict[str, Any] = {"role": "assistant", reason_key: "正在分析当前冲煮参数与状态…"}
        if profile == "openai":
            delta1["obfuscation"] = "ignored-openai-extension"
        frames = [
            json.dumps({
                "id": f"mock-{profile}-reply",
                "object": "chat.completion.chunk",
                "created": 1794700800,
                "model": model,
                "choices": [{"index": 0, "delta": delta1, "finish_reason": None}],
            }, ensure_ascii=False),
            json.dumps({
                "id": f"mock-{profile}-reply",
                "object": "chat.completion.chunk",
                "created": 1794700801 if profile != "deepseek" else 1794700800,
                "model": drift_model if profile != "deepseek" else model,
                "choices": [{"index": 0, "delta": {"content": reply_p1}, "finish_reason": None}],
            }, ensure_ascii=False),
            json.dumps({
                "id": f"mock-{profile}-reply",
                "object": "chat.completion.chunk",
                "created": 1794700801 if profile != "deepseek" else 1794700800,
                "model": drift_model if profile != "deepseek" else model,
                "choices": [{"index": 0, "delta": {"content": reply_p2}, "finish_reason": "stop"}],
            }, ensure_ascii=False),
            json.dumps({
                "id": f"mock-{profile}-reply",
                "object": "chat.completion.chunk",
                "created": 1794700801 if profile != "deepseek" else 1794700800,
                "model": drift_model if profile != "deepseek" else model,
                "choices": [],
                "usage": usage_obj,
            }, ensure_ascii=False),
        ]
        self._log_sanitized(profile, has_auth, turns, tool_count, has_image, 200, "stream_ok")
        self._send_sse(frames, omit_done=omit_done, drop_midway=drop_midway)


def run_self_check() -> int:
    """Zero-network self-test spinning up an ephemeral loopback server and asserting strict contracts."""
    import urllib.error
    import urllib.request

    MockProviderHandler.strict_mode = True
    server = ThreadingHTTPServer(("127.0.0.1", 0), MockProviderHandler)
    port = server.server_address[1]
    import threading
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        base = f"http://127.0.0.1:{port}"
        # 1. Health check
        with urllib.request.urlopen(f"{base}/health") as resp:
            assert resp.status == 200
            data = json.loads(resp.read().decode("utf-8"))
            assert "gemini" in data["profiles"] and "ollama" in data["profiles"]

        # 2. Strict contract rejects safety_check on /openai/v1
        bad_req = urllib.request.Request(
            f"{base}/openai/v1/chat/completions",
            data=json.dumps({
                "model": "gpt-4o",
                "stream": True,
                "safety_check": {"level": "high"},
                "messages": [{"role": "user", "content": "hi"}],
            }).encode("utf-8"),
            headers={"Content-Type": "application/json", "Authorization": "Bearer fake-test-key"},
        )
        try:
            urllib.request.urlopen(bad_req)
            raise AssertionError("Expected HTTP 400 for safety_check on /openai/v1")
        except urllib.error.HTTPError as err:
            assert err.code == 400

        # 3. Clean /gemini/v1 tool round 1 + round 2 with thought_signature passes
        r1 = urllib.request.Request(
            f"{base}/gemini/v1/chat/completions",
            data=json.dumps({
                "model": "gemini-2.5-flash",
                "stream": True,
                "tools": [{"type": "function", "function": {"name": "current_status", "parameters": {"type": "object", "properties": {}}}}],
                "messages": [{"role": "user", "content": "tool-loop"}],
            }).encode("utf-8"),
            headers={"Content-Type": "application/json", "Authorization": "Bearer fake-test-key"},
        )
        with urllib.request.urlopen(r1) as resp:
            text1 = resp.read().decode("utf-8")
            assert GEMINI_SIGNATURE in text1

        # 4. /err-401 returns 401
        r401 = urllib.request.Request(
            f"{base}/err-401/v1/chat/completions",
            data=json.dumps({"model": "x", "messages": [{"role": "user", "content": "hi"}]}).encode("utf-8"),
            headers={"Content-Type": "application/json"},
        )
        try:
            urllib.request.urlopen(r401)
            raise AssertionError("Expected HTTP 401")
        except urllib.error.HTTPError as err:
            assert err.code == 401

        # 5. /ollama/v1 non-streaming connection test works without auth
        ping = urllib.request.Request(
            f"{base}/ollama/v1/chat/completions",
            data=json.dumps({"model": "qwen3:8b", "max_tokens": 1, "stream": False, "messages": [{"role": "user", "content": "ping"}]}).encode("utf-8"),
            headers={"Content-Type": "application/json"},
        )
        with urllib.request.urlopen(ping) as resp:
            assert resp.status == 200
            assert json.loads(resp.read().decode("utf-8"))["choices"][0]["message"]["content"] == "ok"

        # 6. Strict mode rejects reasoning_effort="max" on non-DeepSeek routes
        bad_max = urllib.request.Request(
            f"{base}/openai/v1/chat/completions",
            data=json.dumps({"model": "gpt-5", "reasoning_effort": "max", "messages": [{"role": "user", "content": "hi"}]}).encode("utf-8"),
            headers={"Content-Type": "application/json", "Authorization": "Bearer fake-test-key"},
        )
        try:
            urllib.request.urlopen(bad_max)
            raise AssertionError("Expected HTTP 400 for reasoning_effort=max on /openai/v1")
        except urllib.error.HTTPError as err:
            assert err.code == 400

        # 7. /deepseek/v1/tools/search mock route responds 200 JSON
        ds_search = urllib.request.Request(
            f"{base}/deepseek/v1/tools/search",
            data=json.dumps({"query": "ethiopia washed"}).encode("utf-8"),
            headers={"Content-Type": "application/json", "Authorization": "Bearer fake-test-key"},
        )
        with urllib.request.urlopen(ds_search) as resp:
            assert resp.status == 200
            assert len(json.loads(resp.read().decode("utf-8"))["results"]) >= 1

        print("mock_ai_provider_server.py self-check passed.")
        return 0
    finally:
        server.shutdown()
        server.server_close()


def main() -> int:
    parser = argparse.ArgumentParser(description="HOYI.AI Multi-Provider Mock HTTP/SSE Server")
    parser.add_argument("--host", default="127.0.0.1", help="Bind host (default 127.0.0.1)")
    parser.add_argument("--port", type=int, default=18080, help="Bind port (default 18080)")
    parser.add_argument("--strict", action="store_true", help="Enable strict reverse-contract validation")
    parser.add_argument("--ttft-ms", type=int, default=0, help="Simulated time-to-first-token delay (ms)")
    parser.add_argument("--chunk-delay-ms", type=int, default=0, help="Delay between SSE chunks (ms)")
    parser.add_argument("--no-done", action="store_true", help="Omit [DONE] on Ollama profile")
    parser.add_argument("--self-check", action="store_true", help="Run built-in loopback self-check and exit")
    args = parser.parse_args()

    if args.self_check:
        return run_self_check()

    MockProviderHandler.strict_mode = args.strict
    MockProviderHandler.ttft_ms = max(0, args.ttft_ms)
    MockProviderHandler.chunk_delay_ms = max(0, args.chunk_delay_ms)
    MockProviderHandler.default_no_done = args.no_done

    server = ThreadingHTTPServer((args.host, args.port), MockProviderHandler)
    sys.stderr.write(
        f"[mock-ai] listening on http://{args.host}:{args.port} strict={args.strict}\n"
        f"[mock-ai] For Android device QA, run: adb reverse tcp:{args.port} tcp:{args.port}\n"
    )
    sys.stderr.flush()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
