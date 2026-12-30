package org.uvcpilot.camera;

public final class SharePolicyTest {
    private static int checks;
    private static void expect(boolean ok) {
        ++checks;
        if (!ok) throw new AssertionError("share condition " + checks);
    }
    public static void main(String[] args) {
        String app = "org.uvcpilot.camera", folder = "DCIM/UvcPilot/";
        String photo = "/external/images/media/19", video = "/external_primary/video/media/890";
        String jpg = "image/jpeg", mp4 = "video/mp4";
        expect(SharePolicy.offer(false, false, ""));
        expect(SharePolicy.offer(false, false, "example/.Receive"));
        expect(!SharePolicy.offer(true, false, "example/.Receive"));
        expect(!SharePolicy.offer(true, true, ""));
        expect(!SharePolicy.offer(true, true, null));
        expect(SharePolicy.offer(true, true, "example/.Receive"));
        expect(SharePolicy.accepts(photo, jpg, app, app, folder, 0, 1));
        expect(SharePolicy.accepts(video, mp4, app, app, folder, 0, 14));
        expect(!SharePolicy.accepts(photo, mp4, app, app, folder, 0, 14));
        expect(!SharePolicy.accepts(video, jpg, app, app, folder, 0, 14));
        expect(!SharePolicy.accepts(photo, jpg, "different", app, folder, 0, 1));
        expect(!SharePolicy.accepts(photo, jpg, app, app, "DCIM/Camera/", 0, 1));
        expect(!SharePolicy.accepts(video, mp4, app, app, folder, 1, 12));
        expect(!SharePolicy.accepts(photo, jpg, app, app, folder, 0, 0));
        expect(!SharePolicy.accepts(photo + "/..", jpg, app, app, folder, 0, 1));
        expect(!SharePolicy.accepts(photo, "image/png", app, app, folder, 0, 1));
        expect(!SharePolicy.accepts(null, jpg, app, app, folder, 0, 1));
        expect(!SharePolicy.accepts("/external/images/media/", jpg, app, app, folder, 0, 1));
        System.out.println("Sharing: " + checks + " checks passed");
    }
}
