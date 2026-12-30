# 给 UvcPilot 接一个按钮

USB 摄像头始终接手机。开发板只发按键信号，平时可以接充电宝，不需要手机热点。短按开始或结束录像，空闲时长按约 1 秒拍一张，松手不会再录像。暂停和恢复预览用屏幕按钮。

## 选开发板

下表是 MicroPython 蓝牙遥控预设。点型号查找官方固件。先对照自己板子的原理图确认按键引脚，开发板品牌和批次可能改变接线。预设经过模拟及编译检查，仍需逐板实测。

| 型号 | 参数 | 默认按键 |
| --- | --- | --- |
| [ESP32-S3](https://micropython.org/download/ESP32_GENERIC_S3/) | `esp32-s3` | BOOT，GPIO0 |
| [ESP32](https://micropython.org/download/ESP32_GENERIC/) | `esp32` | BOOT，GPIO0 |
| [ESP32-C3](https://micropython.org/download/ESP32_GENERIC_C3/) | `esp32-c3` | BOOT，GPIO9 |
| [ESP32-C6](https://micropython.org/download/ESP32_GENERIC_C6/) | `esp32-c6` | BOOT，GPIO9 |
| [Pico W](https://micropython.org/download/RPI_PICO_W/) | `pico-w` | 外接常开按钮，GP15 和 GND 各接一端 |
| [Pico 2 W](https://micropython.org/download/RPI_PICO2_W/) | `pico-2-w` | 同上，不用 BOOTSEL |

ESP32 系列预设会尝试关闭板子的 Wi-Fi。上电时松开 BOOT，以免进入烧录模式。可查阅乐鑫的 [C3](https://docs.espressif.com/projects/esptool/en/latest/esp32c3/advanced-topics/boot-mode-selection.html) 和 [C6](https://docs.espressif.com/projects/esptool/en/latest/esp32c6/advanced-topics/boot-mode-selection.html) 启动引脚说明。

## 蓝牙版，第一次使用

1. 备份板上原程序，安装与板子匹配、支持 BLE 外设模式的 MicroPython。若板子已装好合适版本，可直接复制脚本。解压遥控包或源码包，在包含 `tools` 的目录执行以下命令，把 `esp32-s3` 换成表里的参数。输出目录必须在项目外且尚不存在。

```sh
python3 tools/prepare_remote.py --list
python3 tools/prepare_remote.py --board esp32-s3 "$HOME/uvcpilot-private"
```

2. 新目录内有三个文件。用 Thonny 或 [mpremote](https://docs.micropython.org/en/latest/reference/mpremote.html) **只把 main.py 和 ble_secret.py 复制到板子根目录**。下面是 macOS 示例。先查端口，再修改 PORT。复制会覆盖板上同名文件。

```sh
mpremote connect list
PORT=/dev/cu.usbserial-EXAMPLE
mpremote connect "$PORT" fs ls :
mpremote connect "$PORT" fs cp "$HOME/uvcpilot-private/ble_secret.py" :ble_secret.py
mpremote connect "$PORT" fs cp "$HOME/uvcpilot-private/main.py" :main.py
mpremote connect "$PORT" reset
```

3. 把第三个文件 `uvcpilot-pairing.txt` 私下传到手机。在 UvcPilot 里点「配对 → 选择配对文件」，导入它并允许「附近设备」。显示「已连接」后试按。手机和板子各持有相同密钥，勿上传这两个配对文件。导入后从手机公共下载目录移除 txt。
4. 已有 UvcPilot 配对的板子可加 `--firmware-only` 只生成 main.py，保留原密钥。若有 `presets/`，也可以取对应目录里的 main.py。缺失或无效的密钥会让板子停止启动广播。换密钥时两端一起换，在手机上点「管理 → 更换配对文件」。

## 其他 BLE 板或自定义按钮

需要 [bluetooth.BLE](https://docs.micropython.org/en/latest/library/bluetooth.html) 外设与 GATT 服务、[machine.Pin](https://docs.micropython.org/en/latest/library/machine.Pin.html)、hashlib.sha256 和 MicroPython 常用系统模块。先核对可用 GPIO、有效电平和接线。下面两个例子分别使用低电平按下的 GPIO4 和高电平按下的 D2。

```sh
python3 tools/prepare_remote.py --board esp32-c3 --pin 4 "$HOME/uvc-gpio4"
python3 tools/prepare_remote.py --board custom --pin D2 --active high --name MyButton "$HOME/uvc-d2"
```

默认按下为低电平，内部上拉。高电平按下会自动下拉。已有合适的外部电阻时可加 `--pull none`。引脚名是否可用取决于固件。自己写 Arduino、Zephyr 等固件可参照 [蓝牙协议](PROTOCOL.md)。

## 无蓝牙板或其他品牌遥控器

若能模拟外接键盘，发送一次 F9 按下和释放即可切换录像，F10 拍照。先在 UvcPilot 打开「外接键盘遥控」。该开关默认关闭，应用进入后台后重置。开启时任何外接键盘都能触发，请仅连接可信设备。键盘模式不使用专用蓝牙配对文件。

示例使用普通 [Raspberry Pi Pico](https://circuitpython.org/board/raspberry_pi_pico/) 和 CircuitPython。GP15 和 GND 之间接一个常开按钮，将匹配运行时版本的 [adafruit_hid](https://docs.circuitpython.org/projects/hid/en/latest/api.html) 文件夹放入 `CIRCUITPY/lib/`，再把 `firmware/circuitpython/code.py` 复制到 `CIRCUITPY/`。其他原生 USB HID 板可按接线修改 `board.GP15`。若手机只有一个 USB 口，键盘板和摄像头需接到支持数据传输与足够供电的 OTG 集线器。蓝牙方案可让摄像头独占手机接口。

## 断电与重连

保持 UvcPilot 在前台并解锁。蓝牙板断电时看屏幕计时，必要时触屏结束录像。恢复供电后应用会尝试重连，离线按键不补发。若一直扫描，检查板子的 MicroPython 版本、启动日志、密钥和手机附近设备权限。自动打开 AI 后，请返回 UvcPilot 再拍摄。
