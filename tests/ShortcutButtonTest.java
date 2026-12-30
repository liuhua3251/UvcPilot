package org.uvcpilot.camera;

import static org.uvcpilot.camera.ShortcutButton.*;

public final class ShortcutButtonTest {
    private static int assertions;
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Unexpected shortcut state " + assertions);
        assertions++;
    }
    public static void main(String[] args) {
        ShortcutButton input = new ShortcutButton();
        check(input.up(4, SHUTTER, 0, false) == NONE);
        input.down(4, SHUTTER, 0, 100);
        input.down(4, SHUTTER, 4, 240);
        check(input.up(4, SHUTTER, 350, false) == SHUTTER);
        check(input.up(4, SHUTTER, 351, false) == NONE);
        input.down(4, PHOTO, 0, 360);
        check(input.up(4, PHOTO, 370, false) == PHOTO);
        input.down(4, SHUTTER, 0, 400);
        check(input.up(3, SHUTTER, 440, false) == NONE);
        input.down(4, SHUTTER, 0, 500);
        check(input.up(4, PHOTO, 510, false) == NONE);
        input.down(4, SHUTTER, 0, 600);
        input.cancel();
        check(input.up(4, SHUTTER, 650, false) == NONE);
        input.down(4, SHUTTER, 0, 700);
        check(input.up(4, SHUTTER, 780, true) == NONE);
        input.down(4, SHUTTER, 0, 800);
        check(input.up(4, SHUTTER, 5801, false) == NONE);
        input.down(4, PHOTO, 0, 6000);
        input.down(4, SHUTTER, 0, 6001);
        check(input.up(4, PHOTO, 6100, false) == NONE);
        check(input.up(4, SHUTTER, 6101, false) == NONE);
        input.down(4, SHUTTER, 1, 7000);
        check(input.up(4, SHUTTER, 7010, false) == NONE);
        System.out.println("Keyboard shortcuts: " + assertions + " checks passed");
    }
}
