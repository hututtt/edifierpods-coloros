package io.github.panda35064.edifierpods;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothSocket;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.media.AudioManager;
import android.os.Looper;
import android.widget.Toast;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.util.SparseArray;

import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Manages the Edifier Connect Classic RFCOMM/SPP control session inside
 * {@code com.android.bluetooth}, supporting V2 plain (Fit900NB Turbo), V2 XOR (0xA5),
 * V1 (0x2019), 150ms init query pacing, 250ms post-SET readback, and official app handover.
 */
public final class EdifierSession {
    public interface Listener {
        void onStateUpdated(ConfigStore.HeadsetState state);
    }

    private static final long INIT_QUERY_PACING_MS = 150L;
    private static final long POST_SET_READBACK_MS = 250L;
    private static final long RECONNECT_BACKOFF_MIN_MS = 1800L;
    private static final long RECONNECT_BACKOFF_MAX_MS = 12000L;
    private static final long POWER_OFF_GRACE_MS = 3000L;
    private static final long BLE_SCAN_COMPANION_MS = 3500L;

    // ---- Dual-device control lease (fork4: manual tap is top priority) ----
    // The Edifier SPP control channel is single-owner across dual-device
    // connections: while the other phone holds it, this side's frames are
    // silently ignored, so nobody can steal it unilaterally. Shared
    // mechanism with the Xiaomi side (parameters must match exactly):
    //  - Holder opens a yield-window: after 12s owned it releases SPP for
    //    ~3s, then reclaims (reconnect + handshake) if nobody took over.
    //    UI renders cached state during the window: no flicker/events.
    //    A failed reclaim means the other side took it -> OCCUPIED.
    //  - Tapper force-takeover: any control tap queues the intent
    //    (TTL 600s) and rebuilds the SPP handshake every 1s for 30s to
    //    catch the holder's yield-window; on success the queued intent
    //    executes immediately and is announced. After 30s it falls back
    //    to the restrained 15/30/60s re-probe. Expected latency: a few
    //    seconds, worst case ~15s (just missed a window).
    //  - Manual override: 300s after a manual takeover this side still
    //    opens yield-windows, but the other side's playback must not
    //    steal back (enforced on the loser via suppression, below).
    //  - Anti-pingpong (fork4, last tap wins): losing the channel in
    //    our own yield-window ALWAYS means the other side took it
    //    deliberately (a peer with no intent never probes the window),
    //    even if we tapped here within the last 300s. Enter occupied +
    //    suppress local playback takeover for 300s, drop any stale
    //    queued/force intent, and never steal it back; only a NEW
    //    local tap retakes. After suppression expiry, playback
    //    priority resumes. Idle yield (180s no playback + 300s no
    //    manual) is retained from fork1/fork2.
    //  - Yield-window reliability (fork4): the 12s/3s cycle must never
    //    die silently. Tap deferral has a hard cap, a missing socket
    //    retries instead of cancelling the cycle, cancelled timers
    //    clear their pending marker, and the 10s monitor re-arms the
    //    cycle if OWNED is ever left without a pending window.
    //  - A non-owner with no intent (no queued tap, no playback) must
    //    NOT re-probe: any handshake landing in the holder's window
    //    would steal the channel unintentionally.
    private static final long LEASE_MONITOR_MS = 10_000L;
    private static final long LEASE_REPROBE_MIN_MS = 15_000L;
    private static final long LEASE_REPROBE_MAX_MS = 60_000L;
    private static final long LEASE_TAKEOVER_BURST_MS = 1_500L;
    private static final int LEASE_TAKEOVER_BURST_COUNT = 3;
    private static final long LEASE_IDLE_NO_PLAYBACK_MS = 180_000L;
    private static final long LEASE_MANUAL_OVERRIDE_MS = 300_000L;
    private static final long LEASE_SUPPRESS_MS = 300_000L;
    private static final long LEASE_QUEUED_TTL_MS = 600_000L;
    private static final long LEASE_OCCUPANCY_CHECK_MS = 3_500L;
    private static final long LEASE_QUEUED_EXEC_DELAY_MS = 300L;
    private static final long LEASE_YIELD_WINDOW_PERIOD_MS = 12_000L;
    private static final long LEASE_YIELD_WINDOW_MS = 3_000L;
    // fork4: tap deferral may delay a due window by at most this much;
    // repeated taps/echoes must never postpone it indefinitely.
    private static final long LEASE_YIELD_WINDOW_MAX_DEFER_MS = 5_000L;
    // fork4: an unanswered handshake this soon after our window opened
    // is a window loss (peer grabbed it), however it was detected.
    private static final long LEASE_WINDOW_LOSS_DETECT_MS = 15_000L;
    private static final long LEASE_FORCE_RETRY_MS = 1_000L;
    private static final long LEASE_FORCE_DURATION_MS = 30_000L;
    private static final long LEASE_LOG_RATE_MS = 60_000L;
    // fork2: a write+readback that draws no frame at all means the other
    // phone took the channel after we last owned it (stale OWNED).
    private static final long LEASE_WRITE_CONFIRM_MS = 2_500L;
    private static final long LEASE_LIVENESS_STALE_MS = 45_000L;
    private static final long LEASE_LIVENESS_PROBE_GAP_MS = 20_000L;

    private static final int LEASE_CONNECTING = 0;
    private static final int LEASE_OWNED = 1;
    private static final int LEASE_OCCUPIED = 2;   // other device controls
    private static final int LEASE_YIELDED_IDLE = 3;
    private static final int LEASE_YIELD_WINDOW = 4; // holder released SPP ~3s

    private static final String EDIFIER_GATT_SUFFIX = "-1a48-11e9-ab14-d663bd873d93";
    private static final UUID DEFAULT_READ_UUID = UUID.fromString("48090001-1a48-11e9-ab14-d663bd873d93");
    private static final UUID DEFAULT_WRITE_UUID = UUID.fromString("48090002-1a48-11e9-ab14-d663bd873d93");
    private static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private final Context ctx;
    private final BluetoothDevice device;
    private final ConfigStore.HookConfig cfg;
    private final Listener listener;
    private final EdifierDeviceDetector.CatalogProduct productMeta;

    private final HandlerThread workThread;
    private final Handler workHandler;
    private final Object socketLock = new Object();

    private volatile boolean closed;
    private volatile boolean yielded;
    private volatile boolean disconnectExpected;
    private volatile long expectedDisconnectUntilMs;
    private volatile String disconnectReason = "";
    private volatile BluetoothSocket socket;
    private volatile BluetoothSocket connectingSocket;
    private volatile OutputStream outStream;
    private volatile BluetoothGatt activeGatt;
    private volatile BluetoothGattCharacteristic activeWriteChar;
    private volatile boolean gattConnecting;
    private volatile boolean gattCompanionScanTried;
    private volatile ScanCallback companionScanCallback;
    private volatile Thread readerThread;
    private volatile long reconnectDelayMs = RECONNECT_BACKOFF_MIN_MS;
    private volatile int lastNcSubmodeIndex = -1;
    private volatile int lastNcGain = Integer.MIN_VALUE;
    private volatile int lastAmbientGain = 2; // 1=突出人声, 2=平衡, 3=突出背景声
    private volatile int customEqIndex = 0;
    private volatile boolean pendingPowerOffAfterConnect;
    private String lastLoggedHdCodecKey = "";
    private String lastLoggedMultipointKey = "";

    // Lease state (see constants above)
    private volatile int leaseState = LEASE_CONNECTING;
    private volatile boolean leaseParked; // yielded idle: do not re-probe
    private volatile long leaseLastFrameAtMs;
    private volatile long leaseConnectStartedAtMs;
    private volatile long leaseLastManualAtMs;
    private volatile long leaseLastPlaybackAtMs;
    private volatile boolean leaseWasMusicActive;
    private volatile long leaseReprobeDelayMs = LEASE_REPROBE_MIN_MS;
    private volatile int leaseBurstLeft;
    private volatile int queuedSetCmd = -1;
    private volatile byte[] queuedSetPayload;
    private volatile int queuedQueryCmd;
    private volatile long queuedExpiresAtMs;
    private volatile long leaseLastProbeAtMs;
    // fork3 yield-window / force-takeover / suppression state
    private volatile int leaseYieldWindowGen;
    private volatile int leaseYieldWindowPendingGen;
    private volatile int leaseForceGen;
    private volatile boolean leaseForceActive;
    private volatile long leaseForceUntilMs;
    private volatile long leaseForceIntentUntilMs;
    private volatile boolean leaseReclaimAfterYieldWindow;
    private volatile boolean leaseProbeOnlyHandshake;
    private volatile long leaseManualOverrideUntilMs;
    private volatile long leasePlaybackSuppressedUntilMs;
    // fork4 yield-window reliability state
    private volatile long leaseYieldWindowDueAtMs;
    private volatile long leaseLastYieldWindowAtMs;
    private volatile boolean leaseQueuedAnnounce = true;
    private volatile int leasePendingWriteCmd = -1;
    private volatile byte[] leasePendingWritePayload;
    private volatile int leasePendingWriteQueryCmd;
    private volatile long leasePendingWriteAtMs;
    private volatile long leaseLastYieldLogAtMs = -LEASE_LOG_RATE_MS;
    private volatile long leaseLastReclaimLogAtMs = -LEASE_LOG_RATE_MS;
    private volatile long leaseLastSuppressedLogAtMs = -LEASE_LOG_RATE_MS;

    private final EdifierFraming.StreamParser parser;
    private volatile int protoVersion;
    private volatile int xorMask;
    private volatile EdifierProtocol.DeviceCapabilities caps;
    private volatile byte[] lastRawAncPayload;

    private final ConfigStore.HeadsetState state = new ConfigStore.HeadsetState();

    public EdifierSession(
            Context ctx,
            BluetoothDevice device,
            ConfigStore.HookConfig cfg,
            Listener listener
    ) {
        this.ctx = ctx;
        this.device = device;
        this.cfg = cfg;
        this.listener = listener;

        String rawName = safeGetName(device);
        String mac = safeGetAddress(device);
        String model = EdifierDeviceDetector.normalizeModelName(rawName);
        this.productMeta = EdifierDeviceDetector.findProductByName(rawName);

        if (this.productMeta != null) {
            this.protoVersion = this.productMeta.effectiveProtocolVersion();
            this.xorMask = this.productMeta.effectiveXorMask();
        } else {
            this.protoVersion = EdifierFraming.PROTO_V2;
            this.xorMask = EdifierFraming.MASK_PLAIN;
        }
        this.parser = new EdifierFraming.StreamParser(this.protoVersion, this.xorMask);

        synchronized (state) {
            state.connected = true;
            state.mac = mac;
            state.name = rawName;
            state.modelName = this.productMeta != null ? this.productMeta.name : model;
            state.protocolVersion = this.protoVersion == EdifierFraming.PROTO_V1 ? 1 : 2;
            state.xorMask = this.xorMask;
            state.supportsNcAsm = true;
            state.supportsRepair = true;
            state.supportsShutdown = true;
            state.lastEvent = "Connecting";
            int hfpBat = readHfpBatteryLevel(device);
            if (hfpBat >= 0 && hfpBat <= 100) {
                state.singleBattery = hfpBat;
            }
            state.updatedAtMs = System.currentTimeMillis();
        }

        this.workThread = new HandlerThread("EdifierPods-Session");
        this.workThread.start();
        this.workHandler = new Handler(this.workThread.getLooper());
    }

    public BluetoothDevice getDevice() {
        return device;
    }

    private static int readHfpBatteryLevel(BluetoothDevice dev) {
        if (dev == null) return -1;
        try {
            Object res = dev.getClass().getMethod("getBatteryLevel").invoke(dev);
            if (res instanceof Integer) {
                int v = (Integer) res;
                return (v >= 0 && v <= 100) ? v : -1;
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    public void updateHfpFallbackBattery(int level) {
        if (closed || level < 0 || level > 100) {
            return;
        }
        boolean changed = false;
        synchronized (state) {
            if (!state.hasMultiBattery()) {
                if (state.singleBattery != level) {
                    state.singleBattery = level;
                    state.updatedAtMs = System.currentTimeMillis();
                    changed = true;
                }
            }
        }
        if (changed) {
            emitState();
        }
    }

    public String getMac() {
        return state.mac;
    }

    public ConfigStore.HeadsetState getStateSnapshot() {
        synchronized (state) {
            return state.copy();
        }
    }

    public void start() {
        if (closed) return;
        leaseLastPlaybackAtMs = SystemClock.uptimeMillis();
        emitState();
        workHandler.post(this::connectLoop);
        workHandler.postDelayed(this::leaseMonitorTick, LEASE_MONITOR_MS);
    }

    public void setYielded(boolean yield) {
        this.yielded = yield;
        // Edifier Connect handover overrides the lease entirely.
        leaseYieldWindowGen++;
        leaseYieldWindowPendingGen = 0;
        leaseForceGen++;
        leaseForceActive = false;
        leaseReclaimAfterYieldWindow = false;
        leaseProbeOnlyHandshake = false;
        if (yield) {
            XposedCompat.log("Yielding RFCOMM session to Edifier Connect for " + state.mac);
            closeSocketQuietly();
        } else if (!closed) {
            leaseState = LEASE_CONNECTING;
            leaseParked = false;
            XposedCompat.log("Resuming RFCOMM session for " + state.mac);
            reconnectDelayMs = RECONNECT_BACKOFF_MIN_MS;
            workHandler.removeCallbacksAndMessages(null);
            workHandler.postDelayed(this::connectLoop, 600L);
            // removeCallbacksAndMessages also killed the lease monitor.
            workHandler.postDelayed(this::leaseMonitorTick, LEASE_MONITOR_MS);
        }
    }

    public void close() {
        closed = true;
        leaseYieldWindowGen++;
        leaseYieldWindowPendingGen = 0;
        leaseForceGen++;
        leaseForceActive = false;
        workHandler.removeCallbacksAndMessages(null);
        closeSocketQuietly();
        try {
            workThread.quitSafely();
        } catch (Throwable ignored) {
        }
        synchronized (state) {
            state.connected = false;
            state.updatedAtMs = System.currentTimeMillis();
        }
        emitState();
    }

    private void connectLoop() {
        if (closed || yielded || leaseParked) {
            return;
        }
        if (leaseState == LEASE_YIELD_WINDOW && !leaseForceActive) {
            return; // reclaim timer drives the reconnect after the window
        }
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter != null && adapter.isDiscovering()) {
                adapter.cancelDiscovery();
            }
        } catch (Throwable ignored) {
        }

        UUID uuid = EdifierDeviceDetector.SPP_UUID;
        if (productMeta != null && !productMeta.sppUuid.isEmpty()) {
            try {
                uuid = UUID.fromString(productMeta.sppUuid);
            } catch (Throwable ignored) {
            }
        }

        BluetoothSocket s = openSocketWithFallbacks(uuid);
        if (s == null) {
            if (!closed && !yielded) {
                XposedCompat.log("Edifier RFCOMM unavailable for " + state.modelName
                        + " (" + state.mac + "), trying BLE GATT fallback");
                tryConnectBleGatt(device, false);
            }
            return;
        }
        if (closed || yielded) {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
            return;
        }

        reconnectDelayMs = RECONNECT_BACKOFF_MIN_MS;
        parser.reset();
        synchronized (socketLock) {
            this.socket = s;
            try {
                this.outStream = s.getOutputStream();
            } catch (Throwable t) {
                closeSocketQuietly();
                scheduleReconnect();
                return;
            }
        }

        // fork3: reclaim / force-takeover / re-probe attempts must not
        // flicker the UI or spam events; cached state stays on screen
        // until a frame confirms ownership (or occupation is declared).
        boolean leaseAttempt = leaseReclaimAfterYieldWindow || leaseForceActive
                || leaseState == LEASE_OCCUPIED;
        if (!leaseAttempt) {
            synchronized (state) {
                state.lastEvent = "SPP";
                state.updatedAtMs = System.currentTimeMillis();
            }
            emitState();
            XposedCompat.log("Edifier RFCOMM connected to " + state.modelName + " (" + state.mac
                    + ") proto=" + (protoVersion == EdifierFraming.PROTO_V1 ? "V1" : "V2")
                    + " mask=0x" + String.format(Locale.US, "%02X", xorMask));
        } else {
            XposedCompat.debug("Lease: SPP attempt socket open for " + state.mac
                    + " reclaim=" + leaseReclaimAfterYieldWindow
                    + " force=" + leaseForceActive + " state=" + leaseState);
        }

        leaseConnectStartedAtMs = SystemClock.uptimeMillis();
        final BluetoothSocket connectedSocket = s;
        final long attemptStartMs = leaseConnectStartedAtMs;
        workHandler.postDelayed(() -> leaseOccupancyCheck(connectedSocket, attemptStartMs),
                LEASE_OCCUPANCY_CHECK_MS);
        startReader(s);
        if (pendingPowerOffAfterConnect) {
            pendingPowerOffAfterConnect = false;
            disconnectExpected = true;
            expectedDisconnectUntilMs = SystemClock.uptimeMillis() + POWER_OFF_GRACE_MS;
            workHandler.postDelayed(() -> {
                boolean ok = sendFrame(EdifierProtocol.CMD_POWER_OFF, EdifierProtocol.buildEmpty());
                XposedCompat.log("TX deferred PowerOff (0xEC 0xCE) ok=" + ok);
            }, 150L);
            return;
        }
        if (leaseProbeOnlyHandshake) {
            // fork3 reclaim/force attempt: a single ANC query (retried
            // once if silent) proves ownership without a full init
            // burst every cycle. Force success runs full init queries
            // from handleFrame; reclaim keeps cached state + fresh ANC.
            leaseProbeOnlyHandshake = false;
            postSend(EdifierProtocol.CMD_ANC_QUERY, EdifierProtocol.buildEmpty(), 100L);
            workHandler.postDelayed(() -> {
                if (leaseLastFrameAtMs < attemptStartMs && s == socket) {
                    sendFrame(EdifierProtocol.CMD_ANC_QUERY, EdifierProtocol.buildEmpty());
                }
            }, 600L);
        } else {
            scheduleInitialQueries();
        }
    }

    private BluetoothSocket openSocketWithFallbacks(UUID uuid) {
        // Official EC v8.5.8 SPPManager order: UUID primary -> Ch 1 fallback -> insecure variants -> Ch 5
        BluetoothSocket s = tryConnect(() -> device.createRfcommSocketToServiceRecord(uuid), "secure-UUID");
        if (s != null) return s;

        s = tryConnect(() -> createReflectionSocket(1, false), "rfcomm-ch1");
        if (s != null) return s;

        s = tryConnect(() -> device.createInsecureRfcommSocketToServiceRecord(uuid), "insecure-UUID");
        if (s != null) return s;

        s = tryConnect(() -> createReflectionSocket(1, true), "insecure-ch1");
        if (s != null) return s;

        s = tryConnect(() -> createReflectionSocket(5, false), "rfcomm-ch5");
        if (s != null) return s;

        return tryConnect(() -> createReflectionSocket(5, true), "insecure-ch5");
    }

    // ==================== BLE GATT Fallback (EC v8.5.8 BLEManager parity) ====================

    private void tryConnectBleGatt(final BluetoothDevice target, final boolean isCompanion) {
        if (closed || yielded || target == null) return;
        synchronized (socketLock) {
            if (activeGatt != null || gattConnecting) return;
            gattConnecting = true;
        }
        try {
            XposedCompat.log("Trying BLE GATT connect to " + safeGetAddress(target)
                    + (isCompanion ? " (companion)" : " (direct)"));
            BluetoothGatt gatt = target.connectGatt(ctx, false, new BluetoothGattCallback() {
                @Override
                public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
                    if (closed || yielded) {
                        closeGattQuietly(g);
                        return;
                    }
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        XposedCompat.log("BLE GATT connected status=" + status + " addr=" + safeGetAddress(target));
                        try {
                            if (!g.requestMtu(247)) {
                                g.discoverServices();
                            }
                        } catch (Throwable t) {
                            try {
                                g.discoverServices();
                            } catch (Throwable ignored) {
                            }
                        }
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        XposedCompat.debug("BLE GATT disconnected status=" + status + " addr=" + safeGetAddress(target));
                        boolean hadReady = (activeGatt == g && activeWriteChar != null);
                        closeGattQuietly(g);
                        if (disconnectExpected && SystemClock.uptimeMillis() <= expectedDisconnectUntilMs) {
                            disconnectExpected = false;
                            return;
                        }
                        if (!isCompanion && !hadReady && !gattCompanionScanTried && !closed && !yielded) {
                            gattCompanionScanTried = true;
                            scanCompanionBleAndConnect();
                        } else {
                            scheduleReconnect();
                        }
                    }
                }

                @Override
                public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
                    if (closed || yielded) return;
                    XposedCompat.debug("BLE GATT MTU=" + mtu + " status=" + status);
                    try {
                        g.discoverServices();
                    } catch (Throwable ignored) {
                    }
                }

                @Override
                public void onServicesDiscovered(BluetoothGatt g, int status) {
                    if (closed || yielded || status != BluetoothGatt.GATT_SUCCESS) {
                        closeGattQuietly(g);
                        if (!isCompanion && !gattCompanionScanTried) {
                            gattCompanionScanTried = true;
                            scanCompanionBleAndConnect();
                        } else {
                            scheduleReconnect();
                        }
                        return;
                    }
                    BluetoothGattService svc = findEdifierGattService(g);
                    if (svc == null) {
                        XposedCompat.debug("No Edifier GATT service on " + safeGetAddress(target));
                        closeGattQuietly(g);
                        if (!isCompanion && !gattCompanionScanTried) {
                            gattCompanionScanTried = true;
                            scanCompanionBleAndConnect();
                        } else {
                            scheduleReconnect();
                        }
                        return;
                    }
                    BluetoothGattCharacteristic readChar = findCharacteristic(svc,
                            productMeta != null ? productMeta.readUuid : "", DEFAULT_READ_UUID);
                    BluetoothGattCharacteristic writeChar = findCharacteristic(svc,
                            productMeta != null ? productMeta.writeUuid : "", DEFAULT_WRITE_UUID);
                    if (readChar == null || writeChar == null) {
                        XposedCompat.debug("Edifier GATT read/write characteristic missing");
                        closeGattQuietly(g);
                        scheduleReconnect();
                        return;
                    }
                    try {
                        g.setCharacteristicNotification(readChar, true);
                        BluetoothGattDescriptor cccd = readChar.getDescriptor(CCCD_UUID);
                        if (cccd != null) {
                            cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                            g.writeDescriptor(cccd);
                        }
                    } catch (Throwable t) {
                        XposedCompat.debug("BLE CCCD enable warning: " + t.getMessage());
                    }

                    parser.reset();
                    reconnectDelayMs = RECONNECT_BACKOFF_MIN_MS;
                    synchronized (socketLock) {
                        gattConnecting = false;
                        activeGatt = g;
                        activeWriteChar = writeChar;
                    }
                    boolean leaseAttempt = leaseReclaimAfterYieldWindow || leaseForceActive
                            || leaseState == LEASE_OCCUPIED;
                    if (!leaseAttempt) {
                        synchronized (state) {
                            state.lastEvent = "BLE-GATT";
                            state.updatedAtMs = System.currentTimeMillis();
                        }
                        emitState();
                    }
                    XposedCompat.log("Edifier BLE GATT ready on " + safeGetAddress(target));
                    if (leaseReclaimAfterYieldWindow || leaseState == LEASE_OCCUPIED) {
                        // fork3: a reclaim/re-probe that falls back to
                        // GATT still has to prove ownership; silence
                        // -> OCCUPIED (force loop handles itself).
                        leaseConnectStartedAtMs = SystemClock.uptimeMillis();
                        final long attemptStartMs = leaseConnectStartedAtMs;
                        workHandler.postDelayed(
                                () -> leaseOccupancyCheck(null, attemptStartMs),
                                LEASE_OCCUPANCY_CHECK_MS);
                    }
                    if (leaseProbeOnlyHandshake) {
                        leaseProbeOnlyHandshake = false;
                        workHandler.postDelayed(() -> sendFrame(
                                EdifierProtocol.CMD_ANC_QUERY,
                                EdifierProtocol.buildEmpty()), 300L);
                    } else {
                        workHandler.postDelayed(EdifierSession.this::scheduleInitialQueries, 300L);
                    }
                }

                @Override
                public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic characteristic) {
                    byte[] value = characteristic != null ? characteristic.getValue() : null;
                    if (value != null && value.length > 0) {
                        List<EdifierFraming.Frame> frames = parser.feed(value, 0, value.length);
                        for (EdifierFraming.Frame f : frames) {
                            handleFrame(f);
                        }
                    }
                }

                @Override
                public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic characteristic, byte[] value) {
                    if (value != null && value.length > 0) {
                        List<EdifierFraming.Frame> frames = parser.feed(value, 0, value.length);
                        for (EdifierFraming.Frame f : frames) {
                            handleFrame(f);
                        }
                    }
                }
            }, BluetoothDevice.TRANSPORT_LE);
            if (gatt == null) {
                synchronized (socketLock) {
                    gattConnecting = false;
                }
                scheduleReconnect();
            } else {
                synchronized (socketLock) {
                    activeGatt = gatt;
                }
            }
        } catch (Throwable t) {
            XposedCompat.log("BLE GATT connect failed for " + safeGetAddress(target) + ": " + t.getMessage());
            synchronized (socketLock) {
                gattConnecting = false;
            }
            scheduleReconnect();
        }
    }

    private void scanCompanionBleAndConnect() {
        if (closed || yielded) return;
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            BluetoothLeScanner scanner = adapter != null ? adapter.getBluetoothLeScanner() : null;
            if (scanner == null) {
                scheduleReconnect();
                return;
            }
            final boolean[] found = new boolean[1];
            final ScanCallback cb = new ScanCallback() {
                @Override
                public void onScanResult(int callbackType, ScanResult result) {
                    if (closed || yielded || found[0] || result == null || result.getDevice() == null) return;
                    ScanRecord rec = result.getScanRecord();
                    if (rec == null) return;
                    boolean match = false;
                    if (productMeta != null) {
                        List<ParcelUuid> uuids = rec.getServiceUuids();
                        if (uuids != null) {
                            for (ParcelUuid pu : uuids) {
                                if (pu == null || pu.getUuid() == null) continue;
                                String u = pu.getUuid().toString().toLowerCase(Locale.US);
                                if ((!productMeta.searchUuid.isEmpty() && productMeta.searchUuid.equals(u))
                                        || (!productMeta.serviceUuid.isEmpty() && productMeta.serviceUuid.equals(u))) {
                                    match = true;
                                    break;
                                }
                            }
                        }
                    }
                    if (!match) {
                        SparseArray<byte[]> mfg = rec.getManufacturerSpecificData();
                        if (mfg != null) {
                            for (int i = 0; i < mfg.size(); i++) {
                                String decoded = EdifierDeviceDetector.extractClassicMacFromMfgData(
                                        mfg.keyAt(i), mfg.valueAt(i), EdifierDeviceDetector.DEFAULT_MANUFACTURER_ID);
                                if (decoded != null && decoded.equalsIgnoreCase(state.mac)) {
                                    match = true;
                                    break;
                                }
                            }
                        }
                    }
                    if (match) {
                        found[0] = true;
                        stopCompanionScan();
                        tryConnectBleGatt(result.getDevice(), true);
                    }
                }
            };
            companionScanCallback = cb;
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build();
            scanner.startScan(null, settings, cb);
            workHandler.postDelayed(() -> {
                stopCompanionScan();
                if (!found[0] && !closed && !yielded) {
                    scheduleReconnect();
                }
            }, BLE_SCAN_COMPANION_MS);
        } catch (Throwable t) {
            XposedCompat.debug("Companion BLE scan failed: " + t.getMessage());
            scheduleReconnect();
        }
    }

    private void stopCompanionScan() {
        ScanCallback cb = companionScanCallback;
        companionScanCallback = null;
        if (cb == null) return;
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            BluetoothLeScanner scanner = adapter != null ? adapter.getBluetoothLeScanner() : null;
            if (scanner != null) {
                scanner.stopScan(cb);
            }
        } catch (Throwable ignored) {
        }
    }

    private BluetoothGattService findEdifierGattService(BluetoothGatt g) {
        if (g == null || g.getServices() == null) return null;
        String wanted = productMeta != null ? productMeta.serviceUuid : "";
        if (!wanted.isEmpty()) {
            try {
                BluetoothGattService exact = g.getService(UUID.fromString(wanted));
                if (exact != null) return exact;
            } catch (Throwable ignored) {
            }
        }
        for (BluetoothGattService svc : g.getServices()) {
            if (svc == null || svc.getUuid() == null) continue;
            String u = svc.getUuid().toString().toLowerCase(Locale.US);
            if (u.startsWith("4809") && u.endsWith(EDIFIER_GATT_SUFFIX)) {
                return svc;
            }
        }
        return null;
    }

    private static BluetoothGattCharacteristic findCharacteristic(
            BluetoothGattService svc, String preferredUuidStr, UUID fallbackUuid) {
        if (preferredUuidStr != null && !preferredUuidStr.isEmpty()) {
            try {
                BluetoothGattCharacteristic c = svc.getCharacteristic(UUID.fromString(preferredUuidStr));
                if (c != null) return c;
            } catch (Throwable ignored) {
            }
        }
        return svc.getCharacteristic(fallbackUuid);
    }

    private void closeGattQuietly(BluetoothGatt g) {
        synchronized (socketLock) {
            if (g == activeGatt) {
                activeGatt = null;
                activeWriteChar = null;
                gattConnecting = false;
            }
        }
        if (g != null) {
            try {
                g.disconnect();
            } catch (Throwable ignored) {
            }
            try {
                g.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private interface SocketFactory {
        BluetoothSocket create() throws Exception;
    }

    private BluetoothSocket tryConnect(SocketFactory factory, String label) {
        if (closed || yielded) return null;
        BluetoothSocket candidate = null;
        try {
            candidate = factory.create();
            if (candidate == null) return null;
            if (closed || yielded) {
                try {
                    candidate.close();
                } catch (Throwable ignored) {
                }
                return null;
            }
            connectingSocket = candidate;
            candidate.connect();
            if (closed || yielded) {
                try {
                    candidate.close();
                } catch (Throwable ignored) {
                }
                return null;
            }
            return candidate;
        } catch (Throwable t) {
            XposedCompat.log("RFCOMM " + label + " failed for " + state.mac + ": " + t.getMessage());
            if (candidate != null) {
                try {
                    candidate.close();
                } catch (Throwable ignored) {
                }
            }
            return null;
        } finally {
            if (connectingSocket == candidate) {
                connectingSocket = null;
            }
        }
    }

    private BluetoothSocket createReflectionSocket(int channel, boolean insecure) throws Exception {
        String name = insecure ? "createInsecureRfcommSocket" : "createRfcommSocket";
        Method m = device.getClass().getMethod(name, int.class);
        return (BluetoothSocket) m.invoke(device, channel);
    }

    private void startReader(final BluetoothSocket s) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[1024];
            try {
                InputStream is = s.getInputStream();
                while (!closed && !yielded && s == socket) {
                    int n = is.read(buf);
                    if (n < 0) {
                        break;
                    }
                    if (n > 0) {
                        List<EdifierFraming.Frame> frames = parser.feed(buf, 0, n);
                        for (EdifierFraming.Frame f : frames) {
                            handleFrame(f);
                        }
                    }
                }
            } catch (Throwable e) {
                if (disconnectExpected && SystemClock.uptimeMillis() <= expectedDisconnectUntilMs) {
                    String why = (disconnectReason != null && !disconnectReason.isEmpty())
                            ? disconnectReason : "power-off/repair command";
                    XposedCompat.log("Expected disconnect after " + why);
                } else if (!closed && !yielded) {
                    XposedCompat.debug("RFCOMM read ended: " + e.getMessage());
                }
            } finally {
                if (s == socket) {
                    closeSocketQuietly();
                    if (!closed && !yielded && !leaseParked && leaseState != LEASE_OCCUPIED) {
                        if (disconnectExpected && SystemClock.uptimeMillis() <= expectedDisconnectUntilMs) {
                            disconnectExpected = false;
                            disconnectReason = "";
                        } else {
                            scheduleReconnect();
                        }
                    }
                }
            }
        }, "EdifierPods-RX-" + (state.mac.length() >= 5 ? state.mac.substring(state.mac.length() - 5) : "bt"));
        t.setDaemon(true);
        this.readerThread = t;
        t.start();
    }

    private void scheduleReconnect() {
        if (closed || yielded || leaseParked) return;
        if (leaseState == LEASE_YIELD_WINDOW || leaseForceActive) {
            return; // reclaim timer / force-takeover loop drives reconnects
        }
        if (leaseState == LEASE_OCCUPIED) {
            // fork3: re-probing without intent would steal the channel
            // whenever an attempt lands in the holder's yield-window.
            // Only a queued/manual intent or unsuppressed playback may
            // re-probe (15/30/60s); otherwise park until tap/play.
            if (!leaseHasTakeoverIntent()) {
                leaseLogSuppressed("occupied, no takeover intent, parked (no re-probe)");
                return;
            }
            long delay = leaseReprobeDelayMs;
            leaseReprobeDelayMs = Math.min(LEASE_REPROBE_MAX_MS, leaseReprobeDelayMs * 2);
            XposedCompat.log("Lease: occupied by other device, re-probe in " + delay + "ms for " + state.mac);
            workHandler.postDelayed(this::connectLoop, delay);
            return;
        }
        long delay = reconnectDelayMs;
        reconnectDelayMs = Math.min(RECONNECT_BACKOFF_MAX_MS, (long) (reconnectDelayMs * 1.6));
        workHandler.postDelayed(this::connectLoop, delay);
    }

    private void closeSocketQuietly() {
        stopCompanionScan();
        BluetoothGatt g;
        BluetoothSocket pending = connectingSocket;
        connectingSocket = null;
        if (pending != null) {
            try {
                pending.close();
            } catch (Throwable ignored) {
            }
        }
        synchronized (socketLock) {
            outStream = null;
            BluetoothSocket s = socket;
            socket = null;
            g = activeGatt;
            activeGatt = null;
            activeWriteChar = null;
            gattConnecting = false;
            if (s != null) {
                try {
                    s.close();
                } catch (Throwable ignored) {
                }
            }
        }
        if (g != null) {
            try {
                g.disconnect();
            } catch (Throwable ignored) {
            }
            try {
                g.close();
            } catch (Throwable ignored) {
            }
        }
    }

    // ==================== Paced Init Queries ====================

    private void scheduleInitialQueries() {
        // Priority sequence: 0xD8 capability bitmap -> 0xD0 battery -> 0xF2 device state -> 0xCC ANC -> 0xC6 FW version
        long d = 100L;
        postSend(EdifierProtocol.CMD_CAPABILITY_QUERY, EdifierProtocol.buildEmpty(), d);
        d += INIT_QUERY_PACING_MS;
        postSend(EdifierProtocol.CMD_BATTERY_QUERY, EdifierProtocol.buildEmpty(), d);
        d += INIT_QUERY_PACING_MS;
        postSend(EdifierProtocol.CMD_DEVICE_STATE_QUERY_F2, EdifierProtocol.buildEmpty(), d);
        d += INIT_QUERY_PACING_MS;
        postSend(EdifierProtocol.CMD_ANC_QUERY, EdifierProtocol.buildEmpty(), d);
        d += INIT_QUERY_PACING_MS;
        postSend(EdifierProtocol.CMD_FW_VERSION_QUERY, EdifierProtocol.buildEmpty(), d);
    }

    private void scheduleCapabilityGatedQueries(EdifierProtocol.DeviceCapabilities c) {
        long d = INIT_QUERY_PACING_MS;
        if (c.deviceStateQueryByCmdF2) {
            postSend(EdifierProtocol.CMD_DEVICE_STATE_QUERY_F2, EdifierProtocol.buildEmpty(), d);
            d += INIT_QUERY_PACING_MS;
        }
        if (c.supportsWindNoise) {
            postSend(EdifierProtocol.CMD_WIND_NOISE_QUERY, EdifierProtocol.buildEmpty(), d);
            d += INIT_QUERY_PACING_MS;
        }
        if (c.supportsSpatialAudio) {
            postSend(EdifierProtocol.CMD_SPATIAL_AUDIO_QUERY, EdifierProtocol.buildEmpty(), d);
            d += INIT_QUERY_PACING_MS;
        }
        if (c.supportsScene) {
            postSend(EdifierProtocol.CMD_SCENE_QUERY, EdifierProtocol.buildEmpty(), d);
            d += INIT_QUERY_PACING_MS;
        }
        if (c.eqGroupIndex > 0) {
            postSend(EdifierProtocol.CMD_EQ_QUERY, EdifierProtocol.buildEmpty(), d);
            d += INIT_QUERY_PACING_MS;
            if (EdifierProtocolGroups.findCustomEqItem(c.eqGroupIndex) != null) {
                postSend(EdifierProtocol.CMD_CUSTOM_EQ_QUERY, EdifierProtocol.buildEmpty(), d);
                d += INIT_QUERY_PACING_MS;
            }
        }
        if (c.supportsLdac) {
            postSend(EdifierProtocol.CMD_LDAC_QUERY, EdifierProtocol.buildEmpty(), d);
            d += INIT_QUERY_PACING_MS;
        }
        if (c.supportsLhdc) {
            postSend(EdifierProtocol.CMD_LHDC_QUERY, EdifierProtocol.buildEmpty(), d);
            d += INIT_QUERY_PACING_MS;
        }
        if (c.supportsHdAudioCodec) {
            postSend(EdifierProtocol.CMD_HD_CODEC_QUERY, EdifierProtocol.buildEmpty(), d);
            d += INIT_QUERY_PACING_MS;
        }
        if (c.supportsMultipoint) {
            postSend(EdifierProtocol.CMD_MULTIPOINT_QUERY, EdifierProtocol.buildEmpty(), d);
            d += INIT_QUERY_PACING_MS;
        }
        if (c.supportsBtPairRecord) {
            postSend(EdifierProtocol.CMD_PAIR_RECORD_QUERY, EdifierProtocol.buildEmpty(), d);
            d += INIT_QUERY_PACING_MS;
        }
        if (c.supportsInEarDetect) {
            postSend(EdifierProtocol.CMD_IN_EAR_QUERY, EdifierProtocol.buildEmpty(), d);
            d += INIT_QUERY_PACING_MS;
        }
        if (c.supportsLed) {
            postSend(EdifierProtocol.CMD_LED_QUERY, EdifierProtocol.buildEmpty(), d);
            d += INIT_QUERY_PACING_MS;
        }
        if (c.supportsBeepSwitch) {
            postSend(EdifierProtocol.CMD_BEEP_SWITCH_QUERY, EdifierProtocol.buildEmpty(), d);
            d += INIT_QUERY_PACING_MS;
        }
        if (c.supportsBeepLanguage) {
            postSend(EdifierProtocol.CMD_PROMPT_LANG_QUERY, EdifierProtocol.buildEmpty(), d);
            d += INIT_QUERY_PACING_MS;
        }
        if (c.supportsTapSensitive) {
            postSend(EdifierProtocol.CMD_TAP_SENSITIVITY_QUERY, EdifierProtocol.buildEmpty(), d);
            d += INIT_QUERY_PACING_MS;
        }
        if (c.supportsBeepVolume) {
            postSend(EdifierProtocol.CMD_PROMPT_VOL_QUERY, EdifierProtocol.buildEmpty(), d);
            d += INIT_QUERY_PACING_MS;
        }
        if (c.supportsTimerShutdown) {
            postSend(EdifierProtocol.CMD_AUTO_OFF_QUERY, EdifierProtocol.buildEmpty(), d);
            d += INIT_QUERY_PACING_MS;
        }
        if (c.supportsNoAudioAutoOff) {
            postSend(EdifierProtocol.CMD_NO_AUDIO_OFF_QUERY, EdifierProtocol.buildEmpty(), d);
        }
    }

    private void postSend(final int cmd, final byte[] payload, long delayMs) {
        workHandler.postDelayed(() -> sendFrame(cmd, payload), Math.max(0L, delayMs));
    }

    private boolean sendFrame(int cmd, byte[] payload) {
        if (closed || yielded) return false;
        OutputStream os;
        BluetoothGatt gatt;
        BluetoothGattCharacteristic writeChar;
        synchronized (socketLock) {
            os = outStream;
            gatt = activeGatt;
            writeChar = activeWriteChar;
        }
        int pVer = protoVersion == EdifierFraming.PROTO_AUTO ? parser.getDetectedProtocol() : protoVersion;
        if (pVer <= 0) pVer = EdifierFraming.PROTO_V2;
        int mask = xorMask;
        byte[] wire = EdifierFraming.buildTxFrame(pVer, mask, cmd, payload);

        if (os != null) {
            try {
                synchronized (socketLock) {
                    os.write(wire);
                    os.flush();
                }
                XposedCompat.debug("TX(SPP) cmd=0x" + String.format(Locale.US, "%02X", cmd) + " [" + EdifierFraming.bytesToHex(wire) + "]");
                return true;
            } catch (Throwable t) {
                XposedCompat.debug("TX(SPP) failed cmd=0x" + String.format(Locale.US, "%02X", cmd) + ": " + t.getMessage());
                return false;
            }
        }
        if (gatt != null && writeChar != null) {
            try {
                int props = writeChar.getProperties();
                int writeType = (props & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                        ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                        : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
                boolean ok;
                if (Build.VERSION.SDK_INT >= 33) {
                    ok = gatt.writeCharacteristic(writeChar, wire, writeType) == 0;
                } else {
                    writeChar.setWriteType(writeType);
                    writeChar.setValue(wire);
                    ok = gatt.writeCharacteristic(writeChar);
                }
                XposedCompat.debug("TX(BLE) cmd=0x" + String.format(Locale.US, "%02X", cmd) + " ok=" + ok);
                return ok;
            } catch (Throwable t) {
                XposedCompat.debug("TX(BLE) failed cmd=0x" + String.format(Locale.US, "%02X", cmd) + ": " + t.getMessage());
                return false;
            }
        }
        return false;
    }

    // ==================== Frame Dispatch ====================

    private void handleFrame(EdifierFraming.Frame f) {
        XposedCompat.debug("RX " + f.toHex());
        long frameAtMs = SystemClock.uptimeMillis();
        leaseLastFrameAtMs = frameAtMs;
        if (leasePendingWriteCmd >= 0 && frameAtMs > leasePendingWriteAtMs) {
            leasePendingWriteCmd = -1; // headset answered: write confirmed
            leasePendingWritePayload = null;
        }
        // fork4: a frame already in flight when the yield-window opened
        // must not flip us back to OWNED and cancel the reclaim timer
        // (that left OWNED with no socket and no window cycle). The
        // reclaim handshake is the ownership proof for this cycle.
        if (leaseState != LEASE_OWNED && leaseState != LEASE_YIELD_WINDOW) {
            boolean wasForce = leaseForceActive;
            boolean wasReclaim = leaseReclaimAfterYieldWindow;
            leaseState = LEASE_OWNED;
            leaseParked = false;
            leaseReprobeDelayMs = LEASE_REPROBE_MIN_MS;
            leaseBurstLeft = 0;
            leaseForceActive = false;
            leaseForceGen++;
            leaseForceIntentUntilMs = 0L;
            leaseReclaimAfterYieldWindow = false;
            leaseYieldWindowGen++; // cancel any pending window/reclaim timer
            leaseYieldWindowPendingGen = 0;
            if (wasForce) {
                // Manual takeover won: 300s override (yield-windows still
                // open; the loser's playback suppression protects it).
                leaseManualOverrideUntilMs = frameAtMs + LEASE_MANUAL_OVERRIDE_MS;
                leasePlaybackSuppressedUntilMs = 0L;
                XposedCompat.log("Lease: force-takeover succeeded for " + state.mac
                        + ", manual override 300s");
                if (queuedSetCmd < 0) {
                    // Refresh-only takeover: still announce explicitly
                    // (leaseExecuteQueued announces the queued-intent case).
                    synchronized (state) {
                        state.lastEvent = "ForceTakeoverSucceeded";
                        state.updatedAtMs = System.currentTimeMillis();
                    }
                    emitState();
                }
                scheduleInitialQueries(); // refresh state the other side may have changed
            } else if (wasReclaim) {
                leaseLogReclaim("reclaim succeeded, control retained");
            } else {
                XposedCompat.log("Lease: control owned for " + state.mac);
            }
            leaseScheduleYieldWindow();
            workHandler.postDelayed(this::leaseExecuteQueued, LEASE_QUEUED_EXEC_DELAY_MS);
        } else if (leaseYieldWindowPendingGen == 0 && socket != null) {
            // Socket dropped/reconnected while leaseState stayed OWNED:
            // make sure the yield-window cycle is running again.
            leaseScheduleYieldWindow();
        }
        if (protoVersion == EdifierFraming.PROTO_AUTO && f.protocolVersion > 0) {
            protoVersion = f.protocolVersion;
            xorMask = f.xorMask;
            synchronized (state) {
                state.protocolVersion = protoVersion == EdifierFraming.PROTO_V1 ? 1 : 2;
                state.xorMask = xorMask;
            }
        }

        byte[] p = f.payload;
        boolean dirty = false;

        switch (f.cmd) {
            case EdifierProtocol.CMD_BATTERY_QUERY: {
                EdifierProtocol.BatteryReading br = EdifierProtocol.parseBattery(p);
                if (br != null) {
                    synchronized (state) {
                        if (br.isTws) {
                            if (br.left >= 0) state.leftBattery = br.left;
                            if (br.right >= 0) state.rightBattery = br.right;
                            if (br.box >= 0) state.caseBattery = br.box;
                        } else if (br.single >= 0) {
                            state.singleBattery = br.single;
                        }
                        dirty = true;
                    }
                }
                break;
            }
            case EdifierProtocol.CMD_DEVICE_STATE_QUERY_F2: {
                EdifierProtocol.DeviceStateReading ds = EdifierProtocol.parseDeviceStateF2(p);
                if (ds != null) {
                    synchronized (state) {
                        if (ds.isTws) {
                            if (ds.left >= 0) state.leftBattery = ds.left;
                            if (ds.right >= 0) state.rightBattery = ds.right;
                            if (ds.box >= 0) state.caseBattery = ds.box;
                            if (ds.caseStateKnown) state.caseCharging = ds.caseCharging;
                            if (ds.single >= 0 && state.leftBattery < 0 && state.rightBattery < 0) {
                                state.singleBattery = ds.single;
                            }
                        } else {
                            if (ds.single >= 0) state.singleBattery = ds.single;
                            if (ds.singleChargingKnown) state.singleCharging = ds.singleCharging;
                            if (ds.left >= 0) state.leftBattery = ds.left;
                            if (ds.right >= 0) state.rightBattery = ds.right;
                        }
                        dirty = true;
                    }
                }
                break;
            }
            case EdifierProtocol.CMD_CAPABILITY_QUERY: {
                EdifierProtocol.DeviceCapabilities parsed = EdifierProtocol.DeviceCapabilities.parse(p);
                this.caps = parsed;
                synchronized (state) {
                    state.capabilitiesLoaded = true;
                    state.ancGroupIndex = parsed.ncGroupIndex;
                    state.supportsNcAsm = parsed.ncGroupIndex > 0 || state.supportsNcAsm;
                    state.supportsWindNoise = parsed.supportsWindNoise;
                    state.supportsDsee = parsed.supportsWindNoise;
                    state.supportsSpatialAudio = parsed.supportsSpatialAudio;
                    state.supportsSpeakToChat = parsed.supportsSpatialAudio;
                    state.supportsScene = parsed.supportsScene;
                    state.eqGroupIndex = parsed.eqGroupIndex;
                    state.supportsEq = parsed.eqGroupIndex > 0;
                    state.tapGroupIndex = parsed.tapGroupIndex;
                    state.supportsTouchSensor = parsed.tapGroupIndex > 0;
                    state.supportsTapSensitive = parsed.supportsTapSensitive;
                    state.supportsLed = parsed.supportsLed;
                    state.supportsBeepSwitch = parsed.supportsBeepSwitch;
                    state.supportsBeepLanguage = parsed.supportsBeepLanguage;
                    state.supportsPromptVolume = parsed.supportsBeepVolume;
                    state.supportsWearDetect = parsed.supportsInEarDetect;
                    state.supportsMultipoint = parsed.supportsMultipoint;
                    state.supportsPairingRecord = parsed.supportsBtPairRecord;
                    state.supportsLdac = parsed.supportsLdac;
                    state.supportsLhdc = parsed.supportsLhdc;
                    state.supportsHdCodec = parsed.supportsHdAudioCodec;
                    state.supportsConnectionMode = parsed.supportsLdac || parsed.supportsLhdc || parsed.supportsHdAudioCodec;
                    state.supportsAutoPowerOff = parsed.supportsTimerShutdown;
                    state.supportsNoAudioAutoOff = parsed.supportsNoAudioAutoOff;
                    state.supportsShutdown = parsed.supportsShutdown;
                    state.supportsRepair = parsed.supportsRepair;
                    dirty = true;
                }
                // Re-decode cached ANC response if 0xCC arrived before 0xD8
                if (lastRawAncPayload != null) {
                    applyAncPayload(lastRawAncPayload);
                }
                scheduleCapabilityGatedQueries(parsed);
                break;
            }
            case EdifierProtocol.CMD_ANC_QUERY: {
                lastRawAncPayload = p.clone();
                dirty = applyAncPayload(p);
                break;
            }
            case EdifierProtocol.CMD_ANC_SET: {
                if (p.length >= 2) {
                    lastRawAncPayload = p.clone();
                    dirty = applyAncPayload(p);
                } else {
                    XposedCompat.debug("RX ANC_SET ACK: " + f.toHex());
                }
                break;
            }
            case EdifierProtocol.CMD_FW_VERSION_QUERY: {
                String fw = EdifierProtocol.parseFirmwareVersion(p);
                if (!fw.isEmpty()) {
                    synchronized (state) {
                        state.firmwareVersion = fw;
                        dirty = true;
                    }
                }
                break;
            }
            case EdifierProtocol.CMD_WIND_NOISE_QUERY:
            case EdifierProtocol.CMD_WIND_NOISE_SET: {
                boolean on = EdifierProtocol.parseBool(p);
                synchronized (state) {
                    state.windNoiseReduction = on;
                    state.dsee = on;
                    dirty = true;
                }
                break;
            }
            case EdifierProtocol.CMD_SPATIAL_AUDIO_QUERY:
            case EdifierProtocol.CMD_SPATIAL_AUDIO_SET: {
                boolean on = EdifierProtocol.parseBool(p);
                synchronized (state) {
                    state.spatialAudio = on;
                    state.supportsSpeakToChat = state.hasEffectiveSpatialAudio();
                    state.speakToChat = state.isEffectiveSpatialAudioOn();
                    dirty = true;
                }
                break;
            }
            case EdifierProtocol.CMD_SCENE_QUERY: {
                EdifierProtocol.SceneState ss = EdifierProtocol.parseSceneResponse(p);
                if (ss != null) {
                    synchronized (state) {
                        state.sceneIndex = ss.sceneIndex;
                        if (ss.groupIndex > 0) {
                            state.sceneGroupIndex = ss.groupIndex;
                        }
                        EdifierProtocolGroups.SceneItem si = EdifierProtocolGroups.findSceneItem(
                                state.sceneGroupIndex, ss.sceneIndex);
                        state.gameMode = si != null ? si.isGameMode() : (ss.sceneIndex == 1);
                        state.supportsSpeakToChat = state.hasEffectiveSpatialAudio();
                        state.speakToChat = state.isEffectiveSpatialAudioOn();
                        dirty = true;
                    }
                }
                break;
            }
            case EdifierProtocol.CMD_SCENE_SET: {
                XposedCompat.debug("RX SCENE_SET ACK: " + f.toHex());
                break;
            }
            case EdifierProtocol.CMD_EQ_QUERY: {
                int eqIdx = EdifierProtocol.parseU8(p, -1);
                if (eqIdx >= 0) {
                    synchronized (state) {
                        state.eqPresetId = eqIdx;
                        EdifierProtocolGroups.EqItem item = EdifierProtocolGroups.findEqItem(state.eqGroupIndex, eqIdx);
                        if (item != null) {
                            state.eqPresetName = item.labelZh;
                        }
                        dirty = true;
                    }
                }
                break;
            }
            case EdifierProtocol.CMD_EQ_SET: {
                XposedCompat.debug("RX EQ_SET ACK: " + f.toHex());
                break;
            }
            case EdifierProtocol.CMD_CUSTOM_EQ_QUERY: {
                EdifierProtocol.CustomEqState ceq = EdifierProtocol.parseCustomEqResponse(p);
                if (ceq != null) {
                    customEqIndex = ceq.eqIndex;
                    synchronized (state) {
                        state.customEqGroup = ceq.groupIndex;
                        state.eqBandCount = ceq.bands.size();
                        state.customEqData = EdifierProtocol.serializeCustomEqBands(ceq.bands);
                        dirty = true;
                    }
                    XposedCompat.debug("Parsed CustomEQ G" + ceq.groupIndex + " bands=" + ceq.bands.size()
                            + " data=" + state.customEqData);
                }
                break;
            }
            case EdifierProtocol.CMD_CUSTOM_EQ_SET: {
                XposedCompat.debug("RX CUSTOM_EQ_SET ACK: " + f.toHex());
                break;
            }
            case EdifierProtocol.CMD_CUSTOM_EQ_RESET: {
                XposedCompat.debug("RX CUSTOM_EQ_RESET ACK: " + f.toHex());
                if (p.length >= 2) {
                    EdifierProtocol.CustomEqState ceq = EdifierProtocol.parseCustomEqResponse(p);
                    if (ceq != null) {
                        customEqIndex = ceq.eqIndex;
                        synchronized (state) {
                            state.customEqGroup = ceq.groupIndex;
                            state.eqBandCount = ceq.bands.size();
                            state.customEqData = EdifierProtocol.serializeCustomEqBands(ceq.bands);
                            dirty = true;
                        }
                        XposedCompat.debug("Parsed CustomEQ after reset G" + ceq.groupIndex
                                + " bands=" + ceq.bands.size() + " data=" + state.customEqData);
                    }
                }
                break;
            }
            case EdifierProtocol.CMD_LDAC_QUERY:
            case EdifierProtocol.CMD_LDAC_SET: {
                int mode = EdifierProtocol.parseU8(p, -1);
                if (mode >= 0) {
                    synchronized (state) {
                        state.ldacMode = mode;
                        dirty = true;
                    }
                }
                break;
            }
            case EdifierProtocol.CMD_LHDC_QUERY: {
                int mode = EdifierProtocol.parseU8(p, -1);
                if (mode >= 0) {
                    synchronized (state) {
                        state.lhdcMode = mode;
                        dirty = true;
                    }
                }
                break;
            }
            case EdifierProtocol.CMD_LHDC_SET: {
                XposedCompat.debug("RX LHDC_SET ACK: " + f.toHex());
                break;
            }
            case EdifierProtocol.CMD_LED_QUERY: {
                synchronized (state) {
                    state.ledEnabled = EdifierProtocol.parseBool(p);
                    dirty = true;
                }
                break;
            }
            case EdifierProtocol.CMD_LED_SET: {
                XposedCompat.debug("RX LED_SET ACK: " + f.toHex());
                break;
            }
            case EdifierProtocol.CMD_BEEP_SWITCH_QUERY: {
                synchronized (state) {
                    state.beepSwitchEnabled = EdifierProtocol.parseBool(p);
                    dirty = true;
                }
                break;
            }
            case EdifierProtocol.CMD_BEEP_SWITCH_SET: {
                XposedCompat.debug("RX BEEP_SWITCH_SET ACK: " + f.toHex());
                break;
            }
            case EdifierProtocol.CMD_PROMPT_LANG_QUERY: {
                int lang = EdifierProtocol.parseU8(p, -1);
                if (lang >= 0) {
                    synchronized (state) {
                        state.beepLanguage = lang;
                        dirty = true;
                    }
                }
                break;
            }
            case EdifierProtocol.CMD_PROMPT_LANG_SET: {
                XposedCompat.debug("RX PROMPT_LANG_SET ACK: " + f.toHex());
                break;
            }
            case EdifierProtocol.CMD_TAP_SENSITIVITY_QUERY: {
                int sens = p.length >= 2 ? (p[1] & 0xFF) : EdifierProtocol.parseU8(p, -1);
                if (sens >= 0 && sens <= 2) {
                    synchronized (state) {
                        state.tapSensitivity = sens;
                        dirty = true;
                    }
                }
                break;
            }
            case EdifierProtocol.CMD_TAP_SENSITIVITY_SET: {
                XposedCompat.debug("RX TAP_SENSITIVITY_SET ACK: " + f.toHex());
                break;
            }
            case EdifierProtocol.CMD_HD_CODEC_QUERY: {
                EdifierProtocol.HdCodecState hc = EdifierProtocol.parseHdCodecResponse(p);
                if (hc != null) {
                    synchronized (state) {
                        if (hc.groupIndex > 0) {
                            state.hdCodecGroup = hc.groupIndex;
                        }
                        state.hdCodecMode = hc.ldacMode;
                        state.hdLhdcMode = hc.lhdcMode;
                        dirty = true;
                    }
                    String key = hc.groupIndex + ":" + hc.ldacMode + ":" + hc.lhdcMode;
                    String msg = "RX HD_CODEC_QUERY G" + hc.groupIndex
                            + " ldac=" + hc.ldacMode + " lhdc=" + hc.lhdcMode
                            + " raw=" + f.toHex();
                    if (!key.equals(lastLoggedHdCodecKey)) {
                        lastLoggedHdCodecKey = key;
                        XposedCompat.log(msg);
                    } else {
                        XposedCompat.debug(msg);
                    }
                }
                break;
            }
            case EdifierProtocol.CMD_HD_CODEC_SET: {
                XposedCompat.debug("RX HD_CODEC_SET ACK: " + f.toHex());
                break;
            }
            case EdifierProtocol.CMD_DEVICE_EXCEPTION: {
                int code = EdifierProtocol.parseDeviceExceptionCode(p);
                if (code >= 0) {
                    String desc = EdifierProtocol.describeDeviceException(code);
                    XposedCompat.log("RX DEVICE_EXCEPTION (0x16) code=" + code + " (" + desc + ") raw=" + f.toHex());
                    synchronized (state) {
                        state.lastEvent = "ex:" + code + ":" + System.currentTimeMillis();
                        dirty = true;
                    }
                }
                break;
            }
            case EdifierProtocol.CMD_POWER_OFF: {
                XposedCompat.log("RX PowerOff ACK: " + f.toHex());
                break;
            }
            case EdifierProtocol.CMD_MULTIPOINT_QUERY:
            case EdifierProtocol.CMD_MULTIPOINT_SET: {
                EdifierProtocol.MultipointState mp = EdifierProtocol.parseMultipointState(p);
                if (mp != null) {
                    synchronized (state) {
                        state.multipointEnabled = mp.enabled;
                        state.multipointIndex = mp.isIndexed ? mp.index : -1;
                        dirty = true;
                    }
                    String key = mp.isIndexed + ":" + mp.index + ":" + mp.enabled;
                    String msg = "RX MULTIPOINT indexed=" + mp.isIndexed
                            + " idx=" + mp.index + " enabled=" + mp.enabled
                            + " restart=" + mp.restartRequired + " mutexHd=" + mp.mutuallyExclusiveWithHd;
                    if (!key.equals(lastLoggedMultipointKey)) {
                        lastLoggedMultipointKey = key;
                        XposedCompat.log(msg);
                    } else {
                        XposedCompat.debug(msg);
                    }
                }
                break;
            }
            case EdifierProtocol.CMD_PAIR_RECORD_QUERY: {
                EdifierProtocol.PairingRecordList list = EdifierProtocol.parsePairingRecords(p);
                synchronized (state) {
                    state.multipointDevices = list.serializeCompact();
                    dirty = true;
                }
                break;
            }
            case EdifierProtocol.CMD_PROMPT_VOL_QUERY:
            case EdifierProtocol.CMD_PROMPT_VOL_SET: {
                int vol = EdifierProtocol.parseU8(p, -1);
                if (vol >= 0) {
                    synchronized (state) {
                        state.promptToneVolume = Math.max(0, Math.min(15, vol));
                        dirty = true;
                    }
                }
                break;
            }
            case EdifierProtocol.CMD_IN_EAR_QUERY: {
                if (p.length >= 2) {
                    synchronized (state) {
                        int g = p[0] & 0xFF;
                        int m = p[1] & 0xFF;
                        if (g > 0) state.inEarGroupIndex = g;
                        state.inEarMode = m;
                        state.wearAutoPause = m != 0;
                        dirty = true;
                    }
                } else if (p.length == 1) {
                    synchronized (state) {
                        int m = p[0] & 0xFF;
                        state.inEarMode = m;
                        state.wearAutoPause = m != 0;
                        dirty = true;
                    }
                }
                break;
            }
            case EdifierProtocol.CMD_IN_EAR_SET: {
                XposedCompat.debug("RX IN_EAR_SET ACK: " + f.toHex());
                break;
            }
            case EdifierProtocol.CMD_AUTO_OFF_QUERY:
            case EdifierProtocol.CMD_AUTO_OFF_SET: {
                int mins = EdifierProtocol.parseAutoOffMinutes(p);
                synchronized (state) {
                    state.autoPowerOffMinutes = mins;
                    dirty = true;
                }
                break;
            }
            case EdifierProtocol.CMD_NO_AUDIO_OFF_QUERY:
            case EdifierProtocol.CMD_NO_AUDIO_OFF_SET: {
                synchronized (state) {
                    state.noAudioAutoOff = EdifierProtocol.parseBool(p);
                    dirty = true;
                }
                break;
            }
            default:
                break;
        }

        if (dirty) {
            synchronized (state) {
                state.updatedAtMs = System.currentTimeMillis();
            }
            emitState();
        }
    }

    private boolean applyAncPayload(byte[] p) {
        EdifierProtocol.AncState anc = EdifierProtocol.parseAncResponse(p);
        if (anc == null) return false;
        synchronized (state) {
            int g = anc.groupIndex > 0 ? anc.groupIndex : state.ancGroupIndex;
            if (g > 0) state.ancGroupIndex = g;
            state.ancConfigIndex = anc.ancConfigIndex;
            EdifierProtocolGroups.AncItem item = EdifierProtocolGroups.findAncItem(state.ancGroupIndex, anc.ancConfigIndex);
            if (item != null) {
                state.ancMode = item.toSimpleAncMode();
                if (item.toSimpleAncMode() == ConfigStore.ANC_NC) {
                    lastNcSubmodeIndex = item.wireIndex;
                }
            } else {
                // Safe fallback when group is unknown (common Edifier convention: 1=Off, 2=ANC, 3=Ambient)
                if (anc.ancConfigIndex == 1) state.ancMode = ConfigStore.ANC_OFF;
                else if (anc.ancConfigIndex == 2) state.ancMode = ConfigStore.ANC_NC;
                else state.ancMode = ConfigStore.ANC_AMBIENT;
            }
            if (anc.hasGain()) {
                if (item != null && item.adjustableGain) {
                    int clamped = item.clampGain(anc.gainDb);
                    state.ancGainDb = clamped;
                    if (item.toSimpleAncMode() == ConfigStore.ANC_NC) {
                        lastNcGain = clamped;
                        state.asmLevel = Math.max(1, Math.min(20, clamped));
                    } else if (item.hasDiscreteGainStops()) {
                        lastAmbientGain = clamped;
                        state.asmLevel = clamped;
                    } else {
                        lastAmbientGain = clamped;
                        state.asmLevel = Math.max(1, Math.min(20, clamped + 10));
                    }
                } else {
                    state.ancGainDb = anc.gainDb;
                    state.asmLevel = Math.max(1, Math.min(20, anc.gainDb + 10));
                }
            }
            state.updatedAtMs = System.currentTimeMillis();
        }
        return true;
    }

    private void emitState() {
        if (listener != null) {
            listener.onStateUpdated(getStateSnapshot());
        }
    }

    // ==================== Command API ====================

    public void setSimpleAncMode(int mode) {
        int group = state.ancGroupIndex;
        int targetIdx = 1;
        if (mode == ConfigStore.ANC_NC && lastNcSubmodeIndex > 0
                && EdifierProtocolGroups.findAncItem(group, lastNcSubmodeIndex) != null) {
            targetIdx = lastNcSubmodeIndex;
        } else if (mode == ConfigStore.ANC_AMBIENT) {
            EdifierProtocolGroups.AncItem amb = EdifierProtocolGroups.findAmbientItem(group);
            targetIdx = amb != null ? amb.wireIndex : 3;
        } else if (mode == ConfigStore.ANC_OFF) {
            EdifierProtocolGroups.AncItem off = EdifierProtocolGroups.findOffItem(group);
            targetIdx = off != null ? off.wireIndex : 1;
        } else {
            EdifierProtocolGroups.AncItem nc = EdifierProtocolGroups.findPrimaryNcItem(group);
            targetIdx = nc != null ? nc.wireIndex : 2;
        }
        // Always pass null gain when switching top-level mode so 0xC1 sends 2 bytes
        // [groupIndex, targetIdx], preserving voice prompts (e.g. "环境音") and headset's saved stop.
        setAncSubmode(group, targetIdx, null);
    }

    public void setAncSubmode(int groupIndex, int ancConfigIndex, Integer gainDb) {
        int g = groupIndex > 0 ? groupIndex : Math.max(1, state.ancGroupIndex);
        EdifierProtocolGroups.AncItem item = EdifierProtocolGroups.findAncItem(g, ancConfigIndex);
        Integer effectiveGain = null;
        if (gainDb != null && item != null && item.adjustableGain) {
            effectiveGain = item.clampGain(gainDb);
            if (item.toSimpleAncMode() == ConfigStore.ANC_NC) {
                lastNcGain = effectiveGain;
            } else {
                lastAmbientGain = effectiveGain;
            }
        } else if (gainDb != null) {
            effectiveGain = gainDb;
        }
        synchronized (state) {
            state.ancGroupIndex = g;
            state.ancConfigIndex = ancConfigIndex;
            if (item != null) {
                state.ancMode = item.toSimpleAncMode();
                if (item.toSimpleAncMode() == ConfigStore.ANC_NC) {
                    lastNcSubmodeIndex = item.wireIndex;
                }
            }
            if (effectiveGain != null) {
                state.ancGainDb = effectiveGain;
                if (item != null && item.hasDiscreteGainStops()) {
                    state.asmLevel = effectiveGain;
                } else {
                    state.asmLevel = Math.max(1, Math.min(20, effectiveGain + 10));
                }
            }
            state.updatedAtMs = System.currentTimeMillis();
        }
        emitState();
        sendAndReadback(
                EdifierProtocol.CMD_ANC_SET,
                EdifierProtocol.buildAncSet(g, ancConfigIndex, effectiveGain),
                EdifierProtocol.CMD_ANC_QUERY
        );
    }

    public void cycleAncMode() {
        if (cfg != null) cfg.reload(false);
        int cur = state.ancMode;
        int next;
        if (cfg != null && cfg.cycleMode == ConfigStore.CYCLE_2WAY) {
            next = (cur == ConfigStore.ANC_NC) ? ConfigStore.ANC_AMBIENT : ConfigStore.ANC_NC;
        } else {
            if (cur == ConfigStore.ANC_NC) next = ConfigStore.ANC_AMBIENT;
            else if (cur == ConfigStore.ANC_AMBIENT) next = ConfigStore.ANC_OFF;
            else next = ConfigStore.ANC_NC;
        }
        setSimpleAncMode(next);
    }

    public void setWindNoise(boolean enabled) {
        sendAndReadback(EdifierProtocol.CMD_WIND_NOISE_SET,
                EdifierProtocol.buildWindNoiseSet(enabled),
                EdifierProtocol.CMD_WIND_NOISE_QUERY);
    }

    public void setSpatialAudio(boolean enabled) {
        if (state.supportsSpatialAudio) {
            synchronized (state) {
                state.spatialAudio = enabled;
                state.speakToChat = enabled;
                state.updatedAtMs = System.currentTimeMillis();
            }
            emitState();
            sendAndReadback(EdifierProtocol.CMD_SPATIAL_AUDIO_SET,
                    EdifierProtocol.buildSpatialAudioSet(enabled),
                    EdifierProtocol.CMD_SPATIAL_AUDIO_QUERY);
            return;
        }
        EdifierProtocolGroups.SceneItem spatialItem = EdifierProtocolGroups.findSpatialSceneItem(state.sceneGroupIndex);
        if (spatialItem != null) {
            EdifierProtocolGroups.SceneItem musicItem = EdifierProtocolGroups.findMusicSceneItem(state.sceneGroupIndex);
            int targetIdx = enabled ? spatialItem.wireIndex : (musicItem != null ? musicItem.wireIndex : 0);
            setScene(0, targetIdx);
        }
    }

    public void setScene(int groupIndex, int sceneIndex) {
        synchronized (state) {
            state.sceneIndex = sceneIndex;
            EdifierProtocolGroups.SceneItem si = EdifierProtocolGroups.findSceneItem(state.sceneGroupIndex, sceneIndex);
            state.gameMode = si != null ? si.isGameMode() : (sceneIndex == 1);
            state.supportsSpeakToChat = state.hasEffectiveSpatialAudio();
            state.speakToChat = state.isEffectiveSpatialAudioOn();
            state.updatedAtMs = System.currentTimeMillis();
        }
        emitState();
        boolean includeGroup = groupIndex > 0;
        sendAndReadback(EdifierProtocol.CMD_SCENE_SET,
                EdifierProtocol.buildSceneSet(groupIndex, sceneIndex, includeGroup),
                EdifierProtocol.CMD_SCENE_QUERY);
    }

    public void setGameMode(boolean enabled) {
        int g = state.sceneGroupIndex;
        EdifierProtocolGroups.SceneItem[] items = EdifierProtocolGroups.getSceneGroup(g);
        int target = enabled ? 1 : 0;
        for (EdifierProtocolGroups.SceneItem it : items) {
            if (enabled && it.isGameMode()) {
                target = it.wireIndex;
                break;
            }
            if (!enabled && !it.isGameMode()) {
                target = it.wireIndex;
                break;
            }
        }
        setScene(0, target);
    }

    public void setEqPreset(int eqConfigIndex) {
        final EdifierProtocolGroups.EqItem item;
        synchronized (state) {
            state.eqPresetId = eqConfigIndex;
            item = EdifierProtocolGroups.findEqItem(state.eqGroupIndex, eqConfigIndex);
            if (item != null) {
                state.eqPresetName = item.labelZh;
            }
            state.updatedAtMs = System.currentTimeMillis();
        }
        emitState();
        sendAndReadback(EdifierProtocol.CMD_EQ_SET,
                EdifierProtocol.buildEqSet(eqConfigIndex),
                EdifierProtocol.CMD_EQ_QUERY);
        if (item != null && item.isCustomEq()) {
            workHandler.postDelayed(() -> sendFrame(EdifierProtocol.CMD_CUSTOM_EQ_QUERY,
                    EdifierProtocol.buildEmpty()), 350L);
        }
    }

    public void queryCustomEq() {
        workHandler.post(() -> sendFrame(EdifierProtocol.CMD_CUSTOM_EQ_QUERY, EdifierProtocol.buildEmpty()));
    }

    public void setCustomEqBand(int bandIdx, int filterMode, int freqHz, float gainDb, float qFactor) {
        final int cg;
        synchronized (state) {
            cg = state.customEqGroup > 0 ? state.customEqGroup : 1;
            List<EdifierProtocol.CustomEqBand> bands =
                    EdifierProtocol.parseCustomEqBandsCompact(state.customEqData, cg);
            boolean updated = false;
            for (EdifierProtocol.CustomEqBand b : bands) {
                if (b.index == bandIdx) {
                    b.filterMode = filterMode;
                    b.freqHz = freqHz;
                    b.gainDb = gainDb;
                    b.qFactor = qFactor;
                    updated = true;
                    break;
                }
            }
            if (!updated) {
                bands.add(new EdifierProtocol.CustomEqBand(bandIdx, filterMode, freqHz, gainDb, qFactor));
            }
            state.customEqGroup = cg;
            state.customEqData = EdifierProtocol.serializeCustomEqBands(bands);
            state.updatedAtMs = System.currentTimeMillis();
        }
        emitState();
        byte[] payload = EdifierProtocol.buildCustomEqSetBand(
                cg, customEqIndex, bandIdx, filterMode, freqHz, gainDb, qFactor);
        XposedCompat.debug("TX CustomEqSet G" + cg + " band=" + bandIdx
                + " freq=" + freqHz + " gain=" + gainDb + " Q=" + qFactor);
        sendAndReadback(EdifierProtocol.CMD_CUSTOM_EQ_SET, payload,
                EdifierProtocol.CMD_CUSTOM_EQ_QUERY);
    }

    public void resetCustomEq() {
        sendAndReadback(EdifierProtocol.CMD_CUSTOM_EQ_RESET,
                EdifierProtocol.buildEmpty(),
                EdifierProtocol.CMD_CUSTOM_EQ_QUERY);
    }

    public void setLdacMode(int mode) {
        synchronized (state) {
            state.ldacMode = mode;
            state.updatedAtMs = System.currentTimeMillis();
        }
        emitState();
        sendAndReadback(EdifierProtocol.CMD_LDAC_SET,
                EdifierProtocol.buildLdacSet(mode),
                EdifierProtocol.CMD_LDAC_QUERY);
    }

    public void setHdCodecMode(int mode) {
        setHdCodecMode(0, mode);
    }

    public void setHdCodecMode(int groupOverride, int mode) {
        final int g = groupOverride > 0 ? groupOverride : (state.hdCodecGroup > 0 ? state.hdCodecGroup : 0x11);
        EdifierProtocolGroups.HdCodecGroupSpec spec = EdifierProtocolGroups.getHdCodecSpec(g);
        if (spec.supportsLhdc && !spec.supportsLdac) {
            setHdCodecMode(g, 0, mode);
        } else {
            setHdCodecMode(g, mode, 0);
        }
    }

    public void setHdCodecMode(int groupOverride, int ldacMode, int lhdcMode) {
        final int g = groupOverride > 0 ? groupOverride : (state.hdCodecGroup > 0 ? state.hdCodecGroup : 0x11);
        final EdifierProtocolGroups.HdCodecGroupSpec spec = EdifierProtocolGroups.getHdCodecSpec(g);
        final int effLdac = spec.supportsLdac ? Math.max(0, ldacMode) : 0;
        final int effLhdc = spec.supportsLhdc ? Math.max(0, lhdcMode) : 0;
        synchronized (state) {
            state.hdCodecGroup = g;
            state.hdCodecMode = effLdac;
            state.hdLhdcMode = effLhdc;
            if (spec.closesMultipoint() && (effLdac > 0 || effLhdc > 0)) {
                state.multipointEnabled = false;
            }
            state.updatedAtMs = System.currentTimeMillis();
        }
        emitState();
        disconnectExpected = true;
        disconnectReason = spec.requiresRepair()
                ? "HD codec switch (headset entering pairing mode)"
                : "HD codec switch (headset reconnecting)";
        expectedDisconnectUntilMs = SystemClock.uptimeMillis() + 5000L;
        // fork6 merge: upstream LDAC/LHDC payload, routed through the
        // lease funnel (queue/force-takeover/write-confirm watchdog)
        // instead of upstream's direct sendFrame. Skip readback when the
        // headset is about to enter pairing mode (upstream semantics).
        byte[] payload = EdifierProtocol.buildHdCodecSet(g, effLdac, effLhdc);
        XposedCompat.log("TX HD_CODEC_SET G" + g + " ldac=" + effLdac + " lhdc=" + effLhdc
                + " len=" + payload.length);
        sendAndReadback(EdifierProtocol.CMD_HD_CODEC_SET, payload,
                spec.requiresRepair() ? 0 : EdifierProtocol.CMD_HD_CODEC_QUERY);
    }

    public void setMultipoint(boolean enabled) {
        final int mpIndex;
        synchronized (state) {
            mpIndex = state.multipointIndex;
            state.multipointEnabled = enabled;
            state.updatedAtMs = System.currentTimeMillis();
        }
        emitState();
        final boolean indexed = mpIndex >= 0;
        final boolean restart = !indexed || mpIndex == 0 || mpIndex == 2 || mpIndex == 0xFF;
        if (restart) {
            disconnectExpected = true;
            disconnectReason = "multipoint switch";
            expectedDisconnectUntilMs = SystemClock.uptimeMillis() + 5000L;
        }
        byte[] payload = EdifierProtocol.buildMultipointSet(indexed, mpIndex, enabled);
        XposedCompat.log("TX MULTIPOINT_SET indexed=" + indexed + " idx=" + mpIndex
                + " enabled=" + enabled + " len=" + payload.length);
        sendAndReadback(EdifierProtocol.CMD_MULTIPOINT_SET,
                payload,
                EdifierProtocol.CMD_MULTIPOINT_QUERY);
    }

    public void performMultipointAction(String targetMac, int actionType) {
        byte[] payload = EdifierProtocol.buildPairRecordAction(targetMac);
        if (payload.length != 6) return;
        int cmd = EdifierProtocol.CMD_PAIR_RECORD_CONNECT;
        if (actionType == EdifierProtocol.MP_ACTION_DISCONNECT) cmd = EdifierProtocol.CMD_PAIR_RECORD_DISCONNECT;
        else if (actionType == EdifierProtocol.MP_ACTION_DELETE) cmd = EdifierProtocol.CMD_PAIR_RECORD_DELETE;
        sendAndReadback(cmd, payload, EdifierProtocol.CMD_PAIR_RECORD_QUERY);
    }

    public void setPromptVolume(int volume) {
        sendAndReadback(EdifierProtocol.CMD_PROMPT_VOL_SET,
                EdifierProtocol.buildPromptVolumeSet(volume),
                EdifierProtocol.CMD_PROMPT_VOL_QUERY);
    }

    public void setTapSetting(int optionType, int funcIndex, int childIndex) {
        sendAndReadback(EdifierProtocol.CMD_TAP_SET,
                EdifierProtocol.buildTapSet(optionType, funcIndex, childIndex), 0);
    }

    public void setTapSensitivity(int index) {
        sendAndReadback(EdifierProtocol.CMD_TAP_SENSITIVITY_SET,
                EdifierProtocol.buildTapSensitivitySet(index),
                EdifierProtocol.CMD_TAP_SENSITIVITY_QUERY);
    }

    public void setWearDetect(boolean enabled) {
        setInEarMode(state.inEarGroupIndex, enabled ? 1 : 0);
    }

    public void setInEarMode(int groupIndex, int modeIndex) {
        int g = groupIndex > 0 ? groupIndex : Math.max(1, state.inEarGroupIndex);
        synchronized (state) {
            state.inEarGroupIndex = g;
            state.inEarMode = modeIndex;
            state.wearAutoPause = modeIndex != 0;
            state.updatedAtMs = System.currentTimeMillis();
        }
        emitState();
        sendAndReadback(EdifierProtocol.CMD_IN_EAR_SET,
                EdifierProtocol.buildInEarSet(g, modeIndex),
                EdifierProtocol.CMD_IN_EAR_QUERY);
    }

    public void setLedEnabled(boolean enabled) {
        synchronized (state) {
            state.ledEnabled = enabled;
            state.updatedAtMs = System.currentTimeMillis();
        }
        emitState();
        sendAndReadback(EdifierProtocol.CMD_LED_SET,
                EdifierProtocol.buildLedSet(enabled),
                EdifierProtocol.CMD_LED_QUERY);
    }

    public void setBeepSwitchEnabled(boolean enabled) {
        synchronized (state) {
            state.beepSwitchEnabled = enabled;
            state.updatedAtMs = System.currentTimeMillis();
        }
        emitState();
        sendAndReadback(EdifierProtocol.CMD_BEEP_SWITCH_SET,
                EdifierProtocol.buildBeepSwitchSet(enabled),
                EdifierProtocol.CMD_BEEP_SWITCH_QUERY);
    }

    public void setBeepLanguage(int langIndex) {
        synchronized (state) {
            state.beepLanguage = langIndex;
            state.updatedAtMs = System.currentTimeMillis();
        }
        emitState();
        sendAndReadback(EdifierProtocol.CMD_PROMPT_LANG_SET,
                EdifierProtocol.buildPromptLangSet(langIndex),
                EdifierProtocol.CMD_PROMPT_LANG_QUERY);
    }

    public void setLhdcMode(int mode) {
        synchronized (state) {
            state.lhdcMode = mode;
            state.updatedAtMs = System.currentTimeMillis();
        }
        emitState();
        disconnectExpected = true;
        disconnectReason = "LHDC switch (headset entering pairing mode)";
        expectedDisconnectUntilMs = SystemClock.uptimeMillis() + 5000L;
        sendAndReadback(EdifierProtocol.CMD_LHDC_SET,
                EdifierProtocol.buildLhdcSet(mode),
                EdifierProtocol.CMD_LHDC_QUERY);
    }

    public void setAutoPowerOff(int minutes) {
        if (minutes <= 0) {
            sendAndReadback(EdifierProtocol.CMD_AUTO_OFF_CANCEL,
                    EdifierProtocol.buildEmpty(),
                    EdifierProtocol.CMD_AUTO_OFF_QUERY);
        } else {
            sendAndReadback(EdifierProtocol.CMD_AUTO_OFF_SET,
                    EdifierProtocol.buildAutoOffSet(minutes),
                    EdifierProtocol.CMD_AUTO_OFF_QUERY);
        }
    }

    public void setNoAudioAutoOff(boolean enabled) {
        sendAndReadback(EdifierProtocol.CMD_NO_AUDIO_OFF_SET,
                EdifierProtocol.buildNoAudioAutoOffSet(enabled),
                EdifierProtocol.CMD_NO_AUDIO_OFF_QUERY);
    }

    public void powerOff() {
        // Explicit user power-off must never be dropped by stale handover state
        yielded = false;
        leaseParked = false;
        leaseNoteManualTap();
        disconnectExpected = true;
        disconnectReason = "power-off command";
        expectedDisconnectUntilMs = SystemClock.uptimeMillis() + POWER_OFF_GRACE_MS;
        if (leaseState != LEASE_OWNED) {
            // fork3: queue + force-takeover like any other control tap;
            // executeQueued re-arms disconnectExpected when it fires.
            leaseQueueIntent(EdifierProtocol.CMD_POWER_OFF, EdifierProtocol.buildEmpty(), 0);
            leaseMarkQueued();
            leaseForceTakeover("power-off");
            return;
        }
        workHandler.post(() -> {
            boolean hasLink;
            synchronized (socketLock) {
                hasLink = (outStream != null) || (activeGatt != null && activeWriteChar != null);
            }
            if (!hasLink) {
                XposedCompat.log("powerOff: socket closed for " + state.mac + ", attempting quick reconnect");
                pendingPowerOffAfterConnect = true;
                connectLoop();
                return;
            }
            boolean ok = sendFrame(EdifierProtocol.CMD_POWER_OFF, EdifierProtocol.buildEmpty());
            XposedCompat.log("TX PowerOff (0xEC 0xCE) ok=" + ok + " mac=" + state.mac);
        });
    }

    public void enterPairingMode() {
        disconnectExpected = true;
        disconnectReason = "enter-pairing command";
        expectedDisconnectUntilMs = SystemClock.uptimeMillis() + POWER_OFF_GRACE_MS;
        sendAndReadback(EdifierProtocol.CMD_REPAIR, EdifierProtocol.buildEmpty(), 0);
    }

    public void refreshAll() {
        if (closed || yielded) return;
        leaseNoteManualTap();
        if (leaseState != LEASE_OWNED) {
            leaseMarkQueued();
            leaseForceTakeover("refresh");
            return;
        }
        scheduleInitialQueries();
    }

    private void sendAndReadback(final int setCmd, final byte[] setPayload, final int queryCmd) {
        leaseNoteManualTap();
        if (!closed && !yielded && leaseState != LEASE_OWNED) {
            // fork3 manual top priority: queue the latest intent
            // (TTL 600s), give immediate feedback, and force-takeover
            // (1s handshake rebuilds for 30s) to catch the holder's
            // yield-window — even if the other side is playing. This
            // also covers tapping during our own yield-window: the
            // first force attempt doubles as an immediate reclaim.
            leaseQueueIntent(setCmd, setPayload, queryCmd);
            leaseMarkQueued();
            leaseForceTakeover("manual");
            return;
        }
        workHandler.post(() -> {
            long writeAtMs = SystemClock.uptimeMillis();
            boolean sent = sendFrame(setCmd, setPayload);
            if (sent) {
                // fork4: if a yield-window hard deadline cuts this write
                // before any frame confirms it, it is re-queued and
                // re-executed after reclaim (see leaseStartYieldWindow).
                leasePendingWriteCmd = setCmd;
                leasePendingWritePayload = setPayload;
                leasePendingWriteQueryCmd = queryCmd;
                leasePendingWriteAtMs = writeAtMs;
            }
            if (sent && queryCmd > 0) {
                workHandler.postDelayed(() -> sendFrame(queryCmd, EdifierProtocol.buildEmpty()), POST_SET_READBACK_MS);
            }
            // fork2 write-confirmation watchdog: if neither the set nor its
            // readback query draws any frame, our OWNED state is stale — the
            // other phone took the channel and the headset silently ignores
            // our writes. Queue the intent, surface it, and take over.
            workHandler.postDelayed(() -> {
                if (closed || yielded || leaseState != LEASE_OWNED) return;
                if (leaseLastFrameAtMs > writeAtMs) return; // headset answered
                XposedCompat.log("Lease: write unanswered cmd=0x"
                        + String.format(Locale.US, "%02X", setCmd)
                        + ", stale OWNED -> occupied for " + state.mac);
                leaseState = LEASE_OCCUPIED;
                leaseQueueIntent(setCmd, setPayload, queryCmd);
                leaseMarkQueued();
                closeSocketQuietly();
                leaseForceTakeover("write-unanswered");
            }, LEASE_WRITE_CONFIRM_MS);
        });
    }

    /** Surface queued/occupied to the module UI (toast from the Bluetooth
     *  process is unreliable on ColorOS; the UI toasts on this event). */
    private void leaseMarkQueued() {
        synchronized (state) {
            state.lastEvent = "OtherDeviceControlQueued";
            state.updatedAtMs = System.currentTimeMillis();
        }
        emitState();
        leaseToast("正在接管控制…");
    }

    /** Any manual tap: breaks playback suppression, starts the 300s
     *  manual-override clock, and counts as recent manual activity. */
    private void leaseNoteManualTap() {
        long now = SystemClock.uptimeMillis();
        leaseLastManualAtMs = now;
        leaseManualOverrideUntilMs = now + LEASE_MANUAL_OVERRIDE_MS;
        if (leasePlaybackSuppressedUntilMs > now) {
            XposedCompat.log("Lease: suppressed playback takeover broken by manual tap for "
                    + state.mac);
        }
        leasePlaybackSuppressedUntilMs = 0L;
    }

    private void leaseQueueIntent(int setCmd, byte[] setPayload, int queryCmd) {
        leaseQueueIntent(setCmd, setPayload, queryCmd, true);
    }

    private void leaseQueueIntent(int setCmd, byte[] setPayload, int queryCmd,
                                  boolean announce) {
        leaseQueuedAnnounce = announce;
        queuedSetCmd = setCmd;
        queuedSetPayload = setPayload;
        queuedQueryCmd = queryCmd;
        queuedExpiresAtMs = SystemClock.uptimeMillis() + LEASE_QUEUED_TTL_MS;
        XposedCompat.log("Lease: force-takeover queued intent cmd=0x"
                + String.format(Locale.US, "%02X", setCmd)
                + " state=" + leaseState + " for " + state.mac);
    }

    private boolean leaseIsSuppressed(long now) {
        return leasePlaybackSuppressedUntilMs > now;
    }

    private boolean leaseIsMusicActive() {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            return am != null && am.isMusicActive();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Intent that justifies re-probing an occupied channel: a queued
     *  tap, a manual force intent still inside its TTL, or unsuppressed
     *  local playback. Without intent we park (see scheduleReconnect). */
    private boolean leaseHasTakeoverIntent() {
        long now = SystemClock.uptimeMillis();
        if (queuedSetCmd >= 0 && now <= queuedExpiresAtMs) return true;
        if (leaseForceIntentUntilMs > now) return true;
        return !leaseIsSuppressed(now) && leaseIsMusicActive();
    }

    // Rate-limited lease logs (yield-window/reclaim fire every cycle).
    private void leaseLogYieldWindow(String msg) {
        long now = SystemClock.uptimeMillis();
        if (now - leaseLastYieldLogAtMs >= LEASE_LOG_RATE_MS) {
            leaseLastYieldLogAtMs = now;
            XposedCompat.log("Lease: yield-window " + msg + " for " + state.mac);
        } else {
            XposedCompat.debug("Lease: yield-window " + msg + " for " + state.mac);
        }
    }

    private void leaseLogReclaim(String msg) {
        long now = SystemClock.uptimeMillis();
        if (now - leaseLastReclaimLogAtMs >= LEASE_LOG_RATE_MS) {
            leaseLastReclaimLogAtMs = now;
            XposedCompat.log("Lease: reclaim " + msg + " for " + state.mac);
        } else {
            XposedCompat.debug("Lease: reclaim " + msg + " for " + state.mac);
        }
    }

    private void leaseLogSuppressed(String msg) {
        long now = SystemClock.uptimeMillis();
        if (now - leaseLastSuppressedLogAtMs >= LEASE_LOG_RATE_MS) {
            leaseLastSuppressedLogAtMs = now;
            XposedCompat.log("Lease: suppressed " + msg + " for " + state.mac);
        } else {
            XposedCompat.debug("Lease: suppressed " + msg + " for " + state.mac);
        }
    }

    // ==================== Dual-device lease ====================

    private void leaseMonitorTick() {
        if (closed) return;
        try {
            long now = SystemClock.uptimeMillis();
            boolean music = leaseIsMusicActive();
            if (music) {
                leaseLastPlaybackAtMs = now;
                if (!yielded && !leaseForceActive
                        && (leaseState == LEASE_OCCUPIED || leaseState == LEASE_YIELDED_IDLE)) {
                    if (leaseIsSuppressed(now)) {
                        // fork3 anti-pingpong: the other side tapped
                        // manually within the last 300s; playback here
                        // must not steal back. Do not touch
                        // leaseLastProbeAtMs so takeover fires on the
                        // first tick after suppression expires. A local
                        // tap breaks suppression immediately.
                        leaseLogSuppressed("playback takeover suppressed until +"
                                + (leasePlaybackSuppressedUntilMs - now) / 1000 + "s");
                    } else if (!leaseWasMusicActive
                            || now - leaseLastProbeAtMs > LEASE_LIVENESS_PROBE_GAP_MS) {
                        // Rising edge, or still not owned while playing
                        // (covers music already active at session start,
                        // and playback priority resuming after expiry).
                        leaseLastProbeAtMs = now;
                        leaseTakeover("playback");
                    }
                } else if (!yielded && leaseState == LEASE_OWNED
                        && leaseLastFrameAtMs > 0
                        && now - leaseLastFrameAtMs > LEASE_WRITE_CONFIRM_MS * 4
                        && now - leaseLastProbeAtMs > LEASE_LIVENESS_PROBE_GAP_MS) {
                    // fork2: playing but headset silent = stale OWNED (other
                    // phone took the channel). Probe; silence -> occupied ->
                    // takeover + queued feedback via write watchdog path.
                    leaseLastProbeAtMs = now;
                    final long probeAtMs = now;
                    workHandler.post(() -> sendFrame(EdifierProtocol.CMD_ANC_QUERY,
                            EdifierProtocol.buildEmpty()));
                    workHandler.postDelayed(() -> {
                        if (closed || yielded || leaseState != LEASE_OWNED) return;
                        if (leaseLastFrameAtMs > probeAtMs) return;
                        XposedCompat.log("Lease: playback probe unanswered -> occupied for " + state.mac);
                        leaseState = LEASE_OCCUPIED;
                        leaseMarkOccupied();
                        closeSocketQuietly();
                        if (!leaseIsSuppressed(SystemClock.uptimeMillis())) {
                            leaseTakeover("playback-stale-owned");
                        } else {
                            leaseLogSuppressed("playback-stale-owned takeover suppressed");
                        }
                    }, LEASE_OCCUPANCY_CHECK_MS);
                }
            }
            // fork4 watchdog: OWNED over SPP (or with no transport at
            // all) but no pending yield-window means the cycle died
            // (cancelled timer / missing socket at schedule time).
            // Re-arm it; the peer's tap must always find a window.
            if (!yielded && !leaseParked && leaseState == LEASE_OWNED
                    && leaseYieldWindowPendingGen == 0 && activeGatt == null) {
                XposedCompat.log("Lease: yield-window cycle dead while OWNED, re-arming for "
                        + state.mac);
                leaseScheduleYieldWindow();
            }
            leaseWasMusicActive = music;
            if (!yielded && leaseState == LEASE_OWNED && !music
                    && now - leaseLastPlaybackAtMs > LEASE_IDLE_NO_PLAYBACK_MS
                    && now - leaseLastManualAtMs > LEASE_MANUAL_OVERRIDE_MS) {
                leaseYieldIdle();
            }
            // fork2 liveness: OWNED but no frame for a while may mean the
            // other phone took the channel behind our back. Probe with a
            // query; silence confirms occupation before the user taps.
            // (With fork3 yield-windows, reclaim handshakes refresh
            // leaseLastFrameAtMs every cycle, so this rarely fires.)
            if (!yielded && !leaseParked && leaseState == LEASE_OWNED
                    && leaseLastFrameAtMs > 0
                    && now - leaseLastFrameAtMs > LEASE_LIVENESS_STALE_MS
                    && now - leaseLastProbeAtMs > LEASE_LIVENESS_PROBE_GAP_MS) {
                leaseLastProbeAtMs = now;
                final long probeAtMs = now;
                workHandler.post(() -> sendFrame(EdifierProtocol.CMD_ANC_QUERY,
                        EdifierProtocol.buildEmpty()));
                workHandler.postDelayed(() -> {
                    if (closed || yielded || leaseParked || leaseState != LEASE_OWNED) return;
                    if (leaseLastFrameAtMs > probeAtMs) return;
                    XposedCompat.log("Lease: liveness probe unanswered -> occupied for " + state.mac);
                    leaseState = LEASE_OCCUPIED;
                    leaseMarkOccupied();
                    closeSocketQuietly();
                    scheduleReconnect();
                }, LEASE_OCCUPANCY_CHECK_MS);
            }
        } catch (Throwable t) {
            XposedCompat.debug("Lease monitor error: " + t.getMessage());
        } finally {
            if (!closed) {
                workHandler.postDelayed(this::leaseMonitorTick, LEASE_MONITOR_MS);
            }
        }
    }

    private void leaseMarkOccupied() {
        // Coalesce repeats; a queued force-takeover keeps its event so
        // the UI does not flicker between queued and occupied.
        synchronized (state) {
            // fork4: occupied supersedes a stale queued event too, so
            // the UI always shows who controls now.
            if ("OtherDeviceControl".equals(state.lastEvent)) {
                return;
            }
            state.lastEvent = "OtherDeviceControl";
            state.updatedAtMs = System.currentTimeMillis();
        }
        emitState();
    }

    private void leaseYieldIdle() {
        leaseState = LEASE_YIELDED_IDLE;
        leaseParked = true;
        leaseYieldWindowGen++;
        leaseYieldWindowPendingGen = 0;
        leaseReclaimAfterYieldWindow = false;
        leaseProbeOnlyHandshake = false;
        synchronized (state) {
            state.lastEvent = "YieldedIdle";
            state.updatedAtMs = System.currentTimeMillis();
        }
        emitState();
        XposedCompat.log("Lease: yielding control (idle) for " + state.mac);
        closeSocketQuietly();
    }

    // ==================== fork3 yield-window (holder) ====================

    /** While OWNED over SPP, open a yield-window every 12s so a manual
     *  tap on the other phone can take over within ~15s worst case.
     *  Runs during the 300s manual override too. GATT transport has no
     *  SPP window (fallback path only). */
    private void leaseScheduleYieldWindow() {
        if (closed || yielded || leaseParked || leaseState != LEASE_OWNED) return;
        if (activeGatt != null && socket == null) {
            leaseYieldWindowPendingGen = 0;
            return; // BLE GATT fallback: no SPP to release
        }
        final int gen = ++leaseYieldWindowGen;
        leaseYieldWindowPendingGen = gen;
        leaseYieldWindowDueAtMs = SystemClock.uptimeMillis() + LEASE_YIELD_WINDOW_PERIOD_MS;
        if (socket == null) {
            // fork4: OWNED but transport momentarily gone (reconnect
            // race). Retry shortly and rebuild the link if needed;
            // never let the cycle die here.
            workHandler.postDelayed(() -> {
                if (closed || yielded || leaseParked || gen != leaseYieldWindowGen) return;
                if (leaseState != LEASE_OWNED) {
                    if (gen == leaseYieldWindowPendingGen) leaseYieldWindowPendingGen = 0;
                    return;
                }
                if (socket == null && activeGatt == null) {
                    XposedCompat.log("Lease: OWNED with no transport, reconnecting for "
                            + state.mac);
                    connectLoop();
                }
                if (gen == leaseYieldWindowPendingGen) leaseYieldWindowPendingGen = 0;
                leaseScheduleYieldWindow();
            }, 1_000L);
            return;
        }
        workHandler.postDelayed(() -> leaseStartYieldWindow(gen), LEASE_YIELD_WINDOW_PERIOD_MS);
    }

    private void leaseStartYieldWindow(final int gen) {
        if (closed || yielded || leaseParked || gen != leaseYieldWindowGen) {
            if (gen == leaseYieldWindowPendingGen) leaseYieldWindowPendingGen = 0;
            return;
        }
        if (leaseState != LEASE_OWNED) {
            if (gen == leaseYieldWindowPendingGen) leaseYieldWindowPendingGen = 0;
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (socket == null) {
            if (activeGatt != null) {
                if (gen == leaseYieldWindowPendingGen) leaseYieldWindowPendingGen = 0;
                return; // GATT transport: no SPP window
            }
            // fork4: transport briefly gone while OWNED; keep the same
            // timer alive and retry instead of killing the cycle.
            workHandler.postDelayed(() -> leaseStartYieldWindow(gen), 1_000L);
            return;
        }
        // Do not release mid-write: a tap inside the write-confirmation
        // window defers the yield-window until the write is answered
        // (or the watchdog declares stale OWNED and force-takes-over).
        // fork4 hard cap: deferral ends LEASE_YIELD_WINDOW_MAX_DEFER_MS
        // after the window first came due, however often taps/echoes
        // refresh leaseLastManualAtMs; a write cut by the cap is
        // re-queued below and re-executed after reclaim.
        long hardDeadlineMs = leaseYieldWindowDueAtMs + LEASE_YIELD_WINDOW_MAX_DEFER_MS;
        long sinceManual = now - leaseLastManualAtMs;
        boolean writeUnconfirmed = leasePendingWriteCmd >= 0
                && now - leasePendingWriteAtMs < LEASE_WRITE_CONFIRM_MS;
        if (now < hardDeadlineMs
                && ((leaseLastManualAtMs > 0 && sinceManual < LEASE_WRITE_CONFIRM_MS)
                        || writeUnconfirmed)) {
            long deferMs = LEASE_WRITE_CONFIRM_MS
                    - Math.min(sinceManual, now - leasePendingWriteAtMs) + 100L;
            deferMs = Math.max(100L, Math.min(deferMs, hardDeadlineMs - now));
            workHandler.postDelayed(() -> leaseStartYieldWindow(gen), deferMs);
            return;
        }
        if (disconnectExpected && now <= expectedDisconnectUntilMs
                && now < hardDeadlineMs) {
            long deferMs = Math.max(100L,
                    Math.min(expectedDisconnectUntilMs - now + 100L, hardDeadlineMs - now));
            workHandler.postDelayed(() -> leaseStartYieldWindow(gen), deferMs);
            return;
        }
        if (leasePendingWriteCmd >= 0
                && now - leasePendingWriteAtMs < LEASE_WRITE_CONFIRM_MS
                && queuedSetCmd < 0) {
            XposedCompat.log("Lease: yield-window hard deadline cut unconfirmed write cmd=0x"
                    + String.format(Locale.US, "%02X", leasePendingWriteCmd)
                    + ", re-queueing for after reclaim, " + state.mac);
            leaseQueueIntent(leasePendingWriteCmd, leasePendingWritePayload,
                    leasePendingWriteQueryCmd, false);
        }
        leasePendingWriteCmd = -1;
        leasePendingWritePayload = null;
        leaseState = LEASE_YIELD_WINDOW;
        leaseLastYieldWindowAtMs = now;
        if (gen == leaseYieldWindowPendingGen) leaseYieldWindowPendingGen = 0;
        leaseLogYieldWindow("releasing SPP for ~3s");
        // No emitState: UI keeps rendering cached/last state, no
        // flicker, no error, no event spam during the window.
        closeSocketQuietly();
        workHandler.postDelayed(() -> leaseReclaim(gen), LEASE_YIELD_WINDOW_MS);
    }

    private void leaseReclaim(final int gen) {
        if (closed || yielded || leaseParked || gen != leaseYieldWindowGen) return;
        if (leaseState != LEASE_YIELD_WINDOW) return; // tap/force already acted
        long now = SystemClock.uptimeMillis();
        // Idle-yield instead of reclaiming when nobody here is using it:
        // frees the channel for good until local tap/playback.
        if (!leaseIsMusicActive()
                && now - leaseLastPlaybackAtMs > LEASE_IDLE_NO_PLAYBACK_MS
                && now - leaseLastManualAtMs > LEASE_MANUAL_OVERRIDE_MS) {
            leaseYieldIdle();
            return;
        }
        leaseState = LEASE_CONNECTING;
        leaseReclaimAfterYieldWindow = true;
        leaseProbeOnlyHandshake = true;
        leaseLogReclaim("reconnect + handshake after yield-window");
        connectLoop();
        // Success: handleFrame -> OWNED + next yield-window in 12s.
        // Failure: leaseOccupancyCheck -> OCCUPIED (+ suppression).
    }

    /** fork4 last-tap-wins: we lost the channel in our own yield-window.
     *  A peer with no intent never probes the window, so whoever took
     *  it acted deliberately and their tap is newer than ours — even
     *  if we tapped here within the last 300s (the common case: we
     *  force-took-over, then the peer tapped back). Enter occupied,
     *  suppress local playback takeover for 300s, drop stale queued /
     *  force intent so nothing re-probes and steals it back. Only a
     *  NEW local tap retakes (leaseNoteManualTap breaks suppression). */
    private void leaseOnLostInYieldWindow() {
        long now = SystemClock.uptimeMillis();
        leasePlaybackSuppressedUntilMs = now + LEASE_SUPPRESS_MS;
        leaseManualOverrideUntilMs = 0L;
        leaseForceIntentUntilMs = 0L;
        leaseBurstLeft = 0;
        if (queuedSetCmd >= 0) {
            XposedCompat.log("Lease: dropping queued intent cmd=0x"
                    + String.format(Locale.US, "%02X", queuedSetCmd)
                    + " after yield-window loss for " + state.mac);
            queuedSetCmd = -1;
            queuedSetPayload = null;
        }
        XposedCompat.log("Lease: yield-window lost to other device (manual tap here "
                + (leaseLastManualAtMs > 0 ? (now - leaseLastManualAtMs) / 1000 : -1)
                + "s ago), occupied + playback suppressed 300s, "
                + "only a new local tap retakes, " + state.mac);
    }

    // ==================== fork3 force-takeover (tapper) ====================

    /** Manual tap while not owned: rebuild the SPP handshake every 1s
     *  for 30s to catch the holder's yield-window, then fall back to
     *  15/30/60s re-probe while the queued intent (TTL 600s) lives. */
    private void leaseForceTakeover(String reason) {
        if (closed || yielded) return;
        long now = SystemClock.uptimeMillis();
        leaseParked = false;
        leasePlaybackSuppressedUntilMs = 0L; // manual tap breaks suppression
        leaseForceIntentUntilMs = now + LEASE_QUEUED_TTL_MS;
        if (leaseState == LEASE_YIELDED_IDLE || leaseState == LEASE_YIELD_WINDOW) {
            leaseState = LEASE_CONNECTING;
            leaseReclaimAfterYieldWindow = false;
        }
        // fork4: always cancel any pending window/reclaim timer (also
        // the stale-OWNED watchdog path, where state was just flipped
        // to OCCUPIED); success re-arms the cycle from handleFrame.
        leaseYieldWindowGen++;
        leaseYieldWindowPendingGen = 0;
        if (leaseForceActive) {
            leaseForceUntilMs = now + LEASE_FORCE_DURATION_MS; // new tap re-arms
            XposedCompat.debug("Lease: force-takeover re-armed (" + reason + ") for " + state.mac);
            return;
        }
        leaseForceActive = true;
        leaseForceUntilMs = now + LEASE_FORCE_DURATION_MS;
        final int gen = ++leaseForceGen;
        XposedCompat.log("Lease: force-takeover start (" + reason
                + "), 1s handshake rebuilds for 30s, " + state.mac);
        workHandler.post(() -> leaseForceAttempt(gen));
    }

    private void leaseForceAttempt(final int gen) {
        if (closed || yielded || !leaseForceActive || gen != leaseForceGen) return;
        if (leaseState == LEASE_OWNED) {
            leaseForceActive = false;
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (now >= leaseForceUntilMs) {
            leaseForceTimeout(gen);
            return;
        }
        // Rebuild rather than write into a silent socket. connectLoop
        // sends the init handshake; a frame within 1s means we caught
        // the yield-window (handleFrame flips to OWNED and stops us).
        closeSocketQuietly();
        leaseProbeOnlyHandshake = true;
        final long attemptStartMs = SystemClock.uptimeMillis();
        connectLoop();
        long elapsed = SystemClock.uptimeMillis() - attemptStartMs;
        // ~1s cadence, but always leave >=500ms for the probe reply
        // when the SPP connect itself was slow.
        long waitMs = Math.max(500L, LEASE_FORCE_RETRY_MS - elapsed);
        workHandler.postDelayed(() -> {
            if (closed || yielded || !leaseForceActive || gen != leaseForceGen) return;
            if (leaseState == LEASE_OWNED || leaseLastFrameAtMs > attemptStartMs) return;
            XposedCompat.debug("Lease: force-takeover attempt unanswered, retrying for "
                    + state.mac);
            leaseForceAttempt(gen);
        }, waitMs);
    }

    private void leaseForceTimeout(final int gen) {
        if (gen != leaseForceGen) return;
        leaseForceActive = false;
        leaseForceGen++;
        if (leaseState == LEASE_OWNED) return;
        leaseState = LEASE_OCCUPIED;
        XposedCompat.log("Lease: force-takeover 30s unanswered, falling back "
                + "to 15/30/60s re-probe for " + state.mac);
        leaseMarkOccupied();
        closeSocketQuietly();
        leaseReprobeDelayMs = LEASE_REPROBE_MIN_MS;
        scheduleReconnect();
    }

    // ==================== playback takeover (fork1/fork2) ====================

    private void leaseTakeover(String reason) {
        if (closed || yielded || leaseForceActive) return;
        if (leaseState == LEASE_YIELD_WINDOW || leaseState == LEASE_CONNECTING) {
            return; // holder window/reclaim in progress; do not churn it
        }
        if (reason.startsWith("playback")
                && leaseIsSuppressed(SystemClock.uptimeMillis())) {
            leaseLogSuppressed("playback takeover (" + reason + ") suppressed");
            return;
        }
        leaseParked = false;
        if (leaseState == LEASE_YIELDED_IDLE) {
            leaseState = LEASE_CONNECTING;
        }
        leaseBurstLeft = LEASE_TAKEOVER_BURST_COUNT;
        XposedCompat.log("Lease: takeover (" + reason + ") for " + state.mac);
        workHandler.post(() -> {
            if (closed || yielded || leaseParked || leaseState == LEASE_OWNED) return;
            // Rebuild the SPP connection rather than writing into a silent one.
            closeSocketQuietly();
            connectLoop();
            leaseBurstRetry();
        });
    }

    private void leaseBurstRetry() {
        workHandler.postDelayed(() -> {
            if (closed || yielded || leaseParked || leaseState == LEASE_OWNED
                    || leaseForceActive) return;
            if (leaseBurstLeft-- <= 0) return;
            XposedCompat.log("Lease: takeover burst retry left=" + leaseBurstLeft + " for " + state.mac);
            closeSocketQuietly();
            connectLoop();
            leaseBurstRetry();
        }, LEASE_TAKEOVER_BURST_MS);
    }

    private void leaseOccupancyCheck(BluetoothSocket s, long attemptStartMs) {
        if (closed || yielded || leaseParked) return;
        if (s != null && s != socket) return; // superseded connection
        if (leaseLastFrameAtMs >= attemptStartMs) return; // headset answered: owned
        if (leaseForceActive) return; // force loop retries every 1s itself
        // Socket connected but every handshake frame went unanswered:
        // the other phone owns the SPP control channel. After a
        // yield-window reclaim this also means we lost the channel in
        // the window (anti-pingpong suppression may apply).
        boolean lostInYieldWindow = leaseReclaimAfterYieldWindow
                || (leaseLastYieldWindowAtMs > 0
                        && SystemClock.uptimeMillis() - leaseLastYieldWindowAtMs
                                <= LEASE_WINDOW_LOSS_DETECT_MS);
        leaseReclaimAfterYieldWindow = false;
        leaseState = LEASE_OCCUPIED;
        if (lostInYieldWindow) {
            leaseOnLostInYieldWindow();
        }
        leaseMarkOccupied();
        XposedCompat.log("Lease: handshake unanswered, other device controls " + state.mac
                + (lostInYieldWindow ? " (reclaim failed)" : ""));
        closeSocketQuietly();
        scheduleReconnect();
    }

    private void leaseExecuteQueued() {
        if (queuedSetCmd < 0) return;
        int cmd = queuedSetCmd;
        byte[] payload = queuedSetPayload;
        int query = queuedQueryCmd;
        long expires = queuedExpiresAtMs;
        queuedSetCmd = -1;
        queuedSetPayload = null;
        if (SystemClock.uptimeMillis() > expires) {
            XposedCompat.log("Lease: queued intent expired for " + state.mac);
            return;
        }
        if (closed || yielded || leaseState != LEASE_OWNED) return;
        XposedCompat.log("Lease: executing queued intent cmd=0x"
                + String.format(Locale.US, "%02X", cmd) + " for " + state.mac);
        if (leaseQueuedAnnounce) {
            // Announce takeover in the UI process (see MainActivity).
            synchronized (state) {
                state.lastEvent = "ForceTakeoverSucceeded";
                state.updatedAtMs = System.currentTimeMillis();
            }
            emitState();
        }
        workHandler.post(() -> {
            if (cmd == EdifierProtocol.CMD_POWER_OFF
                    || cmd == EdifierProtocol.CMD_REPAIR
                    || cmd == EdifierProtocol.CMD_HD_CODEC_SET) {
                disconnectExpected = true;
                expectedDisconnectUntilMs = SystemClock.uptimeMillis() + POWER_OFF_GRACE_MS;
            }
            if (sendFrame(cmd, payload)) {
                leasePendingWriteCmd = cmd;
                leasePendingWritePayload = payload;
                leasePendingWriteQueryCmd = query;
                leasePendingWriteAtMs = SystemClock.uptimeMillis();
                if (query > 0) {
                    workHandler.postDelayed(() -> sendFrame(query, EdifierProtocol.buildEmpty()),
                            POST_SET_READBACK_MS);
                }
            }
        });
    }

    private void leaseToast(String text) {
        try {
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show();
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static String safeGetName(BluetoothDevice dev) {
        return EdifierDeviceDetector.effectiveDeviceName(dev);
    }

    private static String safeGetAddress(BluetoothDevice dev) {
        try {
            String a = dev.getAddress();
            return a != null ? a.trim().toUpperCase(Locale.US) : "";
        } catch (Throwable ignored) {
            return "";
        }
    }
}
