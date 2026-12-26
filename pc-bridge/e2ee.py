"""
bridge E2EE Cryptography & Windows DPAPI Vault.

Byte-for-byte compatible with Android's `com.phoneagent.app.crypto.E2eeCrypto`:
- Key agreement: ECDH over NIST P-256 (secp256r1), X.509 SPKI DER public keys
- Key derivation: RFC 5869 HKDF-SHA256 -> 32-byte AES-256 key
- Cipher: AES-256-GCM with 12-byte random IV, 128-bit tag, AAD = "pa1:<dir>:<seq>"
"""

from __future__ import annotations

import base64
import ctypes
import ctypes.wintypes
import hashlib
import json
import os
import re
import secrets
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Optional

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF


@dataclass
class EncryptedEnvelope:
    dir: str
    seq: int
    iv_b64: str
    ct_b64: str

    def to_dict(self) -> dict:
        return {
            "dir": self.dir,
            "seq": self.seq,
            "iv": self.iv_b64,
            "ct": self.ct_b64,
        }

    @classmethod
    def from_dict(cls, data: dict) -> "EncryptedEnvelope":
        return cls(
            dir=str(data["dir"]),
            seq=int(data["seq"]),
            iv_b64=str(data["iv"]),
            ct_b64=str(data["ct"]),
        )


def generate_ec_keypair() -> ec.EllipticCurvePrivateKey:
    return ec.generate_private_key(ec.SECP256R1())


def encode_public_key(private_key: ec.EllipticCurvePrivateKey) -> str:
    spki_der = private_key.public_key().public_bytes(
        encoding=serialization.Encoding.DER,
        format=serialization.PublicFormat.SubjectPublicKeyInfo,
    )
    return base64.b64encode(spki_der).decode("ascii")


def normalize_pairing_code(code: str) -> str:
    return re.sub(r"[^A-Z0-9]", "", code.upper())


def generate_pairing_code() -> str:
    alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    part1 = "".join(secrets.choice(alphabet) for _ in range(3))
    part2 = "".join(secrets.choice(alphabet) for _ in range(3))
    return f"{part1}-{part2}"


def derive_session_key(
    my_private_key: ec.EllipticCurvePrivateKey,
    peer_public_key_b64: str,
    salt: bytes,
    pairing_code: str,
) -> bytes:
    peer_der = base64.b64decode(peer_public_key_b64.strip())
    peer_pub = serialization.load_der_public_key(peer_der)
    if not isinstance(peer_pub, ec.EllipticCurvePublicKey):
        raise ValueError("Peer key is not an EllipticCurvePublicKey")

    shared_secret = my_private_key.exchange(ec.ECDH(), peer_pub)
    info = f"PhoneAgent-E2EE-v1:{normalize_pairing_code(pairing_code)}".encode("utf-8")
    hkdf = HKDF(
        algorithm=hashes.SHA256(),
        length=32,
        salt=salt if salt else bytes(32),
        info=info,
    )
    return hkdf.derive(shared_secret)


def encrypt(
    session_key: bytes,
    plaintext_utf8: str,
    direction: str,
    seq: int,
    fixed_iv: Optional[bytes] = None,
) -> EncryptedEnvelope:
    iv = fixed_iv if fixed_iv is not None else secrets.token_bytes(12)
    aad = f"pa1:{direction}:{seq}".encode("utf-8")
    ct = AESGCM(session_key).encrypt(iv, plaintext_utf8.encode("utf-8"), aad)
    return EncryptedEnvelope(
        dir=direction,
        seq=seq,
        iv_b64=base64.b64encode(iv).decode("ascii"),
        ct_b64=base64.b64encode(ct).decode("ascii"),
    )


def decrypt(session_key: bytes, envelope: EncryptedEnvelope) -> str:
    iv = base64.b64decode(envelope.iv_b64)
    ct = base64.b64decode(envelope.ct_b64)
    aad = f"pa1:{envelope.dir}:{envelope.seq}".encode("utf-8")
    pt = AESGCM(session_key).decrypt(iv, ct, aad)
    return pt.decode("utf-8")


def compute_fingerprint(session_key: bytes) -> str:
    digest = hashlib.sha256(session_key + b"fingerprint").digest()
    hex_str = digest[:8].hex().upper()
    return "-".join(hex_str[i : i + 4] for i in range(0, 16, 4))


def encode_pairing_token(ws_url: str, pc_pub_b64: str, code: str, salt_b64: str, pc_name: str) -> str:
    payload = json.dumps(
        {
            "ws": ws_url,
            "pc_pub": pc_pub_b64,
            "code": normalize_pairing_code(code),
            "salt": salt_b64,
            "pc_name": pc_name,
        },
        separators=(",", ":"),
        ensure_ascii=False,
    ).encode("utf-8")
    b64url = base64.urlsafe_b64encode(payload).decode("ascii")
    return f"pa1://pair?d={b64url}"


# --- Windows DPAPI Encrypted Vault ---


class _DATA_BLOB(ctypes.Structure):
    _fields_ = [
        ("cbData", ctypes.wintypes.DWORD),
        ("pbData", ctypes.POINTER(ctypes.c_char)),
    ]


def _dpapi_protect(raw: bytes) -> bytes:
    if sys.platform != "win32":
        return raw
    crypt32 = ctypes.windll.crypt32
    kernel32 = ctypes.windll.kernel32
    in_buf = ctypes.create_string_buffer(raw, len(raw))
    in_blob = _DATA_BLOB(len(raw), in_buf)
    out_blob = _DATA_BLOB()
    if not crypt32.CryptProtectData(
        ctypes.byref(in_blob),
        "PhoneAgentE2EEVault",
        None,
        None,
        None,
        0x01,  # CRYPTPROTECT_UI_FORBIDDEN
        ctypes.byref(out_blob),
    ):
        raise OSError("Windows DPAPI CryptProtectData failed")
    try:
        return ctypes.string_at(out_blob.pbData, out_blob.cbData)
    finally:
        kernel32.LocalFree(out_blob.pbData)


def _dpapi_unprotect(protected: bytes) -> bytes:
    if sys.platform != "win32":
        return protected
    crypt32 = ctypes.windll.crypt32
    kernel32 = ctypes.windll.kernel32
    in_buf = ctypes.create_string_buffer(protected, len(protected))
    in_blob = _DATA_BLOB(len(protected), in_buf)
    out_blob = _DATA_BLOB()
    if not crypt32.CryptUnprotectData(
        ctypes.byref(in_blob),
        None,
        None,
        None,
        None,
        0x01,
        ctypes.byref(out_blob),
    ):
        raise OSError("Windows DPAPI CryptUnprotectData failed")
    try:
        return ctypes.string_at(out_blob.pbData, out_blob.cbData)
    finally:
        kernel32.LocalFree(out_blob.pbData)


class PairedDeviceVault:
    """Persists paired phone session keys encrypted at rest with Windows DPAPI."""

    def __init__(self, vault_path: Path):
        self.vault_path = vault_path

    def load_all(self) -> dict[str, dict]:
        if not self.vault_path.exists():
            return {}
        try:
            wrapper = json.loads(self.vault_path.read_text(encoding="utf-8"))
            blob = base64.b64decode(wrapper["blob"])
            raw = _dpapi_unprotect(blob) if wrapper.get("dpapi") else blob
            return json.loads(raw.decode("utf-8"))
        except Exception:
            return {}

    def save_device(self, device_id: str, device_name: str, session_key: bytes, fingerprint: str) -> None:
        devices = self.load_all()
        devices[device_id] = {
            "device_id": device_id,
            "device_name": device_name,
            "session_key_b64": base64.b64encode(session_key).decode("ascii"),
            "fingerprint": fingerprint,
        }
        self._write_all(devices)

    def get_device(self, device_id: str) -> Optional[dict]:
        return self.load_all().get(device_id)

    def clear_all(self) -> None:
        if self.vault_path.exists():
            self.vault_path.unlink(missing_ok=True)

    def _write_all(self, devices: dict[str, dict]) -> None:
        raw = json.dumps(devices, ensure_ascii=False).encode("utf-8")
        use_dpapi = sys.platform == "win32"
        blob = _dpapi_protect(raw) if use_dpapi else raw
        wrapper = {
            "dpapi": use_dpapi,
            "blob": base64.b64encode(blob).decode("ascii"),
        }
        self.vault_path.parent.mkdir(parents=True, exist_ok=True)
        self.vault_path.write_text(json.dumps(wrapper, indent=2), encoding="utf-8")
        if sys.platform != "win32":
            os.chmod(self.vault_path, 0o600)
