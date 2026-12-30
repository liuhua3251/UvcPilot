package org.uvcpilot.camera;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.SystemClock;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Android BLE 按键连接与鉴权模块（纯 Java 8，Android API 31-35，无外部依赖）。
 *
 * <p>职责边界：仅负责 BLE 扫描、GATT 连接、CCCD 订阅、16 字节随机 Nonce 挑战握手、
 * 17 字节 HMAC-SHA256 帧校验、防重放/防过期按键分发及断连自愈；录制逻辑由调用方负责。
 */
public final class BleLink {

    public static final int KEY_SHORT = 1;
    public static final int KEY_LONG = 2;

    public interface Listener {
        void status(String text);

        void key(int kind);
    }

    private static final UUID SERVICE_UUID =
            UUID.fromString("80481b50-a161-4614-b077-d71610833a01");
    private static final UUID NOTIFY_CHAR_UUID =
            UUID.fromString("80481b50-a161-4614-b077-d71610833a02");
    private static final UUID WRITE_CHAR_UUID =
            UUID.fromString("80481b50-a161-4614-b077-d71610833a03");
    private static final UUID CCCD_UUID =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final ParcelUuid SERVICE_PARCEL_UUID = new ParcelUuid(SERVICE_UUID);

    private static final String HMAC_ALG = "HmacSHA256";
    private static final int NONCE_LEN = 16;
    private static final int HEADER_LEN = 5;
    private static final int TAG_LEN = 12;
    private static final int PACKET_LEN = HEADER_LEN + TAG_LEN; // 17 bytes
    private static final int KIND_HANDSHAKE = 0;

    // 扫描与超时参数（兼顾低延迟重连与 Android 30s 内最多 5 次扫描限制）
    private static final long SCAN_WINDOW_MS = 12_000L;
    private static final long SCAN_CYCLE_PAUSE_MS = 2_000L;
    private static final long CONNECT_TIMEOUT_MS = 10_000L;
    private static final long HANDSHAKE_TIMEOUT_MS = 8_000L;
    private static final long BACKOFF_INITIAL_MS = 1_500L;
    private static final long BACKOFF_MAX_MS = 20_000L;
    private static final int BACKOFF_JITTER_MS = 500;
    private static final long STABLE_SESSION_MS = 5_000L;

    // 按键时效与序列窗口限制
    private static final long KEY_EVENT_TTL_MS = 2_000L;
    private static final long MAX_SEQ_GAP = 256L;
    private static final long UINT32_MAX = 0xFFFFFFFFL;
    private static final int MAX_BAD_PACKETS = 3;

    private enum State {
        STOPPED,
        WAIT_BT,
        BACKOFF,
        SCANNING,
        CONNECTING,
        HANDSHAKING,
        READY
    }

    private final Context appContext;
    private final SecretKeySpec hmacKeySpec;
    private final Listener listener;
    private final Handler mainHandler;
    private final SecureRandom secureRandom;
    private final Object queueToken = new Object();

    // 以下状态字段仅在主线程读写
    private boolean running;
    private boolean receiverRegistered;
    private State state = State.STOPPED;
    private String lastStatus;

    private long activeScanGen;
    private ScanSessionCallback activeScanCallback;

    private long activeConnGen;
    private BluetoothGatt activeGatt;
    private byte[] sessionNonce;
    private boolean cccdAcked;
    private boolean nonceDispatched;
    private long lastSeq;
    private long readySinceElapsedMs;
    private int badPacketCount;
    private int retryAttempt;

    private final Runnable scanWindowTimeoutRunnable = new Runnable() {
        @Override
        public void run() {
            if (!running || state != State.SCANNING) {
                return;
            }
            stopScanInternal();
            schedulePauseBeforeRescan();
        }
    };

    private final Runnable connectTimeoutRunnable = new Runnable() {
        @Override
        public void run() {
            if (!running || state != State.CONNECTING) {
                return;
            }
            failAndScheduleRetry("连接超时，准备重连");
        }
    };

    private final Runnable handshakeTimeoutRunnable = new Runnable() {
        @Override
        public void run() {
            if (!running || state != State.HANDSHAKING) {
                return;
            }
            failAndScheduleRetry("握手超时，准备重连");
        }
    };

    private final Runnable backoffRetryRunnable = new Runnable() {
        @Override
        public void run() {
            if (!running || state != State.BACKOFF) {
                return;
            }
            tryStartScan();
        }
    };

    private final BroadcastReceiver btStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null
                    || !BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())) {
                return;
            }
            final int btState =
                    intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
            postToMain(() -> onBluetoothStateChanged(btState));
        }
    };

    public BleLink(Context context, byte[] key, Listener listener) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(listener, "listener");
        if (key.length == 0) {
            throw new IllegalArgumentException("key must not be empty");
        }
        Context app = context.getApplicationContext();
        this.appContext = (app != null) ? app : context;
        this.listener = listener;
        this.mainHandler = new Handler(Looper.getMainLooper());
        this.secureRandom = new SecureRandom();

        byte[] keyCopy = Arrays.copyOf(key, key.length);
        try {
            this.hmacKeySpec = new SecretKeySpec(keyCopy, HMAC_ALG);
            Mac probe = Mac.getInstance(HMAC_ALG);
            probe.init(this.hmacKeySpec);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HMAC init failed");
        } finally {
            Arrays.fill(keyCopy, (byte) 0);
        }
    }

    public void start() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            startOnMain();
        } else {
            postToMain(this::startOnMain);
        }
    }

    public void stop() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            stopOnMain();
        } else {
            postToMain(this::stopOnMain);
        }
    }

    private void startOnMain() {
        if (running) {
            if (state == State.BACKOFF || state == State.WAIT_BT) {
                cancelTimers();
                retryAttempt = 0;
                lastStatus = null;
                tryStartScan();
            }
            return;
        }
        running = true;
        retryAttempt = 0;
        lastStatus = null;

        if (!appContext.getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
                || getAdapter() == null) {
            running = false;
            state = State.STOPPED;
            emitStatus("设备不支持蓝牙");
            return;
        }

        registerBtReceiverIfNeeded();
        tryStartScan();
    }

    private void stopOnMain() {
        if (!running && state == State.STOPPED) {
            return;
        }
        running = false;
        state = State.STOPPED;
        retryAttempt = 0;
        cancelTimers();
        mainHandler.removeCallbacksAndMessages(queueToken);
        unregisterBtReceiverIfNeeded();
        stopScanInternal();
        closeGattAndClearSession();
        lastStatus = null;
        emitStatus("已停止");
    }

    private void onBluetoothStateChanged(int btState) {
        if (!running) {
            return;
        }
        if (btState == BluetoothAdapter.STATE_TURNING_OFF
                || btState == BluetoothAdapter.STATE_OFF) {
            cancelTimers();
            stopScanInternal();
            closeGattAndClearSession();
            state = State.WAIT_BT;
            emitStatus("蓝牙已关闭");
        } else if (btState == BluetoothAdapter.STATE_ON) {
            cancelTimers();
            stopScanInternal();
            closeGattAndClearSession();
            retryAttempt = 0;
            tryStartScan();
        }
    }

    @SuppressLint("MissingPermission")
    private void tryStartScan() {
        if (!running) {
            return;
        }
        cancelTimers();
        stopScanInternal();
        closeGattAndClearSession();

        BluetoothAdapter adapter = getAdapter();
        if (adapter == null) {
            state = State.WAIT_BT;
            emitStatus("蓝牙不可用");
            return;
        }
        if (!adapter.isEnabled()) {
            state = State.WAIT_BT;
            emitStatus("蓝牙未开启");
            return;
        }
        if (!hasBlePermissions()) {
            scheduleBackoff("缺少蓝牙权限");
            return;
        }

        BluetoothLeScanner scanner;
        try {
            scanner = adapter.getBluetoothLeScanner();
        } catch (Throwable t) {
            scanner = null;
        }
        if (scanner == null) {
            scheduleBackoff("扫描器未就绪，稍后重试");
            return;
        }

        List<ScanFilter> filters = Collections.singletonList(
                new ScanFilter.Builder().setServiceUuid(SERVICE_PARCEL_UUID).build());
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .setNumOfMatches(ScanSettings.MATCH_NUM_ONE_ADVERTISEMENT)
                .setReportDelay(0L)
                .build();

        final long gen = ++activeScanGen;
        ScanSessionCallback callback = new ScanSessionCallback(gen);
        try {
            scanner.startScan(filters, settings, callback);
        } catch (SecurityException e) {
            scheduleBackoff("缺少蓝牙权限");
            return;
        } catch (Throwable t) {
            scheduleBackoff("扫描启动失败，稍后重试");
            return;
        }

        activeScanCallback = callback;
        state = State.SCANNING;
        scheduleTimer(scanWindowTimeoutRunnable, SCAN_WINDOW_MS);
        emitStatus("正在扫描");
    }

    @SuppressLint("MissingPermission")
    private void stopScanInternal() {
        activeScanGen++;
        ScanSessionCallback callback = activeScanCallback;
        activeScanCallback = null;
        if (callback == null) {
            return;
        }
        BluetoothAdapter adapter = getAdapter();
        if (adapter == null || !adapter.isEnabled() || !hasBlePermissions()) {
            return;
        }
        try {
            BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
            if (scanner != null) {
                scanner.stopScan(callback);
            }
        } catch (Throwable ignored) {
            // 蓝牙正在关闭或权限回收时忽略异常
        }
    }

    private void handleScanResult(long gen, ScanResult result) {
        if (!running || state != State.SCANNING || gen != activeScanGen) {
            return;
        }
        BluetoothDevice device = result.getDevice();
        if (device == null) {
            return;
        }
        ScanRecord record = result.getScanRecord();
        List<ParcelUuid> serviceUuids = (record != null) ? record.getServiceUuids() : null;
        if (serviceUuids == null || !serviceUuids.contains(SERVICE_PARCEL_UUID)) {
            return;
        }

        cancelTimers();
        stopScanInternal();
        connectToDevice(device);
    }

    private void handleScanFailed(long gen, int errorCode) {
        if (!running || state != State.SCANNING || gen != activeScanGen) {
            return;
        }
        cancelTimers();
        stopScanInternal();
        if (errorCode == ScanCallback.SCAN_FAILED_ALREADY_STARTED) {
            scheduleBackoff("扫描繁忙，稍后重试");
        } else {
            scheduleBackoff("扫描失败，稍后重试");
        }
    }

    @SuppressLint("MissingPermission")
    private void connectToDevice(BluetoothDevice device) {
        if (!running) {
            return;
        }
        BluetoothAdapter adapter = getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            state = State.WAIT_BT;
            emitStatus("蓝牙未开启");
            return;
        }
        if (!hasBlePermissions()) {
            scheduleBackoff("缺少蓝牙权限");
            return;
        }

        closeGattAndClearSession();
        final long gen = ++activeConnGen;
        GattSessionCallback callback = new GattSessionCallback(gen);
        BluetoothGatt gatt;
        try {
            gatt = device.connectGatt(appContext, false, callback, BluetoothDevice.TRANSPORT_LE);
        } catch (SecurityException e) {
            scheduleBackoff("缺少蓝牙权限");
            return;
        } catch (Throwable t) {
            scheduleBackoff("连接启动失败，准备重连");
            return;
        }

        if (gatt == null) {
            scheduleBackoff("连接创建失败，准备重连");
            return;
        }

        activeGatt = gatt;
        state = State.CONNECTING;
        scheduleTimer(connectTimeoutRunnable, CONNECT_TIMEOUT_MS);
        emitStatus("正在连接");
    }

    @SuppressLint("MissingPermission")
    private void handleConnectionStateChange(
            long gen, BluetoothGatt gatt, int status, int newState) {
        if (!isCurrentConn(gen, gatt)) {
            if (gatt != null && gatt != activeGatt) {
                closeGattQuietly(gatt, false);
            }
            return;
        }

        if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
            if (state != State.CONNECTING) {
                return;
            }
            cancelTimers();
            state = State.HANDSHAKING;
            scheduleTimer(handshakeTimeoutRunnable, HANDSHAKE_TIMEOUT_MS);
            emitStatus("正在握手");

            boolean discoverOk;
            try {
                discoverOk = gatt.discoverServices();
            } catch (SecurityException e) {
                failAndScheduleRetry("缺少蓝牙权限");
                return;
            } catch (Throwable t) {
                discoverOk = false;
            }
            if (!discoverOk) {
                failAndScheduleRetry("服务发现失败，准备重连");
            }
            return;
        }

        if (state == State.READY
                && readySinceElapsedMs > 0L
                && (SystemClock.elapsedRealtime() - readySinceElapsedMs) >= STABLE_SESSION_MS) {
            retryAttempt = 0;
        }
        failAndScheduleRetry("连接断开，准备重连");
    }

    @SuppressLint("MissingPermission")
    private void handleServicesDiscovered(long gen, BluetoothGatt gatt, int status) {
        if (!isCurrentConn(gen, gatt) || state != State.HANDSHAKING) {
            return;
        }
        if (status != BluetoothGatt.GATT_SUCCESS) {
            failAndScheduleRetry("服务发现失败，准备重连");
            return;
        }

        BluetoothGattService service = gatt.getService(SERVICE_UUID);
        if (service == null) {
            failAndScheduleRetry("服务不匹配，准备重连");
            return;
        }

        BluetoothGattCharacteristic notifyChar = service.getCharacteristic(NOTIFY_CHAR_UUID);
        BluetoothGattCharacteristic writeChar = service.getCharacteristic(WRITE_CHAR_UUID);
        if (notifyChar == null || writeChar == null) {
            failAndScheduleRetry("特征缺失，准备重连");
            return;
        }
        if ((notifyChar.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0
                || (writeChar.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE) == 0) {
            failAndScheduleRetry("特征属性不匹配，准备重连");
            return;
        }

        BluetoothGattDescriptor cccd = notifyChar.getDescriptor(CCCD_UUID);
        if (cccd == null) {
            failAndScheduleRetry("缺少订阅描述符，准备重连");
            return;
        }

        boolean notifyEnabled;
        try {
            notifyEnabled = gatt.setCharacteristicNotification(notifyChar, true);
        } catch (SecurityException e) {
            failAndScheduleRetry("缺少蓝牙权限");
            return;
        } catch (Throwable t) {
            notifyEnabled = false;
        }

        if (!notifyEnabled || !writeCccdEnableNotify(gatt, cccd)) {
            failAndScheduleRetry("订阅失败，准备重连");
        }
    }

    private void handleDescriptorWrite(
            long gen, BluetoothGatt gatt, UUID charUuid, UUID descUuid, int status) {
        if (!isCurrentConn(gen, gatt) || state != State.HANDSHAKING) {
            return;
        }
        if (!NOTIFY_CHAR_UUID.equals(charUuid) || !CCCD_UUID.equals(descUuid) || cccdAcked) {
            return;
        }
        if (status != BluetoothGatt.GATT_SUCCESS) {
            failAndScheduleRetry("订阅确认失败，准备重连");
            return;
        }

        BluetoothGattService service = gatt.getService(SERVICE_UUID);
        BluetoothGattCharacteristic writeChar =
                (service != null) ? service.getCharacteristic(WRITE_CHAR_UUID) : null;
        if (writeChar == null) {
            failAndScheduleRetry("握手特征不可用，准备重连");
            return;
        }

        cccdAcked = true;
        byte[] nonce = new byte[NONCE_LEN];
        secureRandom.nextBytes(nonce);
        wipeSessionNonce();
        sessionNonce = nonce;
        nonceDispatched = true;

        byte[] wireNonce = Arrays.copyOf(nonce, NONCE_LEN);
        if (!writeNonceWithResponse(gatt, writeChar, wireNonce)) {
            Arrays.fill(wireNonce, (byte) 0);
            failAndScheduleRetry("握手发送失败，准备重连");
        }
    }

    private void handleCharacteristicWrite(
            long gen, BluetoothGatt gatt, UUID charUuid, int status) {
        if (!isCurrentConn(gen, gatt) || !WRITE_CHAR_UUID.equals(charUuid)) {
            return;
        }
        if (status != BluetoothGatt.GATT_SUCCESS) {
            failAndScheduleRetry("握手写入失败，准备重连");
        }
    }

    private void handleCharacteristicChanged(
            long gen, BluetoothGatt gatt, UUID charUuid, byte[] payload, long rxElapsedMs) {
        try {
            if (!isCurrentConn(gen, gatt) || !NOTIFY_CHAR_UUID.equals(charUuid)) {
                return;
            }
            if (state != State.HANDSHAKING && state != State.READY) {
                return;
            }
            if (!nonceDispatched || sessionNonce == null) {
                return;
            }
            if (payload == null || payload.length != PACKET_LEN) {
                onInvalidPacket();
                return;
            }
            if (!verifyPacketMac(sessionNonce, payload)) {
                onInvalidPacket();
                return;
            }

            badPacketCount = 0;
            long seq = readUint32LE(payload, 0);
            int kind = payload[4] & 0xFF;

            if (state == State.HANDSHAKING) {
                if (seq != 0L || kind != KIND_HANDSHAKE) {
                    failAndScheduleRetry("握手响应无效，准备重连");
                    return;
                }
                cancelTimers();
                lastSeq = 0L;
                state = State.READY;
                readySinceElapsedMs = SystemClock.elapsedRealtime();
                emitStatus("已连接");
                return;
            }

            // READY 态：严格递增、不重复、不重放
            if (seq <= lastSeq) {
                return;
            }
            if ((seq - lastSeq) > MAX_SEQ_GAP) {
                failAndScheduleRetry("序列同步异常，准备重连");
                return;
            }

            lastSeq = seq;
            boolean seqExhausted = (seq == UINT32_MAX);
            long ageMs = SystemClock.elapsedRealtime() - rxElapsedMs;
            boolean expired = (ageMs < 0L || ageMs > KEY_EVENT_TTL_MS);

            if (!expired && (kind == KEY_SHORT || kind == KEY_LONG)) {
                listener.key(kind);
            }

            if (seqExhausted && running && isCurrentConn(gen, gatt)) {
                retryAttempt = 0;
                failAndScheduleRetry("会话轮换，准备重连");
            }
        } finally {
            if (payload != null) {
                Arrays.fill(payload, (byte) 0);
            }
        }
    }

    private void onInvalidPacket() {
        if (state == State.HANDSHAKING) {
            failAndScheduleRetry("握手校验失败，准备重连");
            return;
        }
        badPacketCount++;
        if (badPacketCount >= MAX_BAD_PACKETS) {
            failAndScheduleRetry("校验异常，准备重连");
        }
    }

    private void failAndScheduleRetry(String statusText) {
        if (!running) {
            return;
        }
        cancelTimers();
        stopScanInternal();
        closeGattAndClearSession();

        BluetoothAdapter adapter = getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            state = State.WAIT_BT;
            emitStatus("蓝牙已关闭");
            return;
        }
        scheduleBackoff(statusText);
    }

    private void schedulePauseBeforeRescan() {
        if (!running) {
            return;
        }
        cancelTimers();
        state = State.BACKOFF;
        long jitter = secureRandom.nextInt(BACKOFF_JITTER_MS + 1);
        scheduleTimer(backoffRetryRunnable, SCAN_CYCLE_PAUSE_MS + jitter);
    }

    private void scheduleBackoff(String statusText) {
        if (!running) {
            return;
        }
        cancelTimers();
        stopScanInternal();
        closeGattAndClearSession();

        int shift = Math.min(retryAttempt, 5);
        retryAttempt = Math.min(retryAttempt + 1, 10);
        long expDelay = Math.min(BACKOFF_MAX_MS, BACKOFF_INITIAL_MS * (1L << shift));
        long jitter = secureRandom.nextInt(BACKOFF_JITTER_MS + 1);

        state = State.BACKOFF;
        scheduleTimer(backoffRetryRunnable, expDelay + jitter);
        emitStatus(statusText);
    }

    private void closeGattAndClearSession() {
        activeConnGen++;
        BluetoothGatt gatt = activeGatt;
        activeGatt = null;
        wipeSessionNonce();
        cccdAcked = false;
        nonceDispatched = false;
        lastSeq = 0L;
        readySinceElapsedMs = 0L;
        badPacketCount = 0;
        if (gatt != null) {
            closeGattQuietly(gatt, true);
        }
    }

    @SuppressLint("MissingPermission")
    private void closeGattQuietly(BluetoothGatt gatt, boolean disconnectFirst) {
        if (disconnectFirst) {
            try {
                gatt.disconnect();
            } catch (Throwable ignored) {
                // ignore
            }
        }
        try {
            gatt.close();
        } catch (Throwable ignored) {
            // ignore
        }
    }

    private void wipeSessionNonce() {
        if (sessionNonce != null) {
            Arrays.fill(sessionNonce, (byte) 0);
            sessionNonce = null;
        }
    }

    @SuppressLint("MissingPermission")
    @SuppressWarnings("deprecation")
    private boolean writeCccdEnableNotify(BluetoothGatt gatt, BluetoothGattDescriptor cccd) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                int code = gatt.writeDescriptor(
                        cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                return code == BluetoothStatusCodes.SUCCESS;
            }
            return cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    && gatt.writeDescriptor(cccd);
        } catch (Throwable t) {
            return false;
        }
    }

    @SuppressLint("MissingPermission")
    @SuppressWarnings("deprecation")
    private boolean writeNonceWithResponse(
            BluetoothGatt gatt, BluetoothGattCharacteristic writeChar, byte[] value) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                int code = gatt.writeCharacteristic(
                        writeChar, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                return code == BluetoothStatusCodes.SUCCESS;
            }
            writeChar.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            return writeChar.setValue(value) && gatt.writeCharacteristic(writeChar);
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean verifyPacketMac(byte[] nonce, byte[] packet) {
        if (nonce == null || nonce.length != NONCE_LEN
                || packet == null || packet.length != PACKET_LEN) {
            return false;
        }
        byte[] fullMac = null;
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(hmacKeySpec);
            mac.update(nonce, 0, NONCE_LEN);
            mac.update(packet, 0, HEADER_LEN);
            fullMac = mac.doFinal();
            return constantTimeEquals(fullMac, 0, packet, HEADER_LEN, TAG_LEN);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            return false;
        } finally {
            if (fullMac != null) {
                Arrays.fill(fullMac, (byte) 0);
            }
        }
    }

    private static boolean constantTimeEquals(
            byte[] a, int aOff, byte[] b, int bOff, int len) {
        if (a == null || b == null || len <= 0
                || aOff < 0 || bOff < 0
                || a.length - aOff < len || b.length - bOff < len) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < len; i++) {
            diff |= (a[aOff + i] ^ b[bOff + i]) & 0xFF;
        }
        return diff == 0;
    }

    private static long readUint32LE(byte[] buf, int off) {
        return (buf[off] & 0xFFL)
                | ((buf[off + 1] & 0xFFL) << 8)
                | ((buf[off + 2] & 0xFFL) << 16)
                | ((buf[off + 3] & 0xFFL) << 24);
    }

    private boolean isCurrentConn(long gen, BluetoothGatt gatt) {
        return running && gatt != null && gatt == activeGatt && gen == activeConnGen;
    }

    private boolean hasBlePermissions() {
        return appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                        == PackageManager.PERMISSION_GRANTED
                && appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                        == PackageManager.PERMISSION_GRANTED;
    }

    private BluetoothAdapter getAdapter() {
        BluetoothManager bm =
                (BluetoothManager) appContext.getSystemService(Context.BLUETOOTH_SERVICE);
        return (bm != null) ? bm.getAdapter() : null;
    }

    private void registerBtReceiverIfNeeded() {
        if (receiverRegistered) {
            return;
        }
        IntentFilter filter = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(btStateReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                appContext.registerReceiver(btStateReceiver, filter);
            }
            receiverRegistered = true;
        } catch (Throwable ignored) {
            receiverRegistered = false;
        }
    }

    private void unregisterBtReceiverIfNeeded() {
        if (!receiverRegistered) {
            return;
        }
        receiverRegistered = false;
        try {
            appContext.unregisterReceiver(btStateReceiver);
        } catch (IllegalArgumentException ignored) {
            // ignore
        }
    }

    private void postToMain(Runnable task) {
        mainHandler.postAtTime(task, queueToken, SystemClock.uptimeMillis());
    }

    private void scheduleTimer(Runnable timerTask, long delayMs) {
        mainHandler.postAtTime(timerTask, queueToken, SystemClock.uptimeMillis() + delayMs);
    }

    private void cancelTimers() {
        mainHandler.removeCallbacks(scanWindowTimeoutRunnable);
        mainHandler.removeCallbacks(connectTimeoutRunnable);
        mainHandler.removeCallbacks(handshakeTimeoutRunnable);
        mainHandler.removeCallbacks(backoffRetryRunnable);
    }

    private void emitStatus(String text) {
        if (text == null || text.equals(lastStatus)) {
            return;
        }
        lastStatus = text;
        listener.status(text);
    }

    private final class ScanSessionCallback extends ScanCallback {
        private final long gen;

        ScanSessionCallback(long gen) {
            this.gen = gen;
        }

        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            if (result == null) {
                return;
            }
            postToMain(() -> handleScanResult(gen, result));
        }

        @Override
        public void onBatchScanResults(List<ScanResult> results) {
            if (results == null || results.isEmpty()) {
                return;
            }
            for (ScanResult r : results) {
                if (r != null) {
                    postToMain(() -> handleScanResult(gen, r));
                    break;
                }
            }
        }

        @Override
        public void onScanFailed(int errorCode) {
            postToMain(() -> handleScanFailed(gen, errorCode));
        }
    }

    private final class GattSessionCallback extends BluetoothGattCallback {
        private final long gen;

        GattSessionCallback(long gen) {
            this.gen = gen;
        }

        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            postToMain(() -> handleConnectionStateChange(gen, gatt, status, newState));
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            postToMain(() -> handleServicesDiscovered(gen, gatt, status));
        }

        @Override
        public void onDescriptorWrite(
                BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
            final UUID descUuid = (descriptor != null) ? descriptor.getUuid() : null;
            final UUID charUuid =
                    (descriptor != null && descriptor.getCharacteristic() != null)
                            ? descriptor.getCharacteristic().getUuid()
                            : null;
            postToMain(() -> handleDescriptorWrite(gen, gatt, charUuid, descUuid, status));
        }

        @Override
        public void onCharacteristicWrite(
                BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
            final UUID charUuid = (characteristic != null) ? characteristic.getUuid() : null;
            postToMain(() -> handleCharacteristicWrite(gen, gatt, charUuid, status));
        }

        @Override
        public void onCharacteristicChanged(
                BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, byte[] value) {
            final long rxElapsedMs = SystemClock.elapsedRealtime();
            final UUID charUuid = (characteristic != null) ? characteristic.getUuid() : null;
            final byte[] copy = (value != null) ? Arrays.copyOf(value, value.length) : null;
            postToMain(() -> handleCharacteristicChanged(gen, gatt, charUuid, copy, rxElapsedMs));
        }

        @SuppressWarnings("deprecation")
        @Override
        public void onCharacteristicChanged(
                BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                return;
            }
            final long rxElapsedMs = SystemClock.elapsedRealtime();
            final UUID charUuid = (characteristic != null) ? characteristic.getUuid() : null;
            final byte[] raw = (characteristic != null) ? characteristic.getValue() : null;
            final byte[] copy = (raw != null) ? Arrays.copyOf(raw, raw.length) : null;
            postToMain(() -> handleCharacteristicChanged(gen, gatt, charUuid, copy, rxElapsedMs));
        }
    }
}
