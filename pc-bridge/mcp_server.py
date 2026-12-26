"""
bridge MCP Server (Standard stdio transport).

Allows any MCP-compatible LLM / agent host
to freely inspect and control the paired Android smartphone over the E2EE bridge.

Usage:
    1. Start `python server.py --port 8765` and pair your smartphone over E2EE.
    2. Register this script as an MCP stdio server in your LLM host:
       Command: python
       Args: ["C:/bridge/pc-bridge/mcp_server.py"]
"""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import sys
from typing import Any

import httpx

from mcp_tools import handle_mcp_request


async def run_stdio_server(bridge_url: str) -> None:
    rpc_endpoint = bridge_url.rstrip("/") + "/api/phone-rpc"

    async with httpx.AsyncClient(timeout=40.0, trust_env=False) as client:
        async def call_phone_rpc(method: str, params: dict[str, Any]) -> dict[str, Any]:
            try:
                resp = await client.post(
                    rpc_endpoint,
                    json={"method": method, "params": params},
                )
            except httpx.ConnectError:
                return {
                    "ok": False,
                    "error": (
                        f"Не удалось подключиться к bridge ({bridge_url}). "
                        "Убедитесь, что запущен `python server.py` и смартфон подключён по E2EE."
                    ),
                }
            try:
                data = resp.json()
            except Exception:
                return {"ok": False, "error": f"HTTP {resp.status_code}: {resp.text[:300]}"}
            if resp.status_code >= 400 and "ok" not in data:
                return {"ok": False, "error": data.get("error") or f"HTTP {resp.status_code}"}
            return data

        loop = asyncio.get_running_loop()
        while True:
            raw_line = await loop.run_in_executor(None, sys.stdin.readline)
            if not raw_line:
                break
            line = raw_line.strip()
            if not line:
                continue

            try:
                msg = json.loads(line)
            except json.JSONDecodeError as exc:
                err = {
                    "jsonrpc": "2.0",
                    "id": None,
                    "error": {"code": -32700, "message": f"Parse error: {exc}"},
                }
                sys.stdout.write(json.dumps(err, ensure_ascii=False) + "\n")
                sys.stdout.flush()
                continue

            response = await handle_mcp_request(msg, call_phone_rpc)
            if response is not None:
                sys.stdout.write(json.dumps(response, ensure_ascii=False) + "\n")
                sys.stdout.flush()


def main() -> None:
    sys.stdin.reconfigure(encoding="utf-8")
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description="bridge MCP stdio server")
    parser.add_argument(
        "--bridge-url",
        default=os.environ.get("BRIDGE_URL") or os.environ.get("PHONEAGENT_BRIDGE_URL", "http://127.0.0.1:8765"),
        help="URL of running bridge (default: http://127.0.0.1:8765)",
    )
    args = parser.parse_args()
    try:
        asyncio.run(run_stdio_server(args.bridge_url))
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
