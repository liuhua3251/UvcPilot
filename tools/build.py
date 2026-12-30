#!/usr/bin/env python3
"""Standalone ARM64 build using the Android SDK and a local development key."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import urllib.request
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[1]
MAIN = ROOT / "app/src/main"
PACKAGE = "org.uvcpilot.camera"
ANDROID = "{http://schemas.android.com/apk/res/android}"
TOOLS = "{http://schemas.android.com/tools}"
DEPS = {
    "uvc.aar": ("com/herohan/UVCAndroid/1.0.13/UVCAndroid-1.0.13.aar",
                "4f1295a6c6b5e8590fb7dde3c60f30a94166db45c2d07efa63c85d5da8bfff17"),
    "hutool.jar": ("cn/hutool/hutool-core/5.8.35/hutool-core-5.8.35.jar",
                   "69fb13e89d17fd0f254a77fd5c1df4783151a8d90999d0288d0732da6f82365e")
}


def run(*args):
    subprocess.run([str(a) for a in args], check=True)


def cached(folder, name, offline):
    rel, digest = DEPS[name]
    target = folder / name
    if not target.exists() and not offline:
        with urllib.request.urlopen("https://repo.maven.apache.org/maven2/" + rel, timeout=60) as r:
            data = r.read()
        if hashlib.sha256(data).hexdigest() != digest:
            raise SystemExit("Unexpected checksum for " + name)
        target.write_bytes(data)
    if not target.is_file() or hashlib.sha256(target.read_bytes()).hexdigest() != digest:
        raise SystemExit("Missing or invalid dependency: " + str(target))
    return target


def manifest(out):
    ET.register_namespace("android", ANDROID[1:-1])
    doc = ET.parse(MAIN / "AndroidManifest.xml")
    root = doc.getroot()
    root.set("package", PACKAGE)
    for item in list(root):
        if item.get(TOOLS + "node") == "remove":
            root.remove(item)
    root.insert(0, ET.Element("uses-sdk", {ANDROID+"minSdkVersion": "31", ANDROID+"targetSdkVersion": "35"}))
    root.find("application").set(ANDROID + "extractNativeLibs", "true")
    doc.write(out, encoding="utf-8", xml_declaration=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true")
    args = parser.parse_args()
    sdk = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or ".")
    bt = Path(os.environ.get("BUILD_TOOLS", sdk / "build-tools/35.0.0"))
    api = Path(os.environ.get("ANDROID_JAR", sdk / "platforms/android-35/android.jar"))
    if not api.is_file() or not (bt/"aapt2").is_file():
        raise SystemExit("Set ANDROID_HOME to an SDK with Android 35 and Build Tools 35.0.0")
    cache = Path(os.environ.get("UVCPILOT_CACHE", Path.home() / ".cache/uvcpilot"))
    cache.mkdir(parents=True, exist_ok=True)
    aar = cached(cache, "uvc.aar", args.offline)
    hutool = cached(cache, "hutool.jar", args.offline)
    out = ROOT / "build"
    out.mkdir(exist_ok=True)
    apk = out / "UvcPilot-0.2.0-arm64.apk"
    with tempfile.TemporaryDirectory(prefix="uvcpilot-") as tmp:
        t = Path(tmp)
        lib = t / "uvc"
        with zipfile.ZipFile(aar) as z:
            z.extractall(lib)
        for sub in ("gen", "classes", "dex"):
            (t / sub).mkdir()
        manifest(t/"AndroidManifest.xml")
        run(bt/"aapt2", "compile", "--dir", lib/"res", "-o", t/"lib.zip")
        run(bt/"aapt2", "compile", "--dir", MAIN/"res", "-o", t/"app.zip")
        run(bt/"aapt2", "link", "-I", api, "-o", t/"base.apk", "--manifest", t/"AndroidManifest.xml",
            "--version-code", "2", "--version-name", "0.2.0", "--java", t/"gen",
            "--extra-packages", "com.serenegiant.uvccamera", t/"lib.zip", t/"app.zip")
        cp = os.pathsep.join(map(str, (lib/"classes.jar", hutool, bt/"core-lambda-stubs.jar")))
        sources = sorted((MAIN/"java").rglob("*.java")) + sorted((t/"gen").rglob("*.java"))
        run("javac", "-encoding", "UTF-8", "-source", "8", "-target", "8", "-bootclasspath", api,
            "-cp", cp, "-d", t/"classes", *sources)
        run("jar", "cf", t/"java.jar", "-C", t/"classes", ".")
        run(bt/"d8", "--min-api", "31", "--lib", api, "--output", t/"dex",
            t/"java.jar", lib/"classes.jar", hutool)
        with zipfile.ZipFile(t/"base.apk", "a", compression=zipfile.ZIP_DEFLATED) as z:
            for f in sorted((t/"dex").glob("*.dex")):
                z.write(f, f.name)
            for f in sorted((lib/"jni/arm64-v8a").glob("*.so")):
                z.write(f, "lib/arm64-v8a/" + f.name)
            for name in ("LICENSE", "THIRD_PARTY.md"):
                z.write(ROOT/name, "assets/" + name)
            for f in sorted((ROOT/"licenses").glob("*.txt")):
                z.write(f, "assets/licenses/" + f.name)
        run(bt/"zipalign", "-f", "4", t/"base.apk", t/"aligned.apk")
        home = Path.home() / ".local/share/UvcPilot"
        home.mkdir(mode=0o700, parents=True, exist_ok=True)
        key = home / "development.jks"
        if not key.exists():
            old = os.umask(0o077)
            try:
                run("keytool", "-genkeypair", "-keystore", key, "-alias", "uvcpilot", "-keyalg", "RSA",
                    "-keysize", "3072", "-validity", "3650", "-dname", "CN=UvcPilot Local Development",
                    "-storepass", "android", "-keypass", "android")
            finally:
                os.umask(old)
        run(bt/"apksigner", "sign", "--ks", key, "--ks-pass", "pass:android", "--out", t/"signed.apk", t/"aligned.apk")
        run(bt/"apksigner", "verify", "--verbose", t/"signed.apk")
        run(bt/"zipalign", "-c", "4", t/"signed.apk")
        run("python3", ROOT/"tools/check_apk.py", t/"signed.apk", bt/"aapt")
        shutil.copyfile(t/"signed.apk", apk)
    print(apk.name, hashlib.sha256(apk.read_bytes()).hexdigest())


if __name__ == "__main__":
    main()
