"""Multi-board profile and protocol verification suite for UvcPilot BLE firmware."""

import os, sys, types, unittest  # noqa: E401
from unittest.mock import patch

sys.dont_write_bytecode = True
FIRMWARE_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path[:0] = [FIRMWARE_DIR, os.path.join(os.path.dirname(FIRMWARE_DIR), "tools")]

from prepare_remote import PROFILES, render  # noqa: E402
import test_main as tm  # noqa: E402

SERVICE_LE = bytes.fromhex("013a831016d777b0144661a1501b4880")
CASES = (
    ("esp32-s3", {}, 0, 0, "up", "S3-Camera", True), ("esp32", {}, 0, 0, "up", "UvcPilot-ESP32", True),
    ("esp32-c3", {}, 9, 0, "up", "UvcPilot-C3", True), ("esp32-c6", {}, 9, 0, "up", "UvcPilot-C6", True),
    ("pico-w", {}, 15, 0, "up", "UvcPilot-PicoW", False), ("pico-2-w", {}, 15, 0, "up", "UvcPilot-Pico2W", False),
    ("custom", {"pin": "D2", "active": "high"}, "D2", 1, "down", "UvcPilot-Button", False),
    ("custom", {"pin": 4, "active": "high", "pull": "none", "name": "Hi-Btn"}, 4, 1, "none", "Hi-Btn", False),
)


def make_machine_mod(pressed_level):
    idle, created = 1 - pressed_level, []

    class RecordingPin(tm.FakePin):
        PULL_DOWN = 3

        def __init__(self, pin_id, mode=None, pull=None):
            super().__init__(pin_id, mode, pull, initial_value=idle)
            created.append(self)

        def press(self):
            self._value = pressed_level

        def release(self):
            self._value = idle

    mod = types.ModuleType("machine")
    mod.Pin = RecordingPin
    return mod, RecordingPin, created


def run_ms(fw, clock, duration_ms, step_ms=5):
    fw.step()
    while duration_ms > 0:
        dt = min(step_ms, duration_ms)
        clock.advance(dt)
        fw.step()
        duration_ms -= dt


def tap(fw, clock, pin, hold_ms, release_ms=45):
    pin.press()
    run_ms(fw, clock, hold_ms)
    pin.release()
    run_ms(fw, clock, release_ms)


class TestBoardProfiles(unittest.TestCase):
    def test_01_presets_default_main_and_validation(self):
        self.assertFalse(os.path.exists(os.path.join(FIRMWARE_DIR, "ble_secret.py")))
        self.assertEqual([b for b, (p, _, _) in PROFILES.items() if p is not None], [c[0] for c in CASES[:6]])
        with open(os.path.join(FIRMWARE_DIR, "main.py"), "r", encoding="utf-8") as f:
            self.assertEqual(render("esp32-s3"), f.read())
        for bad_kw in ({}, {"pin": 4, "active": "high", "pull": "up"}, {"pin": 4, "active": "low", "pull": "down"}):
            with self.assertRaises(ValueError):
                render("custom", **bad_kw)

    def test_02_profiles_pin_init_protocol_buttons_and_disconnect(self):
        n1, n2 = bytes(0xA0 + i for i in range(16)), bytes(0xB0 + i for i in range(16))
        exp_pkt = lambda n, s, k: tm.expected_packet(tm.TEST_KEY, n, s, k)
        for idx, (board, kw, exp_pin, exp_lvl, exp_pull, exp_name, wifi_off) in enumerate(CASES):
            with self.subTest(board=board, kw=kw):
                clock, ble, net = tm.FakeClock(1000), tm.FakeBLE(), tm.FakeNetworkModule()
                bt_mod = tm.FakeBluetoothModule(ble)
                mach_mod, pin_cls, pins = make_machine_mod(exp_lvl)
                with patch.dict(sys.modules, {"machine": mach_mod, "bluetooth": bt_mod, "network": net}):
                    ns = {"__name__": f"rendered_profile_{idx}"}
                    exec(compile(render(board, **kw), f"<render:{board}>", "exec"), ns)
                    self.assertEqual((pins, ble.is_active), ([], False))
                    self.assertEqual((ns["BOARD"], ns["BUTTON_PIN"], ns["PRESSED_LEVEL"], ns["BUTTON_PULL"], ns["DEVICE_NAME"]), (board, exp_pin, exp_lvl, exp_pull, exp_name))
                    fw = ns["BleButtonFirmware"](ticks_ms_fn=clock.ticks_ms, ticks_diff_fn=clock.ticks_diff, sleep_ms_fn=clock.advance)
                    fw.start()
                pin, pull_map = pins[0], {"up": pin_cls.PULL_UP, "down": pin_cls.PULL_DOWN, "none": None}
                self.assertEqual((len(pins), pin.pin_id, pin.mode, pin.pull), (1, exp_pin, pin_cls.IN, pull_map[exp_pull]))
                for iface in (tm.FakeNetworkModule.STA_IF, tm.FakeNetworkModule.AP_IF):
                    self.assertEqual(net.instances[iface].calls, [False] if wifi_off else [])
                svc_uuid, chars = ble.registered_services[0]
                self.assertEqual(svc_uuid, tm.FakeUUID("80481b50-a161-4614-b077-d71610833a01"))
                self.assertEqual(chars, ((tm.FakeUUID("80481b50-a161-4614-b077-d71610833a02"), bt_mod.FLAG_NOTIFY), (tm.FakeUUID("80481b50-a161-4614-b077-d71610833a03"), bt_mod.FLAG_WRITE)))
                adv, resp = dict(tm.parse_ad_structures(ble.adv_calls[0]["adv_data"])), dict(tm.parse_ad_structures(ble.adv_calls[0]["resp_data"]))
                self.assertEqual((adv.get(0x01), adv.get(0x07), resp.get(0x09)), (b"\x06", SERVICE_LE, exp_name.encode()))
                ble.simulate_connect(1)
                pin.press(); run_ms(fw, clock, 50)
                ble.simulate_write(1, fw._handshake_handle, b"bad")
                self.assertFalse(fw.is_ready)
                ble.simulate_write(1, fw._handshake_handle, n1)
                run_ms(fw, clock, 1100); pin.release(); run_ms(fw, clock, 45)
                self.assertEqual([p for _, _, p in ble.notifications], [exp_pkt(n1, 0, 0)])
                tap(fw, clock, pin, 20)
                tap(fw, clock, pin, 120)
                pin.press(); run_ms(fw, clock, 1030)
                self.assertEqual(len(ble.notifications), 2)
                run_ms(fw, clock, 5)
                self.assertEqual(len(ble.notifications), 3)
                pin.release(); run_ms(fw, clock, 45)
                self.assertEqual([p for _, _, p in ble.notifications], [exp_pkt(n1, 0, 0), exp_pkt(n1, 1, 1), exp_pkt(n1, 2, 2)])
                pin.press(); run_ms(fw, clock, 100)
                adv_n = len(ble.adv_calls)
                ble.simulate_disconnect(1)
                self.assertTrue(ble.is_advertising and not fw.is_ready and len(ble.adv_calls) == adv_n + 1)
                pin.release(); run_ms(fw, clock, 45)
                tap(fw, clock, pin, 120)
                ble.simulate_connect(2); run_ms(fw, clock, 12000)
                self.assertEqual(ble.disconnect_calls, [2])
                ble.simulate_connect(3); ble.simulate_write(3, fw._handshake_handle, n2)
                tap(fw, clock, pin, 100)
                self.assertEqual([p for _, _, p in ble.notifications[3:]], [exp_pkt(n2, 0, 0), exp_pkt(n2, 1, 1)])


if __name__ == "__main__":
    unittest.main(verbosity=2)
