#!/usr/bin/env python3
"""Run host-side tests. Uses only temporary pairing keys and simulated hardware."""
import ast
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[1]
src = root / "app/src/main/java/org/uvcpilot/camera"


def run(*args, **kw):
    return subprocess.run(list(map(str, args)), cwd=root, check=True, **kw)


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def check_permissions():
    tree = ET.parse(root/"app/src/main/AndroidManifest.xml")
    perms = {p.get("{http://schemas.android.com/apk/res/android}name")
             for p in tree.findall("uses-permission")
             if p.get("{http://schemas.android.com/tools}node") != "remove"}
    require(perms == {"android.permission." + p for p in
                      ("CAMERA", "BLUETOOTH_SCAN", "BLUETOOTH_CONNECT")}, "Manifest permissions")
    print("Manifest allowlist passed")


def pairing(folder, classes):
    target = folder / "private"
    cmd = [sys.executable, "-B", "tools/make_pairing.py", target]
    result = run(*cmd, capture_output=True)
    secret = target / "ble_secret.py"
    phone = target / "uvcpilot-pairing.txt"
    source = ast.parse(secret.read_text(encoding="ascii"))
    raw = ast.literal_eval(source.body[0].value)
    require(isinstance(raw, bytes) and len(raw) == 32 and any(raw), "Invalid board key")
    require(raw.hex().encode() not in result.stdout + result.stderr, "Unexpected secret output")
    if os.name == "posix":
        for path in (target, secret, phone):
            require(path.stat().st_mode & 0o077 == 0, "Private path has broad permissions")
    before = [f.read_bytes() for f in (phone, secret)]
    second = subprocess.run(list(map(str, cmd)), cwd=root, capture_output=True)
    require(second.returncode != 0 and before == [f.read_bytes() for f in (phone, secret)], "Overwrote an existing key")
    run("java", "-cp", classes, "org.uvcpilot.camera.PairingTest", phone, input=raw)


if __name__ == "__main__":
    check_permissions()
    run(sys.executable, "-B", "firmware/test_main.py")
    run(sys.executable, "-B", "firmware/test_profiles.py")
    run(sys.executable, "-B", "tests/test_remote_tools.py")
    with tempfile.TemporaryDirectory() as tmp:
        directory = Path(tmp)
        run("javac", "-encoding", "UTF-8", "-d", directory, src/"Pairing.java", src/"CaptureState.java", src/"ShortcutButton.java", src/"SharePolicy.java",
            *sorted((root/"tests").glob("*.java")))
        pairing(directory, directory)
        run("java", "-ea", "-cp", directory, "org.uvcpilot.camera.CaptureStateTest")
        run("java", "-ea", "-cp", directory, "org.uvcpilot.camera.ShortcutButtonTest")
        run("java", "-ea", "-cp", directory, "org.uvcpilot.camera.PhotoStateTest")
        run("java", "-ea", "-cp", directory, "org.uvcpilot.camera.SharePolicyTest")
