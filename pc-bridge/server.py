"""
bridge Server (WebSocket E2EE Tunnel + Localhost Web Dashboard).

Run:
    python server.py --port 8765

Security model:
- Web Dashboard (/), key rotation (/api/rotate-pairing), and MCP transports
  are strictly restricted to localhost (127.0.0.1 / ::1).
- LAN devices can only access /api/pair-info (public key + salt) and /ws (strict E2EE auth).
- All commands and telemetry between Phone and PC are encrypted with AES-256-GCM + replay protection.
"""

from __future__ import annotations

import argparse
import asyncio
import base64
import json
import secrets
import socket
import sys
import time
import uuid
from pathlib import Path
from typing import Any, Optional

from aiohttp import WSMsgType, web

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
    generate_pairing_code,
    normalize_pairing_code,
)
from mcp_tools import MCP_TOOLS, handle_mcp_request, validate_rpc
from qr_svg import generate_qr_svg
from updates import VERSION, latest_release
import httpx

BASE_DIR = Path(__file__).resolve().parent


def detect_lan_ip() -> str:
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            return s.getsockname()[0]
    except Exception:
        return "127.0.0.1"


def is_localhost(request: web.Request) -> bool:
    if request.remote not in ("127.0.0.1", "::1"):
        return False
    address = request.transport.get_extra_info("sockname") if request.transport else None
    if not address:
        return False
    port = address[1]
    suffix = "" if port == 80 else f":{port}"
    hosts = {f"{host}{suffix}" for host in ("127.0.0.1", "localhost", "[::1]")}
    host = request.host.lower()
    origins = request.headers.getall("Origin", [])
    return host in hosts and (not origins or origins == [f"http://{host}"])


class BridgeServer:
    def __init__(self, port: int, *, vault_path: Path | None = None):
        self.port = port
        self.pc_name = socket.gethostname()
        self.lan_ip = detect_lan_ip()
        self.vault = PairedDeviceVault(vault_path or BASE_DIR / ".phoneagent_vault.json")

        # Ephemeral pairing session (rotated on startup or via dashboard)
        self.pc_priv_key = generate_ec_keypair()
        self.pc_pub_b64 = encode_public_key(self.pc_priv_key)
        self.pairing_salt = secrets.token_bytes(16)
        self.pairing_code = generate_pairing_code()
        self.pairing_used = False

        # Active phone WebSocket session
        self.phone_ws: Optional[web.WebSocketResponse] = None
        self.session_key: Optional[bytes] = None
        self.connected_device_id: Optional[str] = None
        self.connected_device_name: Optional[str] = None
        self.active_fingerprint: str = ""
        self.phone_status: Optional[dict] = None
        self.send_seq: int = 1
        self.last_recv_seq: int = 0

        # Pending MCP/RPC calls to smartphone (rpc_id -> Future)
        self.pending_rpcs: dict[str, asyncio.Future] = {}

        # Localhost dashboard WebSockets
        self.ui_sockets: set[web.WebSocketResponse] = set()

        # Load last fingerprint if any paired device exists
        saved = self.vault.load_all()
        if saved:
            first = next(iter(saved.values()))
            self.active_fingerprint = first.get("fingerprint", "")

    @property
    def ws_url(self) -> str:
        return f"ws://{self.lan_ip}:{self.port}/ws"

    def rotate_pairing(self, clear_vault: bool = True) -> None:
        if clear_vault:
            self.vault.clear_all()
            self.active_fingerprint = ""
            self._detach_phone()

        self.pc_priv_key = generate_ec_keypair()
        self.pc_pub_b64 = encode_public_key(self.pc_priv_key)
        self.pairing_salt = secrets.token_bytes(16)
        self.pairing_code = generate_pairing_code()
        self.pairing_used = False

    def dashboard_state_dict(self) -> dict:
        salt_b64 = base64.b64encode(self.pairing_salt).decode("ascii")
        token = encode_pairing_token(
            ws_url=self.ws_url,
            pc_pub_b64=self.pc_pub_b64,
            code=self.pairing_code,
            salt_b64=salt_b64,
            pc_name=self.pc_name,
        )
        return {
            "pc_name": self.pc_name,
            "version": VERSION,
            "lan_host": f"{self.lan_ip}:{self.port}",
            "ws_url": self.ws_url,
            "mcp_url": f"http://127.0.0.1:{self.port}/mcp",
            "mcp_stdio": {"mcpServers": {"bridge": {
                "command": sys.executable,
                "args": [str(BASE_DIR / "mcp_server.py"), "--bridge-url", f"http://127.0.0.1:{self.port}"],
            }}},
            "tool_count": len(MCP_TOOLS),
            "pairing_code": "" if self.pairing_used else self.pairing_code,
            "pairing_token": "" if self.pairing_used else token,
            "qr_svg": "" if self.pairing_used else generate_qr_svg(token),
            "connected": self.phone_ws is not None and not self.phone_ws.closed and self.session_key is not None,
            "connected_device_name": self.connected_device_name,
            "fingerprint": self.active_fingerprint,
            "paired_count": len(self.vault.load_all()),
            "phone_status": self.phone_status,
        }

    async def broadcast_ui(self, payload: dict) -> None:
        dead = []
        raw = json.dumps(payload, ensure_ascii=False)
        for ws in list(self.ui_sockets):
            try:
                await ws.send_str(raw)
            except Exception:
                dead.append(ws)
        for ws in dead:
            self.ui_sockets.discard(ws)

    async def broadcast_state(self) -> None:
        await self.broadcast_ui({"type": "state", "state": self.dashboard_state_dict()})

    async def send_encrypted_to_phone(self, payload: dict) -> bool:
        if not self.phone_ws or self.phone_ws.closed or not self.session_key:
            return False
        seq = self.send_seq
        self.send_seq += 1
        env = encrypt(
            session_key=self.session_key,
            plaintext_utf8=json.dumps(payload, ensure_ascii=False),
            direction="c2p",
            seq=seq,
        )
        wire = {"type": "enc", **env.to_dict()}
        try:
            await self.phone_ws.send_str(json.dumps(wire))
        except ConnectionError:
            return False
        return True

    async def call_phone_rpc(
        self,
        method: str,
        params: Optional[dict[str, Any]] = None,
        timeout: float = 25.0,
    ) -> dict[str, Any]:
        if not self.phone_ws or self.phone_ws.closed or not self.session_key:
            return {
                "ok": False,
                "error": "Смартфон не подключён по E2EE. Откройте http://127.0.0.1:"
                f"{self.port} и свяжите смартфон с ПК.",
            }

        rpc_id = str(uuid.uuid4())
        loop = asyncio.get_running_loop()
        fut: asyncio.Future = loop.create_future()
        self.pending_rpcs[rpc_id] = fut

        try:
            await self.broadcast_ui({
                "type": "log", "cls": "user", "meta": "MCP → Смартфон (E2EE)", "text": method,
            })
            if fut.done():
                return fut.result()
            sent = await self.send_encrypted_to_phone(
                {
                    "kind": "phone_rpc",
                    "rpc_id": rpc_id,
                    "method": method,
                    "params": params or {},
                }
            )
            if not sent:
                return {"ok": False, "error": "Не удалось отправить E2EE-команду на смартфон"}
            result = await asyncio.wait_for(fut, timeout=timeout)
            await self.broadcast_ui({
                "type": "log", "cls": "assistant" if result.get("ok") else "error",
                "meta": "Ответ телефона", "text": f"phone_{method} · " + ("выполнено" if result.get("ok") else "ошибка"),
            })
            return result
        except asyncio.TimeoutError:
            return {"ok": False, "error": f"Таймаут ожидания ответа смартфона на {method} ({timeout}s)"}
        finally:
            self.pending_rpcs.pop(rpc_id, None)

    # --- HTTP Handlers ---

    async def handle_index(self, request: web.Request) -> web.Response:
        if not is_localhost(request):
            return web.Response(status=403, text="Dashboard is accessible only from localhost.")
        html = (BASE_DIR / "dashboard.html").read_text(encoding="utf-8")
        return web.Response(text=html, content_type="text/html")

    async def handle_pair_info(self, request: web.Request) -> web.Response:
        # Public key + salt only; pairing code is never exposed over network
        return web.json_response(
            {
                "pc_name": self.pc_name,
                "pc_pub": self.pc_pub_b64,
                "salt": base64.b64encode(self.pairing_salt).decode("ascii"),
                "ws": self.ws_url,
            }
        )

    async def handle_dashboard_state(self, request: web.Request) -> web.Response:
        if not is_localhost(request):
            return web.json_response({"error": "Localhost only"}, status=403)
        return web.json_response(self.dashboard_state_dict(), headers={"Cache-Control": "no-store"})

    async def handle_rotate_pairing(self, request: web.Request) -> web.Response:
        if not is_localhost(request):
            return web.json_response({"error": "Localhost only"}, status=403)
        self.rotate_pairing(clear_vault=True)
        await self.broadcast_state()
        return web.json_response(self.dashboard_state_dict())

    async def handle_updates(self, request: web.Request) -> web.Response:
        if not is_localhost(request):
            return web.json_response({"error": "Localhost only"}, status=403)
        try:
            result = await latest_release()
        except (httpx.HTTPError, ValueError, TypeError, KeyError, AttributeError):
            return web.json_response({"error": "Не удалось проверить релиз GitHub"}, status=502)
        return web.json_response(result, headers={"Cache-Control": "no-store"})

    async def handle_phone_rpc(self, request: web.Request) -> web.Response:
        if not is_localhost(request):
            return web.json_response({"error": "Localhost only"}, status=403)
        try:
            body = await request.json()
        except Exception:
            return web.json_response({"ok": False, "error": "Invalid JSON"}, status=400)

        if not isinstance(body, dict) or not isinstance(body.get("method"), str) or not isinstance(body.get("params", {}), dict):
            return web.json_response({"ok": False, "error": "Invalid RPC request"}, status=400)
        method = body["method"].strip()
        params = body.get("params") if isinstance(body.get("params"), dict) else {}
        error = validate_rpc(method, params)
        if error:
            return web.json_response({"ok": False, "error": error}, status=400)

        result = await self.call_phone_rpc(method=method, params=params)
        status = 200 if result.get("ok") else 502
        return web.json_response(result, status=status)

    async def handle_mcp_http(self, request: web.Request) -> web.Response:
        """Streamable HTTP MCP JSON-RPC 2.0 endpoint (localhost-only)."""
        if not is_localhost(request):
            return web.json_response({"error": "Localhost only"}, status=403)
        try:
            body = await request.json()
        except Exception:
            return web.json_response(
                {"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": "Parse error"}},
                status=400,
            )

        response = await handle_mcp_request(body, self.call_phone_rpc)
        if response is None:
            return web.Response(status=202)
        return web.json_response(response)

    async def handle_ws_ui(self, request: web.Request) -> web.WebSocketResponse:
        if not is_localhost(request):
            raise web.HTTPForbidden(text="Localhost only")
        ws = web.WebSocketResponse()
        await ws.prepare(request)
        self.ui_sockets.add(ws)
        await ws.send_str(json.dumps({"type": "state", "state": self.dashboard_state_dict()}, ensure_ascii=False))
        try:
            async for _ in ws:
                pass
        finally:
            self.ui_sockets.discard(ws)
        return ws

    # --- Phone E2EE WebSocket ---

    async def handle_ws_phone(self, request: web.Request) -> web.WebSocketResponse:
        ws = web.WebSocketResponse(heartbeat=25)
        await ws.prepare(request)

        authed_key: Optional[bytes] = None
        device_id: Optional[str] = None
        device_name: str = "Android"

        try:
            async for msg in ws:
                if msg.type != WSMsgType.TEXT:
                    continue
                try:
                    frame = json.loads(msg.data)
                except Exception:
                    continue

                if not isinstance(frame, dict):
                    continue
                ftype = frame.get("type")
                if authed_key is not None and (self.phone_ws is not ws or ftype != "enc"):
                    break

                if ftype == "pair_init":
                    if self.pairing_used:
                        await ws.send_str(
                            json.dumps(
                                {
                                    "type": "error",
                                    "message": "Одноразовый код уже использован. Сгенерируйте новый ключ на ПК.",
                                }
                            )
                        )
                        await ws.close()
                        break

                    try:
                        phone_pub = frame["phone_pub"]
                        device_id = str(frame["device_id"])
                        device_name = str(frame.get("device_name") or "Android")
                        proof = EncryptedEnvelope.from_dict(frame["proof"])
                        if proof.dir != "p2c" or proof.seq != 0:
                            raise ValueError("Invalid proof metadata")

                        derived = derive_session_key(
                            my_private_key=self.pc_priv_key,
                            peer_public_key_b64=phone_pub,
                            salt=self.pairing_salt,
                            pairing_code=self.pairing_code,
                        )
                        plain = decrypt(derived, proof)
                        proof_json = json.loads(plain)
                        if not device_id or proof_json.get("device_id") != device_id or proof_json.get("hello") != "pair":
                            raise ValueError("Invalid pairing request")
                        if normalize_pairing_code(proof_json.get("code", "")) != normalize_pairing_code(
                            self.pairing_code
                        ):
                            raise ValueError("Pairing code mismatch")

                        fp = compute_fingerprint(derived)
                        self.vault.save_device(device_id, device_name, derived, fp)
                        self.pairing_used = True

                        ack_proof = encrypt(
                            session_key=derived,
                            plaintext_utf8=json.dumps({"ok": True, "pc_name": self.pc_name}, ensure_ascii=False),
                            direction="c2p",
                            seq=0,
                        )
                        await ws.send_str(
                            json.dumps(
                                {
                                    "type": "pair_ack",
                                    "pc_name": self.pc_name,
                                    "fingerprint": fp,
                                    "proof": ack_proof.to_dict(),
                                }
                            )
                        )

                        if not self.pairing_used or self.vault.get_device(device_id) is None:
                            break
                        authed_key = derived
                        self._attach_phone(ws, device_id, device_name, derived, fp)
                        await self.broadcast_ui(
                            {
                                "type": "log",
                                "cls": "assistant",
                                "meta": "E2EE Сопряжение завершено",
                                "text": f"Подключён смартфон: {device_name} (отпечаток {fp})",
                            }
                        )
                        await self.broadcast_state()
                    except Exception as exc:
                        await ws.send_str(
                            json.dumps(
                                {
                                    "type": "error",
                                    "message": f"Неверный код сопряжения или ошибка E2EE: {exc}",
                                }
                            )
                        )
                        await ws.close()
                        break

                elif ftype == "auth_init":
                    try:
                        device_id = str(frame["device_id"])
                        device_name = str(frame.get("device_name") or "Android")
                        rec = self.vault.get_device(device_id)
                        if not rec:
                            raise ValueError("Устройство не найдено в хранилище ПК. Выполните новое сопряжение.")
                        saved_key = base64.b64decode(rec["session_key_b64"])
                        proof = EncryptedEnvelope.from_dict(frame["proof"])
                        if proof.dir != "p2c" or proof.seq != 0:
                            raise ValueError("Invalid auth_init metadata")

                        plain = decrypt(saved_key, proof)
                        auth_json = json.loads(plain)
                        nonce = str(auth_json["auth"])
                        ts_ms = int(auth_json.get("ts", 0))
                        if abs(time.time() * 1000 - ts_ms) > 300_000:
                            raise ValueError("Время устройства отличается более чем на 5 минут")

                        ack_proof = encrypt(
                            session_key=saved_key,
                            plaintext_utf8=json.dumps({"ok": True, "nonce": nonce}),
                            direction="c2p",
                            seq=0,
                        )
                        await ws.send_str(json.dumps({"type": "auth_ack", "proof": ack_proof.to_dict()}))

                        if self.vault.get_device(device_id) != rec:
                            break
                        authed_key = saved_key
                        fp = rec.get("fingerprint") or compute_fingerprint(saved_key)
                        self._attach_phone(ws, device_id, device_name, saved_key, fp)
                        await self.broadcast_ui(
                            {
                                "type": "log",
                                "cls": "assistant",
                                "meta": "E2EE Подключение",
                                "text": f"Смартфон {device_name} повторно подключён по зашифрованному ключу.",
                            }
                        )
                        await self.broadcast_state()
                    except Exception as exc:
                        await ws.send_str(json.dumps({"type": "error", "message": str(exc)}))
                        await ws.close()
                        break

                elif ftype == "enc":
                    if not authed_key:
                        continue
                    try:
                        env = EncryptedEnvelope.from_dict(frame)
                        if env.dir != "p2c" or env.seq <= self.last_recv_seq:
                            continue
                        plaintext = decrypt(authed_key, env)
                        self.last_recv_seq = env.seq
                        payload = json.loads(plaintext)
                        await self._handle_phone_payload(payload)
                    except Exception:
                        continue
        finally:
            if self.phone_ws is ws:
                self._detach_phone()
                await self.broadcast_ui(
                    {
                        "type": "log",
                        "cls": "",
                        "meta": "Отключение",
                        "text": "Смартфон отключился от ПК-моста.",
                    }
                )
                await self.broadcast_state()
        return ws

    def _detach_phone(self) -> None:
        old = self.phone_ws
        self.phone_ws = None
        self.session_key = None
        self.connected_device_id = None
        self.connected_device_name = None
        self.phone_status = None
        for fut in self.pending_rpcs.values():
            if not fut.done():
                fut.set_result({"ok": False, "error": "Соединение со смартфоном закрыто"})
        self.pending_rpcs.clear()
        if old is not None and not old.closed:
            asyncio.create_task(old.close(code=1000, message=b"Session ended"))

    def _attach_phone(
        self,
        ws: web.WebSocketResponse,
        device_id: str,
        device_name: str,
        key: bytes,
        fingerprint: str,
    ) -> None:
        self._detach_phone()
        self.phone_ws = ws
        self.connected_device_id = device_id
        self.connected_device_name = device_name
        self.session_key = key
        self.active_fingerprint = fingerprint
        self.send_seq = 1
        self.last_recv_seq = 0

    async def _handle_phone_payload(self, payload: dict) -> None:
        kind = payload.get("kind")

        if kind == "phone_status":
            self.phone_status = payload
            await self.broadcast_state()

        elif kind == "phone_rpc_result":
            rpc_id = str(payload.get("rpc_id") or "")
            fut = self.pending_rpcs.get(rpc_id)
            if fut and not fut.done():
                fut.set_result(
                    {
                        "ok": payload.get("ok") is True,
                        "data": payload.get("data"),
                        "error": payload.get("error"),
                    }
                )


def build_app(bridge: BridgeServer) -> web.Application:
    app = web.Application()
    app.router.add_get("/", bridge.handle_index)
    app.router.add_get("/api/pair-info", bridge.handle_pair_info)
    app.router.add_get("/api/dashboard-state", bridge.handle_dashboard_state)
    app.router.add_post("/api/rotate-pairing", bridge.handle_rotate_pairing)
    app.router.add_post("/api/updates", bridge.handle_updates)
    app.router.add_post("/api/phone-rpc", bridge.handle_phone_rpc)
    app.router.add_post("/mcp", bridge.handle_mcp_http)
    app.router.add_get("/ws", bridge.handle_ws_phone)
    app.router.add_get("/ws-ui", bridge.handle_ws_ui)
    return app


def main() -> None:
    parser = argparse.ArgumentParser(description="bridge E2EE Server")
    parser.add_argument("--port", type=int, default=8765, help="Port to listen on (default: 8765)")
    args = parser.parse_args()

    bridge = BridgeServer(port=args.port)
    app = build_app(bridge)

    print("=" * 64)
    print(f" bridge E2EE + MCP ({bridge.pc_name})")
    print("=" * 64)
    print(f" Веб-панель (откройте в браузере на ПК): http://127.0.0.1:{args.port}")
    print(f" MCP HTTP endpoint (localhost)        : http://127.0.0.1:{args.port}/mcp")
    print(f" MCP stdio скрипт                     : {BASE_DIR / 'mcp_server.py'}")
    print(f" Адрес для смартфона в локальной сети : {bridge.lan_ip}:{args.port}")
    print(" Откройте веб-панель, чтобы увидеть код сопряжения.")
    print("=" * 64)

    web.run_app(app, host="0.0.0.0", port=args.port, print=None)


if __name__ == "__main__":
    main()
