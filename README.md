# UvcPilot

English | [简体中文](README.zh-CN.md)

[![License: MIT](docs/badges/license-mit.svg)](LICENSE)
[![CI: liuhua3251/UvcPilot](docs/badges/ci.svg)](.github/workflows/ci.yml)
![Android 12+ ARM64](docs/badges/android-arm64.svg)
[![Remote: MicroPython & CircuitPython](docs/badges/remote-python.svg)](docs/REMOTE.md)

**UvcPilot** turns an Android 12+ phone into a local-first USB UVC camera monitor, JPEG still camera, and guaranteed-silent MP4 recorder—with optional **HMAC-SHA256 authenticated BLE one-button remote control** (ESP32 / Raspberry Pi Pico W) and **user-confirmed Android Share handoff** to any AI app on your phone.

**0.2.0 Preview** · Android 12+ (`minSdk 31`, `targetSdk 35`) · ARM64 (`arm64-v8a`) · Current App UI: Simplified Chinese (`中文界面`) · [MIT License](LICENSE)

## Architecture & Data Flow

`UVC Camera --OTG--> Android Phone <--BLE HMAC-SHA256--> ESP32/Pico Button --Android Share--> Any AI App`

```text
+---------------+   USB OTG (Video Only)   +-----------------------------------------+
|  UVC Camera   | -----------------------> |         UvcPilot (Android 12+)          |
+---------------+                          |  - Foreground preview & idle auto-sleep |
                                           |  - Staged cache write + zero-audio gate |
+---------------+   BLE GATT (17B Packet)  |  - Scoped save -> DCIM/UvcPilot/        |
| ESP32 / Pico  | <----------------------> |    (JPEG photo or silent MP4 video)     |
|  BLE Button   |  16B Nonce + uint32 Seq  +--------------------+--------------------+
+---------------+  + 12B HMAC-SHA256 Tag                        |
                                                                | Intent.ACTION_SEND
+---------------+   USB HID (Optional)                          | (Attachment + Prompt,
| CircuitPython | -----------------------> [F9 Video / F10 JPG] |  User Reviews & Sends)
+---------------+                                               v
                                           +-----------------------------------------+
                                           |     Any Trusted Android AI / App        |
                                           +-----------------------------------------+
```

## Minimal Permissions & Privacy Guarantees

UvcPilot runs strictly in the foreground with no accounts, no cloud backend, no Wi-Fi hotspot, and no background services. Upstream AAR permissions for audio, network, and broad storage are explicitly stripped at manifest merge time (`tools:node="remove"`) and verified in CI.

| Area | Policy in UvcPilot | Enforcement & Details |
| --- | --- | --- |
| **Allowed Permissions** | `CAMERA`, `BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT` | Only 3 permissions in `AndroidManifest.xml` (enforced by `tools/test.py` and `tools/check_apk.py`). `BLUETOOTH_SCAN` sets `neverForLocation` and is requested only when pairing a BLE button. |
| **No Network Access** | **No `INTERNET`** | `INTERNET` stripped; `usesCleartextTraffic="false"` and `allowBackup="false"`. Captures stay in `DCIM/UvcPilot/` by default. |
| **Guaranteed Silent Video** | **No `RECORD_AUDIO`** | Audio capture is disabled during recording, and `VideoStore` inspects staged files before publishing—**rejecting any file that contains an audio track**. |
| **Scoped Storage Only** | **No `MANAGE_EXTERNAL_STORAGE`** | Legacy read/write storage and `FOREGROUND_SERVICE` permissions stripped. Media is staged in app cache first (keep ~2× clip size free) and published via MediaStore to `DCIM/UvcPilot/`. |
| **Manual Share-to-AI** | **No Accessibility Service** | Uses standard Android `Intent.ACTION_SEND` ([`docs/AI_GUIDE.md`](docs/AI_GUIDE.md)). **Never auto-presses Send** and never silently falls back to a different app; you always review the chat, attachment, and prompt before tapping Send. |

## 3-Step Quickstart

1. **Connect via USB OTG**: Install the APK, open UvcPilot, and grant Camera permission. Plug a UVC camera into the phone with a data-capable USB OTG adapter and approve the Android USB access prompt.
2. **Capture JPEG or Silent MP4**: Once the live preview appears, tap **拍照** (*Photo*), or tap **开始录像** (*Start Recording*), wait ~3 seconds, and tap **结束录像** (*Stop Recording*). Tap **查看最近照片** or **查看最近录像** to inspect files saved under `DCIM/UvcPilot/`.
3. **Ask an AI App (Optional)**: Open **AI 设置** (*AI Settings*), choose a trusted share-capable app (or keep the system chooser), enter your default question, and save. Tap **用最近照片问 AI** or **用最近录像问 AI** (or enable auto-open after foreground save for a chosen trusted app), verify the target session, attachment, and text, and **tap Send yourself**.

> Note: When an external app opens via Android Share, it immediately receives read access to that single attachment. Some apps accept only images or only video, or ignore shared text (use **AI 设置 → 复制问题** to paste manually). Gallery cloud sync and third-party app data handling follow their own settings. See [`docs/AI_GUIDE.md`](docs/AI_GUIDE.md).

## Hands-Free Remote Control & Authenticated BLE Protocol

When the phone is mounted on a stand, trigger capture without touching the screen:

| Action | On-Screen Button | BLE Button Board | External Keyboard Mode |
| --- | --- | --- | --- |
| Start / stop video recording | `开始录像` / `结束录像` | Short press & release | `F9` |
| Capture still JPEG | `拍照` | Hold ~1 s while idle | `F10` |
| Pause / resume preview | `暂停预览` / `恢复预览` | — | — |

### Authenticated BLE Button Protocol ([`docs/PROTOCOL.md`](docs/PROTOCOL.md))

The USB camera stays plugged into the phone while the BLE dev board runs on independent power (e.g., a USB power bank) and sends authenticated button events over GATT (`80481b50-a161-4614-b077-d71610833a01`):

- **32-byte offline pre-shared key**: Generated locally outside the repo (`ble_secret.py` on the board, `uvcpilot-pairing.txt` imported privately on the phone; `0700`/`0600` permissions on POSIX). Missing or all-zero keys halt BLE advertising.
- **Per-session 16-byte random nonce**: On every GATT connection, the phone subscribes to event notifications (`...3a02`) and writes a fresh 16-byte random `nonce` (`...3a03`). Connections without a completed handshake within **12 s** are dropped.
- **Monotonic sequence + 12-byte HMAC-SHA256 tag**: Every notification is a fixed 17-byte packet `struct.pack("<IB", seq, kind) + HMAC-SHA256(key, nonce + header)[:12]`, where `seq` is a monotonic little-endian `uint32` (`0` for handshake ack, `1..` for button presses, reset on disconnect) and `kind` is `0` (ack), `1` (short-press release), or `2` (~1 s idle long-press, suppressing short-press on release).
- **35 ms debounce & zero offline replay**: Buttons undergo **35 ms** debounce; a button already held at boot or before handshake must be released first, and **offline presses are dropped rather than queued**. The protocol authenticates board-to-phone events against spoofing/replay within a session (it does not provide mutual authentication or payload encryption).

### 6-Board MicroPython Preset Matrix & Custom Options ([`docs/REMOTE.md`](docs/REMOTE.md))

Generate a private board + phone pairing bundle outside the source tree with `tools/prepare_remote.py`:

```sh
python3 tools/prepare_remote.py --list
python3 tools/prepare_remote.py --board esp32-s3 "$HOME/uvcpilot-private"
```

| Board | `--board` Preset | Default Pin & Switch Wiring | Active / Pull | BLE Scan Name | Board Wi-Fi |
| --- | --- | --- | --- | --- | --- |
| [ESP32-S3](https://micropython.org/download/ESP32_GENERIC_S3/) | `esp32-s3` | `GPIO0` (`BOOT` button) | Active-low, pull-up | `S3-Camera` | Disabled on boot |
| [ESP32](https://micropython.org/download/ESP32_GENERIC/) | `esp32` | `GPIO0` (`BOOT` button) | Active-low, pull-up | `UvcPilot-ESP32` | Disabled on boot |
| [ESP32-C3](https://micropython.org/download/ESP32_GENERIC_C3/) | `esp32-c3` | `GPIO9` (`BOOT` button) | Active-low, pull-up | `UvcPilot-C3` | Disabled on boot |
| [ESP32-C6](https://micropython.org/download/ESP32_GENERIC_C6/) | `esp32-c6` | `GPIO9` (`BOOT` button) | Active-low, pull-up | `UvcPilot-C6` | Disabled on boot |
| [Raspberry Pi Pico W](https://micropython.org/download/RPI_PICO_W/) | `pico-w` | `GP15` to `GND` (external N.O. button) | Active-low, pull-up | `UvcPilot-PicoW` | Untouched |
| [Raspberry Pi Pico 2 W](https://micropython.org/download/RPI_PICO2_W/) | `pico-2-w` | `GP15` to `GND` (external N.O. button, not `BOOTSEL`) | Active-low, pull-up | `UvcPilot-Pico2W` | Untouched |

- **Custom GPIO, pull & active level**: Override `--pin` (`0..255` or a `machine.Pin` name such as `D2`), `--active low|high`, `--pull auto|up|down|none`, `--name <ASCII 1..29B>`, or pass `--firmware-only` to update `main.py` without rotating an existing pairing key:
  ```sh
  python3 tools/prepare_remote.py --board custom --pin D2 --active high --name MyButton "$HOME/uvc-d2"
  ```
- **CircuitPython USB HID Fallback (`F9` / `F10`)**: For boards without BLE (such as a standard Raspberry Pi Pico running CircuitPython + `adafruit_hid`), [`firmware/circuitpython/code.py`](firmware/circuitpython/code.py) sends `F9` (short press) and `F10` (~1 s hold) over USB HID (`GP15` to `GND`, 35 ms debounce, no pairing file). Enable **外接键盘遥控** (*External Keyboard Remote*) in UvcPilot when needed—it defaults to off, resets automatically when the app leaves the foreground, and accepts input from any connected keyboard while enabled (connect trusted devices only). See [`docs/REMOTE.md`](docs/REMOTE.md) for flashing and wiring details.

### Operational & Thermal Notes

- **Recording guards & idle sleep**: Long-press photo capture is ignored while recording. Minimum recording length is **1 s** (**2 s** when waking directly from sleep; follow the red timer). Preview auto-pauses after saving and sleeps after **30 s** idle by default (tap the seconds indicator to choose **15 / 30 / 60 / 120 s**; capture works directly from sleep).
- **Foreground lifecycle & USB power**: UvcPilot connects to one USB Host / OTG UVC camera at a time and operates only in the foreground (leaving the app attempts to finalize the current clip and stops remote input; unplugging mid-recording, low storage, or process termination can drop the in-progress segment). **Pausing or sleeping the video stream does not cut USB VBUS power—unplug the camera immediately if it runs unusually hot.**

## Build & Test From Source

### Command Line (Standalone Builder, No Gradle Required)

Prepare **Python 3.9+**, **JDK 17** (`javac` and `keytool` on `PATH`), **Android SDK Platform 35**, and **Build Tools 35.0.0** on macOS or Linux, with `ANDROID_HOME` pointing to your Android SDK:

```sh
python3 tools/test.py
python3 tools/build.py
```

- The first `tools/build.py` run downloads two pinned Maven Central dependencies (`UVCAndroid 1.0.13` and `hutool-core 5.8.35`), verifies their SHA-256 digests, and caches them in `~/.cache/uvcpilot/`. Subsequent offline builds can pass `python3 tools/build.py --offline` (override paths with `ANDROID_JAR`, `BUILD_TOOLS`, or `UVCPILOT_CACHE`).
- Output APK: `build/UvcPilot-0.2.0-arm64.apk`, signed with an auto-generated local development keystore in `~/.local/share/UvcPilot/` (`0700`) and checked via `tools/check_apk.py`. Sign public releases with your own production keystore (APKs signed by different dev keys cannot upgrade over one another in place).

### Android Studio / Gradle

Open the project root in Android Studio using **JDK 17** and a local **Gradle 8.9** installation (no Gradle wrapper binaries are committed to this repository), or build from a terminal and verify the merged APK permissions:

```sh
gradle :app:assembleDebug
python3 tools/check_apk.py app/build/outputs/apk/debug/app-debug.apk "$ANDROID_HOME/build-tools/35.0.0/aapt"
```

## Verification Status

UvcPilot strictly separates automated host-side verification from physical hardware sign-off—no on-device results are claimed until executed against [`docs/TESTING.md`](docs/TESTING.md).

| Verification Layer | Status | Scope & Coverage |
| --- | --- | --- |
| **Manifest Permission Allowlist** | **Host-verified** (`tools/test.py`, CI) | Asserts `AndroidManifest.xml` grants exact set `{CAMERA, BLUETOOTH_SCAN, BLUETOOTH_CONNECT}` (and `tools/check_apk.py` audits built APKs via `aapt`). |
| **Python Firmware & Tooling Suite (13 tests)** | **Host-verified** (`tools/test.py`, CI) | `firmware/test_main.py` (7 tests: RFC 4231 HMAC-SHA256, 16B nonce handshake & 12 s timeout, 35 ms debounce, offline press drop, `ticks_ms` wraparound) + `firmware/test_profiles.py` (2 suites across 6 presets & custom active-high configs) + `tests/test_remote_tools.py` (4 tests: **6 board presets + 1 custom profile** MicroPython AST compile & secret-isolation check, invalid CLI rejection, CircuitPython `F9`/`F10` HID logic). |
| **Java Core Logic & Pairing Interop** | **Host-verified** (`tools/test.py`, CI) | **160** capture state-machine assertions (`CaptureStateTest`), **12** keyboard shortcut checks (`ShortcutButtonTest`), **21** still-photo state checks (`PhotoStateTest`), **18** share policy & path/MIME checks (`SharePolicyTest`), plus Python-to-Java 32-byte key, CRLF, and malformed-input rejection interop (`PairingTest`). |
| **Physical Phone, UVC Camera & Board Matrix** | **Pending on-device verification** | Live UVC OTG streaming, rotation, hot-plug recovery, `ffprobe` zero-audio-stream verification on recorded MP4s, USB standby power/thermals, physical ESP32 / Pico BLE & HID boards, and third-party AI app share targets must be verified on hardware using [`docs/TESTING.md`](docs/TESTING.md). |

When reporting issues, include your phone model, Android version, UVC camera model, and reproduction steps. **Never upload pairing files (`ble_secret.py`, `uvcpilot-pairing.txt`), signing keys, private recordings, or unredacted system logs.**

## Documentation Index

- [`docs/AI_GUIDE.md`](docs/AI_GUIDE.md) — AI share target setup, manual confirmation workflow, and Android `ACTION_SEND` constraints (Chinese)
- [`docs/REMOTE.md`](docs/REMOTE.md) — 6-board MicroPython BLE button setup, custom GPIO flags, and CircuitPython USB HID `F9`/`F10` remote guide (Chinese)
- [`docs/PROTOCOL.md`](docs/PROTOCOL.md) — BLE GATT UUIDs, 16-byte nonce handshake, and 17-byte `HMAC-SHA256` packet specification (Chinese)
- [`docs/TESTING.md`](docs/TESTING.md) — On-device hardware acceptance checklist for UVC cameras, silent MP4 verification, BLE/HID remotes, and thermals (Chinese)

## License & Attribution

Original UvcPilot code is released under the [MIT License](LICENSE). USB camera integration builds on [UVCAndroid](https://github.com/shiyinghan/UVCAndroid). External dependencies and their bundled native libraries (including `UVCCamera`, `Hutool Core`, `libusb`, `libuvc`, `libjpeg-turbo`, and `libyuv`) retain their own licenses and binary redistribution requirements—see [`THIRD_PARTY.md`](THIRD_PARTY.md) and [`licenses/`](licenses/).
