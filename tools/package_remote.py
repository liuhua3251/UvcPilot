#!/usr/bin/env python3
"""Export a board-only kit using a fixed allowlist. Never package pairing material."""
from pathlib import Path
from zipfile import ZipFile, ZIP_DEFLATED
from prepare_remote import PROFILES, render

ROOT = Path(__file__).resolve().parents[1]
KIT = "UvcPilot-remote/"
FILES = ("LICENSE", "docs/REMOTE.md", "docs/PROTOCOL.md", "firmware/main.py",
         "firmware/circuitpython/code.py", "tools/make_pairing.py", "tools/prepare_remote.py")


def build():
    out = ROOT / "dist" / "UvcPilot-0.2.0-remote.zip"
    out.parent.mkdir(exist_ok=True)
    with ZipFile(out, "w", compression=ZIP_DEFLATED) as bundle:
        for name in FILES:
            bundle.write(ROOT / name, KIT + name)
        bundle.writestr(KIT + "README.md",
                        "# UvcPilot 0.2.0 遥控器安装包\n\n"
                        "第一次使用请看 [安装与接线](docs/REMOTE.md)。电脑需 Python 3.9 或更高版本。\n\n"
                        "已有配对时可用 presets 中对应型号的 main.py。新板请先生成自己的配对文件。\n\n"
                        "这些是 MicroPython 或 CircuitPython 脚本，需要先在板上安装相应运行环境。\n")
        for profile in PROFILES:
            if profile != "custom":
                bundle.writestr(KIT + "presets/" + profile + "/main.py", render(profile))
    print(out.name)


if __name__ == "__main__":
    build()
