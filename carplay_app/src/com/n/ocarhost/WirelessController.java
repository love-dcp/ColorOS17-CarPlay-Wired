package com.n.ocarhost;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Bluetooth RFCOMM + native wireless iAP2 session controller. */
public final class WirelessController {
    public interface Listener {
        void onLog(String line);
        void onState(String state);
        void onWifi(WirelessIap2Session.WifiInfo wifi);
        void onEndpoint(WirelessIap2Session.EndpointInfo endpoint);
    }

    public static final class DeviceItem {
        public final String name;
        public final String address;
        public final BluetoothDevice device;

        DeviceItem(String name, String address, BluetoothDevice device) {
            this.name = name;
            this.address = address;
            this.device = device;
        }

        @Override
        public String toString() {
            return name + "  " + address;
        }
    }

    public static final UUID IPHONE_IAP2_UUID =
            UUID.fromString("00000000-deca-fade-deca-deafdecacafe");
    public static final UUID ACCESSORY_IAP2_UUID =
            UUID.fromString("00000000-deca-fade-deca-deafdecacaff");

    private final Context context;
    private final Listener listener;
    private BluetoothAdapter adapter;
    private BluetoothServerSocket serverSocket;
    private BluetoothSocket clientSocket;
    private volatile boolean serverRunning = false;
    private volatile boolean stopped = false;
    private WirelessIap2Session session;
    private Thread acceptThread;
    private Thread connectThread;
    private String bluetoothMac = "02:00:00:00:00:00";
    private volatile String lastPeerAddress = "";

    public String getLastPeerAddress() {
        return lastPeerAddress;
    }

    public WirelessController(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        BluetoothManager bm = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = bm != null ? bm.getAdapter() : null;
    }

    public static boolean hasPermission(Context ctx) {
        if (Build.VERSION.SDK_INT >= 31) {
            return ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED
                    && ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return ctx.checkSelfPermission(Manifest.permission.BLUETOOTH)
                == PackageManager.PERMISSION_GRANTED;
    }

    public boolean isBluetoothReady() {
        return adapter != null && adapter.isEnabled();
    }

    public boolean isServerRunning() {
        return serverRunning;
    }

    public boolean isSessionActive() {
        return session != null && !session.isClosed();
    }

    public List<DeviceItem> bondedDevices() {
        List<DeviceItem> out = new ArrayList<>();
        if (adapter == null || !hasPermission(context)) return out;
        try {
            for (BluetoothDevice d : adapter.getBondedDevices()) {
                String name;
                try {
                    name = d.getName();
                } catch (Throwable t) {
                    name = d.getAddress();
                }
                if (name == null || name.isEmpty()) name = d.getAddress();
                out.add(new DeviceItem(name, d.getAddress(), d));
            }
        } catch (Throwable t) {
            listener.onLog("读取已配对设备失败: " + t);
        }
        return out;
    }

    public void startServer() {
        if (!hasPermission(context)) {
            listener.onLog("缺少蓝牙权限");
            return;
        }
        if (adapter == null || !adapter.isEnabled()) {
            listener.onLog("蓝牙未开启");
            return;
        }
        stop();
        stopped = false;
        try {
            serverSocket = adapter.listenUsingRfcommWithServiceRecord("iAP2", IPHONE_IAP2_UUID);
        } catch (IOException e) {
            listener.onLog("监听失败: " + e);
            return;
        }
        serverRunning = true;
        listener.onState("server-listening");
        listener.onLog("蓝牙 iAP2 服务已启动，等待接收端连接（UUID …cafe）");
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "wireless-iap2-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void acceptLoop() {
        while (serverRunning && !stopped) {
            BluetoothSocket sock;
            try {
                sock = serverSocket != null ? serverSocket.accept() : null;
            } catch (IOException e) {
                if (serverRunning && !stopped) listener.onLog("accept 结束: " + e);
                break;
            }
            if (sock == null) break;
            String peer = "";
            try {
                peer = sock.getRemoteDevice() != null ? sock.getRemoteDevice().getAddress() : "";
            } catch (Throwable ignored) {
            }
            listener.onLog("接收端已连入 " + peer);
            lastPeerAddress = peer;
            startSession(sock);
        }
        serverRunning = false;
    }

    public void connect(DeviceItem item) {
        if (!hasPermission(context)) {
            listener.onLog("缺少蓝牙权限");
            return;
        }
        if (adapter == null || !adapter.isEnabled()) {
            listener.onLog("蓝牙未开启");
            return;
        }
        stop();
        stopped = false;
        final BluetoothDevice device = item.device;
        lastPeerAddress = item.address;
        listener.onState("connecting");
        listener.onLog("正在连接 " + item.name + " (" + item.address + ")");
        connectThread = new Thread(new Runnable() {
            @Override
            public void run() {
                BluetoothSocket sock = null;
                try {
                    adapter.cancelDiscovery();
                    sock = device.createRfcommSocketToServiceRecord(ACCESSORY_IAP2_UUID);
                    clientSocket = sock;
                    sock.connect();
                    listener.onLog("蓝牙 RFCOMM 已连接 " + item.address);
                    startSession(sock);
                } catch (Throwable t) {
                    try {
                        if (sock != null) sock.close();
                    } catch (Throwable ignored) {
                    }
                    clientSocket = null;
                    listener.onState("idle");
                    listener.onLog("蓝牙连接失败: " + t
                            + "（车机配件走此路径；WinPlay/PC 请改用“启动蓝牙等待”，让 WinPlay 连接本机）");
                }
            }
        }, "wireless-iap2-connect");
        connectThread.setDaemon(true);
        connectThread.start();
    }

    private void startSession(BluetoothSocket sock) {
        resolveBluetoothMac();
        try {
            if (adapter != null) adapter.cancelDiscovery();
        } catch (Throwable ignored) {
        }
        WirelessIap2Session.Listener sl = new WirelessIap2Session.Listener() {
            @Override
            public void onLog(String line) {
                listener.onLog(line);
            }

            @Override
            public void onState(String state) {
                listener.onState(state);
            }

            @Override
            public void onWifi(WirelessIap2Session.WifiInfo wifi) {
                listener.onWifi(wifi);
            }

            @Override
            public void onEndpoint(WirelessIap2Session.EndpointInfo endpoint) {
                listener.onEndpoint(endpoint);
            }

            @Override
            public void onClosed() {
                listener.onState("idle");
                listener.onLog("iAP2 会话已关闭");
            }
        };
        session = new WirelessIap2Session(sock, sl, bluetoothMac, "iPhone", 0);
        try {
            session.start();
        } catch (Throwable t) {
            listener.onLog("iAP2 会话启动失败: " + t);
            session = null;
            try {
                sock.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private void resolveBluetoothMac() {
        if (bluetoothMac != null && !bluetoothMac.startsWith("02:00")) return;
        try {
            Shell.Result r = Shell.root("settings get secure bluetooth_address", 5000);
            String s = r.output == null ? "" : r.output.trim();
            if (s.matches("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}")) {
                bluetoothMac = s;
                return;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (adapter != null) {
                String s = adapter.getAddress();
                if (s != null && s.matches("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}")) {
                    bluetoothMac = s;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public void stop() {
        stopped = true;
        serverRunning = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (Throwable ignored) {
        }
        serverSocket = null;
        try {
            if (clientSocket != null) clientSocket.close();
        } catch (Throwable ignored) {
        }
        clientSocket = null;
        if (session != null) {
            try {
                session.stop();
            } catch (Throwable ignored) {
            }
            session = null;
        }
        listener.onState("idle");
    }
}
