package org.uvcpilot.camera;

/** Map one complete external-keyboard press to one action. Never act on key repeat or a stray up. */
final class ShortcutButton {
    static final int NONE = 0, SHUTTER = 1, PHOTO = 2;
    private int deviceId, pending;
    private long pressedAt;

    void cancel() { pending = NONE; }

    void down(int id, int action, int repeat, long when) {
        if (repeat != 0) return;
        if (pending != NONE) { cancel(); return; }
        deviceId = id;
        pending = action;
        pressedAt = when;
    }

    int up(int id, int action, long when, boolean canceled) {
        boolean accepted = !canceled && id == deviceId && action == pending &&
                when >= pressedAt && when - pressedAt <= 5000;
        cancel();
        return accepted ? action : NONE;
    }
}
