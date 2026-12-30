package org.uvcpilot.camera;

import android.content.Context;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Surface;
import com.herohan.uvcapp.CameraException;
import com.herohan.uvcapp.CameraHelper;
import com.herohan.uvcapp.ICameraHelper;
import com.herohan.uvcapp.VideoCapture;
import com.serenegiant.usb.Size;
import java.io.File;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import static org.uvcpilot.camera.CaptureState.Action;
import static org.uvcpilot.camera.CaptureState.Phase;

/** One UVC device per visible activity. Library callbacks and timers run on the main looper. */
final class UvcSession implements ICameraHelper.StateCallback {
    interface Listener {
        void changed();
        void published(Uri uri);
    }

    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final long TIMEOUT = 12_000;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CameraHelper cam = new CameraHelper();
    private final Context context;
    private final Listener listener;
    private final CaptureState capture = new CaptureState();
    private final Runnable sleep = () -> apply(capture.idleTimeout());
    private UsbDevice selected;
    private Surface surface;
    private boolean released, leaving, waking;
    private File pending;
    private int idleSeconds;
    private String hint = "请接入 USB 摄像头";
    private String format = "";
    private Size size;

    UvcSession(Context context, Listener listener, int idleSeconds) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.idleSeconds = idleSeconds;
        cam.setVideoCaptureConfig(cam.getVideoCaptureConfig().setAudioCaptureEnable(false));
        cam.setStateCallback(this);
    }

    Phase phase() { return capture.phase(); }
    String hint() { return hint; }
    String format() { return format; }
    long seconds() { return capture.elapsed(SystemClock.elapsedRealtime()) / 1000; }
    float aspect() { return size == null || size.height <= 0 ? 16f / 9 : (float) size.width / size.height; }
    boolean idle() { return capture.idle(); }
    boolean canRetry() { return selected == null && !released; }

    void setDelay(int seconds) {
        idleSeconds = seconds;
        armSleep();
    }

    private void armSleep() {
        main.removeCallbacks(sleep);
        if (!released && idleSeconds > 0 && phase() == Phase.PREVIEW) main.postDelayed(sleep, idleSeconds * 1000L);
    }

    private void show(String message) {
        hint = message;
        if (!released && !leaving) listener.changed();
    }

    void surface(Surface next) {
        if (released || surface == next) return;
        if (surface != null && phase() != Phase.CLOSED) cam.removeSurface(surface);
        surface = next;
        if (next != null && next.isValid() && phase() != Phase.CLOSED) cam.addSurface(next, false);
    }

    private static boolean isVideo(UsbDevice d) {
        if (d.getDeviceClass() == UsbConstants.USB_CLASS_VIDEO) return true;
        for (int i = 0; i < d.getInterfaceCount(); i++)
            if (d.getInterface(i).getInterfaceClass() == UsbConstants.USB_CLASS_VIDEO) return true;
        return false;
    }

    private boolean owns(UsbDevice d) {
        return !released && d != null && d.equals(selected);
    }

    @Override public void onAttach(UsbDevice d) {
        if (released || leaving || selected != null || d == null || !isVideo(d)) return;
        selected = d;
        long attempt = capture.ticket();
        show("正在连接，请确认系统的 USB 访问提示");
        cam.selectDevice(d);
        main.postDelayed(() -> {
            if (owns(d) && capture.ticket() == attempt && phase() == Phase.CLOSED) lost(d, "连接超时，请检查 USB 授权后重试");
        }, 30_000);
    }

    @Override public void onDeviceOpen(UsbDevice d, boolean first) {
        if (!owns(d) || phase() != Phase.CLOSED) return;
        cam.setVideoCaptureConfig(cam.getVideoCaptureConfig().setAudioCaptureEnable(false));
        cam.openCamera();
    }

    @Override public void onCameraOpen(UsbDevice d) {
        if (!owns(d) || phase() != Phase.CLOSED) return;
        capture.opened();
        size = cam.getPreviewSize();
        format = size == null ? "UVC" : size.width + " × " + size.height + (size.fps > 0 ? "  ·  " + size.fps + " fps" : "");
        if (surface != null && surface.isValid()) cam.addSurface(surface, false);
        cam.startPreview();
        armSleep();
        show("已连接，可以拍照或录制无声视频");
    }

    private void lost(UsbDevice d, String reason) {
        if (!owns(d)) return;
        main.removeCallbacks(sleep);
        if (surface != null && phase() != Phase.CLOSED) cam.removeSurface(surface);
        boolean takingPhoto = phase() == Phase.PHOTO;
        boolean interrupted = phase() == Phase.STARTING || phase() == Phase.RECORDING || phase() == Phase.STOPPING;
        selected = null;
        format = "";
        size = null;
        capture.close();
        if (takingPhoto) discard();
        if (interrupted) {
            cam.stopRecording();
            discard();
        }
        if (leaving) release();
        else show(interrupted ? "摄像头断开，本段录制中断" : reason);
    }

    @Override public void onDeviceClose(UsbDevice d) { lost(d, "USB 连接已关闭"); }
    @Override public void onCameraClose(UsbDevice d) { lost(d, "摄像头已关闭"); }
    @Override public void onDetach(UsbDevice d) { lost(d, "摄像头已拔出"); }
    @Override public void onCancel(UsbDevice d) { lost(d, "未获 USB 授权，点击重新连接"); }
    @Override public void onError(UsbDevice d, CameraException e) { lost(d, "无法打开，请退出其他相机后重试"); }

    void press() {
        if (released || leaving) return;
        long now = SystemClock.elapsedRealtime();
        if (waking && phase() == Phase.RECORDING && capture.elapsed(now) < 2000) {
            show("摄像头刚刚唤醒，请录满 2 秒再结束");
            return;
        }
        apply(capture.press(now));
    }

    void togglePreview() {
        if (!released && !leaving) apply(capture.preview());
    }

    private void apply(Action action) {
        switch (action) {
            case SLEEP:
                main.removeCallbacks(sleep);
                cam.stopPreview();
                show("已暂停视频流，拍照或录像时会唤醒");
                break;
            case WAKE:
                cam.startPreview();
                armSleep();
                show("预览已恢复");
                break;
            case WAKE_AND_START:
            case START:
                main.removeCallbacks(sleep);
                // CameraHelper serializes both requests on the same worker.
                waking = action == Action.WAKE_AND_START;
                if (waking) cam.startPreview();
                record(capture.ticket());
                break;
            case STOP:
                show("正在保存无声视频…");
                cam.stopRecording();
                timeout(capture.ticket(), Phase.STOPPING);
                break;
            case TOO_SHORT:
                show("请录满 1 秒再结束");
                break;
            default: break;
        }
    }

    private void timeout(long id, Phase expected) {
        main.postDelayed(() -> {
            if (id == capture.ticket() && phase() == expected) fail(id, "相机响应超时，请重新连接");
        }, TIMEOUT);
    }

    private void discard() {
        if (pending != null) pending.delete();
        pending = null;
    }

    private void fail(long id, String text) {
        if (released || capture.ticket() != id) return;
        main.removeCallbacks(sleep);
        if (surface != null) cam.removeSurface(surface);
        capture.close();
        selected = null;
        size = null;
        format = "";
        cam.stopRecording();
        cam.stopPreview();
        cam.closeCamera();
        discard();
        if (leaving) release();
        else show(text);
    }

    void photo() {
        if (released || leaving || !idle()) return;
        boolean wake = phase() == Phase.SLEEP;
        if (!capture.photo()) return;
        main.removeCallbacks(sleep);
        if (wake) cam.startPreview();
        show("正在等待摄像头的新画面…");
        timeout(capture.ticket(), Phase.PHOTO);
    }

    void frame() {
        if (released || leaving || !capture.frame()) return;
        final long id = capture.ticket();
        final File file = new File(context.getCacheDir(), "UVC_" + System.currentTimeMillis() + "_" +
                UUID.randomUUID().toString().substring(0, 8) + ".jpg");
        pending = file;
        show("正在拍照…");
        try {
            PhotoCapture.take(cam, file, ok -> {
                if (released || id != capture.ticket() || leaving) { file.delete(); return; }
                if (!ok || !capture.photoReady(id)) {
                    fail(id, "拍照失败，请重新连接");
                    return;
                }
                publish(id, file, true);
            });
        } catch (RuntimeException e) {
            fail(id, "无法拍照，请重新连接");
        }
    }

    private void record(long id) {
        if (context.getCacheDir().getUsableSpace() < 32L * 1024 * 1024) {
            fail(id, "剩余空间不足，请清理后再试");
            return;
        }
        File file = new File(context.getCacheDir(), "UVC_" + System.currentTimeMillis() + "_" +
                UUID.randomUUID().toString().substring(0, 8) + ".mp4");
        pending = file;
        show("正在启动录像…");
        timeout(id, Phase.STARTING);
        try {
            cam.startRecording(new VideoCapture.OutputFileOptions.Builder(file).build(),
                    new VideoCapture.OnVideoCaptureCallback() {
                @Override public void onStart() {
                    if (!capture.started(id, SystemClock.elapsedRealtime())) return;
                    if (leaving) apply(capture.stop());
                    else show("正在录制无声视频");
                }
                @Override public void onError(int code, String reason, Throwable error) {
                    fail(id, "录像失败，请重新连接（" + code + "）");
                }
                @Override public void onVideoSaved(VideoCapture.OutputFileResults result) {
                    if (id != capture.ticket()) { file.delete(); return; }
                    if (!capture.writing(id)) {
                        fail(id, "录制意外停止，请重新连接");
                        return;
                    }
                    publish(id, file, false);
                }
            });
        } catch (RuntimeException e) {
            fail(id, "录像启动失败，请重新连接");
        }
    }

    private void publish(long id, File file, boolean photo) {
        pending = null;
        cam.stopPreview();
        show(photo ? "正在校验照片…" : "正在校验视频…");
        IO.execute(() -> {
            Uri saved = null;
            try {
                saved = photo ? PhotoCapture.publish(context.getContentResolver(), file)
                              : VideoStore.publish(context.getContentResolver(), file);
                if (saved != null) context.getSharedPreferences("settings", Context.MODE_PRIVATE)
                        .edit().putString("last", saved.toString()).apply();
            } catch (Exception ignored) {
                // A failed save never falls back to an earlier file.
            } finally {
                final Uri output = saved;
                main.post(() -> completeSave(id, output, photo));
                file.delete();
            }
        });
    }

    private void completeSave(long id, Uri output, boolean photo) {
        if (released || !capture.saved(id)) return;
        if (leaving) { release(); return; }
        capture.idleTimeout();
        show(output == null ? "保存失败，请检查设备和存储空间" :
                (photo ? "照片" : "无声录像") + "已保存到 " + VideoStore.DIR);
        if (output != null) listener.published(output);
    }

    /** The shutter only operates with the app visible. Finalize an active take before release. */
    void leave() {
        leaving = true;
        main.removeCallbacks(sleep);
        if (phase() == Phase.RECORDING) apply(capture.stop());
        else if (phase() != Phase.STARTING && phase() != Phase.STOPPING) release();
    }

    private void release() {
        if (released) return;
        released = true;
        if (phase() == Phase.PHOTO) discard();
        capture.close();
        main.removeCallbacksAndMessages(null);
        cam.releaseAll();
    }
}
