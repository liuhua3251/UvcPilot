package org.uvcpilot.camera;

/** Local rules only. Target availability and the read grant are checked at launch. */
final class SharePolicy {
    private SharePolicy() {}

    static boolean offer(boolean automatic, boolean autoEnabled, String component) {
        return !automatic || (autoEnabled && component != null && !component.isEmpty());
    }

    // Only the concrete MediaStore item created for the current installation may be offered.
    static boolean accepts(String path, String mime, String owner, String app,
                           String folder, int pending, long size) {
        if (path == null || app == null || !app.equals(owner) || !"DCIM/UvcPilot/".equals(folder)
                || pending != 0 || size <= 0) return false;
        String collection;
        if ("image/jpeg".equals(mime)) collection = "images";
        else if ("video/mp4".equals(mime)) collection = "video";
        else return false;
        return path.matches("/external(_primary)?/" + collection + "/media/[1-9][0-9]*");
    }
}
