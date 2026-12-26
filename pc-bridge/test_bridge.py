"""Tests for bridge: E2EE crypto, DPAPI vault, QR SVG, and live WebSocket E2EE handshake."""

from __future__ import annotations

import asyncio
import base64
import json
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch
from updates import parse_release
from pathlib import Path

from aiohttp.test_utils import AioHTTPTestCase
from cryptography.exceptions import InvalidTag

from e2ee import (
    EncryptedEnvelope,
    PairedDeviceVault,
    compute_fingerprint,
    decrypt,
    derive_session_key,
    encode_pairing_token,
    encode_public_key,
    encrypt,
    generate_ec_keypair,
    normalize_pairing_code,
)
from qr_svg import generate_qr_svg
from server import BridgeServer, build_app


class E2eeCryptoUnitTest(unittest.TestCase):
    def test_ecdh_hkdf_aes_gcm_roundtrip_and_tamper_detection(self):
        pc_priv = generate_ec_keypair()
        phone_priv = generate_ec_keypair()
        salt = b"\x01\x02\x03\x04\x05\x06\x07\x08\x09\x0a\x0b\x0c\x0d\x0e\x0f\x10"
        code = "A7K-9M2"

        pc_key = derive_session_key(pc_priv, encode_public_key(phone_priv), salt, code)
        phone_key = derive_session_key(phone_priv, encode_public_key(pc_priv), salt, "a7k9m2")

        self.assertEqual(pc_key, phone_key)
        self.assertEqual(len(pc_key), 32)
        self.assertEqual(compute_fingerprint(pc_key), compute_fingerprint(phone_key))

        msg = '{"kind":"phone_rpc_result","ok":true}'
        env = encrypt(phone_key, msg, direction="p2c", seq=7)
        self.assertEqual(decrypt(pc_key, env), msg)

        # Wrong direction or seq in AAD must fail GCM verification
        bad_dir = EncryptedEnvelope(dir="c2p", seq=env.seq, iv_b64=env.iv_b64, ct_b64=env.ct_b64)
        with self.assertRaises(InvalidTag):
            decrypt(pc_key, bad_dir)

        bad_seq = EncryptedEnvelope(dir=env.dir, seq=8, iv_b64=env.iv_b64, ct_b64=env.ct_b64)
        with self.assertRaises(InvalidTag):
            decrypt(pc_key, bad_seq)

    def test_dpapi_vault_persistence(self):
        with tempfile.TemporaryDirectory() as tmp:
            vault = PairedDeviceVault(Path(tmp) / "vault.json")
            key = bytes(range(32))
            fp = compute_fingerprint(key)
            vault.save_device("android-test1", "Pixel 9", key, fp)

            raw_file = (Path(tmp) / "vault.json").read_text(encoding="utf-8")
            self.assertNotIn("Pixel 9", raw_file)

            loaded = vault.get_device("android-test1")
            self.assertIsNotNone(loaded)
            self.assertEqual(loaded["device_name"], "Pixel 9")
            self.assertEqual(base64.b64decode(loaded["session_key_b64"]), key)
            self.assertEqual(loaded["fingerprint"], fp)

    def test_qr_svg_generation_for_full_pairing_token(self):
        pc_priv = generate_ec_keypair()
        token = encode_pairing_token(
            ws_url="ws://192.168.1.42:8765/ws",
            pc_pub_b64=encode_public_key(pc_priv),
            code="A7K-9M2",
            salt_b64=base64.b64encode(b"\xab" * 16).decode("ascii"),
            pc_name="MY-WINDOWS-PC",
        )
        svg = generate_qr_svg(token)
        self.assertTrue(svg.startswith("<svg"))
        self.assertIn("<rect ", svg)
        self.assertTrue(svg.endswith("</svg>"))


class UpdatesTest(unittest.TestCase):
    def setUp(self):
        self.release = {"draft": False, "prerelease": False, "tag_name": "v1.10.0", "assets": [{
            "name": "bridge-windows.zip", "state": "uploaded",
            "browser_download_url": "https://github.com/SimpleIntUser/bridge/releases/download/v1.10.0/bridge-windows.zip",
        }]}

    def test_numeric_version_order_and_no_downgrades(self):
        self.assertTrue(parse_release(self.release, "1.9.9")["download"])
        self.assertIsNone(parse_release(self.release, "1.10.0")["download"])
        self.assertIsNone(parse_release(self.release, "2.0.0")["download"])

    def test_rejects_unexpected_assets_and_tags(self):
        for changed in ({"draft": True}, {"prerelease": True}, {"tag_name": "v1.11.0-beta"},
                        {"assets": []}, {"assets": [dict(self.release["assets"][0], browser_download_url="https://example.org")]}):
            with self.assertRaises(ValueError):
                parse_release({**self.release, **changed}, "1.0.0")


class StdioTest(unittest.TestCase):
    def test_stdio_keeps_serving_after_invalid_request_and_supports_utf8(self):
        requests = [
            "{",
            "[]",
            json.dumps({"jsonrpc": "2.0", "method": "notifications/initialized"}),
            json.dumps({"jsonrpc": "2.0", "method": "tools/list", "id": "тест"}, ensure_ascii=False),
        ]
        result = subprocess.run(
            [sys.executable, str(Path(__file__).with_name("mcp_server.py"))],
            input="\n".join(requests) + "\n", capture_output=True, encoding="utf-8", timeout=30, check=True,
        )
        parse_error, bad_request, reply = map(json.loads, result.stdout.splitlines())
        self.assertEqual(parse_error["error"]["code"], -32700)
        self.assertEqual(bad_request["error"]["code"], -32600)
        self.assertEqual(reply["id"], "тест")
        self.assertEqual(len(reply["result"]["tools"]), 12)


class LiveBridgeWebSocketTest(AioHTTPTestCase):
    async def get_application(self):
        self._tmpdir = tempfile.TemporaryDirectory()
        self.bridge = BridgeServer(port=8765, vault_path=Path(self._tmpdir.name) / "vault.json")
        return build_app(self.bridge)

    async def tearDownAsync(self):
        await super().tearDownAsync()
        self._tmpdir.cleanup()

    async def test_dashboard_origin_and_public_pair_info(self):
        info = await (await self.client.get("/api/pair-info")).json()
        self.assertEqual(set(info), {"pc_name", "pc_pub", "salt", "ws"})
        origin = str(self.client.make_url("/")).rstrip("/")
        self.assertEqual((await self.client.get("/", headers={"Origin": origin})).status, 200)
        for headers in ({"Origin": "https://example.org"}, {"Host": "example.org"}, {"Origin": "null"}):
            for path in ("/api/dashboard-state", "/ws-ui"):
                self.assertEqual((await self.client.get(path, headers=headers)).status, 403)
            for path in ("/api/rotate-pairing", "/mcp", "/api/phone-rpc"):
                self.assertEqual((await self.client.post(path, headers=headers)).status, 403)

    async def test_bad_input_and_offline_phone(self):
        self.assertEqual((await self.client.post("/api/phone-rpc", json=[])).status, 400)
        response = await self.client.post("/api/phone-rpc", json={"method": "status"})
        self.assertEqual(response.status, 502)
        for data, code in (([], -32600), ({"jsonrpc":"2.0", "id":1, "method":"tools/call", "params":[]}, -32602)):
            reply = await (await self.client.post("/mcp", json=data)).json()
            self.assertEqual(reply["error"]["code"], code)

    async def test_update_check_requires_local_request(self):
        with patch("server.latest_release", return_value={"latest": "1.2.0", "download": None}) as check:
            blocked = await self.client.post("/api/updates", headers={"Origin": "https://example.org"})
            self.assertEqual(blocked.status, 403)
            check.assert_not_called()
            local = await self.client.post("/api/updates")
            self.assertEqual((await local.json())["latest"], "1.2.0")
            check.assert_awaited_once()

    async def test_dashboard_and_mcp_settings(self):
        dashboard = await (await self.client.get("/")).text()
        self.assertIn("phone_status", dashboard)
        self.assertNotIn("/api/send-to-phone", dashboard)
        async with self.client.ws_connect("/ws-ui") as ui:
            state = (await ui.receive_json(timeout=3))["state"]
            self.assertEqual(state["mcp_url"], "http://127.0.0.1:8765/mcp")
            config = state["mcp_stdio"]["mcpServers"]["bridge"]
            self.assertTrue(Path(config["command"]).is_file())
            self.assertTrue(Path(config["args"][0]).is_file())
            self.assertEqual(state["tool_count"], 12)

    async def test_only_direct_phone_tools_are_exposed(self):
        listed = await self.client.post("/mcp", json={"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
        tools = (await listed.json())["result"]["tools"]
        expected = {"status", "get_screen", "list_apps", "open_app", "open_url", "tap", "long_press",
                    "swipe", "type_text", "global_action", "set_volume", "set_flashlight"}
        self.assertEqual({tool["name"] for tool in tools}, {"phone_" + method for method in expected})
        self.assertEqual((await self.client.post("/api/send-to-phone", json={})).status, 404)
        for method in ("run_prompt", "stop", "pc_prompt"):
            response = await self.client.post("/api/phone-rpc", json={"method": method})
            self.assertEqual(response.status, 400)
            data = await self.client.post("/mcp", json={
                "jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": "phone_" + method},
            })
            self.assertEqual((await data.json())["error"]["code"], -32602)

    async def test_invalid_commands_rejected_on_both_transports(self):
        for method, params in [
            ("tap", {}), ("long_press", {"x_norm": 0}), ("tap", {"node_id": -1}),
            ("set_volume", {"percent": 101}), ("set_flashlight", {"enabled": "false"}),
            ("type_text", {}), ("swipe", {"direction": "bad"}), ("status", {"extra": True}),
        ]:
            direct = await self.client.post("/api/phone-rpc", json={"method": method, "params": params})
            self.assertEqual(direct.status, 400)
            http = await self.client.post("/mcp", json={
                "jsonrpc": "2.0", "id": 2, "method": "tools/call",
                "params": {"name": "phone_" + method, "arguments": params},
            })
            self.assertEqual((await http.json())["error"]["code"], -32602)

    async def connect_saved(self, device_id):
        key = bytes(range(32))
        self.bridge.vault.save_device(device_id, device_id, key, compute_fingerprint(key))
        ws = await self.client.ws_connect("/ws")
        proof = encrypt(key, json.dumps({"auth": device_id, "ts": int(time.time()*1000)}), "p2c", 0)
        await ws.send_json({"type": "auth_init", "device_id": device_id, "proof": proof.to_dict()})
        ack = await ws.receive_json(timeout=3)
        self.assertEqual(ack["type"], "auth_ack")
        return ws

    async def test_disconnect_completes_pending_rpc_immediately(self):
        ws = await self.connect_saved("one")
        task = asyncio.create_task(self.bridge.call_phone_rpc("status"))
        await ws.receive_json(timeout=3)
        await ws.close()
        self.assertFalse((await asyncio.wait_for(task, 2))["ok"])
        self.assertFalse(self.bridge.pending_rpcs)
        self.assertIsNone(self.bridge.connected_device_name)

    async def test_replacement_and_rotation_close_previous_session(self):
        first = await self.connect_saved("first")
        self.bridge.phone_status = {"battery_percent": 12}
        second = await self.connect_saved("second")
        await first.receive(timeout=3)
        self.assertTrue(first.closed)
        self.assertEqual(self.bridge.connected_device_id, "second")
        self.assertIsNone(self.bridge.phone_status)
        state = await (await self.client.post("/api/rotate-pairing")).json()
        await second.receive(timeout=3)
        self.assertTrue(second.closed)
        self.assertFalse(state["connected"])
        self.assertEqual(state["paired_count"], 0)
        self.assertTrue(state["pairing_token"])

    async def test_full_pairing_and_encrypted_bidirectional_exchange(self):
        # 1. Fetch public pair-info
        resp = await self.client.get("/api/pair-info")
        self.assertEqual(resp.status, 200)
        info = await resp.json()
        salt = base64.b64decode(info["salt"])

        # 2. Simulate Android device deriving session key with PC's one-time pairing code
        phone_priv = generate_ec_keypair()
        session_key = derive_session_key(
            phone_priv,
            info["pc_pub"],
            salt,
            self.bridge.pairing_code,
        )

        # 3. Connect WebSocket & perform pair_init -> pair_ack
        async with self.client.ws_connect("/ws") as ws:
            proof = encrypt(
                session_key,
                json.dumps(
                    {
                        "hello": "pair",
                        "code": normalize_pairing_code(self.bridge.pairing_code),
                        "device_id": "android-unit-1",
                    }
                ),
                direction="p2c",
                seq=0,
            )
            await ws.send_str(
                json.dumps(
                    {
                        "type": "pair_init",
                        "device_id": "android-unit-1",
                        "device_name": "Test Phone",
                        "phone_pub": encode_public_key(phone_priv),
                        "proof": proof.to_dict(),
                    }
                )
            )

            ack_raw = await ws.receive_str()
            ack = json.loads(ack_raw)
            self.assertEqual(ack["type"], "pair_ack")
            ack_plain = json.loads(decrypt(session_key, EncryptedEnvelope.from_dict(ack["proof"])))
            self.assertTrue(ack_plain["ok"])
            self.assertEqual(ack["fingerprint"], compute_fingerprint(session_key))
            state = self.bridge.dashboard_state_dict()
            for field in ("pairing_code", "pairing_token", "qr_svg"):
                self.assertFalse(state[field])

            # 4. Send encrypted phone_status from Phone -> PC
            status_env = encrypt(
                session_key,
                json.dumps(
                    {
                        "kind": "phone_status",
                        "device_name": "Test Phone",
                        "battery_percent": 84,
                        "accessibility_enabled": True,
                    }
                ),
                direction="p2c",
                seq=1,
            )
            await ws.send_str(json.dumps({"type": "enc", **status_env.to_dict()}))
            await asyncio.sleep(0.05)
            self.assertEqual(self.bridge.phone_status["battery_percent"], 84)

            # 5. Test MCP JSON-RPC 2.0 over Streamable HTTP (/mcp): initialize, tools/list, tools/call -> E2EE RPC
            init_resp = await self.client.post(
                "/mcp",
                json={"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2025-03-26"}},
            )
            self.assertEqual(init_resp.status, 200)
            init_body = await init_resp.json()
            self.assertEqual(init_body["result"]["serverInfo"]["name"], "bridge-mcp")

            list_resp = await self.client.post(
                "/mcp",
                json={"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}},
            )
            list_body = await list_resp.json()
            tool_names = {t["name"] for t in list_body["result"]["tools"]}
            self.assertIn("phone_get_screen", tool_names)
            self.assertIn("phone_tap", tool_names)
            self.assertIn("phone_type_text", tool_names)
            self.assertEqual(len(tool_names), 12)

            # Call phone_get_screen via MCP and answer from simulated Android phone over E2EE WebSocket
            async def simulated_phone_rpc_responder():
                raw = await ws.receive_str()
                frame = json.loads(raw)
                self.assertEqual(frame["type"], "enc")
                self.assertEqual(frame["dir"], "c2p")
                self.assertEqual(frame["seq"], 1)
                req_payload = json.loads(decrypt(session_key, EncryptedEnvelope.from_dict(frame)))
                self.assertEqual(req_payload["kind"], "phone_rpc")
                self.assertEqual(req_payload["method"], "get_screen")
                rpc_id = req_payload["rpc_id"]

                reply_env = encrypt(
                    session_key,
                    json.dumps(
                        {
                            "kind": "phone_rpc_result",
                            "rpc_id": rpc_id,
                            "ok": True,
                            "data": {
                                "package_name": "com.android.settings",
                                "screen_width": 1080,
                                "screen_height": 2400,
                                "node_count": 1,
                                "ui_tree": '[0] TextView text="Wi-Fi" (click) center=(500,300)',
                                "screenshot_base64": "ZmFrZV9qcGVn",
                                "screenshot_mime_type": "image/jpeg",
                            },
                        }
                    ),
                    direction="p2c",
                    seq=2,
                )
                await ws.send_str(json.dumps({"type": "enc", **reply_env.to_dict()}))

            responder_task = asyncio.create_task(simulated_phone_rpc_responder())
            mcp_call_resp = await self.client.post(
                "/mcp",
                json={
                    "jsonrpc": "2.0",
                    "id": 3,
                    "method": "tools/call",
                    "params": {"name": "phone_get_screen", "arguments": {"include_screenshot": True}},
                },
            )
            await responder_task
            self.assertEqual(mcp_call_resp.status, 200)
            mcp_body = await mcp_call_resp.json()
            self.assertFalse(mcp_body["result"]["isError"])
            content = mcp_body["result"]["content"]
            self.assertEqual(len(content), 2)
            self.assertEqual(content[0]["type"], "text")
            self.assertIn("com.android.settings", content[0]["text"])
            self.assertEqual(content[1]["type"], "image")
            self.assertEqual(content[1]["mimeType"], "image/jpeg")
            self.assertEqual(content[1]["data"], "ZmFrZV9qcGVn")


if __name__ == "__main__":
    unittest.main()
