"""Optional USB HID remote for a CircuitPython board. Uses no wireless pairing file."""
import time
import board
import digitalio
import usb_hid
from adafruit_hid.keyboard import Keyboard
from adafruit_hid.keycode import Keycode


class Button:
    def __init__(self, pressed, now):
        self.raw = self.stable = pressed
        self.changed = now
        self.down_at = None

    def sample(self, pressed, now):
        if pressed != self.raw:
            self.raw, self.changed = pressed, now
        if self.raw != self.stable and now - self.changed >= 0.035:
            self.stable = self.raw
            if self.stable:
                self.down_at = now
            elif self.down_at is not None:
                duration = now - self.down_at
                self.down_at = None
                return Keycode.F10 if duration >= 1.0 else Keycode.F9
        if self.stable and self.down_at is not None and now - self.down_at >= 1.0:
            self.down_at = None
            return Keycode.F10
        return None


def main():
    # Raspberry Pi Pico: normally open momentary button between GP15 and GND.
    pin = digitalio.DigitalInOut(board.GP15)
    pin.switch_to_input(pull=digitalio.Pull.UP)
    keyboard = Keyboard(usb_hid.devices)
    button = Button(not pin.value, time.monotonic())
    while True:
        key = button.sample(not pin.value, time.monotonic())
        if key is not None:
            try:
                keyboard.send(key)
            except OSError:
                # Never retry a key from a disconnected host.
                pass
        time.sleep(0.005)


if __name__ == "__main__":
    main()
