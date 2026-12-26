package com.n.ocarhost;

import android.bluetooth.BluetoothSocket;
import android.util.Log;

import io.github.shaonialife.cardeck.protocol.NativeBridge;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Wireless iAP2 sender transport over one Bluetooth RFCOMM socket.
 * Protocol state machine, MFi and 0x5703/0x4301 parsing stay in the native
 * cardeck_protocol engine; this class only feeds bytes and polls flow events.
 */
public final class WirelessIap2Session {
    public interface Listener {
        void onLog(String line);
        void onState(String state);
        void onWifi(WifiInfo wifi);
        void onEndpoint(EndpointInfo endpoint);
        void onClosed();
    }

    public static final class WifiInfo {
        public final String ssid;
        public final String passphrase;
        public final int channel;
        public final int security;

        WifiInfo(String ssid, String passphrase, int channel, int security) {
            this.ssid = ssid;
            this.passphrase = passphrase;
            this.channel = channel;
            this.security = security;
        }
    }

    public static final class EndpointInfo {
        public int port;
        public String ident = "";
        public String publicKey = "";
        public String sourceVersion = "";
        public final List<String> ips = new ArrayList<>();
        public String ssid = "";
        public String passphrase = "";
        public int channel;
        public int security;
        public int mutualAuth;
        public long sdkVersion;
        public String asset = "";
        public String peerMac = "";

        public String summary() {
            String ip = ips.isEmpty() ? "(no IP)" : ips.get(0);
            return "AirPlay " + ip + ":" + port
                    + (ssid.isEmpty() ? "" : " · SSID " + ssid)
                    + (sourceVersion.isEmpty() ? "" : " · src " + sourceVersion);
        }
    }

    private static final long DEVICE_ENDPOINT = 0x2000L;
    private static final long SESSION_CREATE = 0x2000L;
    private final BluetoothSocket socket;
    private final Listener listener;
    private final String bluetoothMac;
    private final String deviceName;
    private final String language;
    private final int tzMinutes;
    private final int dst;
    private final int wirelessAllowed;
    private final int carplayPaired;

    private final Object writeLock = new Object();
    private volatile long handle;
    private volatile boolean running = false;
    private volatile boolean flowStarted = false;
    private volatile boolean closed = false;
    private InputStream input;
    private OutputStream output;
    private Thread readerThread;
    private Thread pacerThread;

    public WirelessIap2Session(BluetoothSocket socket, Listener listener,
                               String bluetoothMac, String deviceName,
                               int carplayPaired) {
        this.socket = socket;
        this.listener = listener;
        this.bluetoothMac = bluetoothMac == null ? "02:00:00:00:00:00" : bluetoothMac;
        this.deviceName = deviceName == null ? "iPhone" : deviceName;
        this.language = Locale.getDefault().toLanguageTag();
        this.tzMinutes = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60000;
        this.dst = TimeZone.getDefault().inDaylightTime(new java.util.Date()) ? 1 : 0;
        this.wirelessAllowed = 1;
        this.carplayPaired = carplayPaired;
    }

    public void start() throws IOException {
        if (!NativeBridge.ensureLoaded()) {
            throw new IOException("cardeck_protocol native library not loaded");
        }
        String ver = "";
        try {
            ver = NativeBridge.INSTANCE.nativeVersion();
        } catch (Throwable t) {
            log("nativeVersion failed: " + t);
        }
        log("wireless native engine: " + ver + " (BT MAC " + bluetoothMac + ")");
        input = socket.getInputStream();
        output = socket.getOutputStream();
        handle = NativeBridge.INSTANCE.nativeSessionCreate(SESSION_CREATE);
        if (handle == 0L) {
            throw new IOException("nativeSessionCreate failed");
        }
        NativeBridge.INSTANCE.nativeSetTransport(handle, new NativeBridge.TransportSender() {
            @Override
            public void send(byte[] bytes) {
                try {
                    synchronized (writeLock) {
                        if (!closed && output != null) {
                            output.write(bytes);
                            output.flush();
                        }
                    }
                } catch (IOException e) {
                    log("BT write failed: " + e);
                    closeInternal();
                }
            }
        });
        NativeBridge.INSTANCE.nativeSessionSetEventSink(handle, new NativeBridge.EventSink() {
            @Override
            public void onEvent(int msgId, byte[] bytes) {
                if (msgId < 0) {
                    handleFlowEvent(msgId, bytes);
                } else if (msgId == 0x5703 || msgId == 0x4301 ||
                        msgId == 0x1D01 || msgId == 0x4300 || msgId == 0x4E0E) {
                    log(String.format(Locale.US, "iAP2 msg 0x%04X len=%d",
                            msgId, bytes == null ? 0 : bytes.length));
                }
            }
        });
        running = true;
        listener.onState("connected");
        readerThread = new Thread(new Runnable() {
            @Override
            public void run() {
                readerLoop();
            }
        }, "wireless-iap2-reader");
        readerThread.setDaemon(true);
        readerThread.start();
        pacerThread = new Thread(new Runnable() {
            @Override
            public void run() {
                pacerLoop();
            }
        }, "wireless-iap2-pacer");
        pacerThread.setDaemon(true);
        pacerThread.start();
    }

    private void readerLoop() {
        try {
            long h = handle;
            if (h == 0L) return;
            NativeBridge.INSTANCE.nativeSessionBtAttached(h);
            byte[] buf = new byte[4096];
            while (running && !closed) {
                int n = input.read(buf);
                if (n < 0) break;
                if (n == 0) continue;
                byte[] chunk = new byte[n];
                System.arraycopy(buf, 0, chunk, 0, n);
                NativeBridge.INSTANCE.nativeSessionFeed(h, chunk);
            }
        } catch (Throwable t) {
            if (running && !closed) log("BT read ended: " + t);
        } finally {
            closeInternal();
        }
    }

    private void pacerLoop() {
        while (running && !closed) {
            long h = handle;
            if (h == 0L) break;
            int sleepMs;
            try {
                sleepMs = NativeBridge.INSTANCE.nativeSessionTick(h);
            } catch (Throwable t) {
                log("nativeSessionTick failed: " + t);
                break;
            }
            if (!flowStarted && NativeBridge.INSTANCE.nativeSessionLinkReady(h) == 1) {
                flowStarted = true;
                try {
                    int peer = NativeBridge.INSTANCE.nativeSessionPeerMaxControl(h);
                    log("iAP2 link ready, peerMaxControl=" + peer);
                    NativeBridge.INSTANCE.nativeSessionFlowStart(
                            h,
                            deviceName.getBytes(StandardCharsets.UTF_8),
                            bluetoothMac.getBytes(StandardCharsets.UTF_8),
                            language.getBytes(StandardCharsets.UTF_8),
                            tzMinutes, dst, wirelessAllowed, carplayPaired);
                    listener.onState("iap2-flow-started");
                } catch (Throwable t) {
                    log("nativeSessionFlowStart failed: " + t);
                }
            }
            try {
                Thread.sleep(Math.max(1, Math.min(20, sleepMs)));
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    private void handleFlowEvent(int id, byte[] b) {
        if (b == null) b = new byte[0];
        if (id == -1) {
            WifiInfo w = decodeWifi(b);
            log("EV_WIFI ssid=" + w.ssid + " ch=" + w.channel
                    + " sec=" + w.security + " psk=" + (w.passphrase.isEmpty() ? "(empty)" : "(set)"));
            listener.onWifi(w);
        } else if (id == -2) {
            EndpointInfo e = decodeEndpoint(b);
            e.peerMac = bluetoothMac;
            log("EV_ENDPOINT port=" + e.port + " ips=" + e.ips
                    + " ssid=" + e.ssid + " ident=" + e.ident);
            listener.onEndpoint(e);
        } else if (id == -3) {
            log("iAP2 phase-1 done");
        } else {
            log("iAP2 flow event " + id + " len=" + b.length);
        }
    }

    private static int nul(byte[] b, int from) {
        for (int i = from; i < b.length; i++) {
            if (b[i] == 0) return i;
        }
        return -1;
    }

    private static String takeString(byte[] b, int[] off) {
        int start = off[0];
        int end = nul(b, start);
        if (end < 0) {
            off[0] = b.length;
            return new String(b, start, Math.max(0, b.length - start), StandardCharsets.UTF_8);
        }
        off[0] = end + 1;
        return new String(b, start, end - start, StandardCharsets.UTF_8);
    }

    private static WifiInfo decodeWifi(byte[] b) {
        int[] off = new int[]{0};
        String ssid = takeString(b, off);
        String psk = takeString(b, off);
        int ch = off[0] < b.length ? (b[off[0]] & 0xFF) : 0;
        int sec = off[0] + 1 < b.length ? (b[off[0] + 1] & 0xFF) : 0;
        return new WifiInfo(ssid, psk, ch, sec);
    }

    private static EndpointInfo decodeEndpoint(byte[] b) {
        EndpointInfo e = new EndpointInfo();
        if (b.length < 4) return e;
        e.port = ((b[0] & 0xFF) << 24) | ((b[1] & 0xFF) << 16)
                | ((b[2] & 0xFF) << 8) | (b[3] & 0xFF);
        int[] off = new int[]{4};
        e.ident = takeString(b, off);
        e.publicKey = takeString(b, off);
        e.sourceVersion = takeString(b, off);
        while (off[0] < b.length) {
            String ip = takeString(b, off);
            if (ip.isEmpty()) break;
            e.ips.add(ip);
        }
        e.ssid = takeString(b, off);
        e.passphrase = takeString(b, off);
        e.channel = off[0] < b.length ? (b[off[0]] & 0xFF) : 0;
        e.security = off[0] + 1 < b.length ? (b[off[0] + 1] & 0xFF) : 0;
        e.mutualAuth = off[0] + 2 < b.length ? (b[off[0] + 2] & 0xFF) : 0;
        if (off[0] + 7 <= b.length) {
            e.sdkVersion = ((long) (b[off[0] + 3] & 0xFF) << 24)
                    | ((long) (b[off[0] + 4] & 0xFF) << 16)
                    | ((long) (b[off[0] + 5] & 0xFF) << 8)
                    | (long) (b[off[0] + 6] & 0xFF);
            if (off[0] + 7 < b.length) {
                e.asset = new String(b, off[0] + 7, b.length - off[0] - 7,
                        StandardCharsets.UTF_8).replace("\u0000", "").trim();
            }
        }
        return e;
    }

    private void log(String s) {
        Log.i("CarPlayWireless", s);
        listener.onLog(s);
    }

    public void stop() {
        closeInternal();
    }

    private void closeInternal() {
        if (closed) return;
        closed = true;
        running = false;
        listener.onState("closed");
        long h = handle;
        handle = 0L;
        if (h != 0L) {
            try {
                NativeBridge.INSTANCE.nativeSessionDestroy(h);
            } catch (Throwable ignored) {
            }
        }
        try {
            socket.close();
        } catch (Throwable ignored) {
        }
        listener.onClosed();
    }

    public boolean isClosed() {
        return closed;
    }
}
