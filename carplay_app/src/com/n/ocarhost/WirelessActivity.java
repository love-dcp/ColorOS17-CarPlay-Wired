package com.n.ocarhost;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

import io.github.shaonialife.cardeck.protocol.NativeBridge;

/** Wireless iAP2 discovery / control stage over Bluetooth RFCOMM. */
public class WirelessActivity extends Activity implements WirelessController.Listener {
    private static final int REQ_BT_PERMISSIONS = 71;
    private static final int REQ_ENABLE_BT = 72;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final StringBuilder logBuffer = new StringBuilder();
    private WirelessController controller;
    private TextView stateView;
    private TextView detailView;
    private TextView permissionView;
    private TextView sourceView;
    private TextView endpointView;
    private TextView logView;
    private LinearLayout deviceList;
    private LiquidButton startButton;
    private volatile String lastError = null;
    private volatile boolean airplayStarted = false;
    private WifiManager.WifiLock wifiLock;
    private PowerManager.WakeLock cpuWakeLock;
    private WirelessIap2Session.EndpointInfo lastEndpoint;
    private WirelessVehicleProfile currentProfile;
    private int reconnectAttempts = 0;
    private long lastReconnectMs = 0;
    private final Runnable screenOffOverride = new Runnable() {
        @Override
        public void run() {
            // Do not broadcast a fake SCREEN_ON to OCar: the virtual display is
            // already ALWAYS_UNLOCKED, and this workaround kept the phone awake.
        }
    };

    private String endpointHost(WirelessIap2Session.EndpointInfo e) {
        if (e == null) return "";
        for (String s : e.ips) {
            if (s != null && s.indexOf('.') > 0 && s.indexOf(':') < 0) return s;
        }
        return e.ips.isEmpty() ? "" : e.ips.get(0);
    }

    private void launchWithEndpoint(WirelessIap2Session.EndpointInfo endpoint, boolean fast) {
        if (endpoint == null || endpoint.port <= 0) return;
        String host = endpointHost(endpoint);
        if (host.isEmpty()) return;
        lastEndpoint = endpoint;
        airplayStarted = true;
        lastReconnectMs = System.currentTimeMillis();
        reconnectAttempts = 0;
        acquireWirelessLocks();
        WirelessVehicleProfile p = new WirelessVehicleProfile();
        p.btMac = controller != null ? controller.getLastPeerAddress() : "";
        if (p.btMac == null || p.btMac.isEmpty()) p.btMac = endpoint.peerMac;
        p.ssid = endpoint.ssid;
        p.passphrase = endpoint.passphrase;
        p.channel = endpoint.channel;
        p.security = endpoint.security;
        p.host = host;
        p.port = endpoint.port;
        p.ident = endpoint.ident;
        p.peerMac = endpoint.peerMac;
        currentProfile = p;
        WirelessVehicleProfile.save(this, p);
        appendWirelessLog((fast ? "fast-reconnect vehicle profile hit " : "save vehicle profile + start AirPlay ")
                + "bt=" + p.btMac + " host=" + host + ":" + endpoint.port
                + " ssid=" + p.ssid + " ch=" + p.channel);
        WirelessAirplayLauncher.start(this, endpoint, this);
    }

    private void tryFastReconnect() {
        if (airplayStarted || wirelessDaemonRunning()) return;
        String peer = controller != null ? controller.getLastPeerAddress() : "";
        WirelessVehicleProfile p = WirelessVehicleProfile.load(this, peer);
        if (p == null || p.host.isEmpty() || p.port <= 0) return;
        appendWirelessLog("BT connected, fast-reconnect profile hit: bt=" + p.btMac
                + " host=" + p.host + ":" + p.port + " ssid=" + p.ssid
                + " ch=" + p.channel);
        reconnectAttempts = 0;
        launchWithEndpoint(p.endpoint(), true);
    }

    private final Runnable reconnectWatchdog = new Runnable() {
        @Override
        public void run() {
            if (airplayStarted && !wirelessDaemonRunning()) {
                WirelessVehicleProfile p = currentProfile;
                if (p == null && controller != null) {
                    p = WirelessVehicleProfile.load(WirelessActivity.this,
                            controller.getLastPeerAddress());
                }
                if (p != null && !p.host.isEmpty() && p.port > 0) {
                    long now = System.currentTimeMillis();
                    long wait = Math.min(8000L, 1000L << Math.min(3, reconnectAttempts));
                    if (now - lastReconnectMs >= wait) {
                        lastReconnectMs = now;
                        reconnectAttempts++;
                        appendWirelessLog("AirPlay down, vehicle-profile reconnect attempt="
                                + reconnectAttempts + " backoffMs=" + wait
                                + " endpoint=" + p.host + ":" + p.port);
                        launchWithEndpoint(p.endpoint(), true);
                    }
                }
            } else if (airplayStarted) {
                reconnectAttempts = 0;
            }
            handler.postDelayed(this, 1000);
        }
    };

    private void holdWirelessProcess() {
        try {
            Intent i = new Intent(this, CarPlayService.class);
            i.setAction(CarPlayService.ACTION_WIRELESS_HOLD);
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                startForegroundService(i);
            } else {
                startService(i);
            }
        } catch (Throwable ignored) {
        }
    }

    private void releaseWirelessProcess() {
        try {
            Intent i = new Intent(this, CarPlayService.class);
            i.setAction(CarPlayService.ACTION_WIRELESS_RELEASE);
            startService(i);
        } catch (Throwable ignored) {
        }
    }

    private void acquireWirelessLocks() {
        holdWirelessProcess();
        if (wifiLock == null) {
            try {
                WifiManager wm = (WifiManager) getApplicationContext()
                        .getSystemService(WIFI_SERVICE);
                if (wm != null) {
                    wifiLock = wm.createWifiLock(
                            WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
                            "CarPlayWirelessLowLatency");
                    wifiLock.setReferenceCounted(false);
                }
            } catch (Throwable ignored) {
            }
        }
        if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
        if (cpuWakeLock == null) {
            try {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null) {
                    cpuWakeLock = pm.newWakeLock(
                            PowerManager.PARTIAL_WAKE_LOCK,
                            "CarPlayWirelessCpu");
                    cpuWakeLock.setReferenceCounted(false);
                }
            } catch (Throwable ignored) {
            }
        }
        if (cpuWakeLock != null && !cpuWakeLock.isHeld()) {
            cpuWakeLock.acquire();
        }
        handler.removeCallbacks(screenOffOverride);
        handler.postDelayed(screenOffOverride, 1000);
        new Thread(() -> {
            try {
                WifiManager wm = (WifiManager) getApplicationContext()
                        .getSystemService(WIFI_SERVICE);
                if (wm != null) {
                    android.net.wifi.WifiInfo wi = wm.getConnectionInfo();
                    if (wi != null) {
                        int f = wi.getFrequency();
                        if (f > 0) appendWirelessLog("Wi-Fi 链路频率=" + f
                                + " MHz（" + (f >= 5000 ? "5GHz" : "2.4GHz") + "）");
                    }
                }
            } catch (Throwable ignored) {
            }
            Shell.root("am unfreeze --sticky com.oplus.ocar "
                    + ">/dev/null 2>&1; "
                    + "cmd deviceidle whitelist +com.oplus.ocar "
                    + ">/dev/null 2>&1; "
                    + "cmd deviceidle whitelist +com.n.ocarhost "
                    + ">/dev/null 2>&1; "
                    + "cmd appops set com.oplus.ocar "
                    + "RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1; "
                    + "iw dev wlan0 set power_save off 2>/dev/null; "
                    + "cmd wifi set-scan-always-available disabled "
                    + "2>/dev/null; "
                    + "settings put global ble_scan_always_enabled 0 "
                    + "2>/dev/null", 8000);
        }, "wireless-net-policy-on").start();
    }

    private void releaseWirelessLocks() {
        handler.removeCallbacks(screenOffOverride);
        releaseWirelessProcess();
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Throwable ignored) {
        }
        try {
            if (cpuWakeLock != null && cpuWakeLock.isHeld()) cpuWakeLock.release();
        } catch (Throwable ignored) {
        }
        new Thread(() -> Shell.root(
                "iw dev wlan0 set power_save on 2>/dev/null; "
                + "cmd wifi set-scan-always-available enabled 2>/dev/null; "
                + "settings put global ble_scan_always_enabled 1 2>/dev/null",
                8000), "wireless-net-policy-off").start();
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private TextView text(String s, float sp, int color, boolean medium) {
        TextView v = new TextView(this);
        v.setText(s);
        v.setTextSize(sp);
        v.setTextColor(color);
        if (medium) v.setTypeface(LiquidButton.TypefaceHelper.medium());
        v.setLineSpacing(dp(3), 1f);
        return v;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        controller = new WirelessController(this, this);
        setContentView(buildUi());
        requestBtPermissionsIfNeeded();
        probeNativeEngine();
    }

    private void probeNativeEngine() {
        new Thread(() -> {
            boolean ok = NativeBridge.ensureLoaded();
            String version = "native 未加载";
            if (ok) {
                try {
                    version = "native " + NativeBridge.INSTANCE.nativeVersion();
                } catch (Throwable t) {
                    version = "nativeVersion 失败: " + t;
                }
            }
            final String shown = version;
            handler.post(() -> {
                if (permissionView != null) {
                    permissionView.append(" · " + shown);
                }
                onLog(shown);
            });
        }, "wireless-native-probe").start();
    }

    private ViewGroup buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(4, 7, 14));
        root.addView(new AuroraBackgroundView(this), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setFocusable(false);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(26), dp(20), dp(132));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LiquidButton back = new LiquidButton(this);
        back.setGlassStyle(0xFFFFFFFF);
        back.setIconKind(LiquidIcons.BACK);
        back.setLabel("");
        back.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(52), dp(46));
        blp.rightMargin = dp(12);
        header.addView(back, blp);
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        titles.addView(text("无线连接", 25f, 0xF5FFFFFF, true));
        TextView tiny = text("L I Q U I D   L I N K   ·   W I R E L E S S", 9.5f,
                0x88FFFFFF, false);
        tiny.setLetterSpacing(0.12f);
        titles.addView(tiny);
        header.addView(titles);
        content.addView(header);

        GlassPanel status = new GlassPanel(this);
        status.setPadding(dp(18), dp(16), dp(18), dp(16));
        status.setTintColor(0xFF00C6FF);
        LinearLayout.LayoutParams stp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stp.topMargin = dp(16);
        stateView = text("无线链路未启动", 19f, 0xF5FFFFFF, true);
        status.addView(stateView);
        detailView = text("蓝牙 iAP2 发现阶段：等待启动", 13f, 0xA8FFFFFF, false);
        detailView.setPadding(0, dp(6), 0, dp(8));
        status.addView(detailView);
        permissionView = text("蓝牙权限：检查中", 12f, 0x99FFFFFF, false);
        status.addView(permissionView);
        LinearLayout sourceRow = new LinearLayout(this);
        sourceRow.setOrientation(LinearLayout.HORIZONTAL);
        sourceRow.setGravity(Gravity.CENTER_VERTICAL);
        sourceRow.setPadding(0, dp(8), 0, 0);
        TextView sourceLabel = text("当前画面来源", 12f, 0x99FFFFFF, false);
        sourceLabel.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 0.45f));
        sourceView = text(CastSourceConfig.displayName(CastSourceConfig.load(this)),
                12.5f, 0xF2FFFFFF, true);
        sourceView.setGravity(Gravity.END);
        sourceView.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 0.55f));
        sourceRow.addView(sourceLabel);
        sourceRow.addView(sourceView);
        status.addView(sourceRow);
        content.addView(status, stp);

        startButton = new LiquidButton(this);
        startButton.setLabel("启动蓝牙等待");
        startButton.setIconKind(LiquidIcons.WIFI);
        startButton.setTextSizeSp(16f);
        startButton.setPrimaryStyle(0xFF1FE0B6, 0xFF1E6BFF);
        startButton.setOnClickListener(v -> startWireless());
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(62));
        slp.topMargin = dp(14);
        content.addView(startButton, slp);

        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(10);
        content.addView(tools, tlp);
        LiquidButton refresh = new LiquidButton(this);
        refresh.setGlassStyle(0xFF39D6A0);
        refresh.setIconKind(LiquidIcons.REFRESH);
        refresh.setLabel("刷新设备");
        refresh.setTextSizeSp(13f);
        refresh.setOnClickListener(v -> refreshDevices());
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0, dp(52), 1f);
        tools.addView(refresh, rlp);
        LiquidButton stop = new LiquidButton(this);
        stop.setGlassStyle(0xFFFF7E90);
        stop.setIconKind(LiquidIcons.POWER);
        stop.setLabel("停止");
        stop.setTextSizeSp(13f);
        stop.setOnClickListener(v -> {
            airplayStarted = false;
            handler.removeCallbacks(reconnectWatchdog);
            releaseWirelessLocks();
            WirelessAirplayLauncher.stop();
            controller.stop();
            refreshDevices();
        });
        LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(0, dp(52), 1f);
        stopLp.leftMargin = dp(8);
        tools.addView(stop, stopLp);

        GlassPanel devPanel = new GlassPanel(this);
        devPanel.setPadding(dp(18), dp(14), dp(18), dp(14));
        devPanel.setTintColor(0xFF7A4DFF);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(14);
        devPanel.addView(text("已配对设备（点击连接车机）", 14f, 0xF0FFFFFF, true));
        TextView devHint = text("车机：先系统蓝牙配对，再点设备（走 …caff）。WinPlay/PC：点上方“启动蓝牙等待”，在 WinPlay 里选择这台 OPPO（走 …cafe）；Windows 若连着通话/媒体音频，先在系统蓝牙里关闭音频连接。",
                12f, 0x99FFFFFF, false);
        devHint.setPadding(0, dp(5), 0, dp(6));
        devPanel.addView(devHint);
        deviceList = new LinearLayout(this);
        deviceList.setOrientation(LinearLayout.VERTICAL);
        devPanel.addView(deviceList);
        content.addView(devPanel, dlp);

        GlassPanel endpointPanel = new GlassPanel(this);
        endpointPanel.setPadding(dp(18), dp(14), dp(18), dp(14));
        endpointPanel.setTintColor(0xFF00C6FF);
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        elp.topMargin = dp(14);
        endpointPanel.addView(text("无线端点", 14f, 0xF0FFFFFF, true));
        endpointView = text("等待 iAP2 下发 0x5703 / 0x4301 参数…", 12.5f, 0xA8FFFFFF, false);
        endpointView.setPadding(0, dp(6), 0, 0);
        endpointPanel.addView(endpointView);
        content.addView(endpointPanel, elp);

        GlassPanel logPanel = new GlassPanel(this);
        logPanel.setPadding(dp(18), dp(14), dp(18), dp(14));
        logPanel.setTintColor(0xFF2E8BFF);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.topMargin = dp(14);
        logPanel.addView(text("无线日志", 14f, 0xF0FFFFFF, true));
        logView = new TextView(this);
        logView.setTextColor(0xB8FFFFFF);
        logView.setTextSize(10.5f);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setLineSpacing(dp(2), 1f);
        logView.setPadding(0, dp(8), 0, 0);
        logView.setText("等待蓝牙 iAP2 会话…");
        logPanel.addView(logView);
        content.addView(logPanel, llp);

        scroll.addView(content);
        scroll.post(new Runnable() {
            @Override
            public void run() {
                scroll.scrollTo(0, 0);
            }
        });
        root.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        View bottomVeil = new View(this);
        bottomVeil.setClickable(false);
        bottomVeil.setFocusable(false);
        bottomVeil.setBackground(new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x000A0E18, 0xCC0A0E18, 0xF20A0E18}));
        FrameLayout.LayoutParams veilLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(116));
        veilLp.gravity = Gravity.BOTTOM;
        root.addView(bottomVeil, veilLp);

        LiquidBottomBar bar = new LiquidBottomBar(this);
        bar.setSelectedItem(1);
        bar.setOnItemSelectedListener(index -> {
            if (index == 0) {
                startActivity(new Intent(this, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP |
                                Intent.FLAG_ACTIVITY_SINGLE_TOP));
            } else if (index == 2) {
                startActivity(new Intent(this, CarSystemActivity.class));
            } else if (index == 3) {
                startActivity(new Intent(this, LogActivity.class));
            }
        });
        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(72));
        barLp.gravity = Gravity.BOTTOM;
        barLp.leftMargin = dp(20);
        barLp.rightMargin = dp(20);
        barLp.bottomMargin = dp(18);
        root.addView(bar, barLp);
        return root;
    }

    private void requestBtPermissionsIfNeeded() {
        if (WirelessController.hasPermission(this)) {
            permissionView.setText("蓝牙权限：已授权");
            refreshDevices();
            return;
        }
        permissionView.setText("蓝牙权限：等待授权");
        if (Build.VERSION.SDK_INT >= 31) {
            requestPermissions(new String[]{
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_ADVERTISE
            }, REQ_BT_PERMISSIONS);
        } else {
            requestPermissions(new String[]{
                    Manifest.permission.BLUETOOTH,
                    Manifest.permission.BLUETOOTH_ADMIN
            }, REQ_BT_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_BT_PERMISSIONS) {
            boolean ok = WirelessController.hasPermission(this);
            permissionView.setText(ok ? "蓝牙权限：已授权" : "蓝牙权限：未授权（蓝牙流程不可用）");
            if (ok) refreshDevices();
        }
    }

    private void startWireless() {
        lastError = null;
        if (!WirelessController.hasPermission(this)) {
            requestBtPermissionsIfNeeded();
            return;
        }
        if (!controller.isBluetoothReady()) {
            Toast.makeText(this, "正在请求开启蓝牙", Toast.LENGTH_SHORT).show();
            try {
                startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE),
                        REQ_ENABLE_BT);
            } catch (Throwable t) {
                onLog("无法请求开启蓝牙: " + t);
            }
            return;
        }
        // Keep CPU/Wi-Fi alive through RFCOMM, MFi/iAP2 identification and
        // the wait for 0x4301, while still allowing the phone screen to sleep.
        acquireWirelessLocks();
        controller.startServer();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_ENABLE_BT) {
            permissionView.setText("蓝牙权限：已授权 · 蓝牙状态："
                    + (controller.isBluetoothReady() ? "已开启" : "未开启"));
            if (controller.isBluetoothReady()) controller.startServer();
        }
    }

    private void refreshDevices() {
        if (deviceList == null) return;
        deviceList.removeAllViews();
        if (!WirelessController.hasPermission(this)) {
            deviceList.addView(text("请先授予蓝牙权限", 13f, 0xFFC15E, false));
            return;
        }
        if (!controller.isBluetoothReady()) {
            deviceList.addView(text("蓝牙未开启", 13f, 0xFFFFC15E, false));
            return;
        }
        List<WirelessController.DeviceItem> items = controller.bondedDevices();
        if (items.isEmpty()) {
            deviceList.addView(text("没有已配对设备，请先在系统蓝牙设置中配对车机", 12.5f,
                    0xA8FFFFFF, false));
            return;
        }
        for (WirelessController.DeviceItem item : items) {
            LiquidButton b = new LiquidButton(this);
            b.setGlassStyle(0xFF8B7CFF);
            b.setIconKind(LiquidIcons.LINK);
            b.setLabel(item.name + " · " + item.address);
            b.setTextSizeSp(12f);
            b.setOnClickListener(v -> {
                handler.post(() -> {
                    lastError = null;
                    endpointView.setText("正在连接 " + item.name
                            + "（若这是电脑/WinPlay，请改点上方“启动蓝牙等待”）");
                    controller.connect(item);
                });
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
            lp.topMargin = dp(8);
            deviceList.addView(b, lp);
        }
    }

    @Override
    public void onLog(final String line) {
        handler.post(() -> {
            if (line.contains("失败") || line.contains("缺少") || line.contains("未开启")) {
                lastError = line;
            }
            appendWirelessLog(line);
            if (logBuffer.length() > 12000) {
                logBuffer.delete(0, logBuffer.length() - 8000);
            }
            logBuffer.append(line).append('\n');
            logView.setText(logBuffer.toString());
        });
    }

    private void appendWirelessLog(String line) {
        try {
            java.io.File f = new java.io.File(getFilesDir(), "wireless.log");
            java.io.FileOutputStream fos = new java.io.FileOutputStream(f, true);
            try {
                fos.write((System.currentTimeMillis() + " " + line + "\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } finally {
                fos.close();
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onState(final String state) {
        handler.post(() -> {
            if ("server-listening".equals(state)) {
                stateView.setText("蓝牙等待中");
                detailView.setText("iPhone 角色 iAP2 服务监听中 · 等待 WinPlay/车机连入");
                startButton.setLabel("重新启动蓝牙等待");
            } else if ("connected".equals(state) || "iap2-flow-started".equals(state)) {
                if ("connected".equals(state)) airplayStarted = false;
                stateView.setText("无线 iAP2 已连接");
                detailView.setText("已进入 iAP2 参数协商 · 等待 0x5703 / 0x4301");
                startButton.setLabel("重新启动蓝牙等待");
            } else if ("connecting".equals(state)) {
                stateView.setText("正在连接蓝牙");
                detailView.setText("RFCOMM 建链中…");
            } else if ("idle".equals(state)) {
                if (airplayStarted || wirelessDaemonRunning()) {
                    airplayStarted = true;
                    stateView.setText("无线已连接");
                    detailView.setText("AirPlay 运行中 · 蓝牙控制通道已结束");
                    startButton.setLabel("重新启动蓝牙等待");
                } else if (lastError != null) {
                    stateView.setText("连接失败");
                    detailView.setText(lastError);
                } else {
                    stateView.setText("无线链路未启动");
                    detailView.setText("蓝牙 iAP2 发现阶段：等待启动");
                    startButton.setLabel("启动蓝牙等待");
                }
            }
        });
    }

    @Override
    public void onWifi(final WirelessIap2Session.WifiInfo wifi) {
        handler.post(() -> endpointView.setText("0x5703 热点：SSID=" + wifi.ssid
                + " · 信道=" + wifi.channel + " · 加密=" + wifi.security
                + (wifi.passphrase.isEmpty() ? " · 无密码" : " · 密码已收到")));
    }

    @Override
    public void onEndpoint(final WirelessIap2Session.EndpointInfo endpoint) {
        if (airplayStarted) {
            String nh = endpointHost(endpoint);
            String oh = endpointHost(lastEndpoint);
            if (!nh.isEmpty() && endpoint.port > 0 &&
                    (!nh.equals(oh) || endpoint.port != lastEndpoint.port)) {
                appendWirelessLog("0x4301 endpoint changed " + oh + ":" + lastEndpoint.port
                        + " -> " + nh + ":" + endpoint.port + ", restart AirPlay");
                launchWithEndpoint(endpoint, false);
            } else {
                handler.post(() -> endpointView.setText("0x4301 endpoint active\n"
                        + endpoint.summary()));
            }
            return;
        }
        boolean hasIpv4 = false;
        for (String s : endpoint.ips) {
            if (s != null && s.indexOf('.') > 0 && s.indexOf(':') < 0) {
                hasIpv4 = true;
                break;
            }
        }
        if (!hasIpv4) {
            handler.post(() -> endpointView.setText("0x4301 仅收到 IPv6 端点，等待 IPv4：\n"
                    + endpoint.summary()));
            return;
        }
        lastEndpoint = endpoint;
        acquireWirelessLocks();
        handler.post(() -> endpointView.setText("0x4301 endpoint: " + endpoint.summary()
                + "\nident=" + endpoint.ident
                + "\npublicKey=" + (endpoint.publicKey.length() > 32
                ? endpoint.publicKey.substring(0, 32) + "..." : endpoint.publicKey)));
        launchWithEndpoint(endpoint, false);
    }

    private boolean wirelessDaemonRunning() {
        try {
            java.io.File pidFile = new java.io.File(
                    "/data/local/tmp/carplay/wireless_daemon.pid");
            if (!pidFile.exists()) return false;
            java.io.FileInputStream in = new java.io.FileInputStream(pidFile);
            byte[] buf = new byte[32];
            int n = in.read(buf);
            in.close();
            if (n <= 0) return false;
            String pid = new String(buf, 0, n, "UTF-8").trim();
            if (!pid.isEmpty() && new java.io.File("/proc/" + pid).exists()) return true;
        } catch (Throwable ignored) {
        }
        try {
            Shell.Result r = Shell.root("pidof carplay_usb_daemon 2>/dev/null", 2000);
            return r.code == 0 && r.output != null && !r.output.trim().isEmpty();
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (sourceView != null) {
            sourceView.setText(CastSourceConfig.displayName(CastSourceConfig.load(this)));
        }
        handler.postDelayed(reconnectWatchdog, 1500);
        handler.postDelayed(() -> {
            if (wirelessDaemonRunning()) {
                airplayStarted = true;
                acquireWirelessLocks();
                stateView.setText("无线已连接");
                detailView.setText("AirPlay 运行中 · 蓝牙控制通道已结束");
                startButton.setLabel("重新启动蓝牙等待");
            }
        }, 300);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(reconnectWatchdog);
        releaseWirelessLocks();
        WirelessAirplayLauncher.stop();
        if (controller != null) controller.stop();
        super.onDestroy();
    }
}
