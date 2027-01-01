package com.n.ocarhost;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.io.File;
import java.io.FileInputStream;

/** Foreground service: installs bundled assets and controls the root session. */
public class CarPlayService extends Service {
    public static final String ACTION_START = "com.n.ocarhost.action.START";
    public static final String ACTION_STOP = "com.n.ocarhost.action.STOP";
    public static final String ACTION_WIRELESS_HOLD =
            "com.n.ocarhost.action.WIRELESS_HOLD";
    public static final String ACTION_WIRELESS_RELEASE =
            "com.n.ocarhost.action.WIRELESS_RELEASE";
    private boolean wirelessHold = false;

    private static final String CHANNEL_ID = "carplay_session";
    private static final int NOTIF_ID = 0x0CA7;
    private static final String DIR = AssetInstaller.CARPLAY_DIR;
    private static final String STATE_FILE = DIR + "/apk_session.state";
    private static final String STOP_FILE = DIR + "/apk_stop_request";
    private static final String ERR_FILE = DIR + "/apk_error.txt";
    private static final String PAUSE_AUTO_FILE = DIR + "/auto_connect_paused";
    private static final String ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE";
    private static final String EXTRA_USB_CONNECTED = "connected";

    private static volatile String lastError = "";
    private static volatile String uiState = "idle";
    private static volatile boolean preparing = false;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean requested = false;
    private boolean stopping = false;
    private long startAt = 0;
    private int lastPollState = -1;
    private boolean usbConnected = false;
    private boolean usbSeenRunning = false;
    private boolean usbPowered = false;
    private long runningSince = 0;
    private long usbDisconnectedAt = 0;
    private boolean usbReceiverRegistered = false;
    private PowerManager.WakeLock cpuWakeLock;
    private final Runnable screenOffOverride = new Runnable() {
        @Override
        public void run() {
            // The old workaround broadcast SCREEN_ON to OCar every second while
            // the phone was locked.  With ALWAYS_UNLOCKED displays it is wrong:
            // it kept the phone awake and fought the system lock state.
        }
    };
    private void acquireSessionWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (cpuWakeLock == null) {
                if (pm != null) {
                    cpuWakeLock = pm.newWakeLock(
                            PowerManager.PARTIAL_WAKE_LOCK,
                            "CarPlayWiredSessionCpu");
                    cpuWakeLock.setReferenceCounted(false);
                }
            }
            if (cpuWakeLock != null && !cpuWakeLock.isHeld()) cpuWakeLock.acquire();
        } catch (Throwable ignored) {
        }
    }

    private void releaseSessionWakeLock() {
        try {
            handler.removeCallbacks(screenOffOverride);
            if (cpuWakeLock != null && cpuWakeLock.isHeld()) cpuWakeLock.release();
        } catch (Throwable ignored) {
        }
        try {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    Shell.root("true", 3000);
                }
            }, "carplay-screen-restore").start();
        } catch (Throwable ignored) {
        }
    }
    // Do not let the car's role-switch / USB re-enumeration (brief VBUS and
    // UDC disappearance at session start) look like a physical unplug.
    private static final long RUNNING_SETTLE_MS = 15000L;
    private static final long USB_LOST_MS = 10000L;
    private static final long POWER_UNPLUG_DEBOUNCE_MS = 3000L;
    // The car's custom iPhone USB gadget leaves Android USB_STATE and the
    // battery "plugged" flag false even while CarPlay is connected.  Power
    // based auto-stop therefore killed healthy car sessions at +15 s.
    // Keep physical unplug handling out of the service; Stop button /
    // return-to-car card / daemon exit handle session teardown.
    private static final boolean USB_UNPLUG_AUTOSTOP = false;

    private final Runnable autoStopRunnable = new Runnable() {
        @Override
        public void run() {
            long now = System.currentTimeMillis();
            boolean poweredNow;
            try {
                Intent batt = registerReceiver(null,
                        new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                poweredNow = usbPowered || (batt != null &&
                        batt.getIntExtra("plugged", 0) != 0);
            } catch (Throwable t) {
                poweredNow = usbPowered;
            }
            if (USB_UNPLUG_AUTOSTOP && requested && !stopping &&
                    isRunningState(uiState) &&
                    runningSince > 0 && now - runningSince >= RUNNING_SETTLE_MS &&
                    !usbConnected && !poweredNow) {
                beginAutoStop("USB 已拔出，自动断开连接");
            }
        }
    };

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_POWER_DISCONNECTED.equals(action)) {
                // VBUS removed. Debounce: car USB role-switch can also drop
                // VBUS briefly, so only stop after the session is stable and
                // USB_STATE also reports disconnected.
                usbPowered = false;
                handler.removeCallbacks(autoStopRunnable);
                handler.postDelayed(autoStopRunnable, POWER_UNPLUG_DEBOUNCE_MS);
            } else if (Intent.ACTION_POWER_CONNECTED.equals(action)) {
                usbPowered = true;
                handler.removeCallbacks(autoStopRunnable);
            } else if (ACTION_USB_STATE.equals(action)) {
                boolean conn = intent.getBooleanExtra(EXTRA_USB_CONNECTED, false);
                usbConnected = conn;
                if (conn) {
                    usbDisconnectedAt = 0;
                    handler.removeCallbacks(autoStopRunnable);
                } else if (usbSeenRunning) {
                    if (usbDisconnectedAt == 0) usbDisconnectedAt = System.currentTimeMillis();
                }
            }
        }
    };

    private static boolean isRunningState(String st) {
        return "running".equals(st);
    }

    private final Runnable poller = new Runnable() {
        @Override
        public void run() {
            if (!requested && !stopping) return;
            String st = readState();
            if (st.isEmpty()) st = "idle";
            String err = readText(ERR_FILE);
            if (!err.isEmpty()) lastError = err;
            if (!st.equals(uiState)) {
                uiState = st;
                if (isRunningState(st)) {
                    if (runningSince == 0) runningSince = System.currentTimeMillis();
                } else {
                    runningSince = 0;
                }
                updateNotification(st);
            }
            // Physical unplug fallback: only after we saw USB connected while
            // AirPlay was actually running and after the car-side setup has
            // settled.  This avoids stopping during gadget re-enumeration.
            if (isRunningState(st)) {
                long now = System.currentTimeMillis();
                if (usbConnected) {
                    usbSeenRunning = true;
                    usbDisconnectedAt = 0;
                } else if (USB_UNPLUG_AUTOSTOP && usbSeenRunning &&
                        runningSince > 0 &&
                        now - runningSince >= RUNNING_SETTLE_MS) {
                    if (usbDisconnectedAt == 0) usbDisconnectedAt = now;
                    if (now - usbDisconnectedAt > USB_LOST_MS) {
                        handler.removeCallbacks(autoStopRunnable);
                        beginAutoStop("USB 连接丢失，自动断开连接");
                        return;
                    }
                }
            } else {
                usbSeenRunning = false;
                usbDisconnectedAt = 0;
            }
            if (st.equals("idle") && requested && !stopping && !preparing) {
                long elapsed = System.currentTimeMillis() - startAt;
                if (elapsed > 2500) {
                    requested = false;
                    // Wrapper exited on its own (car disconnected / daemon ended).
                    stopForegroundCompat();
                    stopSelf();
                    return;
                }
            }
            if (st.equals("idle") && stopping) {
                stopping = false;
                requested = false;
                stopForegroundCompat();
                stopSelf();
                return;
            }
            if (requested && !stopping && !preparing && st.equals("idle") &&
                    startAt > 0 && System.currentTimeMillis() - startAt > 12000) {
                lastError = "启动超时，请查看日志";
                requested = false;
                stopForegroundCompat();
                stopSelf();
                return;
            }
            handler.postDelayed(this, 1000);
        }
    };

    public static String readState() {
        if (preparing) return "starting";
        String s = readText(new File(STATE_FILE).getAbsolutePath());
        if (s.equals("starting") || s.equals("running") ||
                s.equals("stopping") || s.equals("idle")) {
            return s;
        }
        return uiState;
    }

    public static String getLastError() {
        return lastError;
    }

    public static String readLogs() {
        return LogReader.collect();
    }

    private static String readText(String path) {
        File f = new File(path);
        if (!f.exists() || !f.canRead()) return "";
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 8192)];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n <= 0) break;
                off += n;
            }
            return new String(buf, 0, off, "UTF-8").trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static void deleteError() {
        try {
            new File(ERR_FILE).delete();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_USB_STATE);
        filter.addAction(Intent.ACTION_POWER_DISCONNECTED);
        filter.addAction(Intent.ACTION_POWER_CONNECTED);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(usbReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(usbReceiver, filter);
            }
            usbReceiverRegistered = true;
        } catch (Throwable ignored) {
            usbReceiverRegistered = false;
        }
        try {
            Intent sticky = registerReceiver(null, new IntentFilter(ACTION_USB_STATE));
            usbConnected = sticky != null
                    && sticky.getBooleanExtra(EXTRA_USB_CONNECTED, false);
            Intent batt = registerReceiver(null,
                    new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            usbPowered = batt != null && batt.getIntExtra("plugged", 0) != 0;
        } catch (Throwable ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        startForeground(NOTIF_ID, buildNotification("CarPlay 准备中"));
        if (ACTION_WIRELESS_HOLD.equals(action)) {
            wirelessHold = true;
            startForeground(NOTIF_ID, buildNotification("无线 CarPlay 会话保持中"));
            return START_STICKY;
        }
        if (ACTION_WIRELESS_RELEASE.equals(action)) {
            wirelessHold = false;
            if (!requested && !stopping) {
                stopForegroundCompat();
                stopSelf();
            }
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(action)) {
            beginStop();
        } else if (ACTION_START.equals(action)) {
            beginStart();
        } else {
            String st = readState();
            if (st.equals("running") || st.equals("starting")) {
                requested = true;
                handler.removeCallbacks(poller);
                handler.post(poller);
            } else {
                stopForegroundCompat();
                stopSelf();
            }
        }
        return START_NOT_STICKY;
    }

    private void beginStart() {
        if (requested || stopping) return;
        requested = true;
        acquireSessionWakeLock();
        handler.removeCallbacks(screenOffOverride);
        handler.postDelayed(screenOffOverride, 1000);
        preparing = true;
        startAt = System.currentTimeMillis();
        lastError = "";
        uiState = "starting";
        handler.removeCallbacks(poller);
        handler.post(poller);
        new Thread(new Runnable() {
            @Override
            public void run() {
                Shell.Result root = Shell.root("id", 20000);
                if (stopping) {
                    preparing = false;
                    return;
                }
                if (root.code != 0 || !root.output.contains("uid=0")) {
                    fail("Root 未授权，请在 KernelSU 超级用户中允许本应用");
                    return;
                }
                try {
                    AssetInstaller.install(CarPlayService.this);
                } catch (Throwable t) {
                    fail("释放运行文件失败: " + t.getMessage());
                    return;
                }
                if (stopping) {
                    preparing = false;
                    return;
                }
                Shell.root("am unfreeze --sticky com.oplus.ocar "
                        + ">/dev/null 2>&1; "
                        + "cmd deviceidle whitelist +com.oplus.ocar "
                        + ">/dev/null 2>&1; "
                        + "cmd deviceidle whitelist +com.n.ocarhost "
                        + ">/dev/null 2>&1; "
                        + "cmd deviceidle whitelist +com.autonavi.minimap "
                        + ">/dev/null 2>&1; "
                        + "cmd appops set com.oplus.ocar "
                        + "RUN_ANY_IN_BACKGROUND allow "
                        + ">/dev/null 2>&1; "
                        + "cmd appops set com.n.ocarhost "
                        + "RUN_ANY_IN_BACKGROUND allow "
                        + ">/dev/null 2>&1");
                Shell.root("rm -f " + STOP_FILE + " " + ERR_FILE + " "
                        + PAUSE_AUTO_FILE
                        + "; printf starting > " + STATE_FILE);
                String cmd = "nohup sh " + DIR + "/apk_session.sh > "
                        + DIR + "/apk_session.out 2>&1 &";
                Shell.Result r = Shell.root(cmd, 15000);
                if (r.code != 0) {
                    fail("启动脚本失败: " + r.output);
                    return;
                }
                preparing = false;
                uiState = "starting";
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        updateNotification("starting");
                    }
                });
            }
        }).start();
    }

    private void beginStop() {
        stopping = true;
        requested = true;
        handler.removeCallbacks(autoStopRunnable);
        handler.removeCallbacks(poller);
        handler.post(poller);
        new Thread(new Runnable() {
            @Override
            public void run() {
                Shell.root("touch " + PAUSE_AUTO_FILE + " " + STOP_FILE, 8000);
            }
        }).start();
    }

    /** USB unplug / lost connection: stop and restore without pausing auto-connect. */
    private void beginAutoStop(String reason) {
        if (stopping) return;
        stopping = true;
        requested = true;
        lastError = reason;
        handler.removeCallbacks(poller);
        handler.post(poller);
        new Thread(new Runnable() {
            @Override
            public void run() {
                Shell.root("touch " + STOP_FILE + "; echo " + reason
                        + " >> " + DIR + "/ocarhost.log", 8000);
            }
        }).start();
    }

    private void fail(final String msg) {
        lastError = msg;
        preparing = false;
        new Thread(new Runnable() {
            @Override
            public void run() {
                // Persist a short error text for later status display.
                String safe = msg.replace("'", "").replace("\n", " ");
                Shell.root("printf '%s' '" + safe + "' > " + ERR_FILE, 5000);
            }
        }).start();
        uiState = "idle";
        requested = false;
        stopping = false;
        handler.post(new Runnable() {
            @Override
            public void run() {
                stopForegroundCompat();
                stopSelf();
            }
        });
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager)
                    getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                        "CarPlay 连接", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("CarPlay 直连会话状态");
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
    }

    private String notificationText(String state) {
        if ("running".equals(state)) return "已连接 · Car+ 投屏中";
        if ("starting".equals(state)) return "正在连接车机…";
        if ("stopping".equals(state)) return "正在断开…";
        return "未连接";
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 1, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, CarPlayService.class).setAction(ACTION_STOP);
        PendingIntent spi = PendingIntent.getService(this, 2, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("CarPlay 直连")
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(pi);
        b.addAction(new Notification.Action.Builder(
                android.R.drawable.ic_media_pause, "停止", spi).build());
        return b.build();
    }

    private void updateNotification(String state) {
        try {
            NotificationManager nm = (NotificationManager)
                    getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIF_ID, buildNotification(notificationText(state)));
            }
        } catch (Throwable ignored) {
        }
    }

    private void stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onDestroy() {
        releaseSessionWakeLock();
        handler.removeCallbacks(autoStopRunnable);
        handler.removeCallbacks(poller);
        if (usbReceiverRegistered) {
            try {
                unregisterReceiver(usbReceiver);
            } catch (Throwable ignored) {
            }
            usbReceiverRegistered = false;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
