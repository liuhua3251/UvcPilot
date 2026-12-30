#!/usr/bin/env python3
"""Build a ready-to-copy MicroPython button directory without touching a device."""
import argparse
from pathlib import Path
import re
import sys

from make_pairing import create_pairing_directory

ROOT = Path(__file__).resolve().parents[1]
PROFILES = {
    # pin id, local name, switch
    "esp32-s3": (0, "S3-Camera", "BOOT"),
    "esp32": (0, "UvcPilot-ESP32", "BOOT"),
    "esp32-c3": (9, "UvcPilot-C3", "BOOT"),
    "esp32-c6": (9, "UvcPilot-C6", "BOOT"),
    "pico-w": (15, "UvcPilot-PicoW", "GP15 to GND"),
    "pico-2-w": (15, "UvcPilot-Pico2W", "GP15 to GND"),
    "custom": (None, "UvcPilot-Button", "supply --pin"),
}


def pin_id(value):
    if value.isascii() and value.isdecimal() and 0 <= int(value) <= 255:
        return int(value)
    if re.fullmatch(r"[A-Za-z][A-Za-z0-9_]{0,23}", value):
        return value
    raise argparse.ArgumentTypeError("expected GPIO 0..255 or a machine.Pin name such as D2")


def render(board, pin=None, active="low", pull="auto", name=None):
    default_pin, default_name, _ = PROFILES[board]
    pin = default_pin if pin is None else pin_id(str(pin))
    if pin is None:
        raise ValueError("custom needs a pin number or board pin name (--pin)")
    name = default_name if name is None else name
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,28}", name):
        raise ValueError("name must be 1..29 ASCII letters, digits, dots, underscores or hyphens")
    if active not in ("low", "high") or pull not in ("auto", "up", "down", "none"):
        raise ValueError("invalid input configuration")
    if pull == "auto":
        pull = "up" if active == "low" else "down"
    if (active, pull) in (("low", "down"), ("high", "up")):
        raise ValueError("pull must hold the button at its inactive level")
    source = (ROOT / "firmware/main.py").read_text(encoding="utf-8")
    start = source.index("# BEGIN BOARD SETTINGS")
    end = source.index("# END BOARD SETTINGS", start)
    settings = ("# BEGIN BOARD SETTINGS\n"
                f"BOARD = {board!r}\n"
                f"BUTTON_PIN = {pin!r}\n"
                f"PRESSED_LEVEL = {int(active == 'high')}\n"
                f"BUTTON_PULL = {pull!r}\n"
                f"DEVICE_NAME = {name!r}\n")
    return source[:start] + settings + source[end:]


def prepare(directory, source, firmware_only):
    directory = Path(directory).expanduser().absolute()
    try:
        directory.resolve().relative_to(ROOT)
    except ValueError:
        pass
    else:
        if not firmware_only:
            raise ValueError("choose a private directory outside the source tree")
    if firmware_only:
        directory.mkdir(mode=0o700)
    else:
        create_pairing_directory(str(directory))
    path = directory / "main.py"
    with path.open("x", encoding="utf-8") as handle:
        handle.write(source)
    return directory


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", nargs="?", type=Path, help="new output directory")
    parser.add_argument("--list", action="store_true", help="show board profiles")
    parser.add_argument("--board", choices=PROFILES)
    parser.add_argument("--pin", type=pin_id, help="override the preset pin")
    parser.add_argument("--active", choices=("low", "high"), default="low")
    parser.add_argument("--pull", choices=("auto", "up", "down", "none"), default="auto")
    parser.add_argument("--name", help="BLE scan response name, up to 29 ASCII bytes")
    parser.add_argument("--firmware-only", action="store_true", help="keep existing pairing, write main.py only")
    args = parser.parse_args()
    if args.list:
        for board, (pin, _, label) in PROFILES.items():
            print("{:12} {:8} {}".format(board, "-" if pin is None else "GPIO" + str(pin), label))
        return 0
    if args.directory is None or not args.board:
        parser.error("--board and a new output directory are required (see --list)")
    try:
        source = render(args.board, args.pin, args.active, args.pull, args.name)
        path = prepare(args.directory, source, args.firmware_only)
    except (OSError, ValueError) as exc:
        parser.error(str(exc))
    print("Board:", args.board, "| output:", path)
    print("Copy main.py to the board." if args.firmware_only else
          "Board: main.py + ble_secret.py | Phone: import uvcpilot-pairing.txt privately.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
