"""Manual release checks. No device or pairing information is sent to GitHub."""
from __future__ import annotations

import re

import httpx

VERSION = "1.2.0"
REPO = "SimpleIntUser/bridge"
RELEASES = f"https://github.com/{REPO}/releases"
LATEST = f"https://api.github.com/repos/{REPO}/releases/latest"


def version_tuple(version: str) -> tuple[int, ...]:
    component = r"(?:0|[1-9][0-9]{0,8})"
    if not re.fullmatch(rf"{component}\.{component}\.{component}", version):
        raise ValueError("Invalid version")
    return tuple(map(int, version.split(".")))


def parse_release(data: dict, current: str = VERSION) -> dict:
    tag = data["tag_name"]
    if data["draft"] is not False or data["prerelease"] is not False or not tag.startswith("v"):
        raise ValueError("Stable releases only")
    latest = tag[1:]
    result = {"current": current, "latest": latest, "download": None}
    if version_tuple(latest) > version_tuple(current):
        expected = f"{RELEASES}/download/{tag}/bridge-windows.zip"
        if not any(asset.get("name") == "bridge-windows.zip" and asset.get("state") == "uploaded"
                   and asset.get("browser_download_url") == expected for asset in data["assets"]):
            raise ValueError("Windows archive unavailable")
        result["download"] = expected
    return result


async def latest_release() -> dict:
    async with httpx.AsyncClient(timeout=12, follow_redirects=False) as client:
        response = await client.get(LATEST, headers={
            "User-Agent": f"bridge-windows/{VERSION}",
            "Accept": "application/vnd.github+json",
        })
        response.raise_for_status()
        return parse_release(response.json())
