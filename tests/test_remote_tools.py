"""End-to-end command line and CircuitPython button tests. No USB or real keys."""
import ast
from pathlib import Path
import runpy
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
CLI = ROOT / "tools/prepare_remote.py"


def invoke(*args):
    return subprocess.run([sys.executable, "-B", str(CLI), *map(str, args)], capture_output=True)


class RemoteTools(unittest.TestCase):
    def test_cli_all_presets_no_keys(self):
        boards = ["esp32-s3", "esp32", "esp32-c3", "esp32-c6", "pico-w", "pico-2-w"]
        with tempfile.TemporaryDirectory() as temp:
            listing = invoke("--list").stdout.decode()
            for name in boards:
                with self.subTest(name=name):
                    self.assertIn(name, listing)
                    out = Path(temp) / name
                    cmd = ("--board", name, "--firmware-only", out)
                    self.assertEqual(invoke(*cmd).returncode, 0)
                    self.assertEqual(list(out.iterdir()), [out / "main.py"])
                    source = (out / "main.py").read_text()
                    self.assertIn("BOARD = " + repr(name), source)
                    ast.parse(source)
                    self.assertNotEqual(invoke(*cmd).returncode, 0)
                    self.assertEqual((out/"main.py").read_text(), source)
            self.assertEqual((Path(temp)/"esp32-s3/main.py").read_bytes(),
                             (ROOT/"firmware/main.py").read_bytes())

    def test_new_pairing_and_custom_profile(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "private"
            cmd = ("--board", "custom", "--pin", "D2", "--active", "high", out)
            result = invoke(*cmd)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual({f.name for f in out.iterdir()}, {"main.py", "ble_secret.py", "uvcpilot-pairing.txt"})
            source = (out / "main.py").read_text()
            self.assertIn("BUTTON_PIN = 'D2'", source)
            self.assertIn("BUTTON_PULL = 'down'", source)
            key = ast.literal_eval(ast.parse((out / "ble_secret.py").read_text()).body[0].value)
            self.assertEqual(len(key), 32)
            self.assertTrue((out / "uvcpilot-pairing.txt").read_text() == "UVCPILOT1:" + key.hex() + "\n")
            self.assertNotIn(key.hex().encode(), result.stdout + result.stderr)
            self.assertNotIn(key.hex(), source)
            self.assertNotEqual(invoke(*cmd).returncode, 0)

    def test_bad_settings_no_output(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)/"new"
            for options in (["--board", "custom"], ["--board", "unknown"],
                            ["--board", "esp32", "--active", "low", "--pull", "down"],
                            ["--board", "custom", "--pin", "2;invalid"],
                            ["--board", "pico-w", "--pin", "-1"],
                            ["--board", "esp32", "--name", "x" * 30]):
                self.assertNotEqual(invoke(*options, out).returncode, 0)
                self.assertFalse(out.exists())

    def test_circuitpython_hid(self):
        codes = SimpleNamespace(F9=66, F10=67)
        modules = {k: SimpleNamespace() for k in ("board", "digitalio", "usb_hid", "adafruit_hid")}
        modules["adafruit_hid.keyboard"] = SimpleNamespace(Keyboard=object)
        modules["adafruit_hid.keycode"] = SimpleNamespace(Keycode=codes)
        with patch.dict(sys.modules, modules):
            Button = runpy.run_path(str(ROOT/"firmware/circuitpython/code.py"))["Button"]
        b = Button(True, 0)
        seq = [(1, 1.2), (0, 1.4), (0, 1.45), (1, 1.5), (0, 1.51), (0, 1.56),
               (1, 1.6), (1, 1.64), (0, 1.8), (0, 1.84), (1, 2.0), (1, 2.04),
               (1, 3.1), (1, 4.1), (0, 4.2), (0, 4.3)]
        actual = [b.sample(bool(v), t) for v, t in seq]
        self.assertEqual([v for v in actual if v is not None], [codes.F9, codes.F10])


if __name__ == "__main__":
    unittest.main(verbosity=2)
