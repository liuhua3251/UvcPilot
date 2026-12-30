package org.uvcpilot.camera;

import org.uvcpilot.camera.CaptureState.Action;
import org.uvcpilot.camera.CaptureState.Phase;

/**
 * Dependency-free unit tests for {@link CaptureState}.
 * Covers sleep/wake, single-click wake-and-record, rapid multi-press & min duration,
 * USB unplug/replug across all phases, stale/out-of-order callbacks, save, and re-record.
 */
public final class CaptureStateTest {
    private static int assertions;

    private CaptureStateTest() {}

    public static void main(String[] args) {
        assertions = 0;
        testInitialAndSleepWakeCycle();
        testSingleClickWakeAndStart();
        testRapidMultiPressAndMinDuration();
        testUsbUnplugReplugAcrossPhases();
        testStaleAndOutOfOrderCallbacks();
        testSaveAndReRecordWorkflows();
        System.out.println("CaptureStateTest PASSED (" + assertions + " assertions)");
    }

    private static void testInitialAndSleepWakeCycle() {
        CaptureState s = new CaptureState();
        checkEquals(Phase.CLOSED, s.phase(), "initial phase");
        checkEquals(0L, s.ticket(), "initial ticket");
        checkFalse(s.idle(), "closed is not idle");

        // Operations while CLOSED must no-op without mutating ticket or phase.
        checkEquals(Action.NONE, s.preview(), "preview while closed");
        checkEquals(Action.NONE, s.idleTimeout(), "idleTimeout while closed");
        checkEquals(Action.NONE, s.press(100L), "press while closed");
        checkEquals(Action.NONE, s.stop(), "stop while closed");
        checkFalse(s.started(0L, 100L), "started while closed");
        checkFalse(s.writing(0L), "writing while closed");
        checkFalse(s.saved(0L), "saved while closed");
        checkEquals(Phase.CLOSED, s.phase(), "still closed");
        checkEquals(0L, s.ticket(), "ticket unchanged while closed");

        // Open enters PREVIEW; duplicate opened() in PREVIEW/SLEEP is a no-op.
        s.opened();
        checkEquals(Phase.PREVIEW, s.phase(), "opened -> PREVIEW");
        checkTrue(s.idle(), "PREVIEW is idle");
        checkEquals(0L, s.ticket(), "opened keeps ticket");
        s.opened();
        checkEquals(Phase.PREVIEW, s.phase(), "duplicate opened in PREVIEW");

        // Idle timeout puts PREVIEW -> SLEEP once; repeated idleTimeout() is a no-op.
        checkEquals(Action.SLEEP, s.idleTimeout(), "idleTimeout in PREVIEW");
        checkEquals(Phase.SLEEP, s.phase(), "phase is SLEEP");
        checkTrue(s.idle(), "SLEEP is idle");
        checkEquals(Action.NONE, s.idleTimeout(), "idleTimeout in SLEEP no-op");
        checkEquals(Phase.SLEEP, s.phase(), "still SLEEP");
        s.opened();
        checkEquals(Phase.SLEEP, s.phase(), "opened in SLEEP no-op");

        // Manual preview toggle: SLEEP -> PREVIEW (WAKE) -> SLEEP (SLEEP).
        checkEquals(Action.WAKE, s.preview(), "manual wake from SLEEP");
        checkEquals(Phase.PREVIEW, s.phase(), "phase back to PREVIEW");
        checkEquals(Action.SLEEP, s.preview(), "manual sleep from PREVIEW");
        checkEquals(Phase.SLEEP, s.phase(), "phase back to SLEEP");
    }

    private static void testSingleClickWakeAndStart() {
        CaptureState s = new CaptureState();
        s.opened();
        checkEquals(Action.SLEEP, s.idleTimeout(), "enter SLEEP");
        checkEquals(Phase.SLEEP, s.phase(), "confirm SLEEP");

        // Single shutter press in SLEEP wakes and starts recording in one transition.
        long beforeTicket = s.ticket();
        checkEquals(Action.WAKE_AND_START, s.press(1_000L), "single-click wake and start");
        checkEquals(Phase.STARTING, s.phase(), "SLEEP -> STARTING directly");
        checkFalse(s.idle(), "STARTING is not idle");
        long ticket = s.ticket();
        checkEquals(beforeTicket + 1L, ticket, "press increments ticket");

        // Sleep timer or preview toggle racing during STARTING must be ignored.
        checkEquals(Action.NONE, s.idleTimeout(), "idleTimeout ignored in STARTING");
        checkEquals(Action.NONE, s.preview(), "preview ignored in STARTING");
        checkEquals(Phase.STARTING, s.phase(), "still STARTING");

        // Confirm transition into RECORDING and monotonic elapsed clamping.
        checkTrue(s.started(ticket, 1_250L), "started transitions to RECORDING");
        checkEquals(Phase.RECORDING, s.phase(), "phase is RECORDING");
        checkEquals(0L, s.elapsed(1_200L), "negative clock delta clamped to 0");
        checkEquals(0L, s.elapsed(1_250L), "elapsed at start is 0");
        checkEquals(CaptureState.MIN_MS, s.elapsed(1_250L + CaptureState.MIN_MS), "elapsed at MIN_MS");
    }

    private static void testRapidMultiPressAndMinDuration() {
        CaptureState s = new CaptureState();
        s.opened();

        // First press from PREVIEW -> START; rapid follow-up presses in STARTING are debounced.
        checkEquals(Action.START, s.press(5_000L), "start from PREVIEW");
        long t1 = s.ticket();
        checkEquals(1L, t1, "first recording ticket");
        checkEquals(Action.NONE, s.press(5_005L), "rapid press 1 in STARTING");
        checkEquals(Action.NONE, s.press(5_020L), "rapid press 2 in STARTING");
        checkEquals(Phase.STARTING, s.phase(), "remains STARTING");
        checkEquals(t1, s.ticket(), "ticket unchanged on rapid presses in STARTING");

        // Enter RECORDING at t = 5_100.
        checkTrue(s.started(t1, 5_100L), "onStart");

        // Rapid presses before MIN_MS (1000ms) return TOO_SHORT without stopping or changing ticket.
        checkEquals(Action.TOO_SHORT, s.press(5_100L), "press at 0ms elapsed");
        checkEquals(Action.TOO_SHORT, s.press(5_600L), "press at 500ms elapsed");
        checkEquals(Action.TOO_SHORT, s.press(5_100L + CaptureState.MIN_MS - 1L), "press at 999ms elapsed");
        checkEquals(Phase.RECORDING, s.phase(), "remains RECORDING after TOO_SHORT");
        checkEquals(t1, s.ticket(), "ticket unchanged after TOO_SHORT");
        checkEquals(Action.NONE, s.preview(), "preview ignored during RECORDING");
        checkEquals(Action.NONE, s.idleTimeout(), "idleTimeout ignored during RECORDING");

        // Press at exact MIN_MS boundary stops recording.
        checkEquals(Action.STOP, s.press(5_100L + CaptureState.MIN_MS), "press at exact 1000ms stops");
        checkEquals(Phase.STOPPING, s.phase(), "RECORDING -> STOPPING");
        checkEquals(t1, s.ticket(), "ticket preserved in STOPPING");

        // Rapid presses and duplicate stop() during STOPPING and WRITING are ignored.
        checkEquals(Action.NONE, s.press(6_150L), "rapid press in STOPPING");
        checkEquals(Action.NONE, s.stop(), "duplicate stop in STOPPING");
        checkTrue(s.writing(t1), "STOPPING -> WRITING");
        checkEquals(Phase.WRITING, s.phase(), "phase is WRITING");
        checkEquals(Action.NONE, s.press(6_200L), "rapid press in WRITING");
        checkEquals(Action.NONE, s.stop(), "stop in WRITING");
        checkEquals(Action.NONE, s.preview(), "preview in WRITING");
        checkEquals(Action.NONE, s.idleTimeout(), "idleTimeout in WRITING");
        checkTrue(s.saved(t1), "WRITING -> PREVIEW");

        // Direct stop() (e.g. activity leave) bypasses MIN_MS while in RECORDING.
        checkEquals(Action.START, s.press(7_000L), "second start");
        long t2 = s.ticket();
        checkTrue(s.started(t2, 7_050L), "second started");
        checkEquals(Action.STOP, s.stop(), "direct stop at < MIN_MS");
        checkEquals(Phase.STOPPING, s.phase(), "direct stop -> STOPPING");
    }

    private static void testUsbUnplugReplugAcrossPhases() {
        CaptureState s = new CaptureState();

        // 0. Redundant close() while already CLOSED still increments generation monotonically.
        s.close();
        checkEquals(Phase.CLOSED, s.phase(), "close from CLOSED");
        checkEquals(1L, s.ticket(), "close from CLOSED increments ticket");

        // 1. Unplug in PREVIEW -> replug.
        s.opened();
        long t0 = s.ticket();
        s.close();
        checkEquals(Phase.CLOSED, s.phase(), "close from PREVIEW");
        checkEquals(t0 + 1L, s.ticket(), "close increments ticket from PREVIEW");
        checkFalse(s.idle(), "not idle after close");

        // 2. Replug -> SLEEP -> unplug -> replug.
        s.opened();
        checkEquals(Action.SLEEP, s.idleTimeout(), "to SLEEP");
        long t1 = s.ticket();
        s.close();
        checkEquals(Phase.CLOSED, s.phase(), "close from SLEEP");
        checkEquals(t1 + 1L, s.ticket(), "close increments ticket from SLEEP");

        // 3. Replug -> STARTING -> unplug -> replug.
        s.opened();
        checkEquals(Action.START, s.press(1_000L), "to STARTING");
        long tStart = s.ticket();
        s.close();
        checkEquals(Phase.CLOSED, s.phase(), "close from STARTING");
        checkEquals(tStart + 1L, s.ticket(), "close invalidates STARTING ticket");
        checkFalse(s.started(tStart, 1_100L), "late started after unplug rejected");

        // 4. Replug -> RECORDING -> unplug -> replug.
        s.opened();
        checkEquals(Action.START, s.press(2_000L), "start before RECORDING unplug");
        long tRec = s.ticket();
        checkTrue(s.started(tRec, 2_100L), "enter RECORDING");
        s.close();
        checkEquals(Phase.CLOSED, s.phase(), "close from RECORDING");
        checkEquals(tRec + 1L, s.ticket(), "close invalidates RECORDING ticket");
        checkEquals(Action.NONE, s.stop(), "stop after unplug is NONE");

        // 5. Replug -> STOPPING -> unplug -> replug.
        s.opened();
        checkEquals(Action.START, s.press(4_000L), "start before STOPPING unplug");
        long tStop = s.ticket();
        checkTrue(s.started(tStop, 4_100L), "enter RECORDING");
        checkEquals(Action.STOP, s.press(5_500L), "enter STOPPING");
        s.close();
        checkEquals(Phase.CLOSED, s.phase(), "close from STOPPING");
        checkEquals(tStop + 1L, s.ticket(), "close invalidates STOPPING ticket");
        checkFalse(s.writing(tStop), "late writing after unplug rejected");

        // 6. Replug -> WRITING -> unplug -> replug -> fresh recording succeeds.
        s.opened();
        checkEquals(Action.START, s.press(6_000L), "start before WRITING unplug");
        long tWrite = s.ticket();
        checkTrue(s.started(tWrite, 6_100L), "enter RECORDING");
        checkEquals(Action.STOP, s.press(7_500L), "enter STOPPING");
        checkTrue(s.writing(tWrite), "enter WRITING");
        s.close();
        checkEquals(Phase.CLOSED, s.phase(), "close from WRITING");
        checkEquals(tWrite + 1L, s.ticket(), "close invalidates WRITING ticket");
        checkFalse(s.saved(tWrite), "late saved after unplug rejected");

        // Replug after WRITING disconnect recovers cleanly.
        s.opened();
        checkEquals(Phase.PREVIEW, s.phase(), "replug restores PREVIEW");
        checkEquals(Action.START, s.press(9_000L), "recording works after replug");
        long tFresh = s.ticket();
        checkTrue(tFresh > tWrite, "fresh ticket strictly greater");
        checkTrue(s.started(tFresh, 9_050L), "fresh recording starts");
    }

    private static void testStaleAndOutOfOrderCallbacks() {
        CaptureState s = new CaptureState();
        s.opened();

        // Attempt 1 starts, then closes (simulating timeout/reconnect), Attempt 2 starts.
        checkEquals(Action.START, s.press(1_000L), "attempt 1 start");
        long staleStartTicket = s.ticket();
        s.close();
        s.opened();
        checkEquals(Action.START, s.press(2_000L), "attempt 2 start");
        long activeTicket = s.ticket();

        // Stale started() from attempt 1 must not hijack attempt 2's STARTING state.
        checkFalse(s.started(staleStartTicket, 2_050L), "stale started rejected");
        checkEquals(Phase.STARTING, s.phase(), "attempt 2 still STARTING");

        // Out-of-order writing/saved with active ticket in STARTING must fail.
        checkFalse(s.writing(activeTicket), "writing in STARTING rejected");
        checkFalse(s.saved(activeTicket), "saved in STARTING rejected");

        // Valid started() transitions to RECORDING; duplicate started() and premature writing/saved fail.
        checkTrue(s.started(activeTicket, 2_100L), "valid started accepted");
        checkFalse(s.started(activeTicket, 2_200L), "duplicate started rejected");
        checkFalse(s.writing(activeTicket), "writing in RECORDING rejected");
        checkFalse(s.saved(activeTicket), "saved in RECORDING rejected");

        // Enter STOPPING, disconnect, start Attempt 3 up to STOPPING, and test stale writing().
        checkEquals(Action.STOP, s.press(3_200L), "attempt 2 stop");
        long staleStopTicket = activeTicket;
        checkFalse(s.started(staleStopTicket, 3_250L), "started in STOPPING rejected");
        checkFalse(s.saved(staleStopTicket), "saved in STOPPING rejected");

        s.close();
        s.opened();
        checkEquals(Action.START, s.press(4_000L), "attempt 3 start");
        long ticket3 = s.ticket();
        checkTrue(s.started(ticket3, 4_100L), "attempt 3 started");
        checkEquals(Action.STOP, s.press(5_200L), "attempt 3 stop");

        checkFalse(s.writing(staleStopTicket), "stale writing rejected in attempt 3 STOPPING");
        checkEquals(Phase.STOPPING, s.phase(), "attempt 3 still STOPPING");
        checkTrue(s.writing(ticket3), "valid writing accepted");
        checkFalse(s.writing(ticket3), "duplicate writing rejected");
        checkFalse(s.started(ticket3, 5_300L), "started in WRITING rejected");

        // Disconnect during WRITING, start Attempt 4 up to WRITING, and test stale saved().
        s.close();
        s.opened();
        // Stale saved() arriving while new session is in PREVIEW must return false.
        checkFalse(s.saved(ticket3), "stale saved in PREVIEW rejected");
        checkEquals(Phase.PREVIEW, s.phase(), "PREVIEW untouched by stale saved");

        checkEquals(Action.START, s.press(6_000L), "attempt 4 start");
        long ticket4 = s.ticket();
        checkTrue(s.started(ticket4, 6_100L), "attempt 4 started");
        checkEquals(Action.STOP, s.press(7_200L), "attempt 4 stop");
        checkTrue(s.writing(ticket4), "attempt 4 writing");

        checkFalse(s.saved(ticket3), "stale saved rejected during attempt 4 WRITING");
        checkEquals(Phase.WRITING, s.phase(), "attempt 4 still WRITING");
        checkTrue(s.saved(ticket4), "valid saved accepted");
        checkFalse(s.saved(ticket4), "duplicate saved rejected");
        checkEquals(Phase.PREVIEW, s.phase(), "attempt 4 saved -> PREVIEW");
    }

    private static void testSaveAndReRecordWorkflows() {
        CaptureState s = new CaptureState();
        s.opened();

        // Take 1: normal PREVIEW -> START -> RECORDING -> STOPPING -> WRITING -> saved (PREVIEW).
        checkEquals(Action.START, s.press(10_000L), "take 1 start");
        long t1 = s.ticket();
        checkTrue(s.started(t1, 10_100L), "take 1 started");
        checkEquals(Action.STOP, s.press(11_500L), "take 1 stop");
        checkTrue(s.writing(t1), "take 1 writing");
        checkTrue(s.saved(t1), "take 1 saved");
        checkEquals(Phase.PREVIEW, s.phase(), "take 1 ends in PREVIEW");
        checkTrue(s.idle(), "idle after take 1 save");

        // Take 2: immediate re-record directly from PREVIEW.
        checkEquals(Action.START, s.press(12_000L), "take 2 direct re-record from PREVIEW");
        long t2 = s.ticket();
        checkEquals(t1 + 1L, t2, "take 2 increments ticket");
        checkTrue(s.started(t2, 12_080L), "take 2 started");
        checkEquals(Action.STOP, s.press(13_200L), "take 2 stop");
        checkTrue(s.writing(t2), "take 2 writing");
        checkTrue(s.saved(t2), "take 2 saved");
        checkEquals(Phase.PREVIEW, s.phase(), "take 2 ends in PREVIEW");

        // Take 3: UvcSession post-save sleep transition (saved -> idleTimeout -> SLEEP) then re-record.
        checkEquals(Action.SLEEP, s.idleTimeout(), "post-save transition to SLEEP");
        checkEquals(Phase.SLEEP, s.phase(), "asleep after save");
        checkEquals(Action.WAKE_AND_START, s.press(15_000L), "take 3 wake-and-start re-record");
        long t3 = s.ticket();
        checkEquals(t2 + 1L, t3, "take 3 increments ticket");
        checkTrue(s.started(t3, 15_300L), "take 3 started");
        checkEquals(Action.TOO_SHORT, s.press(16_000L), "take 3 <1s guard active on re-record");
        checkEquals(Action.STOP, s.press(16_300L), "take 3 stop at 1000ms");
        checkTrue(s.writing(t3), "take 3 writing");
        checkTrue(s.saved(t3), "take 3 saved");
        checkEquals(Phase.PREVIEW, s.phase(), "take 3 ends in PREVIEW");
    }

    private static void checkTrue(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError("Assertion failed [" + label + "]: expected true, got false");
        }
        assertions++;
    }

    private static void checkFalse(boolean condition, String label) {
        if (condition) {
            throw new AssertionError("Assertion failed [" + label + "]: expected false, got true");
        }
        assertions++;
    }

    private static void checkEquals(long expected, long actual, String label) {
        if (expected != actual) {
            throw new AssertionError(
                    "Assertion failed [" + label + "]: expected <" + expected + ">, got <" + actual + ">");
        }
        assertions++;
    }

    private static void checkEquals(Object expected, Object actual, String label) {
        boolean match = expected == null ? actual == null : expected.equals(actual);
        if (!match) {
            throw new AssertionError(
                    "Assertion failed [" + label + "]: expected <" + expected + ">, got <" + actual + ">");
        }
        assertions++;
    }
}
