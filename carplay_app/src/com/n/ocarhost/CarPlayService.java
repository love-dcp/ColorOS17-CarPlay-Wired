package com.n.ocarhost;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.io.File;
import java.io.FileInputStream;

/** Foreground service: installs bundled assets and controls the root session. */
public class CarPlayService extends Service {
    public static final String ACTION_START = "com.n.ocarhost.action.START";
    public static final String ACTION_STOP = "com.n.ocarhost.action.STOP";

    private static final String CHANNEL_ID = "carplay_session";
    private static final int NOTIF_ID = 0x0CA7;
    private static final String DIR = AssetInstaller.CARPLAY_DIR;
    private static final String STATE_FILE = DIR + "/apk_session.state";
    private static final String STOP_FILE = DIR + "/apk_stop_request";
    private static final String ERR_FILE = DIR + "/apk_error.txt";

    private static volatile String lastError = "";
    private static volatile String uiState = "idle";
    private static volatile boolean preparing = false;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean requested = false;
    private boolean stopping = false;
    private long startAt = 0;
    private int lastPollState = -1;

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
                updateNotification(st);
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
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        startForeground(NOTIF_ID, buildNotification("CarPlay 准备中"));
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
                Shell.root("rm -f " + STOP_FILE + " " + ERR_FILE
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
        handler.removeCallbacks(poller);
        handler.post(poller);
        new Thread(new Runnable() {
            @Override
            public void run() {
                Shell.root("touch " + STOP_FILE, 8000);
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
        handler.removeCallbacks(poller);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
