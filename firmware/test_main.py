"""Offline unit and protocol verification suite for ESP32-S3 BLE button firmware (main.py).

Constraints enforced by this test suite:
- Runs 100% offline in memory with mock MicroPython hardware modules (bluetooth, machine, network).
- Never creates or reads ble_secret.py or any key file on disk (injects synthetic 32-byte KEY in sys.modules).
- Never accesses hardware devices, external paths, or network.
"""

import ast
import hashlib
import hmac
import os
import struct
import sys
import types
import unittest

sys.dont_write_bytecode = True

BOARD_DIR = os.path.dirname(os.path.abspath(__file__))
if BOARD_DIR not in sys.path:
    sys.path.insert(0, BOARD_DIR)

TEST_KEY = bytes((i * 7 + 3) & 0xFF for i in range(32))

# Inject in-memory ble_secret module BEFORE importing main (never touches disk)
_secret_mod = types.ModuleType("ble_secret")
_secret_mod.KEY = TEST_KEY
sys.modules["ble_secret"] = _secret_mod

import main as fw_mod  # noqa: E402


TICKS_MASK = 0x3FFFFFFF
TICKS_HALF = 0x20000000


def mp_ticks_add(ticks, delta):
    return (ticks + delta) & TICKS_MASK


def mp_ticks_diff(end, start):
    return ((end - start + TICKS_HALF) & TICKS_MASK) - TICKS_HALF


class FakeClock:
    def __init__(self, start_ms=0):
        self.now = start_ms & TICKS_MASK

    def ticks_ms(self):
        return self.now

    def ticks_diff(self, end, start):
        return mp_ticks_diff(end, start)

    def advance(self, delta_ms):
        self.now = mp_ticks_add(self.now, delta_ms)
        return self.now


class FakePin:
    IN = 1
    PULL_UP = 2

    def __init__(self, pin_id, mode=None, pull=None, initial_value=1):
        self.pin_id = pin_id
        self.mode = mode
        self.pull = pull
        self._value = initial_value
        self.raise_on_read = False

    def value(self):
        if self.raise_on_read:
            raise OSError("GPIO read fault")
        return self._value

    def press(self):
        self._value = 0

    def release(self):
        self._value = 1


class FakeWLAN:
    def __init__(self, iface, fail_on_deactivate=False):
        self.iface = iface
        self.is_active = True
        self.calls = []
        self.fail_on_deactivate = fail_on_deactivate

    def active(self, val=None):
        if val is None:
            return self.is_active
        self.calls.append(val)
        if self.fail_on_deactivate and not val:
            raise OSError("WLAN fault")
        self.is_active = bool(val)


class FakeNetworkModule:
    STA_IF = 0
    AP_IF = 1

    def __init__(self, fail_sta=False, fail_ap=False):
        self.instances = {
            self.STA_IF: FakeWLAN(self.STA_IF, fail_on_deactivate=fail_sta),
            self.AP_IF: FakeWLAN(self.AP_IF, fail_on_deactivate=fail_ap),
        }

    def WLAN(self, iface):
        return self.instances[iface]


class FakeUUID:
    def __init__(self, value):
        self.value = str(value)

    def __repr__(self):
        return f"UUID({self.value!r})"

    def __eq__(self, other):
        return isinstance(other, FakeUUID) and self.value.lower() == other.value.lower()


class FakeBluetoothModule:
    FLAG_WRITE = 0x0008
    FLAG_NOTIFY = 0x0010
    FLAG_WRITE_NO_RESPONSE = 0x0004
    UUID = FakeUUID

    def __init__(self, ble_instance):
        self._ble = ble_instance

    def BLE(self):
        return self._ble


class FakeBLE:
    def __init__(self, auto_disconnect_irq=True):
        self.is_active = False
        self.config_kwargs = {}
        self.irq_handler = None
        self.registered_services = None
        self.buffers = {}
        self.gatt_values = {}
        self.adv_calls = []
        self.is_advertising = False
        self.notifications = []
        self.disconnect_calls = []
        self.auto_disconnect_irq = auto_disconnect_irq
        self.fail_next_adv = 0
        self.fail_next_notify = 0

    def active(self, val=None):
        if val is None:
            return self.is_active
        self.is_active = bool(val)
        return self.is_active

    def config(self, **kwargs):
        self.config_kwargs.update(kwargs)

    def irq(self, handler):
        self.irq_handler = handler

    def gatts_register_services(self, services):
        self.registered_services = services
        handles = []
        next_handle = 10
        for _svc_uuid, chars in services:
            svc_handles = []
            for _char_def in chars:
                svc_handles.append(next_handle)
                self.gatt_values[next_handle] = b""
                next_handle += 2  # leave +1 for synthetic CCCD handle tests
            handles.append(tuple(svc_handles))
        return tuple(handles)

    def gatts_set_buffer(self, value_handle, size, append=False):
        self.buffers[value_handle] = (size, append)

    def gatts_read(self, value_handle):
        return self.gatt_values.get(value_handle, b"")

    def gatts_notify(self, conn_handle, value_handle, data):
        if self.fail_next_notify > 0:
            self.fail_next_notify -= 1
            raise OSError("BLE notify failed")
        self.notifications.append((conn_handle, value_handle, bytes(data)))

    def gap_advertise(self, interval_us, adv_data=None, *, resp_data=None, connectable=True):
        # Signature matches MicroPython 1.29 keyword-only resp_data
        if self.fail_next_adv > 0:
            self.fail_next_adv -= 1
            raise OSError("BLE advertise busy")
        self.is_advertising = interval_us is not None
        self.adv_calls.append(
            {
                "interval_us": interval_us,
                "adv_data": bytes(adv_data) if adv_data is not None else None,
                "resp_data": bytes(resp_data) if resp_data is not None else None,
                "connectable": connectable,
            }
        )

    def gap_disconnect(self, conn_handle):
        self.disconnect_calls.append(conn_handle)
        if self.auto_disconnect_irq and self.irq_handler is not None:
            self.irq_handler(2, (conn_handle, 0, b"\x11\x22\x33\x44\x55\x66"))

    # --- Test driver helpers ---
    def simulate_connect(self, conn_handle=1):
        self.is_advertising = False
        self.irq_handler(1, (conn_handle, 0, b"\xaa\xbb\xcc\xdd\xee\xff"))

    def simulate_disconnect(self, conn_handle=1):
        self.irq_handler(2, (conn_handle, 0, b"\xaa\xbb\xcc\xdd\xee\xff"))

    def simulate_write(self, conn_handle, attr_handle, payload):
        self.gatt_values[attr_handle] = bytes(payload)
        self.irq_handler(3, (conn_handle, attr_handle))


def parse_ad_structures(payload):
    idx = 0
    fields = []
    while idx < len(payload):
        length = payload[idx]
        if length == 0:
            break
        end = idx + 1 + length
        if end > len(payload):
            raise AssertionError("Truncated AD structure")
        ad_type = payload[idx + 1]
        ad_data = payload[idx + 2 : end]
        fields.append((ad_type, ad_data))
        idx = end
    return fields


def expected_packet(key, nonce, seq, kind):
    header = struct.pack("<IB", seq, kind)
    tag = hmac.new(key, nonce + header, hashlib.sha256).digest()[:12]
    return header + tag


class FirmwareTestRig:
    def __init__(self, initial_pin=1, start_ms=1000, key=TEST_KEY, auto_disconnect_irq=True):
        self.clock = FakeClock(start_ms=start_ms)
        self.pin = FakePin(0, FakePin.IN, FakePin.PULL_UP, initial_value=initial_pin)
        self.net = FakeNetworkModule()
        self.ble = FakeBLE(auto_disconnect_irq=auto_disconnect_irq)
        self.bt_mod = FakeBluetoothModule(self.ble)
        self.key = key
        self.fw = fw_mod.BleButtonFirmware(
            ble=self.ble,
            bluetooth_mod=self.bt_mod,
            pin=self.pin,
            network_mod=self.net,
            key_provider=lambda: self.key,
            ticks_ms_fn=self.clock.ticks_ms,
            ticks_diff_fn=self.clock.ticks_diff,
            sleep_ms_fn=lambda ms: self.clock.advance(ms),
        )
        self.fw.start()
        self.event_handle = self.fw._event_handle
        self.handshake_handle = self.fw._handshake_handle

    def run_ms(self, duration_ms, step_ms=5):
        self.fw.step()  # sample the transition at t=0 before advancing simulated time
        elapsed = 0
        while elapsed < duration_ms:
            dt = min(step_ms, duration_ms - elapsed)
            self.clock.advance(dt)
            self.fw.step()
            elapsed += dt


class TestBleButtonFirmware(unittest.TestCase):
    def test_01_static_constraints_and_no_secret_file_on_disk(self):
        secret_path = os.path.join(BOARD_DIR, "ble_secret.py")
        self.assertFalse(os.path.exists(secret_path), "ble_secret.py must not exist on disk")

        main_path = os.path.join(BOARD_DIR, "main.py")
        with open(main_path, "r", encoding="utf-8") as f:
            src = f.read()

        tree = ast.parse(src)
        found_secret_import = False
        forbidden_calls = {"open"}
        forbidden_modules = {"neopixel"}

        for node in ast.walk(tree):
            if isinstance(node, ast.ImportFrom):
                if node.module == "ble_secret" and any(a.name == "KEY" for a in node.names):
                    found_secret_import = True
                self.assertNotIn(node.module, forbidden_modules)
            elif isinstance(node, ast.Import):
                for alias in node.names:
                    self.assertNotIn(alias.name, forbidden_modules)
            elif isinstance(node, ast.Call) and isinstance(node.func, ast.Name):
                self.assertNotIn(node.func.id, forbidden_calls)

        self.assertTrue(found_secret_import, "main.py must import KEY via 'from ble_secret import KEY'")

    def test_02_wifi_disabled_and_ble_gatt_adv_spec(self):
        rig = FirmwareTestRig()

        # Both STA and AP must be explicitly turned off
        self.assertFalse(rig.net.instances[FakeNetworkModule.STA_IF].is_active)
        self.assertFalse(rig.net.instances[FakeNetworkModule.AP_IF].is_active)
        self.assertEqual(rig.net.instances[FakeNetworkModule.STA_IF].calls, [False])
        self.assertEqual(rig.net.instances[FakeNetworkModule.AP_IF].calls, [False])

        # BLE active & GATT service registration
        self.assertTrue(rig.ble.is_active)
        self.assertEqual(len(rig.ble.registered_services), 1)
        svc_uuid, chars = rig.ble.registered_services[0]
        self.assertEqual(svc_uuid, FakeUUID("80481b50-a161-4614-b077-d71610833a01"))
        self.assertEqual(len(chars), 2)
        self.assertEqual(
            chars[0],
            (FakeUUID("80481b50-a161-4614-b077-d71610833a02"), FakeBluetoothModule.FLAG_NOTIFY),
        )
        self.assertEqual(
            chars[1],
            (FakeUUID("80481b50-a161-4614-b077-d71610833a03"), FakeBluetoothModule.FLAG_WRITE),
        )
        # Ensure WRITE_NO_RESPONSE is NOT set on handshake characteristic
        self.assertEqual(chars[1][1] & FakeBluetoothModule.FLAG_WRITE_NO_RESPONSE, 0)

        # Verify Advertising Data & Scan Response Data
        self.assertTrue(rig.ble.is_advertising)
        self.assertEqual(len(rig.ble.adv_calls), 1)
        adv = rig.ble.adv_calls[0]["adv_data"]
        resp = rig.ble.adv_calls[0]["resp_data"]
        self.assertLessEqual(len(adv), 31)
        self.assertLessEqual(len(resp), 31)

        adv_fields = dict(parse_ad_structures(adv))
        self.assertEqual(adv_fields.get(0x01), b"\x06")
        expected_le_uuid = bytes.fromhex("013a831016d777b0144661a1501b4880")
        self.assertEqual(adv_fields.get(0x07), expected_le_uuid)

        resp_fields = dict(parse_ad_structures(resp))
        self.assertEqual(resp_fields.get(0x09), b"S3-Camera")

    def test_03_hmac_sha256_rfc4231_and_micropython_sha256_subset(self):
        # RFC 4231 Test Case 1 (20-byte key)
        k1 = b"\x0b" * 20
        d1 = b"Hi There"
        self.assertEqual(
            fw_mod.hmac_sha256(k1, d1).hex(),
            "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7",
        )

        # RFC 4231 Test Case 2 ("Jefe")
        self.assertEqual(
            fw_mod.hmac_sha256(b"Jefe", b"what do ya want for nothing?").hex(),
            "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
        )

        # RFC 4231 Test Case 6 (131-byte key > 64-byte block size)
        k6 = b"\xaa" * 131
        d6 = b"Test Using Larger Than Block-Size Key - Hash Key First"
        self.assertEqual(
            fw_mod.hmac_sha256(k6, d6).hex(),
            "60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54",
        )

        # 32-byte key + 21-byte (16B nonce + 5B header) cross-check with stdlib hmac
        nonce = bytes(range(16))
        for seq, kind in ((0, 0), (1, 1), (2, 2), (0x12345678, 1)):
            pkt = fw_mod.build_packet(TEST_KEY, nonce, seq, kind)
            self.assertEqual(len(pkt), 17)
            self.assertEqual(pkt, expected_packet(TEST_KEY, nonce, seq, kind))

        # Verify compatibility with strict MicroPython hashlib.sha256 (only update & digest)
        real_sha256 = fw_mod.hashlib.sha256

        class MinimalMicroPythonSha256:
            def __init__(self, data=b""):
                self._h = real_sha256(data)

            def update(self, data):
                self._h.update(data)

            def digest(self):
                return self._h.digest()

        orig_hashlib = fw_mod.hashlib
        stub_mod = types.SimpleNamespace(sha256=MinimalMicroPythonSha256)
        fw_mod.hashlib = stub_mod
        try:
            pkt_stub = fw_mod.build_packet(TEST_KEY, nonce, 42, 1)
            self.assertEqual(pkt_stub, expected_packet(TEST_KEY, nonce, 42, 1))
        finally:
            fw_mod.hashlib = orig_hashlib

    def test_04_strict_handshake_and_12s_timeout(self):
        rig = FirmwareTestRig(start_ms=500)
        rig.ble.simulate_connect(conn_handle=7)
        self.assertTrue(rig.fw.is_connected)
        self.assertFalse(rig.fw.is_ready)

        # Simulated CCCD write on event_handle + 1 and invalid-length nonce writes on handshake_handle
        rig.ble.simulate_write(7, rig.event_handle + 1, b"\x01\x00")
        for bad_nonce in (b"", b"\x01", b"x" * 15, b"y" * 17, b"z" * 32):
            rig.ble.simulate_write(7, rig.handshake_handle, bad_nonce)
            self.assertFalse(rig.fw.is_ready)
            self.assertEqual(len(rig.ble.notifications), 0)

        # Advance 11,995 ms (< 12s): still connected, not timed out yet
        rig.run_ms(11995)
        self.assertTrue(rig.fw.is_connected)
        self.assertEqual(rig.ble.disconnect_calls, [])

        # Advance 5 more ms (= 12,000 ms without handshake): disconnects and re-advertises
        adv_count_before = len(rig.ble.adv_calls)
        rig.run_ms(5)
        self.assertEqual(rig.ble.disconnect_calls, [7])
        self.assertFalse(rig.fw.is_connected)
        self.assertFalse(rig.fw.is_ready)
        self.assertTrue(rig.ble.is_advertising)
        self.assertEqual(len(rig.ble.adv_calls), adv_count_before + 1)

        # Also test timeout when BLE stack delays or omits disconnect IRQ
        rig_no_irq = FirmwareTestRig(start_ms=100, auto_disconnect_irq=False)
        rig_no_irq.ble.simulate_connect(conn_handle=3)
        rig_no_irq.run_ms(12000)
        self.assertEqual(rig_no_irq.ble.disconnect_calls, [3])
        self.assertTrue(rig_no_irq.ble.is_advertising)

    def test_05_debounce_short_press_and_long_press_sequence(self):
        rig = FirmwareTestRig(start_ms=0)
        nonce = bytes(0xA0 + i for i in range(16))

        rig.ble.simulate_connect(conn_handle=1)
        rig.ble.simulate_write(1, rig.event_handle + 1, b"\x01\x00")
        rig.ble.simulate_write(1, rig.handshake_handle, nonce)

        # Verify handshake notification: seq=0, kind=0
        self.assertTrue(rig.fw.is_ready)
        self.assertEqual(len(rig.ble.notifications), 1)
        conn_h, attr_h, hs_pkt = rig.ble.notifications[0]
        self.assertEqual((conn_h, attr_h), (1, rig.event_handle))
        self.assertEqual(hs_pkt, expected_packet(TEST_KEY, nonce, 0, 0))

        # 1) Sub-35ms contact bounce / glitches must NOT trigger anything
        for glitch_ms in (5, 15, 30):
            rig.pin.press()
            rig.run_ms(glitch_ms)
            rig.pin.release()
            rig.run_ms(40)
        self.assertEqual(len(rig.ble.notifications), 1)

        # 2) Short press with switch bounce on press and release -> emits kind=1, seq=1 on release
        rig.pin.press()
        rig.run_ms(10)
        rig.pin.release()
        rig.run_ms(10)
        rig.pin.press()
        rig.run_ms(35)  # debounced press confirmed here
        rig.run_ms(150)  # held 150ms (< 1000ms); still held -> no notification yet
        self.assertEqual(len(rig.ble.notifications), 1)

        # Brief 15ms release glitch during hold must NOT split or trigger premature release
        rig.pin.release()
        rig.run_ms(15)
        rig.pin.press()
        rig.run_ms(50)
        self.assertEqual(len(rig.ble.notifications), 1)

        # Actual release: after 35ms debounce, emits seq=1, kind=1
        rig.pin.release()
        rig.run_ms(30)
        self.assertEqual(len(rig.ble.notifications), 1)
        rig.run_ms(5)
        self.assertEqual(len(rig.ble.notifications), 2)
        self.assertEqual(rig.ble.notifications[1][2], expected_packet(TEST_KEY, nonce, 1, 1))

        # 3) Long press: >=1000ms immediately emits kind=2 once, release emits nothing
        rig.pin.press()
        rig.run_ms(35)  # debounced press confirmed at t_press
        rig.run_ms(995)  # 995ms debounced hold -> not yet 1000ms
        self.assertEqual(len(rig.ble.notifications), 2)
        rig.run_ms(5)  # 1000ms debounced hold -> fires kind=2 immediately (seq=2)!
        self.assertEqual(len(rig.ble.notifications), 3)
        self.assertEqual(rig.ble.notifications[2][2], expected_packet(TEST_KEY, nonce, 2, 2))

        # Continue holding another 1500ms -> no duplicate kind=2
        rig.run_ms(1500)
        self.assertEqual(len(rig.ble.notifications), 3)

        # Release after long press (with bounce) -> no kind=1 backfill!
        rig.pin.release()
        rig.run_ms(10)
        rig.pin.press()
        rig.run_ms(10)
        rig.pin.release()
        rig.run_ms(50)
        self.assertEqual(len(rig.ble.notifications), 3)

        # 4) Next short press increments seq=3, kind=1
        rig.pin.press()
        rig.run_ms(120)
        rig.pin.release()
        rig.run_ms(40)
        self.assertEqual(len(rig.ble.notifications), 4)
        self.assertEqual(rig.ble.notifications[3][2], expected_packet(TEST_KEY, nonce, 3, 1))

        # Stay connected > 20s after valid handshake -> must NOT disconnect
        rig.run_ms(20000)
        self.assertTrue(rig.fw.is_connected)
        self.assertTrue(rig.fw.is_ready)
        self.assertEqual(rig.ble.disconnect_calls, [])

    def test_06_drop_boot_offline_unready_and_disconnect_reconnect(self):
        # Boot with BOOT button ALREADY held low (initial_pin=0)
        rig = FirmwareTestRig(initial_pin=0, start_ms=0)
        nonce1 = b"\x11" * 16
        nonce2 = b"\x22" * 16

        rig.run_ms(200)
        rig.ble.simulate_connect(conn_handle=1)
        rig.ble.simulate_write(1, rig.handshake_handle, nonce1)
        self.assertEqual(len(rig.ble.notifications), 1)  # only kind=0 handshake

        # Keep holding boot-held button past 1200ms and then release -> MUST emit nothing
        rig.run_ms(1200)
        rig.pin.release()
        rig.run_ms(60)
        self.assertEqual(len(rig.ble.notifications), 1)

        # Disconnect while pressing a button -> drop in-flight press and immediately re-advertise
        rig.pin.press()
        rig.run_ms(200)
        adv_before = len(rig.ble.adv_calls)
        rig.ble.simulate_disconnect(conn_handle=1)
        self.assertFalse(rig.fw.is_connected)
        self.assertFalse(rig.fw.is_ready)
        self.assertTrue(rig.ble.is_advertising)
        self.assertEqual(len(rig.ble.adv_calls), adv_before + 1)

        # Release and press multiple times while offline -> dropped, never queued
        rig.pin.release()
        rig.run_ms(60)
        rig.pin.press()
        rig.run_ms(150)
        rig.pin.release()
        rig.run_ms(60)
        rig.pin.press()
        rig.run_ms(1200)
        rig.pin.release()
        rig.run_ms(60)
        self.assertEqual(len(rig.ble.notifications), 1)

        # Reconnect, start pressing 15ms BEFORE handshake (mid-debounce!), complete handshake while held
        rig.ble.simulate_connect(conn_handle=2)
        rig.pin.press()
        rig.run_ms(15)
        rig.ble.simulate_write(2, rig.handshake_handle, nonce2)
        self.assertEqual(len(rig.ble.notifications), 2)
        self.assertEqual(rig.ble.notifications[1][2], expected_packet(TEST_KEY, nonce2, 0, 0))

        # Hold that pre-handshake press past 1200ms and release -> MUST emit nothing!
        rig.run_ms(1200)
        rig.pin.release()
        rig.run_ms(60)
        self.assertEqual(len(rig.ble.notifications), 2)

        # Fresh press after release in new session starts cleanly at seq=1 with nonce2
        rig.pin.press()
        rig.run_ms(100)
        rig.pin.release()
        rig.run_ms(45)
        self.assertEqual(len(rig.ble.notifications), 3)
        self.assertEqual(rig.ble.notifications[2][2], expected_packet(TEST_KEY, nonce2, 1, 1))

    def test_07_exception_resilience_no_backfill_and_ticks_wraparound(self):
        # 1) Invalid/missing KEY does not crash, refuses handshake, times out at 12s & re-advertises
        bad_key_rig = FirmwareTestRig(key=b"short_key")
        bad_key_rig.ble.simulate_connect(conn_handle=1)
        bad_key_rig.ble.simulate_write(1, bad_key_rig.handshake_handle, b"\x33" * 16)
        self.assertFalse(bad_key_rig.fw.is_ready)
        self.assertEqual(len(bad_key_rig.ble.notifications), 0)
        bad_key_rig.run_ms(12000)
        self.assertEqual(bad_key_rig.ble.disconnect_calls, [1])
        self.assertTrue(bad_key_rig.ble.is_advertising)

        # 2) Start near 30-bit ticks_ms wraparound boundary (0x3FFFFF00)
        rig = FirmwareTestRig(start_ms=0x3FFFFF00)
        nonce = b"\x55" * 16
        rig.ble.simulate_connect(conn_handle=4)
        rig.ble.simulate_write(4, rig.handshake_handle, nonce)
        self.assertEqual(len(rig.ble.notifications), 1)

        # Long press crossing 0x3FFFFFFF -> 0x00000000 wraparound
        rig.pin.press()
        rig.run_ms(35)
        rig.run_ms(1000)
        self.assertEqual(len(rig.ble.notifications), 2)
        self.assertEqual(rig.ble.notifications[1][2], expected_packet(TEST_KEY, nonce, 1, 2))
        rig.pin.release()
        rig.run_ms(50)

        # 3) Notify failure on press must NOT crash and must NOT backfill on next press
        rig.ble.fail_next_notify = 1
        rig.pin.press()
        rig.run_ms(100)
        rig.pin.release()
        rig.run_ms(45)
        # Failed event dropped, count unchanged
        self.assertEqual(len(rig.ble.notifications), 2)

        # Transient GPIO read exception does not crash
        rig.pin.raise_on_read = True
        rig.run_ms(50)
        rig.pin.raise_on_read = False
        rig.run_ms(50)

        # Next valid short press emits only 1 notification (seq=2, no backfill of dropped press)
        rig.pin.press()
        rig.run_ms(100)
        rig.pin.release()
        rig.run_ms(45)
        self.assertEqual(len(rig.ble.notifications), 3)
        self.assertEqual(rig.ble.notifications[2][2], expected_packet(TEST_KEY, nonce, 2, 1))

        # 4) Transient gap_advertise error on disconnect recovers automatically via retry loop
        rig.ble.fail_next_adv = 1
        adv_before = len(rig.ble.adv_calls)
        rig.ble.simulate_disconnect(conn_handle=4)
        self.assertTrue(rig.fw._adv_needed)
        rig.run_ms(300)
        self.assertFalse(rig.fw._adv_needed)
        self.assertTrue(rig.ble.is_advertising)
        self.assertEqual(len(rig.ble.adv_calls), adv_before + 1)


if __name__ == "__main__":
    unittest.main(verbosity=2)
