# UvcPilot

[English](README.md) | 简体中文

[![License: MIT](docs/badges/license-mit.svg)](LICENSE)
[![CI: liuhua3251/UvcPilot](docs/badges/ci.svg)](.github/workflows/ci.yml)
![Android 12+ ARM64](docs/badges/android-arm64.svg)
[![Remote: MicroPython & CircuitPython](docs/badges/remote-python.svg)](docs/REMOTE.md)

用 Android 手机连接 USB 摄像头，拍照片或录无声视频。手机放在支架上时，可以用一块开发板通过 **HMAC-SHA256 鉴权蓝牙协议**（或 USB HID 键盘模式）一键遥控。想请 AI 看画面时，可把刚拍的文件和自己的问题通过系统分享一起交给手机里的应用，始终由你自己核对并点击发送。

**0.2.0 预览版**　·　Android 12 及以上（API 31+）　·　ARM64　·　中文界面　·　[MIT 许可](LICENSE)

## 架构与数据流

`UVC Camera --OTG--> Android Phone <--BLE HMAC-SHA256--> ESP32/Pico Button --Android Share--> Any AI App`

```text
+---------------+   USB OTG（仅视频流）    +-----------------------------------------+
|  UVC 摄像头   | -----------------------> |         UvcPilot (Android 12+)          |
+---------------+                          |  - 前台预览与空闲自动休眠               |
                                           |  - 应用缓存暂存 + 零音轨校验拦截        |
+---------------+   BLE GATT（17 字节包）  |  - 发布至相册 DCIM/UvcPilot/            |
| ESP32 / Pico  | <----------------------> |    （JPEG 照片或无声 MP4 视频）         |
|  蓝牙遥控板   |  16B Nonce + uint32 Seq  +--------------------+--------------------+
+---------------+  + 12B HMAC-SHA256 Tag                        |
                                                                | Intent.ACTION_SEND
+---------------+   USB HID（可选备路）                         | （附件 + 提问文字，
| CircuitPython | -----------------------> [F9 录像 / F10 拍照] |   人工核对并点发送）
+---------------+                                               v
                                           +-----------------------------------------+
                                           |       手机上已安装的任意可信 AI 应用     |
                                           +-----------------------------------------+
```

## 最小权限与隐私保证

无需账号、热点或无障碍服务。上游相机库（AAR）附带的录音、联网和旧版全局存储权限已在清单合并阶段显式移除（`tools:node="remove"`），并由测试脚本与 APK 检查脚本双重校验。

| 维度 | UvcPilot 策略 | 实现与约束说明 |
| --- | --- | --- |
| **仅申请 3 项权限** | `CAMERA`、`BLUETOOTH_SCAN`、`BLUETOOTH_CONNECT` | `AndroidManifest.xml` 仅保留此三项（由 `tools/test.py` 与 `tools/check_apk.py` 强制校验）；蓝牙遥控配对才需附近设备权限，且 `BLUETOOTH_SCAN` 声明 `neverForLocation`。 |
| **零联网权限** | **无 `INTERNET`** | 移除 `INTERNET`，设置 `usesCleartextTraffic="false"` 与 `allowBackup="false"`；默认只保存本地。 |
| **强制无声视频** | **无 `RECORD_AUDIO`** | 录像禁用音频，且保存前先在应用缓存校验媒体轨道，**拒绝任何带音轨的文件进入相册**。 |
| **分区存储隔离** | **无 `MANAGE_EXTERNAL_STORAGE`** | 不申请全部文件访问、旧版读写存储或前台服务权限；应用仅前台工作，文件先写入应用缓存，校验后再发布到相册 `DCIM/UvcPilot/`。 |
| **人工确认分享** | **无无障碍服务（No Accessibility Service）** | 走标准 Android 系统分享 `Intent.ACTION_SEND`（详见 [AI 设置和使用限制](docs/AI_GUIDE.md)），**绝不代点发送**，目标失效时不会自动改投其他应用。 |

## 第一次拍摄（三步上手）

1. 安装 APK，打开 UvcPilot 并允许使用相机。用支持数据传输的 OTG 转接头连接 UVC 摄像头，按系统提示确认 USB 访问。
2. 看到画面后点 **拍照**，或点 **开始录像**，等 3 秒再点 **结束录像**。等提示保存成功后，点 **查看最近照片** 或 **查看最近录像**。文件保存在相册的 `DCIM/UvcPilot/`。
3. 要提问，点 **AI 设置**，选择支持系统分享的应用，输入问题并保存。点 **用最近照片问 AI** 或 **用最近录像问 AI**。核对目标会话、附件和文字，再由你点发送。

默认只保存本地。选定可信应用后，可勾选保存后自动打开。打开时对方即可读取附件。部分应用只接收一种格式，或忽略文字（可回 **AI 设置 → 复制问题** 手动粘贴）。详见 [AI 设置和使用限制](docs/AI_GUIDE.md)。

## 一键遥控与鉴权蓝牙协议

| 操作 | 屏幕按钮 | 蓝牙开发板 | 外接键盘模式 |
| --- | --- | --- | --- |
| 开始或结束录像 | 开始录像 / 结束录像 | 短按松开 | `F9` |
| 拍一张 JPEG | 拍照 | 空闲时长按约 1 秒 | `F10` |
| 暂停或恢复预览 | 暂停预览 / 恢复预览 | — | — |

### 鉴权 BLE 协议要点（[BLE 协议](docs/PROTOCOL.md)）

- **离线生成 32 字节预共享密钥**：通过本地脚本在源码树外生成板端 `ble_secret.py` 与手机端 `uvcpilot-pairing.txt`（POSIX 权限 `0700`/`0600`），仓库不存任何密钥；缺失或全零密钥时板端不启动广播。
- **每次连接 16 字节随机 Nonce + 单调递增序号 + 12 字节 HMAC-SHA256 标签**：手机按 128 位服务 UUID（`80481b50-a161-4614-b077-d71610833a01`）连接并写入 16 字节会话随机数 `nonce`（12 秒未完成握手则自动断开）；每条通知固定 17 字节：`struct.pack("<IB", seq, kind) + HMAC-SHA256(key, nonce + header)[:12]`（`seq` 为小端 `uint32` 单调递增序号，断线清空；`kind` 为 `0` 握手响应、`1` 短按松开、`2` 约 1 秒长按拍照且松手不再补发短按）。
- **35 毫秒消抖与离线丢弃**：按键做 **35 ms** 消抖；上电或未完成握手时已按下的按钮须先松开，**离线期间按键直接丢弃、重连不排队补发**。协议用于手机校验板端事件防重放/误触发，不提供双向身份认证或内容加密。详见 [BLE 协议](docs/PROTOCOL.md)。

### 6 种 MicroPython 开发板预设与自定义引脚（[遥控安装说明](docs/REMOTE.md)）

可通过 `tools/prepare_remote.py` 在项目目录外一键生成板端脚本与配对文件：

```sh
python3 tools/prepare_remote.py --list
python3 tools/prepare_remote.py --board esp32-s3 "$HOME/uvcpilot-private"
```

| 开发板型号 | `--board` 参数 | 默认按键与接线 | 有效电平 / 上下拉 | 广播设备名 | 板载 Wi-Fi |
| --- | --- | --- | --- | --- | --- |
| [ESP32-S3](https://micropython.org/download/ESP32_GENERIC_S3/) | `esp32-s3` | `BOOT`（`GPIO0`） | 低电平有效，内部上拉 | `S3-Camera` | 启动时关闭 |
| [ESP32](https://micropython.org/download/ESP32_GENERIC/) | `esp32` | `BOOT`（`GPIO0`） | 低电平有效，内部上拉 | `UvcPilot-ESP32` | 启动时关闭 |
| [ESP32-C3](https://micropython.org/download/ESP32_GENERIC_C3/) | `esp32-c3` | `BOOT`（`GPIO9`） | 低电平有效，内部上拉 | `UvcPilot-C3` | 启动时关闭 |
| [ESP32-C6](https://micropython.org/download/ESP32_GENERIC_C6/) | `esp32-c6` | `BOOT`（`GPIO9`） | 低电平有效，内部上拉 | `UvcPilot-C6` | 启动时关闭 |
| [Pico W](https://micropython.org/download/RPI_PICO_W/) | `pico-w` | 外接常开按钮，`GP15` 与 `GND` 各接一端 | 低电平有效，内部上拉 | `UvcPilot-PicoW` | 不改动 |
| [Pico 2 W](https://micropython.org/download/RPI_PICO2_W/) | `pico-2-w` | 外接常开按钮，`GP15` 与 `GND`（不用 `BOOTSEL`） | 低电平有效，内部上拉 | `UvcPilot-Pico2W` | 不改动 |

- **自定义引脚、上下拉与有效电平**：支持 `--board custom`（或覆盖任意预设引脚），通过 `--pin <0..255 或引脚名如 D2>`、`--active low|high`、`--pull auto|up|down|none`、`--name <1..29 位 ASCII>` 定制硬件接线，或加 `--firmware-only` 仅更新 `main.py` 保留原有配对密钥。
- **CircuitPython USB HID 键盘回退方案（`F9` / `F10`）**：无蓝牙开发板（如普通 Raspberry Pi Pico 配合 `adafruit_hid`）可使用 [`firmware/circuitpython/code.py`](firmware/circuitpython/code.py)（`GP15` 接 `GND`，35 ms 消抖，短按发 `F9` 录像、长按约 1 秒发 `F10` 拍照，无需无线配对文件）。使用时在应用内打开「外接键盘遥控」（默认关闭，切后台自动重置，开启期间仅连接可信键盘或集线器）。详见 [遥控安装说明](docs/REMOTE.md)，其他开发板也可按 [BLE 协议](docs/PROTOCOL.md) 自行实现固件。

## 使用范围与运行注意

- **供电、最小时长与休眠**：摄像头接手机，蓝牙遥控板单独供电。录制时长按无效。录制至少持续 **1 秒**，从休眠唤醒时至少持续 **2 秒**，请以红色计时为准。保存后自动停止预览；空闲时默认 **30 秒**后休眠，点秒数可选 **15、30、60、120 秒**，休眠时可直接拍照或录像。暂停视频流不会切断 USB 供电，设备异常发烫时请拔下停用。
- **硬件与前台约束**：需要支持 USB Host / OTG 的手机和 UVC 摄像头，一次连接一台，默认格式由相机库协商；实际兼容性请按 [真机验收清单](docs/TESTING.md) 检查。应用仅前台工作：切后台时会尝试结束录像并保存，遥控停止；请等保存完成再拔线，录像中断开摄像头、空间不足或进程退出可能丢失本段，返回应用后会尝试重连。
- **存储空间与外部同步**：文件先写入应用缓存，校验后再发布到相册 `DCIM/UvcPilot/`，请预留约两倍录像大小的可用空间。系统相册同步和外部应用的数据处理由各自设置决定。

## 从源码构建

### 命令行

在 macOS 或 Linux 上准备 Python 3.9+、JDK 17（含 `javac` 和 `keytool`）、Android SDK Platform 35 和 Build Tools 35.0.0。设置 `ANDROID_HOME` 指向 SDK 目录，确认 Java 工具已在 `PATH` 中。

```sh
python3 tools/test.py
python3 tools/build.py
```

首次构建会从 Maven Central 下载两项固定版本依赖（`UVCAndroid 1.0.13` 与 `hutool-core 5.8.35`），检查 SHA-256 后缓存到 `~/.cache/uvcpilot/`。已有缓存可运行 `python3 tools/build.py --offline`。可用 `ANDROID_JAR`、`BUILD_TOOLS`、`UVCPILOT_CACHE` 指定非标准目录。

构建结果在 `build/UvcPilot-0.2.0-arm64.apk`。脚本使用本机开发签名，私钥保存在 `~/.local/share/UvcPilot/`，签名仅供本地测试。公开发行时请使用自己保管的正式签名。不同开发密钥签出的 APK 无法互相覆盖升级。

### Android Studio

打开项目根目录，选择 JDK 17 和本地 Gradle 8.9，完成同步后运行 `app`。仓库不附 Gradle 发行包。也可用本机的 `gradle :app:assembleDebug`，再用下列命令检查实际 APK 权限。

```sh
python3 tools/check_apk.py app/build/outputs/apk/debug/app-debug.apk "$ANDROID_HOME/build-tools/35.0.0/aapt"
```

## 验证矩阵与贡献说明

项目严格区分**主机端自动化模拟测试**与**待执行的真机硬件验收**，绝不虚构真机实测结果：

| 验证层级 | 当前状态 | 覆盖范围 |
| --- | --- | --- |
| **清单权限白名单校验** | **主机已验证**（`tools/test.py`、CI） | 校验 `AndroidManifest.xml` 仅包含 `{CAMERA, BLUETOOTH_SCAN, BLUETOOTH_CONNECT}` 三项权限（`tools/check_apk.py` 另用 `aapt` 核验编译产物 APK）。 |
| **Python 固件与工具测试（13 项）** | **主机已验证**（`tools/test.py`、CI） | `firmware/test_main.py`（7 项：RFC 4231 HMAC-SHA256、16B Nonce 握手与 12 秒超时、35 ms 消抖、离线按键丢弃、时钟回绕）+ `firmware/test_profiles.py`（2 项多板协议模拟）+ `tests/test_remote_tools.py`（4 项：**6 种开发板预设 + 1 种自定义配置** MicroPython AST 编译与密钥隔离检查、非法参数拦截、CircuitPython `F9`/`F10` HID 按键状态机）。 |
| **Java 核心状态机与配对互通测试** | **主机已验证**（`tools/test.py`、CI） | **160 项**录像与热插拔/旧回调隔离状态断言（`CaptureStateTest`）、**12 项**外接键盘按键检查（`ShortcutButtonTest`）、**21 项**拍照状态检查（`PhotoStateTest`）、**18 项**分享策略与路径/MIME 校验（`SharePolicyTest`），以及 Python 与 Java 32 字节配对密钥/CRLF/异常文件拒绝互通测试（`PairingTest`）。 |
| **手机、UVC 摄像头与开发板真机实测** | **待真机硬件验证** | 实际 UVC 摄像头出流、画面旋转、热插拔、待机恢复、`ffprobe` 无声音轨核验、温升与功耗、6 种蓝牙板 / HID 开发板逐板实测及目标 AI 应用联调，须按 [真机验收清单](docs/TESTING.md) 在真实硬件上另行核对。 |

报告问题时请注明手机、系统、摄像头型号及复现步骤。**请勿上传配对文件（`ble_secret.py`、`uvcpilot-pairing.txt`）、签名文件、私人录像或完整系统日志。**

## 文档索引

- [AI 设置和使用限制](docs/AI_GUIDE.md) — 分享目标配置、人工确认发送流程及系统分享限制
- [遥控安装说明](docs/REMOTE.md) — 6 种 MicroPython 蓝牙预设、自定义引脚参数与 CircuitPython USB HID 示例
- [BLE 协议](docs/PROTOCOL.md) — GATT 服务 UUID、16 字节会话 Nonce 握手与 17 字节 HMAC-SHA256 报文格式
- [真机验收清单](docs/TESTING.md) — 手机 + UVC 摄像头、无声音轨、蓝牙/键盘遥控与异常温升真机核对表

## 许可和依赖

项目原创代码采用 [MIT 许可](LICENSE)。相机接入基于 [UVCAndroid](https://github.com/shiyinghan/UVCAndroid)。依赖及其原生组件保留各自许可，详见 [第三方声明](THIRD_PARTY.md) 与 [`licenses/`](licenses/)。
