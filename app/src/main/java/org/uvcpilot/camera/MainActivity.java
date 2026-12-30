package org.uvcpilot.camera;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.widget.Switch;
import android.view.Surface;
import android.graphics.SurfaceTexture;
import android.view.TextureView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import com.serenegiant.utils.UVCUtils;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Locale;

import static org.uvcpilot.camera.CaptureState.Phase;

/** Foreground-only recorder. No service, microphone, network or accessibility access. */
public final class MainActivity extends Activity implements TextureView.SurfaceTextureListener,
        BleLink.Listener, UvcSession.Listener {
    private static final int CAMERA = 1, NEARBY = 2, IMPORT = 3;
    private static final int INK = 0xff0d161a, PANEL = 0xff1c2a30, WHITE = 0xffeef7f6;
    private static final int MUTED = 0xffa1b5ba, MINT = 0xff77e4c1, CORAL = 0xffff8179;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private UvcSession session;
    private BleLink remote;
    private boolean visible, resumed, promptRequested;
    private Surface surface;
    private Uri latest;
    long shareRequest;
    private ScrollView scroll;
    private String connection = "未配对";
    private TextView status, hint, format, cover, timer, ble, idle;
    private Button record, photo, preview, pairing, open, aiSettings, ask;
    private TextView aiStatus;
    private Switch keyboard;
    private final ShortcutButton shortcut = new ShortcutButton();
    private TextureView picture;
    private FrameLayout frame;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        UVCUtils.init(getApplication());
        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        layout();
        changed();
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        String last = prefs.getString("last", null);
        if (last != null) latest = Uri.parse(last);
        if (has(Manifest.permission.CAMERA)) connect();
        else if (!promptRequested) requestCamera();
        startRemote();
        ui.post(tick);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
    }

    @Override protected void onPause() {
        resumed = false;
        ++shareRequest;
        shortcut.cancel();
        super.onPause();
    }

    @Override protected void onStop() {
        visible = false;
        ++shareRequest;
        shortcut.cancel();
        keyboard.setChecked(false);
        ui.removeCallbacks(tick);
        if (remote != null) { remote.stop(); remote = null; }
        if (session != null) { session.leave(); session = null; }
        super.onStop();
    }

    private boolean has(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestCamera() {
        promptRequested = true;
        requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA);
    }

    private void connect() {
        if (!visible) return;
        if (!has(Manifest.permission.CAMERA)) { requestCamera(); return; }
        if (session != null) {
            if (!session.canRetry()) return;
            session.leave();
        }
        session = new UvcSession(this, this, delay());
        session.surface(surface);
        changed();
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(code, permissions, grants);
        if (code == CAMERA && has(Manifest.permission.CAMERA)) connect();
        if (code == NEARBY) startRemote();
        changed();
    }

    private boolean bluetoothAllowed() {
        return has(Manifest.permission.BLUETOOTH_SCAN) && has(Manifest.permission.BLUETOOTH_CONNECT);
    }

    private void startRemote() {
        if (!visible || remote != null) return;
        String hex = prefs.getString("key", null);
        if (hex == null) { status("未配对"); return; }
        if (!bluetoothAllowed()) { status("未授权附近设备"); return; }
        byte[] key = Pairing.decode(hex);
        try {
            remote = new BleLink(this, key, this);
            remote.start();
        } finally { Arrays.fill(key, (byte) 0); }
    }

    private void pairingMenu() {
        boolean paired = prefs.contains("key");
        String[] options = paired
                ? new String[]{"重新连接", "更换配对文件", "解除配对"}
                : new String[]{"选择配对文件"};
        new AlertDialog.Builder(this).setTitle("开发板蓝牙遥控")
                .setItems(options, (dialog, index) -> {
                    if (!paired || index == 1) {
                        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                                .addCategory(Intent.CATEGORY_OPENABLE).setType("text/plain");
                        try { startActivityForResult(pick, IMPORT); }
                        catch (android.content.ActivityNotFoundException e) { toast("系统缺少文件选择器"); }
                    } else if (index == 0) {
                        if (!bluetoothAllowed()) requestNearby();
                        else { disconnect(); startRemote(); }
                    } else {
                        new AlertDialog.Builder(this).setTitle("解除遥控配对？")
                                .setMessage("之后需要重新导入配对文件。录像将保留。")
                                .setNegativeButton("取消", null)
                                .setPositiveButton("解除", (d, w) -> {
                                    disconnect();
                                    prefs.edit().remove("key").apply();
                                    status("未配对");
                                }).show();
                    }
                }).setNegativeButton("取消", null).show();
    }

    private void disconnect() {
        if (remote != null) { remote.stop(); remote = null; }
    }

    private void requestNearby() {
        requestPermissions(new String[]{Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT}, NEARBY);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != IMPORT || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (!"content".equals(uri.getScheme())) { toast("请选择配对文件"); return; }
        new Thread(() -> {
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                String key = Pairing.read(in);
                ui.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    disconnect();
                    prefs.edit().putString("key", key).apply();
                    if (bluetoothAllowed()) startRemote(); else requestNearby();
                    changed();
                });
            } catch (Exception e) {
                ui.post(() -> toast("无法导入，请选择 uvcpilot-pairing.txt"));
            }
        }, "PairingImport").start();
    }

    @Override public void status(String value) {
        connection = value;
        changed();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused) { shortcut.cancel(); ++shareRequest; }
        else if (aiStatus != null) aiStatus.setText(AiShare.summary(this));
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (keyboard == null || !keyboard.isChecked() || !visible || !resumed || !hasWindowFocus()
                || (code != KeyEvent.KEYCODE_F9 && code != KeyEvent.KEYCODE_F10))
            return super.dispatchKeyEvent(event);
        InputDevice device = event.getDevice();
        if (device == null || device.isVirtual() || !device.isExternal()
                || !event.isFromSource(InputDevice.SOURCE_KEYBOARD) || !event.hasNoModifiers()) {
            shortcut.cancel();
            return super.dispatchKeyEvent(event);
        }
        int action = code == KeyEvent.KEYCODE_F9 ? ShortcutButton.SHUTTER : ShortcutButton.PHOTO;
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (session == null || (session.phase() != Phase.RECORDING && !session.idle())) {
                shortcut.cancel();
                return true;
            }
            shortcut.down(event.getDeviceId(), action, event.getRepeatCount(), event.getEventTime());
        } else if (event.getAction() == KeyEvent.ACTION_UP) {
            int command = shortcut.up(event.getDeviceId(), action, event.getEventTime(), event.isCanceled());
            if (command == ShortcutButton.SHUTTER) key(BleLink.KEY_SHORT);
            if (command == ShortcutButton.PHOTO) key(BleLink.KEY_LONG);
        } else shortcut.cancel();
        return true;
    }

    @Override public void key(int kind) {
        if (!visible || !resumed || !hasWindowFocus() || session == null) return;
        if (kind == BleLink.KEY_SHORT) session.press();
        else if (kind == BleLink.KEY_LONG) session.photo();
    }

    boolean canShare(Uri uri) {
        return visible && resumed && hasWindowFocus() && !isFinishing() && !isDestroyed()
                && uri.equals(latest) && uri.toString().equals(prefs.getString("last", null))
                && (session == null || session.idle() || session.phase() == Phase.CLOSED);
    }

    @Override public void published(Uri uri) {
        latest = uri;
        changed();
        // Only this completed capture may trigger an automatic handoff, never a stored URI.
        AiShare.offer(this, uri, true);
    }

    private void playLatest() {
        String last = prefs.getString("last", null);
        if (last != null) latest = Uri.parse(last);
        if (latest == null) return;
        try {
            String mime = getContentResolver().getType(latest);
            if (!"image/jpeg".equals(mime) && !"video/mp4".equals(mime)) {
                toast("这份文件已不可用");
                return;
            }
            startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(latest, mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (RuntimeException e) { toast("请在相册的 UvcPilot 目录查看文件"); }
    }

    private int delay() { return prefs.getInt("delay", 30); }

    private void chooseDelay() {
        int[] seconds = {15, 30, 60, 120};
        String[] labels = {"15 秒", "30 秒", "1 分钟", "2 分钟"};
        int index = 0;
        for (int i = 0; i < seconds.length; i++) if (seconds[i] == delay()) index = i;
        new AlertDialog.Builder(this).setTitle("空闲多久后停止预览").setSingleChoiceItems(
                labels, index, (d, i) -> {
                    prefs.edit().putInt("delay", seconds[i]).apply();
                    if (session != null) session.setDelay(seconds[i]);
                    changed();
                    d.dismiss();
                }).setNegativeButton("取消", null).show();
    }

    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_LONG).show(); }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private GradientDrawable box(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    private void put(LinearLayout parent, View v, int margin, int height) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, height);
        params.topMargin = dp(margin);
        parent.addView(v, params);
    }

    private TextView label(String title, int size, int color) {
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER_VERTICAL);
        return t;
    }

    private Button button(String text, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(WHITE);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(box(PANEL, 14));
        b.setOnClickListener(listener);
        return b;
    }

    private LinearLayout line(LinearLayout parent, View left, View right, int margin, int height) {
        LinearLayout line = new LinearLayout(this);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.addView(left, new LinearLayout.LayoutParams(0, -1, 1));
        line.addView(right, new LinearLayout.LayoutParams(-2, -1));
        put(parent, line, margin, dp(height));
        return line;
    }

    private void layout() {
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(root);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets b = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(b.left + dp(20), b.top + dp(12), b.right + dp(20), b.bottom + dp(22));
            return insets;
        });
        TextView title = label("UvcPilot", 27, WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        status = label("", 14, MINT);
        line(root, title, status, 0, 44);

        frame = new FrameLayout(this);
        frame.setBackgroundColor(Color.BLACK);
        picture = new TextureView(this);
        picture.setSurfaceTextureListener(this);
        frame.addView(picture, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        frame.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> resize());
        cover = label("", 16, MUTED);
        cover.setGravity(Gravity.CENTER);
        cover.setBackgroundColor(0xff101e24);
        cover.setPadding(dp(16), 0, dp(16), 0);
        frame.addView(cover, new FrameLayout.LayoutParams(-1, -1));
        timer = label("无声", 13, WHITE);
        timer.setBackground(box(0xdd152328, 8));
        timer.setPadding(dp(10), dp(6), dp(10), dp(6));
        FrameLayout.LayoutParams tag = new FrameLayout.LayoutParams(-2,-2,Gravity.END | Gravity.TOP);
        tag.setMargins(0,dp(10),dp(10),0);
        frame.addView(timer, tag);
        put(root, frame, 12, dp(196));

        format = label("USB  /  UVC", 13, MUTED);
        idle = label("", 13, MINT);
        idle.setMinHeight(dp(48));
        idle.setOnClickListener(v -> chooseDelay());
        line(root, format, idle, 0, 48);
        hint = label("", 15, WHITE);
        hint.setMinHeight(dp(42));
        put(root, hint, 0, -2);
        record = button("开始录像", v -> {
            if (session == null || session.canRetry()) connect();
            else session.press();
        });
        record.setTextColor(INK);
        record.setTextSize(18);
        photo = button("拍照", v -> { if (session != null) session.photo(); });
        photo.setTextColor(MINT);
        photo.setTextSize(17);
        line(root, record, photo, 8, 56);
        LinearLayout.LayoutParams photoParams = new LinearLayout.LayoutParams(dp(110), -1);
        photoParams.leftMargin = dp(10);
        photo.setLayoutParams(photoParams);
        preview = button("暂停预览", v -> { if (session != null) session.togglePreview(); });
        open = button("查看最近文件", v -> playLatest());
        line(root, preview, open, 10, 50);
        LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(0,-1,1);
        right.leftMargin = dp(10);
        open.setLayoutParams(right);
        aiStatus = label(AiShare.summary(this), 14, MUTED);
        aiStatus.setMaxLines(2);
        aiStatus.setEllipsize(android.text.TextUtils.TruncateAt.END);
        aiSettings = button("AI 设置", v -> AiShare.settings(this));
        aiSettings.setTextColor(MINT);
        line(root, aiStatus, aiSettings, 15, 48);
        ask = button("用最近文件问 AI", v -> {
            String last = prefs.getString("last", null);
            if (last != null) {
                latest = Uri.parse(last);
                AiShare.offer(this, latest, false);
            }
        });
        put(root, ask, 8, dp(48));
        TextView caption = label("开发板遥控   /   可选", 13, MUTED);
        put(root, caption, 24, -2);
        ble = label("", 15, WHITE);
        pairing = button("配对", v -> pairingMenu());
        line(root, ble, pairing, 6, 50);
        keyboard = new Switch(this);
        keyboard.setText("外接键盘遥控   ·   F9 录像 / F10 拍照");
        keyboard.setTextSize(14);
        keyboard.setTextColor(WHITE);
        keyboard.setSaveEnabled(false);
        keyboard.setOnCheckedChangeListener((v, enabled) -> {
            shortcut.cancel();
            if (enabled) toast("已接受外接键盘的 F9 和 F10，离开应用后关闭");
            changed();
        });
        put(root, keyboard, 8, dp(50));
        TextView footer = label("开发板短按开始或结束录像，空闲时长按拍照。\n请保持应用在前台，离开时将自动结束录像。", 13, MUTED);
        footer.setLineSpacing(dp(3), 1f);
        put(root, footer, 12, -2);
        setContentView(scroll);
    }

    private void resize() {
        if (frame.getWidth() == 0 || frame.getHeight() == 0 || session == null) return;
        float ratio = session.aspect();
        int w = Math.min(frame.getWidth(), Math.round(frame.getHeight() * ratio));
        int h = Math.round(w / ratio);
        if (picture.getLayoutParams().width != w || picture.getLayoutParams().height != h)
            picture.setLayoutParams(new FrameLayout.LayoutParams(w,h,Gravity.CENTER));
    }

    private void enable(View v, boolean enabled) {
        v.setEnabled(enabled);
        v.setAlpha(enabled ? 1 : 0.46f);
    }

    @Override public void changed() {
        Phase phase = session == null ? Phase.CLOSED : session.phase();
        if (phase == Phase.PHOTO || phase == Phase.STARTING) {
            ++shareRequest;
            // TextureView needs to stay on screen to receive new frame updates.
            if (scroll.getScrollY() > 0) scroll.scrollTo(0, 0);
        }
        boolean recording = phase == Phase.RECORDING;
        boolean sleeping = phase == Phase.SLEEP;
        boolean closed = phase == Phase.CLOSED;
        boolean ready = session != null && session.idle();
        boolean retry = session == null || session.canRetry();
        boolean busy = !closed && !ready;
        String state, action;
        switch (phase) {
            case PREVIEW: state = "●  预览中"; action = "开始录像"; break;
            case SLEEP: state = "已休眠"; action = "开始录像"; break;
            case PHOTO: state = "拍照中"; action = "请稍候…"; break;
            case STARTING: state = "启动中"; action = "准备中…"; break;
            case RECORDING: state = "●  录像中"; action = "结束录像"; break;
            case WRITING:
            case STOPPING: state = "保存中"; action = "保存中…"; break;
            default:
                state = retry ? "等待连接" : "正在连接";
                action = !has(Manifest.permission.CAMERA) ? "允许使用相机" : retry ? "重新连接" : "连接中…";
        }
        status.setText(state);
        status.setTextColor(recording ? CORAL : MINT);
        record.setText(action);
        record.setBackground(box(recording ? CORAL : MINT, 16));
        enable(record, ready || recording || retry);
        enable(photo, ready);
        enable(aiSettings, !busy);
        enable(ask, !busy && latest != null);
        String type = latest == null ? "文件" : latest.getPathSegments().contains("images") ? "照片" : "录像";
        open.setText("查看最近" + type);
        ask.setText("用最近" + type + "问 AI");
        preview.setText(sleeping ? "恢复预览" : "暂停预览");
        enable(preview, ready);
        enable(open, !busy && latest != null);
        enable(pairing, !busy);
        if (closed || phase == Phase.STOPPING || phase == Phase.WRITING) shortcut.cancel();
        enable(keyboard, !busy);
        enable(idle, !busy);
        pairing.setText(prefs.contains("key") ? "管理" : "配对");
        ble.setText(connection);
        idle.setText("空闲 " + delay() + " 秒休眠  ›");
        format.setText(closed ? "USB  /  UVC" : session.format());
        cover.setText(sleeping ? "视频流已暂停\n拍照或录像可直接唤醒" :
                phase == Phase.WRITING ? "正在校验文件" : "接入 USB 摄像头后显示预览");
        cover.setVisibility(closed || sleeping || phase == Phase.WRITING ? View.VISIBLE : View.GONE);
        hint.setText(session == null ? "允许相机权限后，连接支持 UVC 的 USB 摄像头" : session.hint());
        if (visible && (!closed && (!sleeping || keyboard.isChecked() || "已连接".equals(connection))))
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        resize();
        updateTimer();
    }

    private void updateTimer() {
        boolean active = session != null && session.phase() == Phase.RECORDING;
        if (active) {
            long sec = session.seconds();
            timer.setText(String.format(Locale.ROOT, "●  %02d:%02d", sec/60, sec%60));
        } else timer.setText("无声");
        timer.setTextColor(active ? CORAL : WHITE);
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!visible) return;
            if (session != null && session.phase() == Phase.RECORDING) updateTimer();
            ui.postDelayed(this, 500);
        }
    };

    @Override public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
        surface = new Surface(texture);
        if (session != null) session.surface(surface);
    }
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int w, int h) { }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture texture) {
        if (session != null && session.phase() == Phase.PHOTO) session.frame();
    }
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        if (session != null) session.surface(null);
        if (surface != null) surface.release();
        surface = null;
        return true;
    }
}
