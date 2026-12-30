package org.uvcpilot.camera;

/** Main-thread state machine. Each attempt owns a ticket, including after a USB reconnect. */
final class CaptureState {
    enum Phase { CLOSED, PREVIEW, SLEEP, STARTING, RECORDING, STOPPING, PHOTO, WRITING }
    enum Action { NONE, WAKE, SLEEP, START, WAKE_AND_START, STOP, TOO_SHORT }

    static final long MIN_MS = 1000;
    private long generation;
    private long started;
    private Phase phase = Phase.CLOSED;

    Phase phase() { return phase; }
    long ticket() { return generation; }
    boolean idle() { return phase == Phase.PREVIEW || phase == Phase.SLEEP; }
    long elapsed(long now) { return Math.max(0, now - started); }

    void opened() {
        if (phase == Phase.CLOSED) phase = Phase.PREVIEW;
    }

    void close() {
        ++generation;
        phase = Phase.CLOSED;
    }

    Action preview() {
        if (!idle()) return Action.NONE;
        phase = phase == Phase.SLEEP ? Phase.PREVIEW : Phase.SLEEP;
        return phase == Phase.PREVIEW ? Action.WAKE : Action.SLEEP;
    }

    Action idleTimeout() { return phase == Phase.PREVIEW ? preview() : Action.NONE; }

    Action press(long now) {
        if (phase == Phase.RECORDING) {
            if (elapsed(now) < MIN_MS) return Action.TOO_SHORT;
            return stop();
        }
        if (!idle()) return Action.NONE;
        boolean wake = phase == Phase.SLEEP;
        phase = Phase.STARTING;
        ++generation;
        return wake ? Action.WAKE_AND_START : Action.START;
    }

    // Wait for new preview frames before capturing a still, especially after sleep.
    private int framesToSkip;
    private boolean shotRequested;

    boolean photo() {
        if (!idle()) return false;
        framesToSkip = phase == Phase.SLEEP ? 3 : 1;
        shotRequested = false;
        phase = Phase.PHOTO;
        ++generation;
        return true;
    }

    boolean frame() {
        if (phase != Phase.PHOTO || shotRequested || framesToSkip-- > 0) return false;
        shotRequested = true;
        return true;
    }

    boolean photoReady(long id) {
        if (phase != Phase.PHOTO || !shotRequested || generation != id) return false;
        phase = Phase.WRITING;
        return true;
    }

    boolean started(long id, long now) {
        if (generation != id || phase != Phase.STARTING) return false;
        started = now;
        phase = Phase.RECORDING;
        return true;
    }

    Action stop() {
        if (phase != Phase.RECORDING) return Action.NONE;
        phase = Phase.STOPPING;
        return Action.STOP;
    }

    boolean writing(long id) {
        if (id != generation || phase != Phase.STOPPING) return false;
        phase = Phase.WRITING;
        return true;
    }

    boolean saved(long id) {
        if (id != generation || phase != Phase.WRITING) return false;
        phase = Phase.PREVIEW;
        return true;
    }
}
