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
import java.util.concurrent.atomic.AtomicInteger;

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

    // ---- Dual-device control lease (fork7: manual tap is top priority) ----
    // The Edifier SPP control channel is single-owner across dual-device
    // connections: while the other phone holds it, this side's frames are
    // silently ignored, so nobody can steal it unilaterally. Shared
    // mechanism with the Xiaomi side (parameters must match exactly):
    //  - Holder yield-window: hold 3s, release the transport (SPP *and*
    //    BLE GATT) for 7s, then reclaim (reconnect + handshake) if
    //    nobody took over. Cycle 10s, also during local playback and
    //    the 300s manual override. Nobody reclaims early inside the
    //    window: a local tap/playback start there only queues intent
    //    and waits for the window to end. UI renders cached state
    //    during the window: no flicker/events. A failed reclaim means
    //    the other side took it -> OCCUPIED + playback suppression.
    //  - Tapper force-takeover: any control tap queues the intent
    //    (TTL 600s) and rebuilds the SPP handshake on a ~800ms probe
    //    cadence continuously until the intent is confirmed by the
    //    headset or the TTL expires (no sparse 15/30/60s fallback:
    //    a 15s re-probe phase-locks against the old 15s window cycle
    //    and can miss every window forever). Blocking RFCOMM connect()
    //    is interrupted by a watchdog thread closing the candidate
    //    socket, so a hung connect can neither stretch the probe
    //    cadence nor freeze the lease timers. Thread model (v1.2.0):
    //    blocking connectLoop/probe attempts run ONLY on workHandler;
    //    every lease timer (yield-window open/close/reclaim, monitor
    //    watchdog, occupancy/intent/write-confirm deadlines) runs on
    //    the dedicated leaseHandler thread, so a workHandler stuck in
    //    a blocking RFCOMM connect (up to 6 fallback endpoints) can
    //    never freeze the window cycle or the watchdog that would
    //    rescue it. Real-device evidence 2026-12-28 02:02: takeover
    //    owned + queued intent executed, then no window log for 3min
    //    and the peer's 1/s probes got frames=0 -- with timers and
    //    connectLoop sharing workHandler, a blocked connect starves
    //    window opening AND the monitor watchdog alike, and the old
    //    30s log rate-limit hid whether the cycle was alive. Lease
    //    fields are volatile (visibility across reader/GATT/work/
    //    lease threads); generation counters are AtomicInteger so a
    //    cancel from any thread can never be lost to a ++ race, and
    //    every timer callback re-validates gen + state before acting,
    //    which keeps compound transitions safe without a global lock
    //    (a lock held across closeSocket/connect would reintroduce
    //    the freeze this split removes).
    //  - Manual override: 300s after a manual takeover this side still
    //    opens yield-windows, but the other side's playback must not
    //    steal back (enforced on the loser via suppression, below).
    //  - Anti-pingpong (last tap wins): losing the channel in our own
    //    yield-window ALWAYS means the other side took it deliberately
    //    (a peer with no intent never probes the window), even if we
    //    tapped here within the last 300s. Enter occupied + suppress
    //    local playback takeover for 300s and drop stale intent.
    //    Exception: intent queued *after* our window opened is a newer
    //    local tap than the peer's grab; it is retained and force-
    //    probes the peer's windows. Only a NEW local tap retakes
    //    otherwise. Idle yield (180s no playback + 300s no manual)
    //    is retained.
    //  - Yield-window reliability (fork7): the cycle must never die
    //    silently, on either transport. fork6 real-device evidence
    //    (2026-12-28): after a refresh takeover the holder opened no
    //    window for 8+ minutes. Root cause: ownership reached over
    //    the BLE GATT fallback (SPP connect failing outright under
    //    dual-device contention) never scheduled a window at all
    //    (leaseScheduleYieldWindow/leaseStartYieldWindow returned
    //    early for GATT) and the monitor watchdog explicitly excluded
    //    GATT, so nothing re-armed it. Now GATT yields too, lease
    //    attempts never fall back to GATT (except a reclaim, which
    //    must still prove ownership), every OWNED frame re-arms a
    //    missing cycle, and the 2s monitor watchdog force-opens an
    //    overdue window / force-reclaims an overdue window close /
    //    re-kicks a stalled probe loop. Window open/close and
    //    reclaim are logged on EVERY cycle (v1.2.0: no rate limit,
    //    no debug diversion -- silence must unambiguously mean the
    //    cycle is dead), and the monitor logs a lease-state summary
    //    every 30s so a stuck state is visible even between windows.
    //  - A non-owner with no intent (no queued tap, no unsuppressed
    //    playback) must NOT probe: any handshake landing in the
    //    holder's window would steal the channel unintentionally.
    private static final long LEASE_MONITOR_MS = 2_000L;
    private static final long LEASE_IDLE_NO_PLAYBACK_MS = 180_000L;
    private static final long LEASE_MANUAL_OVERRIDE_MS = 300_000L;
    private static final long LEASE_SUPPRESS_MS = 300_000L;
    private static final long LEASE_QUEUED_TTL_MS = 600_000L;
    // Handshake silence deadline: initial connect (full init burst)
    // vs reclaim (single ANC probe, must declare a window loss fast).
    private static final long LEASE_OCCUPANCY_CHECK_MS = 3_500L;
    private static final long LEASE_RECLAIM_CHECK_MS = 1_800L;
    private static final long LEASE_QUEUED_EXEC_DELAY_MS = 400L;
    private static final long LEASE_HOLD_MS = 3_000L;
    private static final long LEASE_YIELD_WINDOW_MS = 7_000L;
    private static final long LEASE_SUMMARY_LOG_MS = 30_000L;
    // Tap deferral may delay a due window by at most this much;
    // repeated taps/echoes must never postpone it indefinitely.
    private static final long LEASE_YIELD_WINDOW_MAX_DEFER_MS = 2_500L;
    // An unanswered handshake this soon after our window opened is a
    // window loss (peer grabbed it), however it was detected.
    private static final long LEASE_WINDOW_LOSS_DETECT_MS = 15_000L;
    private static final long LEASE_PROBE_CADENCE_MS = 800L;
    // Blocking connect() budgets, enforced by the watchdog thread.
    // Probe/reclaim attempts use the primary SPP endpoint only.
    private static final long LEASE_PROBE_CONNECT_TIMEOUT_MS = 1_200L;
    private static final long LEASE_CONNECT_TIMEOUT_MS = 2_500L;
    private static final long LEASE_LOG_RATE_MS = 30_000L;
    private static final long LEASE_PROBE_LOG_RATE_MS = 5_000L;
    // A write+readback that draws no frame at all means the other
    // phone took the channel after we last owned it (stale OWNED).
    private static final long LEASE_WRITE_CONFIRM_MS = 2_500L;
    private static final long LEASE_LIVENESS_STALE_MS = 45_000L;
    private static final long LEASE_LIVENESS_PROBE_GAP_MS = 20_000L;

    private static final int LEASE_CONNECTING = 0;
    private static final int LEASE_OWNED = 1;
    private static final int LEASE_OCCUPIED = 2;   // other device controls
    private static final int LEASE_YIELDED_IDLE = 3;
    private static final int LEASE_YIELD_WINDOW = 4; // holder released transport (7s)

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
    // Dedicated lease-timer thread: never runs blocking connect I/O.
    private final HandlerThread leaseThread;
    private final Handler leaseHandler;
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
    private volatile int queuedSetCmd = -1;
    private volatile byte[] queuedSetPayload;
    private volatile int queuedQueryCmd;
    private volatile long queuedExpiresAtMs;
    private volatile long queuedAtMs;
    private volatile boolean queuedDispatched;
    private volatile long queuedDispatchedAtMs;
    private volatile int queuedDispatchAttempts;
    private volatile boolean queuedSawFrameAfterDispatch;
    private volatile long leaseRefreshIntentAtMs;
    private volatile long leaseRefreshIntentUntilMs;
    private volatile long leaseLastProbeAtMs;
    private volatile long leaseConnectGen;
    private volatile boolean leaseLastConnectOpened;
    private volatile long leaseLastConnectTimeoutLogAtMs = -LEASE_LOG_RATE_MS;
    // fork3 yield-window / force-takeover / suppression state
    private final AtomicInteger leaseYieldWindowGen = new AtomicInteger();
    private volatile int leaseYieldWindowPendingGen;
    private volatile int leaseYieldWindowActiveGen;
    private final AtomicInteger leaseForceGen = new AtomicInteger();
    private volatile boolean leaseForceActive;
    private volatile long leaseForceUntilMs;
    private volatile long leaseForceIntentUntilMs;
    private volatile String leaseForceReason = "";
    private volatile boolean leaseForcePlaybackKind;
    private volatile long leaseForceStartedAtMs;
    private volatile long leaseLastForceAttemptAtMs;
    private volatile int leaseForceAttemptCount;
    private volatile long leaseLastProbeLogAtMs = -LEASE_PROBE_LOG_RATE_MS;
    private volatile boolean leaseReclaimAfterYieldWindow;
    private volatile boolean leaseProbeOnlyHandshake;
    private volatile long leaseManualOverrideUntilMs;
    private volatile long leasePlaybackSuppressedUntilMs;
    // Yield-window reliability state
    private volatile long leaseYieldWindowDueAtMs;
    private volatile long leaseLastYieldWindowAtMs;
    private volatile long leaseYieldWindowOpenedAtMs;
    private volatile boolean leaseQueuedAnnounce = true;
    private volatile int leasePendingWriteCmd = -1;
    private volatile byte[] leasePendingWritePayload;
    private volatile int leasePendingWriteQueryCmd;
    private volatile long leasePendingWriteAtMs;
    private volatile long leaseLastSuppressedLogAtMs = -LEASE_LOG_RATE_MS;
    private volatile long leaseLastSummaryLogAtMs = -LEASE_SUMMARY_LOG_MS;
    // When the reclaim connectLoop actually began on workHandler
    // (0 = still queued behind a blocking connect): the hung-reclaim
    // watchdog must not declare a window lost merely because the
    // reclaim attempt has not started yet.
    private volatile long leaseReclaimConnectBeganAtMs;
    private volatile boolean leaseForceRekickQueued;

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
        this.leaseThread = new HandlerThread("EdifierPods-Lease");
        this.leaseThread.start();
        this.leaseHandler = new Handler(this.leaseThread.getLooper());
    }

    public BluetoothDevice getDevice() {
        return device;
    }

    /** True only while this side provably owns the control channel.
     *  Used to keep upstream HD-codec A2DP sample-rate auto-sync from
     *  renegotiating (and possibly detaching/rebuilding this session)
     *  while the other phone holds control or our window is open. */
    public boolean isLeaseOwned() {
        return !closed && !yielded && leaseState == LEASE_OWNED;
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
        leaseHandler.postDelayed(this::leaseMonitorTick, LEASE_MONITOR_MS);
    }

    public void setYielded(boolean yield) {
        this.yielded = yield;
        // Edifier Connect handover overrides the lease entirely.
        leaseYieldWindowGen.incrementAndGet();
        leaseYieldWindowPendingGen = 0;
        leaseYieldWindowActiveGen = 0;
        leaseForceGen.incrementAndGet();
        leaseForceActive = false;
        leaseReclaimAfterYieldWindow = false;
        leaseProbeOnlyHandshake = false;
        leaseClearIntent("handover");
        if (yield) {
            XposedCompat.log("Yielding RFCOMM session to Edifier Connect for " + state.mac);
            // Drop pending lease timers; the monitor keeps running on
            // leaseHandler (it only logs the summary while yielded).
            leaseHandler.removeCallbacksAndMessages(null);
            leaseHandler.postDelayed(this::leaseMonitorTick, LEASE_MONITOR_MS);
            closeSocketQuietly();
        } else if (!closed) {
            leaseState = LEASE_CONNECTING;
            leaseParked = false;
            XposedCompat.log("Resuming RFCOMM session for " + state.mac);
            reconnectDelayMs = RECONNECT_BACKOFF_MIN_MS;
            workHandler.removeCallbacksAndMessages(null);
            workHandler.postDelayed(this::connectLoop, 600L);
            // Lease timers live on leaseHandler now, so clearing
            // workHandler cannot kill the monitor/window cycle; still
            // reset them so no stale window timer survives handover.
            leaseHandler.removeCallbacksAndMessages(null);
            leaseHandler.postDelayed(this::leaseMonitorTick, LEASE_MONITOR_MS);
        }
    }

    public void close() {
        closed = true;
        leaseYieldWindowGen.incrementAndGet();
        leaseYieldWindowPendingGen = 0;
        leaseYieldWindowActiveGen = 0;
        leaseForceGen.incrementAndGet();
        leaseForceActive = false;
        leaseClearIntent("close");
        workHandler.removeCallbacksAndMessages(null);
        leaseHandler.removeCallbacksAndMessages(null);
        closeSocketQuietly();
        try {
            workThread.quitSafely();
        } catch (Throwable ignored) {
        }
        try {
            leaseThread.quitSafely();
        } catch (Throwable ignored) {
        }
        synchronized (state) {
            state.connected = false;
            state.updatedAtMs = System.currentTimeMillis();
        }
        emitState();
    }

    /** Returns true if an SPP socket opened (handshake may still be
     *  silent = occupied). Lease attempts (force probe / reclaim /
     *  occupied) use the primary SPP endpoint only with a short
     *  connect budget: the 6-endpoint fallback chain can block for
     *  many seconds per endpoint and stretch the probe cadence past
     *  the holder's window. GATT fallback is allowed only for a
     *  plain initial connect and for a reclaim (which must prove
     *  ownership on whichever transport answers, then yield it on
     *  the next window); a force probe must never churn BLE. */
    private boolean connectLoop() {
        if (closed || yielded || leaseParked) {
            return false;
        }
        if (leaseState == LEASE_YIELD_WINDOW) {
            return false; // reclaim timer drives the reconnect; no early reclaim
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

        if (leaseState == LEASE_OWNED && socket != null && !leaseForceActive) {
            return true; // already holding a live SPP link; never churn it
        }
        final boolean reclaimAttempt = leaseReclaimAfterYieldWindow;
        if (reclaimAttempt) {
            leaseReclaimConnectBeganAtMs = SystemClock.uptimeMillis();
        }
        final boolean leaseAttempt = reclaimAttempt || leaseForceActive
                || leaseState == LEASE_OCCUPIED;
        BluetoothSocket s = leaseAttempt
                ? openSocketPrimary(uuid)
                : openSocketWithFallbacks(uuid);
        leaseLastConnectOpened = s != null;
        if (s == null) {
            if (closed || yielded) return false;
            if (leaseForceActive) {
                return false; // probe loop retries on cadence
            }
            if (reclaimAttempt || !leaseAttempt) {
                if (!leaseAttempt) {
                    XposedCompat.log("Edifier RFCOMM unavailable for " + state.modelName
                            + " (" + state.mac + "), trying BLE GATT fallback");
                } else {
                    leaseLogReclaim("SPP connect failed, trying BLE GATT handshake");
                }
                tryConnectBleGatt(device, false);
            } else {
                // Occupied re-probe with SPP down: keep the intent
                // probe loop as the only driver.
                scheduleReconnect();
            }
            return false;
        }
        if (closed || yielded || leaseState == LEASE_YIELD_WINDOW) {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
            return false;
        }

        reconnectDelayMs = RECONNECT_BACKOFF_MIN_MS;
        parser.reset();
        synchronized (socketLock) {
            BluetoothSocket old = this.socket;
            this.socket = s;
            if (old != null && old != s) {
                try {
                    old.close();
                } catch (Throwable ignored) {
                }
            }
            try {
                this.outStream = s.getOutputStream();
            } catch (Throwable t) {
                closeSocketQuietly();
                scheduleReconnect();
                return false;
            }
        }

        // Reclaim / force-takeover / re-probe attempts must not
        // flicker the UI or spam events; cached state stays on screen
        // until a frame confirms ownership (or occupation is declared).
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
                    + " reclaim=" + reclaimAttempt
                    + " force=" + leaseForceActive + " state=" + leaseState);
        }

        leaseConnectStartedAtMs = SystemClock.uptimeMillis();
        final BluetoothSocket connectedSocket = s;
        final long attemptStartMs = leaseConnectStartedAtMs;
        leaseHandler.postDelayed(() -> leaseOccupancyCheck(connectedSocket, attemptStartMs),
                reclaimAttempt ? LEASE_RECLAIM_CHECK_MS : LEASE_OCCUPANCY_CHECK_MS);
        startReader(s);
        if (pendingPowerOffAfterConnect) {
            pendingPowerOffAfterConnect = false;
            disconnectExpected = true;
            expectedDisconnectUntilMs = SystemClock.uptimeMillis() + POWER_OFF_GRACE_MS;
            workHandler.postDelayed(() -> {
                boolean ok = sendFrame(EdifierProtocol.CMD_POWER_OFF, EdifierProtocol.buildEmpty());
                XposedCompat.log("TX deferred PowerOff (0xEC 0xCE) ok=" + ok);
            }, 150L);
            return true;
        }
        if (leaseProbeOnlyHandshake) {
            // Reclaim/force attempt: a single ANC query (retried once
            // if silent) proves ownership without a full init burst
            // every cycle. Force success runs full init queries from
            // handleFrame; reclaim keeps cached state + fresh ANC.
            leaseProbeOnlyHandshake = false;
            postSend(EdifierProtocol.CMD_ANC_QUERY, EdifierProtocol.buildEmpty(), 50L);
            workHandler.postDelayed(() -> {
                if (leaseLastFrameAtMs < attemptStartMs && s == socket
                        && leaseState != LEASE_YIELD_WINDOW) {
                    sendFrame(EdifierProtocol.CMD_ANC_QUERY, EdifierProtocol.buildEmpty());
                }
            }, 350L);
        } else {
            scheduleInitialQueries();
        }
        return true;
    }

    /** Primary SPP endpoint only (secure, then insecure UUID), short
     *  connect budget: lease probe/reclaim attempts. */
    private BluetoothSocket openSocketPrimary(UUID uuid) {
        BluetoothSocket s = tryConnect(() -> device.createRfcommSocketToServiceRecord(uuid),
                "secure-UUID", LEASE_PROBE_CONNECT_TIMEOUT_MS);
        if (s != null) return s;
        if (closed || yielded || leaseState == LEASE_YIELD_WINDOW) return null;
        return tryConnect(() -> device.createInsecureRfcommSocketToServiceRecord(uuid),
                "insecure-UUID", LEASE_PROBE_CONNECT_TIMEOUT_MS);
    }

    private BluetoothSocket openSocketWithFallbacks(UUID uuid) {
        // Official EC v8.5.8 SPPManager order: UUID primary -> Ch 1 fallback -> insecure variants -> Ch 5
        BluetoothSocket s = tryConnect(() -> device.createRfcommSocketToServiceRecord(uuid),
                "secure-UUID", LEASE_CONNECT_TIMEOUT_MS);
        if (s != null) return s;

        s = tryConnect(() -> createReflectionSocket(1, false), "rfcomm-ch1", LEASE_CONNECT_TIMEOUT_MS);
        if (s != null) return s;

        s = tryConnect(() -> device.createInsecureRfcommSocketToServiceRecord(uuid),
                "insecure-UUID", LEASE_CONNECT_TIMEOUT_MS);
        if (s != null) return s;

        s = tryConnect(() -> createReflectionSocket(1, true), "insecure-ch1", LEASE_CONNECT_TIMEOUT_MS);
        if (s != null) return s;

        s = tryConnect(() -> createReflectionSocket(5, false), "rfcomm-ch5", LEASE_CONNECT_TIMEOUT_MS);
        if (s != null) return s;

        return tryConnect(() -> createReflectionSocket(5, true), "insecure-ch5", LEASE_CONNECT_TIMEOUT_MS);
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
                        leaseHandler.postDelayed(
                                () -> leaseOccupancyCheck(null, attemptStartMs),
                                leaseReclaimAfterYieldWindow
                                        ? LEASE_RECLAIM_CHECK_MS : LEASE_OCCUPANCY_CHECK_MS);
                    }
                    if (leaseProbeOnlyHandshake) {
                        leaseProbeOnlyHandshake = false;
                        workHandler.postDelayed(() -> sendFrame(
                                EdifierProtocol.CMD_ANC_QUERY,
                                EdifierProtocol.buildEmpty()), 100L);
                    } else {
                        workHandler.postDelayed(EdifierSession.this::scheduleInitialQueries, 300L);
                    }
                }

                @Override
                public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic characteristic) {
                    if (g != activeGatt || leaseState == LEASE_YIELD_WINDOW) return;
                    byte[] value = characteristic != null ? characteristic.getValue() : null;
                    if (value != null && value.length > 0) {
                        List<EdifierFraming.Frame> frames = parser.feed(value, 0, value.length);
                        for (EdifierFraming.Frame f : frames) {
                            if (g == activeGatt) handleFrame(f);
                        }
                    }
                }

                @Override
                public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic characteristic, byte[] value) {
                    if (g != activeGatt || leaseState == LEASE_YIELD_WINDOW) return;
                    if (value != null && value.length > 0) {
                        List<EdifierFraming.Frame> frames = parser.feed(value, 0, value.length);
                        for (EdifierFraming.Frame f : frames) {
                            if (g == activeGatt) handleFrame(f);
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

    private BluetoothSocket tryConnect(SocketFactory factory, String label, long timeoutMs) {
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
            // Watchdog: connect() blocks this (workHandler) thread, and
            // every lease timer lives on the same handler, so a hung
            // connect would freeze the yield-window cycle and stretch
            // the probe cadence past the holder's window. Closing the
            // candidate from another thread interrupts connect().
            final BluetoothSocket watched = candidate;
            final long gen = ++leaseConnectGen;
            Thread watchdog = new Thread(() -> {
                try {
                    Thread.sleep(Math.max(100L, timeoutMs));
                } catch (InterruptedException ignored) {
                    return;
                }
                if (gen == leaseConnectGen && connectingSocket == watched) {
                    long now = SystemClock.uptimeMillis();
                    if (now - leaseLastConnectTimeoutLogAtMs >= LEASE_LOG_RATE_MS) {
                        leaseLastConnectTimeoutLogAtMs = now;
                        XposedCompat.log("Lease: connect timeout interrupted (" + label
                                + ", budget " + timeoutMs + "ms) for " + state.mac);
                    }
                    try {
                        watched.close();
                    } catch (Throwable ignored) {
                    }
                }
            }, "EdifierPods-ConnectWatchdog");
            watchdog.setDaemon(true);
            watchdog.start();
            try {
                candidate.connect();
            } finally {
                watchdog.interrupt();
            }
            if (closed || yielded || leaseState == LEASE_YIELD_WINDOW) {
                try {
                    candidate.close();
                } catch (Throwable ignored) {
                }
                return null;
            }
            return candidate;
        } catch (Throwable t) {
            XposedCompat.debug("RFCOMM " + label + " failed for " + state.mac + ": " + t.getMessage());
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
                            // A frame buffered before our window opened
                            // must not confirm ownership/intent.
                            if (s == socket && leaseState != LEASE_YIELD_WINDOW) {
                                handleFrame(f);
                            }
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
            return; // reclaim timer / probe loop drives reconnects
        }
        if (leaseState == LEASE_OCCUPIED) {
            // Probing without intent would steal the channel whenever
            // an attempt lands in the holder's yield-window. With
            // intent, the continuous 800ms probe loop is the driver
            // (no sparse re-probe: it phase-locks against the window
            // cycle). Without intent, park until tap/playback.
            if (leaseHasManualIntent()) {
                leaseForceTakeover("reprobe-intent");
            } else if (!leaseIsSuppressed(SystemClock.uptimeMillis())
                    && leaseIsMusicActive()) {
                leaseForceTakeover("playback");
            } else {
                leaseLogSuppressed("occupied, no takeover intent, parked (no probe)");
            }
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
        // Intent confirmation: a dispatched queued intent is retained
        // until the headset confirms it (readback frame; for ANC the
        // reported config index must match the tapped one), so a
        // write into a just-stolen silent socket is never lost.
        leaseMaybeConfirmIntent(f, frameAtMs);
        // A frame already in flight when the yield-window opened must
        // not flip us back to OWNED and cancel the reclaim timer
        // (reader/GATT callbacks also drop window-state frames; this
        // is the belt-and-braces check). The reclaim handshake is the
        // ownership proof for this cycle.
        if (leaseState != LEASE_OWNED && leaseState != LEASE_YIELD_WINDOW) {
            boolean wasForce = leaseForceActive;
            boolean wasReclaim = leaseReclaimAfterYieldWindow;
            String forceReason = leaseForceReason;
            int forceAttempts = leaseForceAttemptCount;
            long forceDurationMs = leaseForceStartedAtMs > 0
                    ? frameAtMs - leaseForceStartedAtMs : 0L;
            boolean refreshIntent = leaseRefreshIntentUntilMs > frameAtMs;
            leaseState = LEASE_OWNED;
            leaseParked = false;
            leaseForceActive = false;
            leaseForceGen.incrementAndGet();
            leaseForceIntentUntilMs = 0L;
            leaseReclaimAfterYieldWindow = false;
            leaseReclaimConnectBeganAtMs = 0L;
            leaseYieldWindowGen.incrementAndGet(); // cancel any pending window/reclaim timer
            leaseYieldWindowPendingGen = 0;
            leaseYieldWindowActiveGen = 0;
            if (wasForce) {
                // Manual/playback takeover won: 300s override (yield-
                // windows still open; the loser's playback suppression
                // protects it). We own now, so suppression ends.
                leaseManualOverrideUntilMs = frameAtMs + LEASE_MANUAL_OVERRIDE_MS;
                leasePlaybackSuppressedUntilMs = 0L;
                XposedCompat.log("Lease: takeover confirmed (" + forceReason
                        + ", attempts=" + forceAttempts
                        + ", durationMs=" + forceDurationMs + ") for " + state.mac);
                if (queuedSetCmd < 0 && (refreshIntent || !leaseForcePlaybackKind)) {
                    // Refresh-only takeover: still announce explicitly
                    // (intent confirmation announces the queued case).
                    synchronized (state) {
                        state.lastEvent = "ForceTakeoverSucceeded";
                        state.updatedAtMs = System.currentTimeMillis();
                    }
                    emitState();
                }
                scheduleInitialQueries(); // refresh state the other side may have changed
            } else if (wasReclaim) {
                leaseLogReclaim("window close reclaim succeeded, control retained");
                if (refreshIntent && queuedSetCmd < 0) {
                    synchronized (state) {
                        state.lastEvent = "ForceTakeoverSucceeded";
                        state.updatedAtMs = System.currentTimeMillis();
                    }
                    emitState();
                    scheduleInitialQueries();
                }
            } else {
                XposedCompat.log("Lease: control owned for " + state.mac);
                if (refreshIntent && queuedSetCmd < 0) {
                    scheduleInitialQueries();
                }
            }
            if (refreshIntent) {
                leaseRefreshIntentAtMs = 0L;
                leaseRefreshIntentUntilMs = 0L;
            }
            // Every ownership (re)acquisition arms the yield-window
            // cycle, on SPP and GATT alike (fork7 root-cause fix).
            leaseScheduleYieldWindow();
            if (queuedSetCmd >= 0 && !queuedDispatched) {
                leaseHandler.postDelayed(this::leaseExecuteQueued, LEASE_QUEUED_EXEC_DELAY_MS);
            }
        } else if (leaseState == LEASE_OWNED && leaseYieldWindowPendingGen == 0) {
            // Socket/GATT dropped and reconnected while leaseState
            // stayed OWNED, or the cycle was cancelled somewhere:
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
            // Queue + force-takeover like any other control tap;
            // executeQueued re-arms disconnectExpected when it fires.
            // Inside our own yield-window this only queues: no early
            // reclaim (leaseForceTakeover is window-aware).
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
            long now = SystemClock.uptimeMillis();
            leaseRefreshIntentAtMs = now;
            leaseRefreshIntentUntilMs = now + LEASE_QUEUED_TTL_MS;
            leaseMarkQueued();
            leaseForceTakeover("refresh");
            return;
        }
        scheduleInitialQueries();
    }

    private void sendAndReadback(final int setCmd, final byte[] setPayload, final int queryCmd) {
        leaseNoteManualTap();
        if (!closed && !yielded && leaseState != LEASE_OWNED) {
            // Manual top priority: queue the latest intent (TTL 600s),
            // give immediate feedback, and force-takeover (800ms probe
            // cadence until confirmed/TTL) to catch the holder's
            // yield-window — even if the other side is playing.
            // Inside our own yield-window leaseForceTakeover only
            // queues: the window runs to its end, then reclaim (or,
            // if the peer grabbed it, force-probing) executes it.
            leaseQueueIntent(setCmd, setPayload, queryCmd);
            leaseMarkQueued();
            leaseForceTakeover("manual");
            return;
        }
        workHandler.post(() -> {
            if (closed || yielded) return;
            if (leaseState != LEASE_OWNED) {
                // Window opened / channel lost between tap and dispatch.
                leaseQueueIntent(setCmd, setPayload, queryCmd);
                leaseMarkQueued();
                leaseForceTakeover("manual");
                return;
            }
            long writeAtMs = SystemClock.uptimeMillis();
            boolean sent = sendFrame(setCmd, setPayload);
            if (sent) {
                // If a yield-window hard deadline cuts this write before
                // any frame confirms it, it is re-queued and re-executed
                // after reclaim (see leaseStartYieldWindow).
                leasePendingWriteCmd = setCmd;
                leasePendingWritePayload = setPayload;
                leasePendingWriteQueryCmd = queryCmd;
                leasePendingWriteAtMs = writeAtMs;
            }
            if (sent && queryCmd > 0) {
                workHandler.postDelayed(() -> sendFrame(queryCmd, EdifierProtocol.buildEmpty()), POST_SET_READBACK_MS);
            }
            // Write-confirmation watchdog: if neither the set nor its
            // readback query draws any frame, our OWNED state is stale
            // — the other phone took the channel and the headset
            // silently ignores our writes. Queue the intent, surface
            // it, and take over. (Also covers a failed sendFrame.)
            leaseHandler.postDelayed(() -> {
                if (closed || yielded || leaseState != LEASE_OWNED) return;
                if (sent && leaseLastFrameAtMs > writeAtMs) return; // headset answered
                XposedCompat.log("Lease: write unanswered cmd=0x"
                        + String.format(Locale.US, "%02X", setCmd)
                        + ", stale OWNED -> occupied for " + state.mac);
                leaseState = LEASE_OCCUPIED;
                leaseYieldWindowGen.incrementAndGet();
                leaseYieldWindowPendingGen = 0;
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

    /** Any manual tap: starts the 300s manual-override clock and
     *  counts as recent manual activity. Playback suppression is NOT
     *  cleared here: the manual probe loop ignores it, and if the
     *  intent expires unconfirmed the peer's manual hold must stay
     *  protected from our playback. Suppression ends when we
     *  actually own the channel again (handleFrame). */
    private void leaseNoteManualTap() {
        long now = SystemClock.uptimeMillis();
        leaseLastManualAtMs = now;
        leaseManualOverrideUntilMs = now + LEASE_MANUAL_OVERRIDE_MS;
        if (leasePlaybackSuppressedUntilMs > now) {
            XposedCompat.log("Lease: manual tap overrides playback suppression for "
                    + state.mac);
        }
    }

    private void leaseQueueIntent(int setCmd, byte[] setPayload, int queryCmd) {
        leaseQueueIntent(setCmd, setPayload, queryCmd, true);
    }

    private void leaseQueueIntent(int setCmd, byte[] setPayload, int queryCmd,
                                  boolean announce) {
        long now = SystemClock.uptimeMillis();
        leaseQueuedAnnounce = announce;
        queuedSetCmd = setCmd;
        queuedSetPayload = setPayload;
        queuedQueryCmd = queryCmd;
        queuedAtMs = now;
        queuedExpiresAtMs = now + LEASE_QUEUED_TTL_MS;
        queuedDispatched = false;
        queuedDispatchedAtMs = 0L;
        queuedDispatchAttempts = 0;
        queuedSawFrameAfterDispatch = false;
        // A queued HD/multipoint/power-off intent must not leave a
        // stale expected-disconnect armed; dispatch re-arms it.
        disconnectExpected = false;
        disconnectReason = "";
        XposedCompat.log("Lease: intent queued cmd=0x"
                + String.format(Locale.US, "%02X", setCmd)
                + " state=" + leaseState + " for " + state.mac);
    }

    private void leaseClearIntent(String why) {
        if (queuedSetCmd >= 0 || leaseRefreshIntentUntilMs > 0) {
            XposedCompat.debug("Lease: intent cleared (" + why + ") for " + state.mac);
        }
        queuedSetCmd = -1;
        queuedSetPayload = null;
        queuedDispatched = false;
        queuedDispatchAttempts = 0;
        leaseRefreshIntentAtMs = 0L;
        leaseRefreshIntentUntilMs = 0L;
        leaseForceIntentUntilMs = 0L;
    }

    /** Manual intent that justifies probing an occupied channel: a
     *  queued tap or a refresh still inside its TTL. */
    private boolean leaseHasManualIntent() {
        long now = SystemClock.uptimeMillis();
        if (queuedSetCmd >= 0 && now <= queuedExpiresAtMs) return true;
        return leaseRefreshIntentUntilMs > now;
    }

    private long leaseManualIntentUntilMs() {
        long until = 0L;
        if (queuedSetCmd >= 0) until = Math.max(until, queuedExpiresAtMs);
        return Math.max(until, leaseRefreshIntentUntilMs);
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

    /** Intent that justifies probing an occupied channel: manual
     *  intent inside its TTL, or unsuppressed local playback.
     *  Without intent we park (see scheduleReconnect). */
    private boolean leaseHasTakeoverIntent() {
        long now = SystemClock.uptimeMillis();
        if (leaseHasManualIntent()) return true;
        return !leaseIsSuppressed(now) && leaseIsMusicActive();
    }

    // Window open/close and reclaim are logged on EVERY cycle
    // (v1.2.0): no 30s rate limit and no debug diversion, so a
    // missing window line unambiguously means the cycle did not run.
    // Only the suppressed-parked line stays rate-limited (it can
    // repeat every monitor tick with no state change).
    private void leaseLogYieldWindow(String msg) {
        XposedCompat.log("Lease: yield-window " + msg + " for " + state.mac);
    }

    private void leaseLogReclaim(String msg) {
        XposedCompat.log("Lease: reclaim " + msg + " for " + state.mac);
    }

    private static String leaseStateName(int st) {
        switch (st) {
            case LEASE_CONNECTING: return "CONNECTING";
            case LEASE_OWNED: return "OWNED";
            case LEASE_OCCUPIED: return "OCCUPIED";
            case LEASE_YIELDED_IDLE: return "YIELDED_IDLE";
            case LEASE_YIELD_WINDOW: return "YIELD_WINDOW";
            default: return "UNKNOWN(" + st + ")";
        }
    }

    /** One summary line every 30s from the monitor, whatever the
     *  state: a stuck lease (dead cycle, queued reclaim, silent
     *  transport) is then diagnosable from any 1-minute log slice. */
    private void leaseLogSummary(long now, boolean music) {
        if (now - leaseLastSummaryLogAtMs < LEASE_SUMMARY_LOG_MS) return;
        leaseLastSummaryLogAtMs = now;
        XposedCompat.log("Lease: state summary state=" + leaseStateName(leaseState)
                + " pendingGen=" + leaseYieldWindowPendingGen
                + " activeGen=" + leaseYieldWindowActiveGen
                + " gen=" + leaseYieldWindowGen.get()
                + " socket=" + (socket != null ? "open" : "null")
                + " connecting=" + (connectingSocket != null)
                + " gatt=" + (activeGatt != null ? "open" : (gattConnecting ? "connecting" : "null"))
                + " force=" + leaseForceActive
                + " reclaim=" + leaseReclaimAfterYieldWindow
                + " queuedCmd=" + queuedSetCmd
                + " parked=" + leaseParked
                + " yielded=" + yielded
                + " music=" + music
                + " lastFrameAgoMs=" + (leaseLastFrameAtMs > 0 ? now - leaseLastFrameAtMs : -1)
                + " windowDueInMs=" + (leaseYieldWindowPendingGen != 0
                        ? leaseYieldWindowDueAtMs - now : -1)
                + " for " + state.mac);
    }

    /** Explicitly (re)arm the yield-window cycle. Called after a
     *  queued intent is dispatched: ownership was just (re)won and
     *  the intent executed, so a fresh hold timer starts now --
     *  never trust that a timer armed before the takeover is still
     *  queued. Bumping the gen invalidates any older timer. */
    private void leaseRearmYieldWindow(String why) {
        if (closed || yielded || leaseParked || leaseState != LEASE_OWNED) return;
        leaseLogYieldWindow("re-armed (" + why + "), next window in "
                + (LEASE_HOLD_MS / 1000) + "s");
        leaseScheduleYieldWindow();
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
            leaseLogSummary(now, music);
            if (music) {
                leaseLastPlaybackAtMs = now;
            }
            if (!yielded) {
                leaseWatchdogs(now, music);
            }
            // Playback takeover: while music plays here and we do not
            // own the channel, probe continuously (the probe loop
            // itself stops when music stops or suppression starts).
            // Inside our own yield-window: no early reclaim.
            if (music && !yielded && !leaseForceActive
                    && (leaseState == LEASE_OCCUPIED || leaseState == LEASE_YIELDED_IDLE)) {
                if (leaseIsSuppressed(now)) {
                    // Anti-pingpong: the other side tapped manually
                    // within the last 300s; playback here must not
                    // steal back. A local tap overrides immediately;
                    // after expiry this branch probes on the next tick.
                    leaseLogSuppressed("playback takeover suppressed until +"
                            + (leasePlaybackSuppressedUntilMs - now) / 1000 + "s");
                } else {
                    leaseForceTakeover("playback");
                }
            } else if (music && !yielded && leaseState == LEASE_OWNED
                    && leaseLastFrameAtMs > 0
                    && now - leaseLastFrameAtMs > LEASE_WRITE_CONFIRM_MS * 4
                    && now - leaseLastProbeAtMs > LEASE_LIVENESS_PROBE_GAP_MS) {
                // Playing but headset silent = stale OWNED (other phone
                // took the channel). Probe; silence -> occupied ->
                // playback probe loop.
                leaseLastProbeAtMs = now;
                final long probeAtMs = now;
                workHandler.post(() -> sendFrame(EdifierProtocol.CMD_ANC_QUERY,
                        EdifierProtocol.buildEmpty()));
                leaseHandler.postDelayed(() -> {
                    if (closed || yielded || leaseState != LEASE_OWNED) return;
                    if (leaseLastFrameAtMs > probeAtMs) return;
                    XposedCompat.log("Lease: playback probe unanswered -> occupied for " + state.mac);
                    leaseState = LEASE_OCCUPIED;
                    leaseYieldWindowGen.incrementAndGet();
                    leaseYieldWindowPendingGen = 0;
                    leaseMarkOccupied();
                    closeSocketQuietly();
                    if (!leaseIsSuppressed(SystemClock.uptimeMillis())) {
                        leaseForceTakeover("playback-stale-owned");
                    } else {
                        leaseLogSuppressed("playback-stale-owned takeover suppressed");
                    }
                }, LEASE_OCCUPANCY_CHECK_MS);
            }
            leaseWasMusicActive = music;
            if (!yielded && leaseState == LEASE_OWNED && !music
                    && now - leaseLastPlaybackAtMs > LEASE_IDLE_NO_PLAYBACK_MS
                    && now - leaseLastManualAtMs > LEASE_MANUAL_OVERRIDE_MS) {
                leaseYieldIdle();
            }
            // Liveness: OWNED but no frame for a while may mean the
            // other phone took the channel behind our back. (With
            // yield-windows, reclaim handshakes refresh
            // leaseLastFrameAtMs every cycle, so this rarely fires.)
            if (!yielded && !leaseParked && leaseState == LEASE_OWNED
                    && leaseLastFrameAtMs > 0
                    && now - leaseLastFrameAtMs > LEASE_LIVENESS_STALE_MS
                    && now - leaseLastProbeAtMs > LEASE_LIVENESS_PROBE_GAP_MS) {
                leaseLastProbeAtMs = now;
                final long probeAtMs = now;
                workHandler.post(() -> sendFrame(EdifierProtocol.CMD_ANC_QUERY,
                        EdifierProtocol.buildEmpty()));
                leaseHandler.postDelayed(() -> {
                    if (closed || yielded || leaseParked || leaseState != LEASE_OWNED) return;
                    if (leaseLastFrameAtMs > probeAtMs) return;
                    XposedCompat.log("Lease: liveness probe unanswered -> occupied for " + state.mac);
                    leaseState = LEASE_OCCUPIED;
                    leaseYieldWindowGen.incrementAndGet();
                    leaseYieldWindowPendingGen = 0;
                    leaseMarkOccupied();
                    closeSocketQuietly();
                    scheduleReconnect();
                }, LEASE_OCCUPANCY_CHECK_MS);
            }
        } catch (Throwable t) {
            XposedCompat.debug("Lease monitor error: " + t.getMessage());
        } finally {
            if (!closed) {
                leaseHandler.postDelayed(this::leaseMonitorTick, LEASE_MONITOR_MS);
            }
        }
    }

    /** Self-healing watchdogs, checked every monitor tick (2s).
     *  Every state that must make progress has a deadline here, so a
     *  lost/cancelled timer or a transport quirk can never leave the
     *  holder holding forever or a tapper probing never. */
    private void leaseWatchdogs(long now, boolean music) {
        // Intent TTL expiry even if the probe loop is not running
        // (e.g. queued inside our window and reclaim hung).
        if (queuedSetCmd >= 0 && now > queuedExpiresAtMs && !queuedDispatched) {
            leaseIntentTimeout("queued intent TTL expired");
            return;
        }
        if (leaseState == LEASE_OWNED && !leaseParked) {
            if (leaseYieldWindowPendingGen == 0) {
                // Cycle dead while OWNED (either transport): re-arm.
                XposedCompat.log("Lease: yield-window cycle dead while OWNED, re-arming for "
                        + state.mac);
                leaseScheduleYieldWindow();
            } else if (leaseYieldWindowDueAtMs > 0
                    && now > leaseYieldWindowDueAtMs + LEASE_YIELD_WINDOW_MAX_DEFER_MS + 3_000L) {
                // Window timer lost/blocked past its hard deadline.
                XposedCompat.log("Lease: yield-window overdue, watchdog opening it for "
                        + state.mac);
                leaseStartYieldWindow(leaseYieldWindowPendingGen);
            }
        }
        if (leaseState == LEASE_YIELD_WINDOW && leaseYieldWindowOpenedAtMs > 0
                && now > leaseYieldWindowOpenedAtMs + LEASE_YIELD_WINDOW_MS + 3_000L) {
            // Reclaim timer lost: close the window now.
            XposedCompat.log("Lease: yield-window close overdue, watchdog reclaiming for "
                    + state.mac);
            leaseReclaim(leaseYieldWindowActiveGen);
        }
        if (leaseState == LEASE_CONNECTING && leaseReclaimAfterYieldWindow
                && leaseReclaimConnectBeganAtMs > 0
                && now > leaseReclaimConnectBeganAtMs + 10_000L
                && !leaseForceActive) {
            // Reclaim handshake hung (connect/GATT never resolved):
            // declare the window lost instead of holding CONNECTING.
            // Only once the reclaim connectLoop has actually begun on
            // workHandler: while it is still queued behind a blocking
            // connect the window is simply still open (peer may grab
            // it, which the eventual handshake/occupancy check then
            // reports), and declaring lost early would suppress local
            // playback for a reclaim that never even ran.
            XposedCompat.log("Lease: reclaim handshake hung, declaring window lost for "
                    + state.mac);
            leaseDeclareWindowLost();
        }
        if (leaseForceActive && leaseState != LEASE_OWNED
                && leaseLastForceAttemptAtMs > 0
                && now - leaseLastForceAttemptAtMs > 3_000L) {
            // Probe loop stalled (attempt runnable lost): re-kick.
            if (!leaseForceRekickQueued) {
                XposedCompat.log("Lease: probe loop stalled, watchdog re-kicking for "
                        + state.mac);
                leaseLastForceAttemptAtMs = now;
                leaseForceRekickQueued = true;
                final int gen = leaseForceGen.get();
                workHandler.post(() -> leaseForceAttempt(gen));
            }
        }
        if (!leaseForceActive && leaseState == LEASE_OCCUPIED && leaseHasManualIntent()) {
            // Occupied with live manual intent but no probe loop.
            leaseForceTakeover("watchdog-intent");
        }
    }

    private void leaseMarkOccupied() {
        synchronized (state) {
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
        leaseYieldWindowGen.incrementAndGet();
        leaseYieldWindowPendingGen = 0;
        leaseYieldWindowActiveGen = 0;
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

    // ==================== yield-window (holder) ====================

    /** While OWNED (SPP or GATT), open a yield-window after 3s of
     *  holding so a manual tap on the other phone can take over;
     *  release for 7s, then reclaim. Runs during playback and the
     *  manual override too. Timer on leaseHandler: a blocking
     *  connect on workHandler must never delay the window. */
    private void leaseScheduleYieldWindow() {
        if (closed || yielded || leaseParked || leaseState != LEASE_OWNED) return;
        final int gen = leaseYieldWindowGen.incrementAndGet();
        leaseYieldWindowPendingGen = gen;
        leaseYieldWindowDueAtMs = SystemClock.uptimeMillis() + LEASE_HOLD_MS;
        if (socket == null && activeGatt == null && !gattConnecting) {
            // OWNED but transport momentarily gone (reconnect race).
            // Retry shortly and rebuild the link if needed; never let
            // the cycle die here.
            leaseHandler.postDelayed(() -> {
                if (closed || yielded || leaseParked || gen != leaseYieldWindowGen.get()) return;
                if (leaseState != LEASE_OWNED) {
                    if (gen == leaseYieldWindowPendingGen) leaseYieldWindowPendingGen = 0;
                    return;
                }
                if (socket == null && activeGatt == null && !gattConnecting
                        && connectingSocket == null) {
                    XposedCompat.log("Lease: OWNED with no transport, reconnecting for "
                            + state.mac);
                    // Blocking connect stays on workHandler.
                    workHandler.post(this::connectLoop);
                }
                if (gen == leaseYieldWindowPendingGen) leaseYieldWindowPendingGen = 0;
                // Preserve the original due time across retries so
                // the overdue watchdog can force the window/rebuild
                // instead of this loop postponing it forever.
                long dueAtMs = leaseYieldWindowDueAtMs;
                leaseScheduleYieldWindow();
                if (leaseYieldWindowPendingGen != 0) {
                    leaseYieldWindowDueAtMs = dueAtMs;
                }
            }, 800L);
            return;
        }
        leaseHandler.postDelayed(() -> leaseStartYieldWindow(gen), LEASE_HOLD_MS);
    }

    private void leaseStartYieldWindow(final int gen) {
        if (closed || yielded || leaseParked || gen != leaseYieldWindowGen.get()) {
            if (gen == leaseYieldWindowPendingGen) leaseYieldWindowPendingGen = 0;
            return;
        }
        if (leaseState != LEASE_OWNED) {
            if (gen == leaseYieldWindowPendingGen) leaseYieldWindowPendingGen = 0;
            return;
        }
        long now = SystemClock.uptimeMillis();
        long hardDeadlineMs = leaseYieldWindowDueAtMs + LEASE_YIELD_WINDOW_MAX_DEFER_MS;
        if (socket == null && activeGatt == null) {
            if (now < hardDeadlineMs + 5_000L) {
                // Transport briefly gone while OWNED; keep the same
                // timer alive and retry instead of killing the cycle.
                leaseHandler.postDelayed(() -> leaseStartYieldWindow(gen), 800L);
                return;
            }
            // No transport for a whole cycle: we are not actually
            // holding the channel. Rebuild it; the handshake decides
            // OWNED (frame) vs OCCUPIED (silence), and either way the
            // cycle restarts from handleFrame/occupancy handling.
            XposedCompat.log("Lease: OWNED with no transport at window time, "
                    + "rebuilding link for " + state.mac);
            if (gen == leaseYieldWindowPendingGen) leaseYieldWindowPendingGen = 0;
            leaseState = LEASE_CONNECTING;
            // Treat the rebuild as a reclaim: primary endpoint only,
            // fast occupancy verdict, hung-reclaim watchdog applies.
            leaseReclaimAfterYieldWindow = true;
            leaseReclaimConnectBeganAtMs = 0L;
            leaseProbeOnlyHandshake = true;
            workHandler.post(this::connectLoop);
            return;
        }
        // Do not release mid-write: an unconfirmed write (or an
        // imminent HD-codec/power-off disconnect) defers the window
        // until it settles, hard-capped so repeated taps/echoes can
        // never postpone the window indefinitely. A write cut by the
        // cap is re-queued below and re-executed after reclaim.
        boolean writeUnconfirmed = leasePendingWriteCmd >= 0
                && now - leasePendingWriteAtMs < LEASE_WRITE_CONFIRM_MS;
        if (now < hardDeadlineMs && writeUnconfirmed) {
            long deferMs = Math.max(100L, Math.min(
                    LEASE_WRITE_CONFIRM_MS - (now - leasePendingWriteAtMs) + 100L,
                    hardDeadlineMs - now));
            leaseHandler.postDelayed(() -> leaseStartYieldWindow(gen), deferMs);
            return;
        }
        if (disconnectExpected && now <= expectedDisconnectUntilMs
                && now < hardDeadlineMs) {
            long deferMs = Math.max(100L,
                    Math.min(expectedDisconnectUntilMs - now + 100L, hardDeadlineMs - now));
            leaseHandler.postDelayed(() -> leaseStartYieldWindow(gen), deferMs);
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
            // This intent predates the window: if the peer grabs the
            // window, their tap is newer and this is dropped.
            queuedAtMs = leasePendingWriteAtMs;
        }
        leasePendingWriteCmd = -1;
        leasePendingWritePayload = null;
        leaseState = LEASE_YIELD_WINDOW;
        leaseLastYieldWindowAtMs = now;
        leaseYieldWindowOpenedAtMs = now;
        leaseYieldWindowActiveGen = gen;
        if (gen == leaseYieldWindowPendingGen) leaseYieldWindowPendingGen = 0;
        leaseLogYieldWindow("window open, releasing transport for "
                + (LEASE_YIELD_WINDOW_MS / 1000) + "s");
        // No emitState: UI keeps rendering cached/last state, no
        // flicker, no error, no event spam during the window.
        closeSocketQuietly();
        leaseHandler.postDelayed(() -> leaseReclaim(gen), LEASE_YIELD_WINDOW_MS);
    }

    private void leaseReclaim(final int gen) {
        if (closed || yielded || leaseParked || gen != leaseYieldWindowGen.get()) return;
        if (leaseState != LEASE_YIELD_WINDOW) return; // already acted
        long now = SystemClock.uptimeMillis();
        leaseLogYieldWindow("window close, reclaiming");
        // Idle-yield instead of reclaiming when nobody here is using
        // it and no local intent is waiting: frees the channel for
        // good until local tap/playback.
        if (!leaseHasManualIntent() && !leaseIsMusicActive()
                && now - leaseLastPlaybackAtMs > LEASE_IDLE_NO_PLAYBACK_MS
                && now - leaseLastManualAtMs > LEASE_MANUAL_OVERRIDE_MS) {
            leaseYieldIdle();
            return;
        }
        leaseState = LEASE_CONNECTING;
        leaseReclaimAfterYieldWindow = true;
        leaseReclaimConnectBeganAtMs = 0L;
        leaseProbeOnlyHandshake = true;
        leaseLogReclaim("reconnect + handshake after yield-window");
        // Blocking connect on workHandler; this lease thread stays
        // free for the monitor/watchdogs while it runs or queues.
        workHandler.post(this::connectLoop);
        // Success: handleFrame -> OWNED + next yield-window in 3s.
        // Failure: leaseOccupancyCheck -> OCCUPIED (+ suppression,
        // retained newer local intent force-probes).
    }

    /** We lost the channel in our own yield-window. A peer with no
     *  intent never probes the window, so whoever took it acted
     *  deliberately and their tap is newer than any intent we queued
     *  before the window opened: enter occupied, suppress local
     *  playback takeover for 300s, drop stale intent. Intent queued
     *  after the window opened is a newer local tap: retain it and
     *  force-probe the peer's windows (last tap wins). */
    private void leaseDeclareWindowLost() {
        long now = SystemClock.uptimeMillis();
        leaseReclaimAfterYieldWindow = false;
        leaseReclaimConnectBeganAtMs = 0L;
        leaseState = LEASE_OCCUPIED;
        leasePlaybackSuppressedUntilMs = now + LEASE_SUPPRESS_MS;
        leaseManualOverrideUntilMs = 0L;
        boolean retainIntent = (queuedSetCmd >= 0 && queuedAtMs > leaseYieldWindowOpenedAtMs)
                || leaseRefreshIntentAtMs > leaseYieldWindowOpenedAtMs;
        if (!retainIntent) {
            if (queuedSetCmd >= 0) {
                XposedCompat.log("Lease: dropping stale queued intent cmd=0x"
                        + String.format(Locale.US, "%02X", queuedSetCmd)
                        + " after yield-window loss for " + state.mac);
            }
            leaseClearIntent("window-loss");
        }
        XposedCompat.log("Lease: yield-window lost to other device (manual tap here "
                + (leaseLastManualAtMs > 0 ? (now - leaseLastManualAtMs) / 1000 : -1)
                + "s ago), occupied + playback suppressed 300s"
                + (retainIntent ? ", newer local intent retained, force-probing" : "")
                + ", " + state.mac);
        leaseMarkOccupied();
        closeSocketQuietly();
        if (retainIntent) {
            leaseForceTakeover("window-loss-newer-intent");
        }
    }

    // ==================== force-takeover probe loop (tapper) ====================

    /** Intent while not owned: rebuild the SPP handshake on a ~800ms
     *  cadence continuously until confirmed or the intent TTL
     *  expires (manual/refresh) / music stops or suppression starts
     *  (playback). No sparse fallback. Inside our own yield-window
     *  this only records intent: no early reclaim. */
    private void leaseForceTakeover(String reason) {
        if (closed || yielded) return;
        long now = SystemClock.uptimeMillis();
        boolean playbackKind = reason.startsWith("playback");
        if (leaseState == LEASE_YIELD_WINDOW) {
            leaseForceIntentUntilMs = Math.max(leaseForceIntentUntilMs,
                    now + LEASE_QUEUED_TTL_MS);
            XposedCompat.log("Lease: intent queued inside yield-window (" + reason
                    + "), reclaim at window end, " + state.mac);
            return;
        }
        if (leaseState == LEASE_OWNED) return;
        leaseParked = false;
        if (leaseState == LEASE_YIELDED_IDLE) {
            leaseState = LEASE_CONNECTING;
        }
        // Cancel any pending window timer (stale-OWNED paths); success
        // re-arms the cycle from handleFrame.
        leaseYieldWindowGen.incrementAndGet();
        leaseYieldWindowPendingGen = 0;
        leaseYieldWindowActiveGen = 0;
        long untilMs = playbackKind
                ? now + LEASE_QUEUED_TTL_MS
                : Math.max(now + 1_000L, leaseManualIntentUntilMs());
        if (!playbackKind) {
            leaseForceIntentUntilMs = untilMs;
        }
        if (leaseForceActive) {
            // New tap re-arms / upgrades a playback loop to manual.
            leaseForceUntilMs = Math.max(leaseForceUntilMs, untilMs);
            if (!playbackKind) {
                leaseForcePlaybackKind = false;
                leaseForceReason = reason;
            }
            XposedCompat.debug("Lease: probe loop re-armed (" + reason + ") for " + state.mac);
            return;
        }
        leaseForceActive = true;
        leaseForcePlaybackKind = playbackKind;
        leaseForceReason = reason;
        leaseForceUntilMs = untilMs;
        leaseForceStartedAtMs = now;
        leaseForceAttemptCount = 0;
        leaseLastForceAttemptAtMs = now;
        final int gen = leaseForceGen.incrementAndGet();
        XposedCompat.log("Lease: takeover probe start (" + reason
                + "), 800ms cadence until "
                + (playbackKind ? "owned/music-stop/suppressed" : "confirmed/TTL")
                + ", " + state.mac);
        workHandler.post(() -> leaseForceAttempt(gen));
    }

    private void leaseForceAttempt(final int gen) {
        leaseForceRekickQueued = false;
        if (closed || yielded || !leaseForceActive || gen != leaseForceGen.get()) return;
        if (leaseState == LEASE_OWNED) {
            leaseForceActive = false;
            return;
        }
        if (leaseState == LEASE_YIELD_WINDOW) {
            // Should not happen (window queues intent instead); stop
            // probing and let reclaim/retained-intent handling run.
            leaseForceActive = false;
            leaseForceGen.incrementAndGet();
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (leaseForcePlaybackKind) {
            if (leaseIsSuppressed(now) || !leaseIsMusicActive()) {
                leaseForceActive = false;
                leaseForceGen.incrementAndGet();
                if (leaseState == LEASE_CONNECTING) leaseState = LEASE_OCCUPIED;
                XposedCompat.log("Lease: playback probe stop ("
                        + (leaseIsSuppressed(now) ? "suppressed" : "music stopped")
                        + ", attempts=" + leaseForceAttemptCount + ") for " + state.mac);
                leaseMarkOccupied();
                closeSocketQuietly();
                return;
            }
            if (now >= leaseForceUntilMs) {
                leaseForceUntilMs = now + LEASE_QUEUED_TTL_MS; // renew while playing
            }
        } else if (now >= leaseForceUntilMs || !leaseHasManualIntent()) {
            leaseIntentTimeout("takeover probe TTL expired");
            return;
        }
        // Rebuild rather than write into a silent socket. connectLoop
        // sends the ANC probe; a frame means we caught the holder's
        // window (handleFrame flips to OWNED and stops us). Blocking
        // connect is watchdog-interrupted, so elapsed stays bounded.
        leaseForceAttemptCount++;
        leaseLastForceAttemptAtMs = now;
        final long attemptStartMs = now;
        closeSocketQuietly();
        leaseProbeOnlyHandshake = true;
        boolean opened = connectLoop();
        long elapsed = SystemClock.uptimeMillis() - attemptStartMs;
        if (leaseState == LEASE_OWNED || leaseLastFrameAtMs > attemptStartMs) {
            return; // handleFrame confirmed ownership
        }
        if (now - leaseLastProbeLogAtMs >= LEASE_PROBE_LOG_RATE_MS) {
            leaseLastProbeLogAtMs = now;
            XposedCompat.log("Lease: probe result attempt=" + leaseForceAttemptCount
                    + " socketOpened=" + opened + " handshake=silent"
                    + " elapsedMs=" + elapsed + " reason=" + leaseForceReason
                    + " for " + state.mac);
        }
        // ~800ms cadence from attempt start, but always leave >=250ms
        // for the probe reply when the connect itself was slow.
        long waitMs = Math.max(250L, LEASE_PROBE_CADENCE_MS - elapsed);
        workHandler.postDelayed(() -> {
            if (closed || yielded || !leaseForceActive || gen != leaseForceGen.get()) return;
            if (leaseState == LEASE_OWNED || leaseLastFrameAtMs > attemptStartMs) return;
            leaseForceAttempt(gen);
        }, waitMs);
    }

    /** Manual intent expired unconfirmed: stop probing, surface the
     *  failure, stay occupied (playback suppression, if any, is
     *  still in force for its remaining time). */
    private void leaseIntentTimeout(String why) {
        boolean hadIntent = queuedSetCmd >= 0 || leaseRefreshIntentUntilMs > 0;
        XposedCompat.log("Lease: intent timeout (" + why
                + ", attempts=" + leaseForceAttemptCount + ") for " + state.mac);
        leaseForceActive = false;
        leaseForceGen.incrementAndGet();
        leaseClearIntent("timeout");
        if (leaseState != LEASE_OWNED) {
            leaseState = LEASE_OCCUPIED;
        }
        closeSocketQuietly();
        if (hadIntent) {
            synchronized (state) {
                state.lastEvent = "TakeoverFailed";
                state.updatedAtMs = System.currentTimeMillis();
            }
            emitState();
            leaseToast("接管失败，另一台设备仍在控制");
        } else {
            leaseMarkOccupied();
        }
    }

    private void leaseOccupancyCheck(BluetoothSocket s, long attemptStartMs) {
        if (closed || yielded || leaseParked) return;
        if (s != null && s != socket) return; // superseded connection
        if (leaseLastFrameAtMs >= attemptStartMs) return; // headset answered: owned
        if (leaseForceActive) return; // probe loop retries on cadence itself
        if (leaseState == LEASE_OWNED || leaseState == LEASE_YIELD_WINDOW) return;
        // Socket/GATT connected but every handshake frame went
        // unanswered: the other phone owns the control channel.
        boolean lostInYieldWindow = leaseReclaimAfterYieldWindow
                || (leaseLastYieldWindowAtMs > 0
                        && SystemClock.uptimeMillis() - leaseLastYieldWindowAtMs
                                <= LEASE_WINDOW_LOSS_DETECT_MS);
        if (lostInYieldWindow) {
            leaseDeclareWindowLost();
            return;
        }
        leaseState = LEASE_OCCUPIED;
        leaseMarkOccupied();
        XposedCompat.log("Lease: handshake unanswered, other device controls " + state.mac);
        closeSocketQuietly();
        scheduleReconnect();
    }

    // ==================== queued intent dispatch + confirmation ====================

    private void leaseExecuteQueued() {
        if (queuedSetCmd < 0 || queuedDispatched) return;
        if (SystemClock.uptimeMillis() > queuedExpiresAtMs) {
            leaseIntentTimeout("queued intent TTL expired before dispatch");
            return;
        }
        if (closed || yielded) return;
        if (leaseState != LEASE_OWNED) {
            // Channel lost again before dispatch: retain + probe.
            leaseForceTakeover("intent-redispatch");
            return;
        }
        final int cmd = queuedSetCmd;
        final byte[] payload = queuedSetPayload;
        final int query = queuedQueryCmd;
        workHandler.post(() -> {
            if (closed || yielded || queuedSetCmd != cmd) return;
            if (leaseState != LEASE_OWNED) {
                leaseForceTakeover("intent-redispatch");
                return;
            }
            if (cmd == EdifierProtocol.CMD_POWER_OFF
                    || cmd == EdifierProtocol.CMD_REPAIR
                    || cmd == EdifierProtocol.CMD_HD_CODEC_SET
                    || cmd == EdifierProtocol.CMD_MULTIPOINT_SET
                    || cmd == EdifierProtocol.CMD_LHDC_SET) {
                disconnectExpected = true;
                disconnectReason = "queued intent cmd=0x"
                        + String.format(Locale.US, "%02X", cmd);
                expectedDisconnectUntilMs = SystemClock.uptimeMillis() + POWER_OFF_GRACE_MS;
            }
            boolean sent = sendFrame(cmd, payload);
            queuedDispatched = true;
            queuedDispatchedAtMs = SystemClock.uptimeMillis();
            queuedDispatchAttempts++;
            queuedSawFrameAfterDispatch = false;
            XposedCompat.log("Lease: intent dispatched cmd=0x"
                    + String.format(Locale.US, "%02X", cmd)
                    + " attempt=" + queuedDispatchAttempts + " sent=" + sent
                    + " for " + state.mac);
            if (sent) {
                leasePendingWriteCmd = cmd;
                leasePendingWritePayload = payload;
                leasePendingWriteQueryCmd = query;
                leasePendingWriteAtMs = queuedDispatchedAtMs;
                if (query > 0) {
                    workHandler.postDelayed(() -> sendFrame(query, EdifierProtocol.buildEmpty()),
                            POST_SET_READBACK_MS);
                } else {
                    // No readback exists (power-off/pairing/HD-repair):
                    // dispatch on an owned channel is the confirmation.
                    leaseConfirmIntent("no-readback dispatch");
                    leaseRearmYieldWindow("queued intent executed");
                    return;
                }
            }
            // Executed: explicitly re-arm the window cycle from now
            // (fresh gen + timer on leaseHandler), so the peer gets
            // its window 3s after our intent lands even if the timer
            // armed at takeover was lost/starved.
            leaseRearmYieldWindow("queued intent executed");
            final long dispatchedAtMs = queuedDispatchedAtMs;
            leaseHandler.postDelayed(() -> leaseIntentConfirmCheck(cmd, dispatchedAtMs),
                    LEASE_WRITE_CONFIRM_MS);
        });
    }

    private void leaseIntentConfirmCheck(int cmd, long dispatchedAtMs) {
        if (closed || yielded) return;
        if (queuedSetCmd != cmd || !queuedDispatched
                || queuedDispatchedAtMs != dispatchedAtMs) {
            return; // confirmed or superseded meanwhile
        }
        if (SystemClock.uptimeMillis() > queuedExpiresAtMs) {
            leaseIntentTimeout("intent confirm TTL expired");
            return;
        }
        if (queuedSawFrameAfterDispatch && leaseState == LEASE_OWNED) {
            // Channel is provably ours but the readback never matched
            // (swallowed set/query): re-dispatch a bounded number of
            // times, then accept owned-channel dispatch as confirmed
            // rather than probing against ourselves.
            if (queuedDispatchAttempts < 3) {
                XposedCompat.log("Lease: intent confirm timeout (channel owned, "
                        + "readback unmatched), re-dispatching cmd=0x"
                        + String.format(Locale.US, "%02X", cmd) + " for " + state.mac);
                queuedDispatched = false;
                leaseExecuteQueued();
            } else {
                leaseConfirmIntent("owned-channel dispatch, readback unmatched");
            }
            return;
        }
        // No frame at all after dispatch: the peer retook the channel
        // under our socket. Retain the intent and probe again.
        XposedCompat.log("Lease: intent confirm timeout (no frame after dispatch), "
                + "re-probing cmd=0x" + String.format(Locale.US, "%02X", cmd)
                + " for " + state.mac);
        queuedDispatched = false;
        leaseState = LEASE_OCCUPIED;
        leaseYieldWindowGen.incrementAndGet();
        leaseYieldWindowPendingGen = 0;
        leaseMarkQueued();
        closeSocketQuietly();
        leaseForceTakeover("intent-confirm-timeout");
    }

    private void leaseMaybeConfirmIntent(EdifierFraming.Frame f, long frameAtMs) {
        if (queuedSetCmd < 0 || !queuedDispatched) return;
        if (frameAtMs <= queuedDispatchedAtMs) return;
        queuedSawFrameAfterDispatch = true;
        if (f.cmd != queuedQueryCmd && f.cmd != queuedSetCmd) return;
        if (queuedSetCmd == EdifierProtocol.CMD_ANC_SET
                && queuedSetPayload != null && queuedSetPayload.length >= 2) {
            // ANC readback must report the tapped config index; a
            // stale-mode report means the set was swallowed.
            EdifierProtocol.AncState anc = EdifierProtocol.parseAncResponse(f.payload);
            if (anc != null && anc.ancConfigIndex != (queuedSetPayload[1] & 0xFF)) {
                XposedCompat.debug("Lease: intent ANC readback mismatch reported="
                        + anc.ancConfigIndex + " wanted=" + (queuedSetPayload[1] & 0xFF)
                        + " for " + state.mac);
                return;
            }
        }
        leaseConfirmIntent("readback cmd=0x" + String.format(Locale.US, "%02X", f.cmd));
    }

    private void leaseConfirmIntent(String how) {
        if (queuedSetCmd < 0) return;
        int cmd = queuedSetCmd;
        boolean announce = leaseQueuedAnnounce;
        long latencyMs = queuedAtMs > 0
                ? SystemClock.uptimeMillis() - queuedAtMs : 0L;
        queuedSetCmd = -1;
        queuedSetPayload = null;
        queuedDispatched = false;
        queuedDispatchAttempts = 0;
        XposedCompat.log("Lease: intent confirmed cmd=0x"
                + String.format(Locale.US, "%02X", cmd) + " via " + how
                + " latencyMs=" + latencyMs + " for " + state.mac);
        if (announce) {
            synchronized (state) {
                state.lastEvent = "ForceTakeoverSucceeded";
                state.updatedAtMs = System.currentTimeMillis();
            }
            emitState();
        }
        // Belt-and-braces: a confirmed intent while OWNED must never
        // leave the window cycle unarmed.
        if (leaseState == LEASE_OWNED && leaseYieldWindowPendingGen == 0
                && leaseYieldWindowActiveGen == 0) {
            leaseRearmYieldWindow("intent confirmed, cycle was unarmed");
        }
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
