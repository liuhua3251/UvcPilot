package org.uvcpilot.camera;

import static org.uvcpilot.camera.CaptureState.Action.*;
import static org.uvcpilot.camera.CaptureState.Phase;

public final class PhotoStateTest {
    private static int checks;
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Failed still capture check " + checks);
        checks++;
    }

    public static void main(String[] args) {
        CaptureState c = new CaptureState();
        check(!c.photo() && !c.frame());
        c.opened();
        check(c.photo());
        long ticket = c.ticket();
        check(!c.photo() && c.press(10) == NONE && c.idleTimeout() == NONE);
        check(c.stop() == NONE && c.preview() == NONE);
        check(!c.photoReady(ticket));
        check(!c.frame() && c.frame() && !c.frame());
        check(!c.started(ticket, 15) && !c.writing(ticket));
        check(!c.photoReady(ticket+1) && c.photoReady(ticket));
        check(!c.photoReady(ticket) && !c.photo());
        check(c.saved(ticket) && !c.saved(ticket));
        check(c.idleTimeout() == SLEEP);
        check(c.photo() && !c.frame() && !c.frame() && !c.frame());
        check(c.frame() && !c.frame());
        long lost = c.ticket();
        c.close();
        c.opened();
        check(!c.photoReady(lost) && !c.saved(lost));
        check(c.press(120) == START && !c.photo());
        check(c.started(c.ticket(), 150) && !c.photo());
        check(c.press(1300) == STOP && !c.photo());
        check(c.writing(c.ticket()) && !c.photo());
        check(c.saved(c.ticket()) && c.photo());
        check(!c.frame() && c.frame() && c.photoReady(c.ticket()));
        long writing = c.ticket();
        c.close();
        check(!c.saved(writing) && c.phase() == Phase.CLOSED);
        System.out.println("Still capture: " + checks + " checks passed");
    }
}
