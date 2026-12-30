"""UvcPilot BLE remote for MicroPython. Configure with tools/prepare_remote.py.

Hardware & Protocol Summary:
- Target: MicroPython with machine.Pin, bluetooth.BLE (peripheral) and hashlib.sha256
- Only ESP32 profiles disable WLAN. Other ports leave it unchanged.
- Input: see BOARD SETTINGS below; 35ms debounce
  - Short press (<1000ms): emit kind=1 on debounced release
  - Long press (>=1000ms): emit kind=2 immediately once at 1000ms, nothing on release
  - Presses starting or occurring during boot/disconnected/unready states are dropped
- GATT Service:      80481b50-a161-4614-b077-d71610833a01
  - Event Notify:    80481b50-a161-4614-b077-d71610833a02 (FLAG_NOTIFY)
  - Handshake Write: 80481b50-a161-4614-b077-d71610833a03 (FLAG_WRITE, with response)
- Advertising: Complete 128-bit Service UUID in adv_data; Complete Local Name in scan response
- Session & Packet (17 bytes fixed):
  - Phone subscribes, writes 16-byte nonce to ...03
  - Board replies with 17-byte notification (seq=0, kind=0), then emits button events (seq=1, 2, ...)
  - Packet = struct.pack("<IB", seq, kind) + HMAC-SHA256(KEY, nonce + header5)[:12]
  - Disconnect & re-advertise if no valid handshake within 12s of connection
"""

import binascii
import hashlib
import struct
import time

try:
    from micropython import const
except ImportError:
    def const(x):
        return x

try:
    from ble_secret import KEY
except Exception:
    KEY = None


# BEGIN BOARD SETTINGS
BOARD = 'esp32-s3'
BUTTON_PIN = 0
PRESSED_LEVEL = 0
BUTTON_PULL = 'up'
DEVICE_NAME = 'S3-Camera'
# END BOARD SETTINGS
SERVICE_UUID_STR = "80481b50-a161-4614-b077-d71610833a01"
EVENT_CHAR_UUID_STR = "80481b50-a161-4614-b077-d71610833a02"
HANDSHAKE_CHAR_UUID_STR = "80481b50-a161-4614-b077-d71610833a03"

DEBOUNCE_MS = const(35)
LONG_PRESS_MS = const(1000)
HANDSHAKE_TIMEOUT_MS = const(12000)
ADV_INTERVAL_US = const(100000)
ADV_RETRY_MS = const(250)
POLL_INTERVAL_MS = const(5)

NONCE_LEN = const(16)
KEY_LEN = const(32)
HEADER_LEN = const(5)
TAG_LEN = const(12)
PACKET_LEN = const(17)

KIND_HANDSHAKE = const(0)
KIND_SHORT_PRESS = const(1)
KIND_LONG_PRESS = const(2)

_IRQ_CENTRAL_CONNECT = const(1)
_IRQ_CENTRAL_DISCONNECT = const(2)
_IRQ_GATTS_WRITE = const(3)

_FLAG_WRITE = const(0x0008)
_FLAG_NOTIFY = const(0x0010)

_AD_TYPE_FLAGS = const(0x01)
_AD_TYPE_UUID128_COMPLETE = const(0x07)
_AD_TYPE_NAME_COMPLETE = const(0x09)
_AD_FLAGS_LE_GENERAL_ONLY = const(0x06)

_HMAC_BLOCK_SIZE = const(64)


def _default_ticks_ms():
    if hasattr(time, "ticks_ms"):
        return time.ticks_ms()
    return int(time.monotonic() * 1000) & 0x3FFFFFFF


def _default_ticks_diff(end, start):
    if hasattr(time, "ticks_diff"):
        return time.ticks_diff(end, start)
    return ((end - start + 0x20000000) & 0x3FFFFFFF) - 0x20000000


def _default_sleep_ms(ms):
    if hasattr(time, "sleep_ms"):
        time.sleep_ms(ms)
    else:
        time.sleep(ms / 1000.0)


def uuid_str_to_le_bytes(uuid_str):
    """Convert standard 128-bit UUID string to 16-byte BLE little-endian representation."""
    hex_str = uuid_str.replace("-", "")
    if len(hex_str) != 32:
        raise ValueError("UUID must be 128-bit")
    raw_be = binascii.unhexlify(hex_str)
    return bytes(raw_be[i] for i in range(15, -1, -1))


def _encode_ad_field(ad_type, payload):
    return bytes((len(payload) + 1, ad_type)) + payload


def build_adv_payload(service_uuid_str=SERVICE_UUID_STR):
    """Build BLE advertising payload containing Flags and Complete 128-bit Service UUID."""
    flags_ad = _encode_ad_field(_AD_TYPE_FLAGS, bytes((_AD_FLAGS_LE_GENERAL_ONLY,)))
    uuid_ad = _encode_ad_field(_AD_TYPE_UUID128_COMPLETE, uuid_str_to_le_bytes(service_uuid_str))
    payload = flags_ad + uuid_ad
    if len(payload) > 31:
        raise ValueError("Advertising payload exceeds 31 bytes")
    return payload


def build_scan_resp_payload(name=DEVICE_NAME):
    """Build BLE scan response payload containing Complete Local Name."""
    name_bytes = name.encode("utf-8") if isinstance(name, str) else bytes(name)
    payload = _encode_ad_field(_AD_TYPE_NAME_COMPLETE, name_bytes)
    if len(payload) > 31:
        raise ValueError("Scan response payload exceeds 31 bytes")
    return payload


def hmac_sha256(key, msg):
    """Compute RFC 2104 HMAC-SHA256 using standard hashlib.sha256 (MicroPython compatible)."""
    if not isinstance(key, bytes):
        raise TypeError("HMAC key must be bytes")
    if not isinstance(msg, bytes):
        msg = bytes(msg)

    if len(key) > _HMAC_BLOCK_SIZE:
        kh = hashlib.sha256()
        kh.update(key)
        key = kh.digest()
    if len(key) < _HMAC_BLOCK_SIZE:
        key = key + (b"\x00" * (_HMAC_BLOCK_SIZE - len(key)))

    ipad = bytes(b ^ 0x36 for b in key)
    opad = bytes(b ^ 0x5C for b in key)

    inner = hashlib.sha256()
    inner.update(ipad)
    inner.update(msg)
    inner_digest = inner.digest()

    outer = hashlib.sha256()
    outer.update(opad)
    outer.update(inner_digest)
    return outer.digest()


def build_packet(key, nonce, seq, kind):
    """Build fixed 17-byte notification packet: seq(u32le) + kind(u8) + HMAC-SHA256[:12]."""
    if not isinstance(key, bytes) or len(key) != KEY_LEN:
        raise ValueError("KEY must be 32-byte bytes")
    if not isinstance(nonce, bytes) or len(nonce) != NONCE_LEN:
        raise ValueError("nonce must be 16-byte bytes")
    if seq < 0 or seq > 0xFFFFFFFF:
        raise ValueError("seq out of uint32 range")
    if kind not in (KIND_HANDSHAKE, KIND_SHORT_PRESS, KIND_LONG_PRESS):
        raise ValueError("invalid event kind")

    header = struct.pack("<IB", seq, kind)
    tag = hmac_sha256(key, nonce + header)[:TAG_LEN]
    return header + tag


def _load_secret_key():
    """Load and validate the 32-byte secret KEY from ble_secret without touching filesystem."""
    k = KEY
    if k is None:
        try:
            from ble_secret import KEY as imported_key
            k = imported_key
        except Exception:
            return None
    if isinstance(k, bytes) and len(k) == KEY_LEN:
        return k
    return None


def disable_wifi(network_mod=None):
    """Disable both Wi-Fi STA and AP interfaces."""
    try:
        if network_mod is None:
            import network as network_mod
    except Exception:
        return

    wlan = getattr(network_mod, "WLAN", None)
    if wlan is None:
        return
    for legacy, current in (("STA_IF", "IF_STA"), ("AP_IF", "IF_AP")):
        number = getattr(network_mod, legacy, getattr(wlan, current, None))
        if number is not None:
            try:
                wlan(number).active(False)
            except (OSError, ValueError, TypeError, AttributeError):
                pass


class ButtonTracker:
    """35ms debouncer + short/long press recognizer with strict unready-press dropping."""

    def __init__(self, initial_pressed, now_ms, debounce_ms=DEBOUNCE_MS, long_press_ms=LONG_PRESS_MS):
        self._debounce_ms = debounce_ms
        self._long_press_ms = long_press_ms
        pressed = bool(initial_pressed)
        self._raw_last = pressed
        self._raw_change_ms = now_ms
        self._stable_pressed = pressed
        self._press_start_ms = now_ms
        self._armed = False
        self._long_fired = False
        self._wait_for_release = pressed

    def disarm(self, current_raw_pressed, now_ms):
        """Drop any in-flight press and require a full debounced release before arming again."""
        pressed = bool(current_raw_pressed)
        if pressed != self._raw_last:
            self._raw_last = pressed
            self._raw_change_ms = now_ms
        self._armed = False
        self._long_fired = False
        if pressed or self._stable_pressed:
            self._wait_for_release = True

    def poll(self, raw_pressed, now_ms, session_ready, ticks_diff_fn=_default_ticks_diff):
        """Advance debounce/timer state and return KIND_SHORT_PRESS, KIND_LONG_PRESS, or None."""
        pressed = bool(raw_pressed)
        if pressed != self._raw_last:
            self._raw_last = pressed
            self._raw_change_ms = now_ms

        if not session_ready:
            if pressed != self._stable_pressed:
                if ticks_diff_fn(now_ms, self._raw_change_ms) >= self._debounce_ms:
                    self._stable_pressed = pressed
            self._armed = False
            self._long_fired = False
            self._wait_for_release = bool(pressed or self._stable_pressed)
            return None

        event = None
        if pressed != self._stable_pressed:
            if ticks_diff_fn(now_ms, self._raw_change_ms) >= self._debounce_ms:
                self._stable_pressed = pressed
                if pressed:
                    if self._wait_for_release:
                        self._armed = False
                        self._long_fired = False
                    else:
                        self._armed = True
                        self._long_fired = False
                        self._press_start_ms = now_ms
                else:
                    if self._armed and not self._long_fired:
                        if ticks_diff_fn(now_ms, self._press_start_ms) >= self._long_press_ms:
                            event = KIND_LONG_PRESS
                        else:
                            event = KIND_SHORT_PRESS
                    self._armed = False
                    self._long_fired = False
                    self._wait_for_release = False
        else:
            if not self._stable_pressed and not pressed:
                self._wait_for_release = False

        if self._stable_pressed and self._armed and not self._long_fired:
            if ticks_diff_fn(now_ms, self._press_start_ms) >= self._long_press_ms:
                self._long_fired = True
                event = KIND_LONG_PRESS

        return event


class BleButtonFirmware:
    """BLE GATT button peripheral state machine."""

    def __init__(
        self,
        ble=None,
        bluetooth_mod=None,
        pin=None,
        network_mod=None,
        key_provider=None,
        ticks_ms_fn=None,
        ticks_diff_fn=None,
        sleep_ms_fn=None,
    ):
        self._ble = ble
        self._bt_mod = bluetooth_mod
        self._pin = pin
        self._network_mod = network_mod
        self._key_provider = key_provider or _load_secret_key
        self._ticks_ms = ticks_ms_fn or _default_ticks_ms
        self._ticks_diff = ticks_diff_fn or _default_ticks_diff
        self._sleep_ms = sleep_ms_fn or _default_sleep_ms

        self._adv_data = build_adv_payload(SERVICE_UUID_STR)
        self._resp_data = build_scan_resp_payload(DEVICE_NAME)

        self._event_handle = None
        self._handshake_handle = None

        self._conn_handle = None
        self._connected_ms = 0
        self._ready = False
        self._nonce = None
        self._seq = 0

        self._adv_needed = True
        self._last_adv_attempt_ms = 0
        self._button = None

    @property
    def is_connected(self):
        return self._conn_handle is not None

    @property
    def is_ready(self):
        return self._ready and self._conn_handle is not None and self._nonce is not None

    @property
    def seq(self):
        return self._seq

    def _read_raw_pressed(self):
        try:
            return self._pin.value() == PRESSED_LEVEL
        except Exception:
            # A failed GPIO read is not a release. Discard the entire press.
            if self._button is not None:
                self._button.disarm(True, self._ticks_ms())
            return True

    def _disarm_button(self, now_ms=None):
        if self._button is None:
            return
        if now_ms is None:
            now_ms = self._ticks_ms()
        self._button.disarm(self._read_raw_pressed(), now_ms)

    def _clear_session(self, now_ms=None):
        self._conn_handle = None
        self._connected_ms = 0
        self._ready = False
        self._nonce = None
        self._seq = 0
        self._adv_needed = True
        self._disarm_button(now_ms)

    def _start_advertising(self, now_ms=None):
        if now_ms is None:
            now_ms = self._ticks_ms()
        self._last_adv_attempt_ms = now_ms
        try:
            self._ble.gap_advertise(
                ADV_INTERVAL_US,
                adv_data=self._adv_data,
                resp_data=self._resp_data,
            )
            self._adv_needed = False
            return True
        except Exception:
            self._adv_needed = True
            return False

    def _force_disconnect_and_advertise(self, now_ms=None):
        if now_ms is None:
            now_ms = self._ticks_ms()
        conn_handle = self._conn_handle
        self._clear_session(now_ms)
        if conn_handle is not None:
            try:
                self._ble.gap_disconnect(conn_handle)
            except Exception:
                pass
        if self._adv_needed:
            self._start_advertising(now_ms)

    def start(self):
        """Configure the selected button and start the BLE peripheral."""
        # The RP2 wireless boards share a Wi-Fi/BLE chip. Leave its WLAN state alone.
        if BOARD in ("esp32", "esp32-s3", "esp32-c3", "esp32-c6"):
            disable_wifi(self._network_mod)

        if self._pin is None:
            from machine import Pin
            if PRESSED_LEVEL not in (0, 1) or BUTTON_PULL not in ("up", "down", "none"):
                raise ValueError("Invalid input level or pull")
            if BUTTON_PULL == "none":
                self._pin = Pin(BUTTON_PIN, Pin.IN, None)
            else:
                pull = Pin.PULL_UP if BUTTON_PULL == "up" else Pin.PULL_DOWN
                self._pin = Pin(BUTTON_PIN, Pin.IN, pull)

        now_ms = self._ticks_ms()
        self._button = ButtonTracker(self._read_raw_pressed(), now_ms)

        bt_mod = self._bt_mod
        if bt_mod is None and self._ble is None:
            try:
                import bluetooth as bt_mod
            except ImportError:
                import ubluetooth as bt_mod
            self._bt_mod = bt_mod

        if self._ble is None:
            self._ble = bt_mod.BLE()

        self._ble.active(True)
        try:
            self._ble.config(gap_name=DEVICE_NAME)
        except Exception:
            pass

        self._ble.irq(self._irq)

        if bt_mod is not None and hasattr(bt_mod, "UUID"):
            uuid_cls = bt_mod.UUID
            flag_notify = getattr(bt_mod, "FLAG_NOTIFY", _FLAG_NOTIFY)
            flag_write = getattr(bt_mod, "FLAG_WRITE", _FLAG_WRITE)
        else:
            uuid_cls = getattr(self._ble, "UUID", str)
            flag_notify = _FLAG_NOTIFY
            flag_write = _FLAG_WRITE

        service_def = (
            uuid_cls(SERVICE_UUID_STR),
            (
                (uuid_cls(EVENT_CHAR_UUID_STR), flag_notify),
                (uuid_cls(HANDSHAKE_CHAR_UUID_STR), flag_write),
            ),
        )
        ((self._event_handle, self._handshake_handle),) = self._ble.gatts_register_services(
            (service_def,)
        )

        try:
            self._ble.gatts_set_buffer(self._handshake_handle, 64, False)
        except Exception:
            pass
        try:
            self._ble.gatts_set_buffer(self._event_handle, 20, False)
        except Exception:
            pass

        self._clear_session(now_ms)
        self._start_advertising(now_ms)

    def _irq(self, event, data):
        try:
            now_ms = self._ticks_ms()
            if event == _IRQ_CENTRAL_CONNECT:
                conn_handle = data[0]
                if self._conn_handle is not None and self._conn_handle != conn_handle:
                    try:
                        self._ble.gap_disconnect(conn_handle)
                    except Exception:
                        pass
                    return
                self._conn_handle = conn_handle
                self._connected_ms = now_ms
                print("BLE: connected")
                self._ready = False
                self._nonce = None
                self._seq = 0
                self._adv_needed = False
                self._disarm_button(now_ms)

            elif event == _IRQ_CENTRAL_DISCONNECT:
                conn_handle = data[0]
                if self._conn_handle is not None and conn_handle != self._conn_handle:
                    return
                self._clear_session(now_ms)
                print("BLE: disconnected")
                self._start_advertising(now_ms)

            elif event == _IRQ_GATTS_WRITE:
                conn_handle, attr_handle = data[0], data[1]
                if self._conn_handle is None or conn_handle != self._conn_handle:
                    return
                if attr_handle != self._handshake_handle:
                    return
                raw = bytes(self._ble.gatts_read(self._handshake_handle))
                if len(raw) != NONCE_LEN:
                    return
                key = self._key_provider()
                if not isinstance(key, bytes) or len(key) != KEY_LEN:
                    return
                pkt = build_packet(key, raw, 0, KIND_HANDSHAKE)
                self._ble.gatts_notify(conn_handle, self._event_handle, pkt)
                self._nonce = raw
                self._seq = 0
                self._ready = True
                print("BLE: authenticated")
                self._disarm_button(now_ms)
        except Exception:
            pass

    def _send_button_event(self, kind, now_ms):
        if not self.is_ready:
            return False
        if self._seq >= 0xFFFFFFFF:
            self._force_disconnect_and_advertise(now_ms)
            return False
        key = self._key_provider()
        if not isinstance(key, bytes) or len(key) != KEY_LEN:
            return False
        next_seq = self._seq + 1
        try:
            pkt = build_packet(key, self._nonce, next_seq, kind)
            self._ble.gatts_notify(self._conn_handle, self._event_handle, pkt)
            self._seq = next_seq
            print("BTN: sent",next_seq,kind)
            return True
        except Exception:
            # Never buffer or backfill failed notifications
            return False

    def step(self, now_ms=None):
        """Run a single non-blocking firmware tick."""
        try:
            if now_ms is None:
                now_ms = self._ticks_ms()

            if self._conn_handle is not None and not self._ready:
                if self._ticks_diff(now_ms, self._connected_ms) >= HANDSHAKE_TIMEOUT_MS:
                    self._force_disconnect_and_advertise(now_ms)

            if self._conn_handle is None and not self._adv_needed and self._ticks_diff(now_ms,self._last_adv_attempt_ms) >= 18000:
                # Refresh advertising if the BLE stack stopped silently.
                self._start_advertising(now_ms)
            if self._conn_handle is None and self._adv_needed:
                if self._ticks_diff(now_ms, self._last_adv_attempt_ms) >= ADV_RETRY_MS:
                    self._start_advertising(now_ms)

            if self._button is not None:
                raw_pressed = self._read_raw_pressed()
                kind = self._button.poll(raw_pressed, now_ms, self.is_ready, self._ticks_diff)
                if kind is not None and self.is_ready:
                    self._send_button_event(kind, now_ms)
        except Exception:
            pass

    def run_forever(self):
        """Infinite main loop; catches all runtime exceptions without crashing."""
        while True:
            try:
                self.step()
            except Exception:
                pass
            try:
                self._sleep_ms(POLL_INTERVAL_MS)
            except Exception:
                pass


def main():
    if _load_secret_key() is None:
        print("UvcPilot: missing or invalid ble_secret.py (expected a 32-byte KEY)")
        return
    print("UvcPilot:", BOARD, "button", BUTTON_PIN, "active", PRESSED_LEVEL, "pull", BUTTON_PULL)
    fw = BleButtonFirmware()
    while True:
        try:
            fw.start()
            print(DEVICE_NAME, "BLE active", fw._ble.active(), "advertising", not fw._adv_needed)
            fw.run_forever()
        except (ImportError, AttributeError, ValueError, TypeError) as error:
            print("UvcPilot: check board profile, Pin, BLE peripheral support and firmware:", error)
            return
        except OSError as error:
            print("UvcPilot: BLE startup error, retrying:", error)
            _default_sleep_ms(2000)


if __name__ == "__main__":
    main()
