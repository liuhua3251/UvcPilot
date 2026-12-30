#!/usr/bin/env python3
"""Check the final APK, including permissions contributed by third-party AARs."""
import re
import subprocess
import sys
import zipfile

apk, aapt = sys.argv[1:]
def dump(kind):
    return subprocess.check_output([aapt, "dump", kind, apk], text=True)

permissions = set(re.findall(r"uses-permission(?:-sdk-\d+)?: name='([^']+)'", dump("permissions")))
expected = {"android.permission." + name for name in ("CAMERA", "BLUETOOTH_SCAN", "BLUETOOTH_CONNECT")}
if permissions != expected:
    raise SystemExit("Unexpected permission set: " + repr(permissions))
info = dump("badging")
if "package: name='org.uvcpilot.camera'" not in info or "launchable-activity: name='org.uvcpilot.camera.MainActivity'" not in info:
    raise SystemExit("Unexpected application or launcher")
with zipfile.ZipFile(apk) as z:
    for name in ("classes.dex", "lib/arm64-v8a/libUVCCamera.so", "lib/arm64-v8a/libuvc.so"):
        if name not in z.namelist():
            raise SystemExit("Missing APK entry: " + name)
    if any(x.endswith((".jks", ".keystore", ".pem", ".py", ".mp4", "-pairing.txt")) for x in z.namelist()):
        raise SystemExit("Non-distributable APK content")
print("APK checked:", ", ".join(sorted(permissions)))
