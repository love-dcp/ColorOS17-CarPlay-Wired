package com.n.ocarhost;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.view.Surface;
import android.view.MotionEvent;

import android.graphics.Color;
import android.graphics.Canvas;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.InputStreamReader;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Root app_process host that reproduces the original OCar CarCast display:
 * a real VirtualDisplay (car resolution/density) backed by a MediaCodec
 * H.264 input surface, with OCar's Cast UI launched inside that display.
 * H.264 Annex-B is written to stdout (consumed by the AirPlay daemon);
 * all diagnostics go to stderr.
 */
public final class OcarCastHost {
    private static final String TAG = "OCARCAST";
    private static final String DISPLAY_FILE =
            "/data/local/tmp/carplay/ocar_cast_display_id";
    private static final String PID_FILE =
            "/data/local/tmp/carplay/ocar_cast.pid";
    private static final String SELF_UI_FLAG =
            "/data/local/tmp/carplay/self_ui_enable";
    private static final String SELF_UI_DIRECT_FLAG =
            "/data/local/tmp/carplay/self_ui_direct";
    private static final String USE_MIRAGE_FLAG =
            "/data/local/tmp/carplay/use_mirage_display";
    private static final String SAVED_ADJ_SECURE =
            "/data/local/tmp/carplay/ocar_saved_adjust_secure";
    private static final String SAVED_ADJ_SYSTEM =
            "/data/local/tmp/carplay/ocar_saved_adjust_system";
    private static final String SAVED_DENSITY =
            "/data/local/tmp/carplay/ocar_saved_density";
    private static final String RESTORE_RESOLUTION_SH =
            "/data/local/tmp/carplay/restore_phone_resolution.sh";
    private static final String BACK_REQUEST_FILE =
            "/data/user/0/com.n.ocarhost/files/back_request";
    private static final String CAST_SOURCE_CONF =
            "/data/local/tmp/carplay/cast_source.conf";
    private static volatile String activeCastSource = "ocar";

    private static OutputStream rawOut;
    private static VirtualDisplay vdisplay;
    private static Object virtualDevice;
    private static VirtualDisplay dummyDisplay;
    private static android.media.ImageReader dummyImageReader;
    private static volatile boolean connectKeepAliveRunning = false;
    private static final String DISABLE_CONNECT_KEEPALIVE_FLAG =
            "/data/local/tmp/carplay/disable_connect_keepalive";
    private static Object vdmCdmProxy;
    private static int vdmCreatedAssocId = -1;
    private static final String VDM_DISABLE_FLAG =
            "/data/local/tmp/carplay/disable_vdm";
    private static final String VDM_ROLE_APP_STREAMING =
            "android.app.role.COMPANION_DEVICE_APP_STREAMING";
    private static final String VDM_DEFAULT_MAC = "02:00:5e:43:50:01";
    private static MediaCodec codec;
    private static volatile View overlayView;
    private static volatile String savedAdjSecure = "2";
    private static volatile String savedAdjSystem = "2";
    private static volatile int castW = 1024;
    private static volatile int castH = 600;
    private static volatile int castDpi = 128;
    private static final String AMAP_STOPPED_FLAG =
            "/data/local/tmp/carplay/ocar_stopped_for_amap";
    private static final String TOUCH_PORT_FILE =
            "/data/local/tmp/carplay/touch.port";
    private static final String SELFUI_TOUCH_PORT_FILE =
            "/data/local/tmp/carplay/selfui_touch.port";
    private static final Object selfUiTouchLock = new Object();
    private static java.net.Socket selfUiTouchSocket;
    private static java.io.OutputStream selfUiTouchOut;
    private static int selfUiTouchPort = -1;
    private static VirtualDisplay selfUiAppDisplay;
    private static volatile int selfUiAppDisplayId = -1;
    private static volatile boolean selfUiEmbeddedActive = false;
    private static volatile boolean selfUiCardActive;
    private static volatile int selfUiCardLeft;
    private static volatile int selfUiCardTop;
    private static volatile int selfUiCardRight;
    private static volatile int selfUiCardBottom;
    private static volatile float selfUiCardScale = 1f;
    private static volatile float selfUiCardTx = 0f;
    private static volatile float selfUiCardTy = 0f;
    private static volatile int selfUiEmbeddedLeft = 0;
    private static volatile int selfUiEmbeddedRight = 0;
    private static volatile DisplayManager activeDisplayManager;
    private static final int DEFAULT_SELFUI_TOUCH_PORT = 47291;
    private static long selfUiTopCheckMs = 0L;
    private static int selfUiTopCheckDisplay = -1;
    private static boolean selfUiTopIsCarUi = false;
    private static boolean selfUiForwardErrorLogged = false;
    private static Object touchInputManager;
    private static Method touchInjectMethod;
    private static Method touchSetDisplayIdMethod;
    private static boolean touchInjectWithDisplay = false;
    private static long touchDownTime = 0;
    private static boolean touchInjectorTried = false;
    private static int touchInjectFailures = 0;
    private static int touchInjectSuccess = 0;
    private static volatile long touchSyncDueMs = 0;
    private static volatile boolean useRootTouchPipe = false;
    private static Process rootTouchProc = null;
    private static java.io.BufferedWriter rootTouchWriter = null;
    private static final Object rootTouchLock = new Object();
    private static boolean rootTouchErrorLogged = false;
    private static volatile boolean displayKeepAliveRunning = false;
    private static volatile Object powerManagerProxy;
    private static volatile java.lang.reflect.Method powerWakeUpWithDisplayId;
    private static volatile java.lang.reflect.Method powerUserActivity;
    private static volatile Object displayWakeLock;
    private static volatile Object cpuWakeLock;

    // Keep the SoC out of suspend while casting without lighting the main
    // screen: a plain (global) PARTIAL_WAKE_LOCK.  ColorOS suspends/throttles
    // background work ~15-20 min after the main screen turns off; the
    // per-display screen-bright lock does not count as "user active", so the
    // encoder/virtual display stalls in bursts.  Holding this lock plus the
    // periodic userActivity kick in startDisplayKeepAlive() keeps the cast
    // pipeline alive like a foreground CarLife session.
    private static void acquireCpuWakeLock(Context ctx) {
        try {
            final Context powerCtx = new android.content.ContextWrapper(ctx) {
                @Override public String getPackageName() {
                    return "com.android.shell";
                }
                @Override public String getOpPackageName() {
                    return "com.android.shell";
                }
            };
            android.os.PowerManager pm = (android.os.PowerManager)
                    powerCtx.getSystemService(Context.POWER_SERVICE);
            java.lang.reflect.Method m = android.os.PowerManager.class
                    .getMethod("newWakeLock", int.class, String.class);
            Object wl = m.invoke(pm, android.os.PowerManager.PARTIAL_WAKE_LOCK,
                    "OcarCast:cpu");
            Class<?> wc = wl.getClass();
            try {
                wc.getMethod("setReferenceCounted", boolean.class)
                        .invoke(wl, false);
            } catch (Throwable ignored) {
            }
            wc.getMethod("acquire").invoke(wl);
            cpuWakeLock = wl;
            log("cpu wake lock acquired");
        } catch (Throwable t) {
            log("cpu wake lock failed: " + t);
        }
    }

    private static void log(String s) {
        try {
            System.err.println(TAG + " " + s);
            System.err.flush();
        } catch (Throwable ignored) {
        }
    }

    private static String resolveCastSource(boolean selfUiFlag) {
        if (selfUiFlag) return "selfui";
        try {
            BufferedReader br = new BufferedReader(
                    new java.io.FileReader(CAST_SOURCE_CONF));
            try {
                String line;
                while ((line = br.readLine()) != null) {
                    String s = line.trim();
                    if (s.startsWith("source=")) {
                        String v = s.substring("source=".length()).trim();
                        if ("ocar".equals(v) || "carwith".equals(v)
                                || "selfui".equals(v)) {
                            return v;
                        }
                    }
                }
            } finally {
                br.close();
            }
        } catch (Throwable ignored) {
        }
        if (!runShOutput("pm path com.oplus.ocar").trim().isEmpty()) {
            return "ocar";
        }
        if (!runShOutput("pm path com.miui.carlink").trim().isEmpty()) {
            return "carwith";
        }
        return "selfui";
    }

    private static int vdFlag(String name, int fallback) {
        try {
            return DisplayManager.class.getField(name).getInt(null);
        } catch (Throwable t) {
            return fallback;
        }
    }

    private static int runRootSh(String cmd) {
        if (android.os.Process.myUid() == 0) {
            return runSh(cmd);
        }
        try {
            ProcessBuilder pb = new ProcessBuilder("/system/bin/su", "0", "-c", cmd);
            pb.redirectErrorStream(true);
            pb.redirectOutput(new File("/dev/null"));
            Process p = pb.start();
            return p.waitFor();
        } catch (Throwable t) {
            log("runRootSh failed: " + cmd + " -> " + t);
            return -1;
        }
    }

    private static int runSh(String cmd) {
        try {
            ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", cmd);
            pb.redirectErrorStream(true);
            pb.redirectOutput(new File("/dev/null"));
            Process p = pb.start();
            return p.waitFor();
        } catch (Throwable t) {
            log("runSh failed: " + cmd + " -> " + t);
            return -1;
        }
    }

    private static void writeText(String path, String value) {
        try {
            FileOutputStream fos = new FileOutputStream(path);
            fos.write(value.getBytes("UTF-8"));
            fos.close();
        } catch (Throwable t) {
            log("write " + path + " failed: " + t);
        }
    }

    private static boolean isAnnexB(byte[] d) {
        return d.length >= 4 && d[0] == 0 && d[1] == 0
                && (d[2] == 1 || (d[2] == 0 && d[3] == 1));
    }

    private static List<byte[]> parseNals(byte[] data) {
        List<byte[]> out = new ArrayList<byte[]>();
        if (data == null || data.length < 4) return out;
        if (isAnnexB(data)) {
            int start = -1;
            int i = 0;
            while (i + 3 < data.length) {
                int sc = 0;
                if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0
                        && data[i + 3] == 1) {
                    sc = 4;
                } else if (data[i] == 0 && data[i + 1] == 0
                        && data[i + 2] == 1) {
                    sc = 3;
                }
                if (sc > 0) {
                    if (start >= 0 && i > start) {
                        out.add(Arrays.copyOfRange(data, start, i));
                    }
                    i += sc;
                    start = i;
                } else {
                    i++;
                }
            }
            if (start >= 0 && start < data.length) {
                out.add(Arrays.copyOfRange(data, start, data.length));
            }
        } else {
            int i = 0;
            while (i + 4 <= data.length) {
                int len = ((data[i] & 0xff) << 24) | ((data[i + 1] & 0xff) << 16)
                        | ((data[i + 2] & 0xff) << 8) | (data[i + 3] & 0xff);
                i += 4;
                if (len <= 0 || i + len > data.length) break;
                out.add(Arrays.copyOfRange(data, i, i + len));
                i += len;
            }
        }
        return out;
    }

    private static int nalType(byte[] n) {
        return (n == null || n.length == 0) ? 0 : (n[0] & 0x1f);
    }

    private static void writeNal(ByteArrayOutputStream out, byte[] nal)
            throws Exception {
        out.write(new byte[]{0, 0, 0, 1});
        out.write(nal);
    }

    private static byte[] byteBufferBytes(ByteBuffer bb) {
        if (bb == null) return null;
        ByteBuffer dup = bb.duplicate();
        byte[] out = new byte[dup.remaining()];
        dup.get(out);
        return out;
    }

    private static boolean allDigits(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static int parseDensityOutput(String out) {
        if (out == null) return -1;
        String[] lines = out.split("\\r?\\n");
        int physical = -1;
        int override = -1;
        for (String line : lines) {
            String s = line.trim();
            if (s.startsWith("Override density:")) {
                String v = s.substring("Override density:".length()).trim();
                if (allDigits(v)) override = Integer.parseInt(v);
            } else if (s.startsWith("Physical density:")) {
                String v = s.substring("Physical density:".length()).trim();
                if (allDigits(v)) physical = Integer.parseInt(v);
            }
        }
        return override > 0 ? override : physical;
    }

    private static void savePhoneDisplayState() {
        String adjSecure = runShOutput(
                "settings get secure oplus_customize_screen_resolution_adjust")
                .trim();
        String adjSystem = runShOutput(
                "settings get system oplus_customize_screen_resolution_adjust")
                .trim();
        if (!allDigits(adjSecure)) adjSecure = "2";
        if (!allDigits(adjSystem)) adjSystem = adjSecure;
        savedAdjSecure = adjSecure;
        savedAdjSystem = adjSystem;
        int density = parseDensityOutput(runShOutput("wm density"));
        if (density <= 0) density = 480;
        writeText(SAVED_ADJ_SECURE, adjSecure);
        writeText(SAVED_ADJ_SYSTEM, adjSystem);
        writeText(SAVED_DENSITY, Integer.toString(density));
        log("saved phone display adjust=" + adjSecure + "/" + adjSystem
                + " density=" + density);
    }

    private static void startAmapExitMonitor(final int displayId) {
        Thread th = new Thread(new Runnable() {
            @Override
            public void run() {
                while (true) {
                    try {
                        Thread.sleep(1000);
                        File flag = new File(AMAP_STOPPED_FLAG);
                        if (!flag.exists()) continue;
                        String pkg = topPackageFromLine(topActivityLine(displayId));
                        if (!pkg.equals("com.autonavi.minimap")
                                && !pkg.startsWith("com.oplus.ocar")) {
                            if (flag.delete()) {
                                log("Amap closed (top=" + pkg
                                        + "); restart OCar");
                                restartOcarLauncher(displayId, castW, castH, castDpi);
                            }
                        }
                    } catch (Throwable t) {
                        log("Amap exit monitor: " + t);
                    }
                }
            }
        });
        th.setDaemon(true);
        th.start();
    }

    private static void startDetachedExitGuard(final int helperPid) {
        String stopPart;
        if ("carwith".equals(activeCastSource)) {
            stopPart = "am force-stop com.miui.carlink; ";
        } else {
            stopPart = "am force-stop com.oplus.ocar; "
                    + "am force-stop com.oplus.linker; "
                    + "sleep 0.4; sh " + RESTORE_RESOLUTION_SH
                    + " >/dev/null 2>&1; ";
        }
        String cmd = "nohup sh -c 'while kill -0 " + helperPid
                + " 2>/dev/null; do sleep 2; done; "
                + stopPart
                + "am stopservice -n com.n.ocarhost/.OverlayService; "
                + "echo \"$(date) helper " + helperPid
                + " exited, restored\" >> "
                + "/data/local/tmp/carplay/resolution_guard.log' "
                + ">/dev/null 2>&1 &";
        runRootSh(cmd);
        log("detached exit guard started for pid=" + helperPid);
    }

    private static void startResolutionGuard() {
        Thread th = new Thread(new Runnable() {
            @Override
            public void run() {
                int[] waits = new int[]{2500, 3000, 5000};
                for (int wait : waits) {
                    try {
                        Thread.sleep(wait);
                        runSh("sh " + RESTORE_RESOLUTION_SH);
                    } catch (Throwable t) {
                        log("resolution guard: " + t);
                    }
                }
                int n = 0;
                while (true) {
                    try {
                        Thread.sleep(4000);
                        n++;
                        String a = runShOutput(
                                "settings get secure oplus_customize_screen_resolution_adjust")
                                .trim();
                        String b = runShOutput(
                                "settings get system oplus_customize_screen_resolution_adjust")
                                .trim();
                        if (!a.equals(savedAdjSecure)
                                || !b.equals(savedAdjSystem)
                                || n % 3 == 0) {
                            runSh("sh " + RESTORE_RESOLUTION_SH);
                        }
                    } catch (Throwable t) {
                        log("resolution guard loop: " + t);
                    }
                }
            }
        });
        th.setDaemon(true);
        th.start();
    }

    private static void startOverlayService(final int displayId) {
        runSh("appops set com.n.ocarhost SYSTEM_ALERT_WINDOW allow");
        runShOutput("am start --user 0 --display " + displayId
                + " -n com.n.ocarhost/.OverlayActivity --ei displayId "
                + displayId);
        try {
            Thread.sleep(700);
        } catch (Throwable ignored) {
        }
        String out = runShOutput("am startservice --user 0 -n "
                + "com.n.ocarhost/.OverlayService --ei displayId " + displayId);
        log("overlay service start: " + out.trim());
        Thread watcher = new Thread(new Runnable() {
            @Override
            public void run() {
                while (true) {
                    try {
                        File f = new File(BACK_REQUEST_FILE);
                        if (f.exists() && f.length() > 0) {
                            if (f.delete()) {
                                log("back overlay clicked");
                                overlayBackAction(displayId);
                            }
                        }
                        Thread.sleep(120);
                    } catch (Throwable t) {
                        log("back watcher: " + t);
                    }
                }
            }
        });
        watcher.setDaemon(true);
        watcher.start();
    }

    private static void startTouchServer(final int displayId) {
        Thread th = new Thread(new Runnable() {
            @Override
            public void run() {
                java.net.ServerSocket ss = null;
                try {
                    ss = new java.net.ServerSocket(0, 8,
                            java.net.InetAddress.getByName("127.0.0.1"));
                    writeText(TOUCH_PORT_FILE, Integer.toString(ss.getLocalPort()));
                    log("touch server port=" + ss.getLocalPort());
                    while (true) {
                        java.net.Socket s = ss.accept();
                        try {
                            s.setTcpNoDelay(true);
                            BufferedReader br = new BufferedReader(
                                    new InputStreamReader(s.getInputStream(),
                                            "UTF-8"));
                            boolean edgeTracking = false;
                            boolean edgeTriggered = false;
                            boolean embeddedGestureActive = false;
                            boolean cardTouchPending = false;
                            boolean cardPanning = false;
                            float cardDownX = 0f;
                            float cardDownY = 0f;
                            float edgeStartX = 0f;
                            float edgeStartY = 0f;
                            long edgeStartMs = 0L;
                            int h = castH > 0 ? castH : 1080;
                            float bottomZone = Math.max(48f, h * 0.08f);
                            float minSwipeUp = Math.max(80f, h * 0.14f);
                            String line;
                            while ((line = br.readLine()) != null) {
                                String[] p = line.trim().split(" +");
                                if (p.length >= 2 && "KEY".equals(p[0])) {
                                    if ("selfui".equals(activeCastSource)) {
                                        forwardSelfUiTouchLine("KEY " + p[1]);
                                    }
                                    continue;
                                }
                                if (p.length < 3) continue;
                                int action;
                                if ("DOWN".equals(p[0])) action = MotionEvent.ACTION_DOWN;
                                else if ("MOVE".equals(p[0])) action = MotionEvent.ACTION_MOVE;
                                else if ("UP".equals(p[0])) action = MotionEvent.ACTION_UP;
                                else if ("CANCEL".equals(p[0])) action = MotionEvent.ACTION_CANCEL;
                                else if ("HOVER".equals(p[0])
                                        && "selfui".equals(activeCastSource))
                                    action = MotionEvent.ACTION_HOVER_MOVE;
                                else continue;
                                float x = Float.parseFloat(p[1]);
                                float y = Float.parseFloat(p[2]);
                                if ("selfui".equals(activeCastSource)) {
                                    if (selfUiEmbeddedActive && selfUiAppDisplayId > 0) {
                                        if (action == MotionEvent.ACTION_DOWN) {
                                            embeddedGestureActive =
                                                    x >= selfUiEmbeddedLeft
                                                            && x <= selfUiEmbeddedRight;
                                        }
                                        if (embeddedGestureActive) {
                                            if (action == MotionEvent.ACTION_DOWN) {
                                                edgeTriggered = false;
                                                if (y >= h - bottomZone) {
                                                    edgeTracking = true;
                                                    edgeStartX = x;
                                                    edgeStartY = y;
                                                    edgeStartMs =
                                                            android.os.SystemClock.uptimeMillis();
                                                } else {
                                                    edgeTracking = false;
                                                }
                                                injectTouchMotion(selfUiAppDisplayId, action,
                                                        x - selfUiEmbeddedLeft, y, p[0]);
                                                continue;
                                            }
                                            if (action == MotionEvent.ACTION_MOVE) {
                                                if (edgeTriggered) {
                                                    continue;
                                                }
                                                if (edgeTracking) {
                                                    float dy = edgeStartY - y;
                                                    float dx = Math.abs(x - edgeStartX);
                                                    long dt = android.os.SystemClock.uptimeMillis()
                                                            - edgeStartMs;
                                                    if (dy >= minSwipeUp
                                                            && dy > dx * 1.3f && dt <= 1200) {
                                                        edgeTriggered = true;
                                                        injectTouchMotion(selfUiAppDisplayId,
                                                                MotionEvent.ACTION_CANCEL,
                                                                x - selfUiEmbeddedLeft, y,
                                                                "CANCEL");
                                                        forwardSelfUiTouchLine("HOME 0 0");
                                                        log("selfui embedded swipe-up -> HOME");
                                                        continue;
                                                    }
                                                }
                                                injectTouchMotion(selfUiAppDisplayId, action,
                                                        x - selfUiEmbeddedLeft, y, p[0]);
                                                continue;
                                            }
                                            if (action == MotionEvent.ACTION_UP
                                                    || action == MotionEvent.ACTION_CANCEL) {
                                                if (edgeTriggered) {
                                                    edgeTracking = false;
                                                    edgeTriggered = false;
                                                    embeddedGestureActive = false;
                                                    continue;
                                                }
                                                if (action == MotionEvent.ACTION_UP
                                                        && edgeTracking) {
                                                    float dy = edgeStartY - y;
                                                    float dx = Math.abs(x - edgeStartX);
                                                    long dt = android.os.SystemClock.uptimeMillis()
                                                            - edgeStartMs;
                                                    if (dy >= minSwipeUp
                                                            && dy > dx * 1.3f && dt <= 1200) {
                                                        injectTouchMotion(
                                                                selfUiAppDisplayId,
                                                                MotionEvent.ACTION_CANCEL,
                                                                x - selfUiEmbeddedLeft, y,
                                                                "CANCEL");
                                                        forwardSelfUiTouchLine("HOME 0 0");
                                                        log("selfui embedded flick-up -> HOME");
                                                        edgeTracking = false;
                                                        edgeTriggered = false;
                                                        embeddedGestureActive = false;
                                                        continue;
                                                    }
                                                }
                                                injectTouchMotion(selfUiAppDisplayId, action,
                                                        x - selfUiEmbeddedLeft, y, p[0]);
                                                edgeTracking = false;
                                                edgeTriggered = false;
                                                embeddedGestureActive = false;
                                                continue;
                                            }
                                            injectTouchMotion(selfUiAppDisplayId, action,
                                                    x - selfUiEmbeddedLeft, y, p[0]);
                                            edgeTracking = false;
                                            edgeTriggered = false;
                                            continue;
                                        }
                                        // Touch landed on the Dock strip.
                                        forwardSelfUiTouchLine(line.trim());
                                        edgeTracking = false;
                                        edgeTriggered = false;
                                        continue;
                                    }
                                    if (!selfUiEmbeddedActive && selfUiCardActive && selfUiAppDisplayId > 0
                                            && action != MotionEvent.ACTION_HOVER_MOVE) {
                                        if (action == MotionEvent.ACTION_DOWN) {
                                            if (x >= selfUiCardLeft && x <= selfUiCardRight
                                                    && y >= selfUiCardTop && y <= selfUiCardBottom) {
                                                cardTouchPending = true;
                                                cardPanning = false;
                                                cardDownX = x;
                                                cardDownY = y;
                                                edgeTracking = false;
                                                edgeTriggered = false;
                                                continue;
                                            }
                                        } else if (cardTouchPending) {
                                            float sc = selfUiCardScale > 0.01f ? selfUiCardScale : 1f;
                                            if (action == MotionEvent.ACTION_MOVE) {
                                                if (!cardPanning) {
                                                    float dist = (float) Math.hypot(x - cardDownX, y - cardDownY);
                                                    if (dist >= 18f) {
                                                        cardPanning = true;
                                                        float mx0 = ((cardDownX - selfUiCardLeft) - selfUiCardTx) / sc;
                                                        float my0 = ((cardDownY - selfUiCardTop) - selfUiCardTy) / sc;
                                                        injectTouchMotion(selfUiAppDisplayId, MotionEvent.ACTION_DOWN,
                                                                mx0, my0, "DOWN");
                                                    }
                                                }
                                                if (cardPanning) {
                                                    float mx = ((x - selfUiCardLeft) - selfUiCardTx) / sc;
                                                    float my = ((y - selfUiCardTop) - selfUiCardTy) / sc;
                                                    injectTouchMotion(selfUiAppDisplayId, MotionEvent.ACTION_MOVE,
                                                            mx, my, "MOVE");
                                                }
                                                edgeTracking = false;
                                                edgeTriggered = false;
                                                continue;
                                            } else if (action == MotionEvent.ACTION_UP
                                                    || action == MotionEvent.ACTION_CANCEL) {
                                                if (cardPanning) {
                                                    float mx = ((x - selfUiCardLeft) - selfUiCardTx) / sc;
                                                    float my = ((y - selfUiCardTop) - selfUiCardTy) / sc;
                                                    injectTouchMotion(selfUiAppDisplayId, action, mx, my, p[0]);
                                                } else if (action == MotionEvent.ACTION_UP) {
                                                    // Clean tap on the live map card -> expand Amap to full embedded mode.
                                                    forwardSelfUiTouchLine("DOWN " + cardDownX + " " + cardDownY);
                                                    forwardSelfUiTouchLine("UP " + x + " " + y);
                                                }
                                                cardTouchPending = false;
                                                cardPanning = false;
                                                edgeTracking = false;
                                                edgeTriggered = false;
                                                continue;
                                            }
                                        }
                                    }
                                    boolean carUiTop = isSelfUiCarUiTop(displayId,
                                            action == MotionEvent.ACTION_DOWN);
                                    if (carUiTop) {
                                        if (action == MotionEvent.ACTION_HOVER_MOVE) {
                                            continue;
                                        }
                                        if (forwardSelfUiTouchLine(line.trim())) {
                                            edgeTracking = false;
                                            edgeTriggered = false;
                                            continue;
                                        }
                                    }
                                }
                                if (action == MotionEvent.ACTION_DOWN) {
                                    edgeTriggered = false;
                                    if (y >= h - bottomZone) {
                                        edgeTracking = true;
                                        edgeStartX = x;
                                        edgeStartY = y;
                                        edgeStartMs = android.os.SystemClock.uptimeMillis();
                                    } else {
                                        edgeTracking = false;
                                    }
                                    injectTouchMotion(displayId, action, x, y, p[0]);
                                    continue;
                                }
                                if (action == MotionEvent.ACTION_MOVE) {
                                    if (edgeTriggered) {
                                        continue;
                                    }
                                    if (edgeTracking) {
                                        float dy = edgeStartY - y;
                                        float dx = Math.abs(x - edgeStartX);
                                        long dt = android.os.SystemClock.uptimeMillis() - edgeStartMs;
                                        if (dy >= minSwipeUp && dy > dx * 1.3f && dt <= 1200) {
                                            edgeTriggered = true;
                                            injectTouchMotion(displayId,
                                                    MotionEvent.ACTION_CANCEL, x, y,
                                                    "CANCEL");
                                            Thread exitTh = new Thread(new Runnable() {
                                                @Override
                                                public void run() {
                                                    exitForegroundAppOnDisplay(displayId);
                                                }
                                            }, "ocar-edge-exit");
                                            exitTh.setDaemon(true);
                                            exitTh.start();
                                            continue;
                                        }
                                    }
                                    injectTouchMotion(displayId, action, x, y, p[0]);
                                    continue;
                                }
                                if (action == MotionEvent.ACTION_UP
                                        || action == MotionEvent.ACTION_CANCEL) {
                                    if (edgeTriggered) {
                                        edgeTracking = false;
                                        edgeTriggered = false;
                                        continue;
                                    }
                                    if (action == MotionEvent.ACTION_UP && edgeTracking) {
                                        float dy = edgeStartY - y;
                                        float dx = Math.abs(x - edgeStartX);
                                        long dt = android.os.SystemClock.uptimeMillis() - edgeStartMs;
                                        edgeTracking = false;
                                        if (dy >= minSwipeUp && dy > dx * 1.3f && dt <= 1200) {
                                            injectTouchMotion(displayId,
                                                    MotionEvent.ACTION_CANCEL, x, y,
                                                    "CANCEL");
                                            Thread exitTh = new Thread(new Runnable() {
                                                @Override
                                                public void run() {
                                                    exitForegroundAppOnDisplay(displayId);
                                                }
                                            }, "ocar-edge-exit");
                                            exitTh.setDaemon(true);
                                            exitTh.start();
                                            continue;
                                        }
                                    } else {
                                        edgeTracking = false;
                                    }
                                    injectTouchMotion(displayId, action, x, y, p[0]);
                                    continue;
                                }
                                injectTouchMotion(displayId, action, x, y, p[0]);
                            }
                        } catch (Throwable t) {
                            log("touch client: " + t);
                        } finally {
                            try { s.close(); } catch (Throwable ignored) {
                            }
                        }
                    }
                } catch (Throwable t) {
                    log("touch server: " + t);
                } finally {
                    try { if (ss != null) ss.close(); } catch (Throwable ignored) {
                    }
                    try { new File(TOUCH_PORT_FILE).delete(); } catch (Throwable ignored) {
                    }
                }
            }
        }, "ocar-touch");
        th.setDaemon(true);
        th.start();
    }

    private static void acquireDisplayWakeLock(Context ctx, int displayId) {
        if (android.os.Process.myUid() != 2000) {
            log("display wake lock skipped: uid=" + android.os.Process.myUid());
            return;
        }
        try {
            final Context powerCtx = android.os.Process.myUid() == 2000
                    ? new android.content.ContextWrapper(ctx) {
                        @Override public String getPackageName() {
                            return "com.android.shell";
                        }
                        @Override public String getOpPackageName() {
                            return "com.android.shell";
                        }
                    } : ctx;
            android.os.PowerManager pm = (android.os.PowerManager)
                    powerCtx.getSystemService(Context.POWER_SERVICE);
            java.lang.reflect.Method m = android.os.PowerManager.class
                    .getMethod("newWakeLock", int.class, String.class, int.class);
            Object wl = m.invoke(pm,
                    android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK,
                    "OcarCast:display:" + displayId, displayId);
            Class<?> wc = wl.getClass();
            try {
                wc.getMethod("setReferenceCounted", boolean.class)
                        .invoke(wl, false);
            } catch (Throwable ignored) {
            }
            wc.getMethod("acquire").invoke(wl);
            displayWakeLock = wl;
            log("display wake lock acquired id=" + displayId);
        } catch (Throwable t) {
            log("display wake lock failed: " + t);
        }
    }

    private static void startDisplayKeepAlive(final int displayId) {
        try {
            android.os.IBinder binder = (android.os.IBinder)
                    Class.forName("android.os.ServiceManager")
                            .getMethod("getService", String.class)
                            .invoke(null, "power");
            Object stub = Class.forName("android.os.IPowerManager$Stub")
                    .getMethod("asInterface", android.os.IBinder.class)
                    .invoke(null, binder);
            Class<?> ip = Class.forName("android.os.IPowerManager");
            powerWakeUpWithDisplayId = ip.getMethod("wakeUpWithDisplayId",
                    long.class, int.class, String.class, String.class, int.class);
            powerUserActivity = ip.getMethod("userActivity",
                    int.class, long.class, int.class, int.class);
            powerManagerProxy = stub;
            displayKeepAliveRunning = true;
            Thread th = new Thread(new Runnable() {
                @Override
                public void run() {
                    boolean logged = false;
                    while (displayKeepAliveRunning) {
                        try {
                            long now = android.os.SystemClock.uptimeMillis();
                            powerUserActivity.invoke(powerManagerProxy,
                                    displayId, now, 0, 0);
                            powerWakeUpWithDisplayId.invoke(powerManagerProxy,
                                    now, 0, "OcarCast", "display keepalive",
                                    displayId);
                            if (!logged) {
                                log("display keepalive ready id=" + displayId);
                                logged = true;
                            }
                        } catch (Throwable t) {
                            if (!logged) {
                                log("display keepalive failed: " + t);
                                logged = true;
                            }
                        }
                        try {
                            Thread.sleep(3000);
                        } catch (InterruptedException ie) {
                            return;
                        }
                    }
                }
            }, "display-keepalive");
            th.setDaemon(true);
            th.start();
        } catch (Throwable t) {
            log("display keepalive init failed: " + t);
        }
    }

    private static int createDummyKeepAliveDisplay(DisplayManager dm) {
        android.media.ImageReader reader = null;
        try {
            final int fPub = vdFlag("VIRTUAL_DISPLAY_FLAG_PUBLIC", 1 << 0);
            final int fPres = vdFlag("VIRTUAL_DISPLAY_FLAG_PRESENTATION", 1 << 1);
            final int fOwnC = vdFlag("VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY", 1 << 3);
            final int fTrust = vdFlag("VIRTUAL_DISPLAY_FLAG_TRUSTED", 1 << 10);
            final int fOwnGroup = vdFlag("VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP", 1 << 11);
            final int fAlwaysUnlocked = vdFlag("VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED", 1 << 12);
            reader = android.media.ImageReader.newInstance(320, 240,
                    PixelFormat.RGBA_8888, 2);
            Surface surface = reader.getSurface();
            VirtualDisplay vd = null;
            final boolean vdmMode = virtualDevice != null;
            if (vdmMode) {
                Object dev = virtualDevice;
                int[] cands = new int[]{
                        fPres | fOwnC | fTrust,
                        fPres | fOwnC | fTrust | fPub
                };
                java.util.concurrent.Executor ex = new java.util.concurrent.Executor() {
                    @Override public void execute(Runnable r) { r.run(); }
                };
                Method createVd = dev.getClass().getMethod("createVirtualDisplay",
                        android.hardware.display.VirtualDisplayConfig.class,
                        java.util.concurrent.Executor.class,
                        VirtualDisplay.Callback.class);
                for (int f : cands) {
                    try {
                        android.hardware.display.VirtualDisplayConfig vcfg =
                                new android.hardware.display.VirtualDisplayConfig.Builder(
                                        "OcarKeepAlive", 320, 240, 160)
                                        .setFlags(f)
                                        .setSurface(surface)
                                        .build();
                        vd = (VirtualDisplay) createVd.invoke(dev, vcfg, ex, null);
                        if (vd != null) break;
                    } catch (Throwable t) {
                        log("connect keepalive vdm create flags=0x"
                                + Integer.toHexString(f) + " failed: "
                                + rootCause(t));
                    }
                }
            } else {
                int legacyFlags = fPres | fOwnC | fTrust | fOwnGroup
                        | fAlwaysUnlocked;
                try {
                    vd = dm.createVirtualDisplay("OcarKeepAlive", 320, 240, 160,
                            surface, legacyFlags);
                } catch (Throwable t) {
                    log("connect keepalive legacy create failed: "
                            + rootCause(t));
                }
                if (vd == null) {
                    vd = dm.createVirtualDisplay("OcarKeepAlive", 320, 240, 160,
                            surface, fPres | fOwnC);
                }
            }
            if (vd == null) {
                log("connect keepalive dummy display create failed mode="
                        + (vdmMode ? "VDM" : "LEGACY"));
                try {
                    reader.close();
                } catch (Throwable ignored) {
                }
                return -1;
            }
            dummyDisplay = vd;
            dummyImageReader = reader;
            int dummyId = vd.getDisplay().getDisplayId();
            log("connect keepalive dummy display id=" + dummyId
                    + " mode=" + (vdmMode ? "VDM" : "LEGACY"));
            return dummyId;
        } catch (Throwable t) {
            log("connect keepalive dummy display failed: " + rootCause(t));
            if (reader != null) {
                try {
                    reader.close();
                } catch (Throwable ignored) {
                }
            }
            return -1;
        }
    }

    private static void startConnectKeepAlive(final DisplayManager dm) {
        if (new File(DISABLE_CONNECT_KEEPALIVE_FLAG).exists()) {
            log("connect keepalive disabled by flag");
            return;
        }
        connectKeepAliveRunning = true;
        Thread th = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(6000);
                } catch (InterruptedException ie) {
                    return;
                }
                if (!connectKeepAliveRunning) return;
                int dummyId = createDummyKeepAliveDisplay(dm);
                if (dummyId <= 0) {
                    log("connect keepalive dummy display failed id=" + dummyId);
                    return;
                }
                int rc = runRootSh("am start --user 0 --display " + dummyId
                        + " --activity-no-animation -n "
                        + "com.oplus.ocar/.connect.ui.ConnectActivity");
                log("connect keepalive initial launch dummyDisplay=" + dummyId
                        + " rc=" + rc);
                int sinceLastPingSec = 0;
                int ping = 0;
                int restores = 0;
                while (connectKeepAliveRunning) {
                    try {
                        for (int i = 0; i < 30 && connectKeepAliveRunning; i++) {
                            Thread.sleep(1000);
                        }
                    } catch (InterruptedException ie) {
                        return;
                    }
                    if (!connectKeepAliveRunning) break;
                    sinceLastPingSec += 30;
                    String dummyTop = topActivityLine(dummyId);
                    if (dummyTop == null || !dummyTop.contains("ConnectActivity")) {
                        rc = runRootSh("am start --user 0 --display " + dummyId
                                + " --activity-no-animation -n "
                                + "com.oplus.ocar/.connect.ui.ConnectActivity");
                        restores++;
                        sinceLastPingSec = 0;
                        log("connect keepalive restored ConnectActivity #" + restores
                                + " dummyDisplay=" + dummyId + " rc=" + rc);
                    } else if (sinceLastPingSec >= 120) {
                        rc = runRootSh("am start --user 0 --display " + dummyId
                                + " --activity-no-animation -n "
                                + "com.n.ocarhost/.OverlayActivity --ez pingOnly true");
                        ping++;
                        sinceLastPingSec = 0;
                        log("connect keepalive ping #" + ping + " dummyDisplay="
                                + dummyId + " rc=" + rc);
                    }
                }
            }
        }, "ocar-connect-keepalive");
        th.setDaemon(true);
        th.start();
    }

    private static boolean sendRootTouch(int displayId, String actionName,
                                         float x, float y) {
        synchronized (rootTouchLock) {
            try {
                if (rootTouchWriter == null || rootTouchProc == null
                        || !rootTouchProc.isAlive()) {
                    ProcessBuilder pb = new ProcessBuilder(
                            "/system/bin/su", "0", "-c",
                            "CLASSPATH=/data/local/tmp/carplay/ocarhost.dex "
                                    + "/system/bin/app_process /system/bin "
                                    + "com.n.ocarhost.TouchInjectHost "
                                    + displayId);
                    pb.redirectError(ProcessBuilder.Redirect.INHERIT);
                    pb.redirectOutput(new File("/dev/null"));
                    rootTouchProc = pb.start();
                    rootTouchWriter = new java.io.BufferedWriter(
                            new java.io.OutputStreamWriter(
                                    rootTouchProc.getOutputStream(), "UTF-8"));
                    rootTouchErrorLogged = false;
                    log("root touch host started for display=" + displayId);
                }
                rootTouchWriter.write(actionName + " " + x + " " + y + "\n");
                rootTouchWriter.flush();
                return true;
            } catch (Throwable t) {
                if (!rootTouchErrorLogged) {
                    rootTouchErrorLogged = true;
                    log("root touch host failed: " + t);
                }
                try {
                    if (rootTouchWriter != null) rootTouchWriter.close();
                } catch (Throwable ignored) {
                }
                try {
                    if (rootTouchProc != null) rootTouchProc.destroy();
                } catch (Throwable ignored) {
                }
                rootTouchWriter = null;
                rootTouchProc = null;
                return false;
            }
        }
    }

    private static void injectTouchMotion(int displayId, int action,
                                          float x, float y, String actionName) {
        boolean ok = false;
        if (action == MotionEvent.ACTION_UP) {
            touchSyncDueMs = android.os.SystemClock.uptimeMillis() + 260;
        }
        if (useRootTouchPipe) {
            if (sendRootTouch(displayId, actionName, x, y)) return;
        }
        try {
            synchronized (OcarCastHost.class) {
                if (!touchInjectorTried) {
                    touchInjectorTried = true;
                    try {
                        // Android 14+/16: InputManager.getInstance()
                        // was removed; InputManagerGlobal is the actual
                        // singleton and exposes
                        // injectInputEvent(InputEvent, mode, displayId).
                        Class<?> im = Class.forName(
                                "android.hardware.input.InputManagerGlobal");
                        Method gi = im.getMethod("getInstance");
                        touchInputManager = gi.invoke(null);
                        // Always set the event's own displayId too: some
                        // ColorOS builds' 3-arg inject path reads the event
                        // displayId rather than (or in addition to) the arg.
                        touchSetDisplayIdMethod = MotionEvent.class
                                .getMethod("setDisplayId", int.class);
                        try {
                            // Always use the two-argument overload.  The
                            // hidden three-argument overload is
                            // injectInputEvent(InputEvent, mode, targetUid),
                            // NOT displayId.  Passing displayId as targetUid
                            // drops every touch.
                            touchInjectMethod = im.getMethod("injectInputEvent",
                                    android.view.InputEvent.class, int.class);
                            touchInjectWithDisplay = false;
                        } catch (NoSuchMethodException nsme) {
                            log("two-arg injectInputEvent missing: " + nsme);
                        }
                        log("touch injector ready=" + (touchInputManager != null));
                    } catch (Throwable t) {
                        log("touch injector init failed: " + t);
                    }
                }
            }
            if (touchInputManager != null && touchInjectMethod != null &&
                    touchSetDisplayIdMethod != null) {
                long now = android.os.SystemClock.uptimeMillis();
                synchronized (OcarCastHost.class) {
                    if (action == MotionEvent.ACTION_DOWN ||
                            action == MotionEvent.ACTION_CANCEL ||
                            touchDownTime == 0) {
                        touchDownTime = now;
                    }
                }
                MotionEvent.PointerProperties[] props =
                        new MotionEvent.PointerProperties[]{
                                new MotionEvent.PointerProperties()
                        };
                props[0].id = 0;
                props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
                MotionEvent.PointerCoords[] coords =
                        new MotionEvent.PointerCoords[]{
                                new MotionEvent.PointerCoords()
                        };
                coords[0].x = x;
                coords[0].y = y;
                coords[0].pressure =
                        (action == MotionEvent.ACTION_UP ||
                                action == MotionEvent.ACTION_CANCEL)
                                ? 0.0f : 1.0f;
                coords[0].size = 1.0f;
                coords[0].touchMajor = 40.0f;
                coords[0].touchMinor = 40.0f;
                coords[0].toolMajor = 40.0f;
                coords[0].toolMinor = 40.0f;
                MotionEvent ev = MotionEvent.obtain(touchDownTime, now, action,
                        1, props, coords, 0, 0, 1.0f, 1.0f, 0, 0,
                        android.view.InputDevice.SOURCE_TOUCHSCREEN, 0);
                try {
                    // InputDispatcher drops SOURCE_UNKNOWN events even when
                    // injectInputEvent returns true; mark them as a real
                    // touchscreen before injecting into the virtual display.
                    ev.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
                    touchSetDisplayIdMethod.invoke(ev, displayId);
                    Object r;
                    if (touchInjectWithDisplay) {
                        r = touchInjectMethod.invoke(touchInputManager, ev,
                                0, displayId);
                    } else {
                        r = touchInjectMethod.invoke(touchInputManager, ev, 0);
                    }
                    ok = Boolean.TRUE.equals(r);
                    if (ok && touchInjectSuccess++ < 5) {
                        log("touch inject ok action=" + actionName
                                + " display=" + displayId + " x=" + x + " y=" + y);
                    }
                } finally {
                    ev.recycle();
                }
            }
        } catch (Throwable t) {
            if (touchInjectFailures++ < 5) log("touch inject failed: " + t);
            try {
                Throwable rc = rootCause(t);
                boolean blocked = rc instanceof SecurityException
                        || (t instanceof java.lang.reflect.InvocationTargetException
                                && rc instanceof SecurityException);
                String detail = String.valueOf(t) + " "
                        + String.valueOf(rc) + " "
                        + String.valueOf(rc.getMessage());
                if (detail.contains("SecurityException")
                        || detail.contains("INJECT_EVENTS")) {
                    blocked = true;
                }
                if (blocked) {
                    useRootTouchPipe = true;
                    log("switching to root TouchInjectHost due to "
                            + rootCause(t));
                    if (sendRootTouch(displayId, actionName, x, y)) return;
                }
            } catch (Throwable ignored) {
            }
        }
        if (!ok) {
            if (touchInjectFailures++ < 5) {
                log("touch inject fallback action=" + actionName +
                        " x=" + x + " y=" + y);
            }
            runSh("input -d " + displayId + " motionevent " + actionName +
                    " " + Math.round(x) + " " + Math.round(y));
        }
    }

    private static void cleanupVdm() {
        try {
            Object vd = virtualDevice;
            virtualDevice = null;
            if (vd != null) {
                vd.getClass().getMethod("close").invoke(vd);
                log("vdm virtual device closed");
            }
        } catch (Throwable t) {
            log("vdm close failed: " + rootCause(t));
        }
        try {
            int aid = vdmCreatedAssocId;
            vdmCreatedAssocId = -1;
            if (aid > 0 && vdmCdmProxy != null) {
                try {
                    vdmCdmProxy.getClass().getMethod("disassociate", int.class)
                            .invoke(vdmCdmProxy, aid);
                    log("vdm disassociated id=" + aid);
                } catch (Throwable t) {
                    log("vdm disassociate failed id=" + aid + ": " + rootCause(t));
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static Throwable rootCause(Throwable t) {
        Throwable c = t;
        while (c != null && c.getCause() != null
                && c instanceof java.lang.reflect.InvocationTargetException) {
            c = c.getCause();
        }
        return c == null ? t : c;
    }

    private static Context createShellAttrContext(Context base) throws Exception {
        final String pkg = "com.android.shell";
        Context pkgCtx = base;
        try {
            pkgCtx = base.createPackageContext(pkg, 0);
        } catch (Throwable t) {
            log("createPackageContext(shell) failed: " + rootCause(t));
        }
        final android.content.AttributionSource attr =
                new android.content.AttributionSource.Builder(
                        android.os.Process.myUid())
                        .setPackageName(pkg)
                        .build();
        return new android.content.ContextWrapper(pkgCtx) {
            @Override public String getPackageName() { return pkg; }
            @Override public String getOpPackageName() { return pkg; }
            @Override public android.content.AttributionSource getAttributionSource() {
                return attr;
            }
            @Override public Context getApplicationContext() { return this; }
            @Override public android.content.pm.ApplicationInfo getApplicationInfo() {
                try {
                    return getPackageManager().getApplicationInfo(pkg, 0);
                } catch (Throwable t) {
                    return super.getApplicationInfo();
                }
            }
        };
    }

    private static int readDisplayGroupId(android.view.Display d) {
        if (d == null) return -1;
        try {
            Class<?> infoCls = Class.forName("android.view.DisplayInfo");
            Object info = infoCls.getDeclaredConstructor().newInstance();
            android.view.Display.class.getMethod("getDisplayInfo", infoCls)
                    .invoke(d, info);
            return infoCls.getField("displayGroupId").getInt(info);
        } catch (Throwable t) {
            log("readDisplayGroupId failed: " + rootCause(t));
            return -1;
        }
    }

    private static void applyDisplayImePolicyLocal(int displayId) {
        try {
            int localPolicy = 0;
            try {
                localPolicy = WindowManager.class
                        .getField("DISPLAY_IME_POLICY_LOCAL").getInt(null);
            } catch (Throwable ignored) {
            }
            android.os.IBinder wb = (android.os.IBinder)
                    Class.forName("android.os.ServiceManager")
                            .getMethod("getService", String.class)
                            .invoke(null, "window");
            Object iwm = Class.forName("android.view.IWindowManager$Stub")
                    .getMethod("asInterface", android.os.IBinder.class)
                    .invoke(null, wb);
            iwm.getClass().getMethod("setDisplayImePolicy", int.class, int.class)
                    .invoke(iwm, displayId, localPolicy);
            log("ime policy LOCAL=" + localPolicy + " set on display=" + displayId);
        } catch (Throwable t) {
            log("ime policy set failed on display=" + displayId + ": " + rootCause(t));
        }
    }

    private static int findShellAppStreamingAssoc(Object cdm, String mac) {
        String wantMac = mac.toLowerCase();
        try {
            Method getA = cdm.getClass().getMethod("getAssociations",
                    String.class, int.class);
            @SuppressWarnings("unchecked")
            List<Object> list = (List<Object>) getA.invoke(cdm,
                    "com.android.shell", 0);
            if (list != null) {
                int bestId = -1;
                for (Object a : list) {
                    String profile = null;
                    try {
                        Object p = a.getClass().getMethod("getDeviceProfile").invoke(a);
                        profile = p == null ? null : p.toString();
                    } catch (Throwable ignored) {
                    }
                    if (!VDM_ROLE_APP_STREAMING.equals(profile)) continue;
                    String addr = null;
                    try {
                        Object m = a.getClass().getMethod("getDeviceMacAddress").invoke(a);
                        addr = m == null ? null : m.toString().toLowerCase();
                    } catch (Throwable ignored) {
                    }
                    if (wantMac.equals(addr)) {
                        int id = ((Integer) a.getClass().getMethod("getId").invoke(a))
                                .intValue();
                        if (id > bestId) bestId = id;
                    }
                }
                if (bestId > 0) return bestId;
            }
        } catch (Throwable t) {
            log("vdm getAssociations failed: " + rootCause(t));
        }
        String out = runShOutput("cmd companiondevice list 0");
        java.util.regex.Matcher mm = java.util.regex.Pattern
                .compile("mId=(\\d+)[^\\n]*mPackageName='com\\.android\\.shell'[^\\n]*mDeviceMacAddress="
                        + java.util.regex.Pattern.quote(wantMac)
                        + "[^\\n]*mDeviceProfile='"
                        + java.util.regex.Pattern.quote(VDM_ROLE_APP_STREAMING) + "'")
                .matcher(out);
        int bestId = -1;
        while (mm.find()) {
            try {
                int id = Integer.parseInt(mm.group(1));
                if (id > bestId) bestId = id;
            } catch (Throwable ignored) {
            }
        }
        return bestId;
    }

    private static int resolveVdmLockStateConstant(Class<?> paramsCls) {
        String[] names = new String[]{
                "LOCK_STATE_UNLOCKED", "LOCK_STATE_ALWAYS_UNLOCKED", "UNLOCKED"
        };
        for (String name : names) {
            try {
                java.lang.reflect.Field f = paramsCls.getField(name);
                int v = f.getInt(null);
                log("vdm lock state " + name + "=" + v);
                return v;
            } catch (Throwable ignored) {
            }
        }
        log("vdm lock state fallback=1");
        return 1;
    }

    private static VirtualDisplay createVdmVirtualDisplay(Context baseCtx,
                                                          int w, int h, int dpi,
                                                          int frameRate,
                                                          Surface surface) {
        if (android.os.Build.VERSION.SDK_INT < 34) {
            log("vdm skipped: sdk=" + android.os.Build.VERSION.SDK_INT);
            return null;
        }
        if (android.os.Process.myUid() != 2000) {
            log("vdm skipped: uid=" + android.os.Process.myUid());
            return null;
        }
        if (new File(VDM_DISABLE_FLAG).exists()) {
            log("vdm skipped: disabled by flag");
            return null;
        }
        Object createdDevice = null;
        int createdAssoc = -1;
        Object cdm = null;
        try {
            Context attrCtx = createShellAttrContext(baseCtx);
            android.os.IBinder cb = (android.os.IBinder)
                    Class.forName("android.os.ServiceManager")
                            .getMethod("getService", String.class)
                            .invoke(null, "companiondevice");
            cdm = Class.forName("android.companion.ICompanionDeviceManager$Stub")
                    .getMethod("asInterface", android.os.IBinder.class)
                    .invoke(null, cb);
            vdmCdmProxy = cdm;

            String mac = VDM_DEFAULT_MAC;
            int assocId = findShellAppStreamingAssoc(cdm, mac);
            if (assocId <= 0) {
                // ColorOS 17's flag-form --mac-address parser is broken; use
                // positional form: associate <user> <pkg> <mac> <profile> <selfManaged>
                String out = runShOutput("cmd companiondevice associate 0 com.android.shell "
                        + mac + " " + VDM_ROLE_APP_STREAMING + " true");
                if (!out.trim().isEmpty()) log("vdm assoc cmd: " + out.trim());
                for (int i = 0; i < 20 && assocId <= 0; i++) {
                    Thread.sleep(120);
                    assocId = findShellAppStreamingAssoc(cdm, mac);
                }
                if (assocId > 0) createdAssoc = assocId;
            }
            if (assocId <= 0) {
                log("vdm skipped: no CDM association created");
                return null;
            }
            log("vdm using assocId=" + assocId + " mac=" + mac
                    + (createdAssoc > 0 ? " (created)" : " (reused)"));

            android.os.IBinder vb = (android.os.IBinder)
                    Class.forName("android.os.ServiceManager")
                            .getMethod("getService", String.class)
                            .invoke(null, "virtualdevice");
            Object ivdm = Class.forName("android.companion.virtual.IVirtualDeviceManager$Stub")
                    .getMethod("asInterface", android.os.IBinder.class)
                    .invoke(null, vb);
            Class<?> vdmCls = Class.forName("android.companion.virtual.VirtualDeviceManager");
            java.lang.reflect.Constructor<?> ctor = vdmCls.getDeclaredConstructor(
                    Class.forName("android.companion.virtual.IVirtualDeviceManager"),
                    Context.class);
            ctor.setAccessible(true);
            Object vdm = ctor.newInstance(ivdm, attrCtx);

            Class<?> paramsCls = Class.forName("android.companion.virtual.VirtualDeviceParams");
            Class<?> builderCls = Class.forName("android.companion.virtual.VirtualDeviceParams$Builder");
            Object builder = builderCls.getConstructor().newInstance();
            int lockState = resolveVdmLockStateConstant(paramsCls);
            builderCls.getMethod("setLockState", int.class).invoke(builder, lockState);
            Object params = builderCls.getMethod("build").invoke(builder);

            createdDevice = vdmCls.getMethod("createVirtualDevice", int.class, paramsCls)
                    .invoke(vdm, assocId, params);
            if (createdDevice == null) {
                log("vdm createVirtualDevice returned null");
                if (createdAssoc > 0) {
                    vdmCreatedAssocId = createdAssoc;
                    cleanupVdm();
                }
                return null;
            }

            final int fPub = vdFlag("VIRTUAL_DISPLAY_FLAG_PUBLIC", 1 << 0);
            final int fPres = vdFlag("VIRTUAL_DISPLAY_FLAG_PRESENTATION", 1 << 1);
            final int fOwnC = vdFlag("VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY", 1 << 3);
            final int fTouch = vdFlag("VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH", 1 << 6);
            final int fTrust = vdFlag("VIRTUAL_DISPLAY_FLAG_TRUSTED", 1 << 10);
            int[] cands = "selfui".equals(activeCastSource)
                    ? new int[]{
                            fOwnC | fTouch | fTrust,
                            fPub | fOwnC | fTouch | fTrust,
                            fPres | fOwnC | fTouch | fTrust
                    }
                    : new int[]{
                            fPub | fPres | fOwnC | fTouch | fTrust,
                            fPres | fOwnC | fTouch | fTrust
                    };
            java.util.concurrent.Executor ex = new java.util.concurrent.Executor() {
                @Override public void execute(Runnable r) { r.run(); }
            };
            Method createVd = createdDevice.getClass().getMethod("createVirtualDisplay",
                    android.hardware.display.VirtualDisplayConfig.class,
                    java.util.concurrent.Executor.class,
                    VirtualDisplay.Callback.class);
            boolean refreshRateLogged = false;
            for (int f : cands) {
                try {
                    android.hardware.display.VirtualDisplayConfig.Builder vcfgBuilder = new android.hardware.display.VirtualDisplayConfig.Builder("OcarCast", w, h, dpi).setFlags(f).setSurface(surface);
                    if (frameRate > 0) {
                        try {
                            vcfgBuilder.getClass()
                                    .getMethod("setRequestedRefreshRate", float.class)
                                    .invoke(vcfgBuilder, (float) frameRate);
                            if (!refreshRateLogged) {
                                log("vdm requestedRefreshRate=" + frameRate);
                                refreshRateLogged = true;
                            }
                        } catch (Throwable t) {
                            if (!refreshRateLogged) {
                                log("vdm requestedRefreshRate skipped: "
                                        + rootCause(t));
                                refreshRateLogged = true;
                            }
                        }
                    }
                    android.hardware.display.VirtualDisplayConfig vcfg =
                            vcfgBuilder.build();
                    VirtualDisplay vd = (VirtualDisplay) createVd.invoke(
                            createdDevice, vcfg, ex, null);
                    if (vd != null) {
                        virtualDevice = createdDevice;
                        vdmCreatedAssocId = createdAssoc;
                        int gid = readDisplayGroupId(vd.getDisplay());
                        log("vdm virtual display created id="
                                + vd.getDisplay().getDisplayId()
                                + " displayGroupId=" + gid
                                + " reqFlags=0x" + Integer.toHexString(f)
                                + " actualFlags=0x"
                                + Integer.toHexString(vd.getDisplay().getFlags()));
                        return vd;
                    }
                } catch (Throwable t) {
                    log("vdm createVirtualDisplay flags=0x"
                            + Integer.toHexString(f) + " failed: " + rootCause(t));
                }
            }
            log("vdm all flag candidates failed -> fallback legacy");
            virtualDevice = createdDevice;
            vdmCreatedAssocId = createdAssoc;
            cleanupVdm();
            return null;
        } catch (Throwable t) {
            log("vdm init failed -> fallback legacy: " + rootCause(t));
            if (createdDevice != null) virtualDevice = createdDevice;
            if (createdAssoc > 0) vdmCreatedAssocId = createdAssoc;
            cleanupVdm();
            return null;
        }
    }

    private static void cleanup() {
        connectKeepAliveRunning = false;
        synchronized (rootTouchLock) {
            try {
                if (rootTouchWriter != null) rootTouchWriter.close();
            } catch (Throwable ignored) {
            }
            try {
                if (rootTouchProc != null) rootTouchProc.destroy();
            } catch (Throwable ignored) {
            }
            rootTouchWriter = null;
            rootTouchProc = null;
        }
        try {
            runSh("am stopservice -n com.n.ocarhost/.OverlayService");
        } catch (Throwable ignored) {
        }
        try {
            if ("carwith".equals(activeCastSource)) {
                runRootSh("am force-stop com.miui.carlink");
            }
        } catch (Throwable ignored) {
        }
        try {
            Object wl = displayWakeLock;
            if (wl != null) {
                wl.getClass().getMethod("release").invoke(wl);
                displayWakeLock = null;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (codec != null) {
                codec.stop();
                codec.release();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (vdisplay != null) vdisplay.release();
        } catch (Throwable ignored) {
        }
        try {
            if (dummyDisplay != null) {
                dummyDisplay.release();
                dummyDisplay = null;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (dummyImageReader != null) {
                dummyImageReader.close();
                dummyImageReader = null;
            }
        } catch (Throwable ignored) {
        }
        releaseSelfUiAppDisplay();
        cleanupVdm();
        try {
            new File(DISPLAY_FILE).delete();
            new File(PID_FILE).delete();
            new File(TOUCH_PORT_FILE).delete();
        } catch (Throwable ignored) {
        }
    }

    private static String runShOutput(String cmd) {
        try {
            ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            BufferedReader br = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(line);
            }
            br.close();
            p.waitFor();
            return sb.toString();
        } catch (Throwable t) {
            log("runShOutput failed: " + t);
            return "";
        }
    }

    private static String topActivityLine(int displayId) {
        return runShOutput("dumpsys activity activities | awk '/^Display #"
                + displayId
                + " /{f=1;next} /^Display #/{if(f)exit} f && /topResumedActivity/{print;exit}'");
    }

    private static boolean isSelfUiCarUiTop(int displayId) {
        return isSelfUiCarUiTop(displayId, false);
    }

    private static boolean isSelfUiCarUiTop(int displayId, boolean force) {
        long now = android.os.SystemClock.uptimeMillis();
        if (force || displayId != selfUiTopCheckDisplay
                || now - selfUiTopCheckMs >= 500L) {
            selfUiTopCheckDisplay = displayId;
            selfUiTopCheckMs = now;
            String line = topActivityLine(displayId);
            selfUiTopIsCarUi = line != null
                    && (line.contains("com.n.ocarhost/.CarUiActivity")
                    || line.contains("com.n.ocarhost/com.n.ocarhost.CarUiActivity"));
        }
        return selfUiTopIsCarUi;
    }

    private static void closeSelfUiTouch() {
        try {
            if (selfUiTouchOut != null) selfUiTouchOut.close();
        } catch (Throwable ignored) {
        }
        try {
            if (selfUiTouchSocket != null) selfUiTouchSocket.close();
        } catch (Throwable ignored) {
        }
        selfUiTouchOut = null;
        selfUiTouchSocket = null;
        selfUiTouchPort = -1;
    }

    private static void startSelfUiTouchStateReader(final java.net.Socket sock) {
        Thread th = new Thread(new Runnable() {
            @Override
            public void run() {
                BufferedReader r = null;
                try {
                    r = new BufferedReader(new InputStreamReader(
                            sock.getInputStream(), "UTF-8"));
                    String line;
                    while ((line = r.readLine()) != null) {
                        String trimmed = line.trim();
                        if (trimmed.length() == 0) continue;
                        String[] p = trimmed.split(" +");
                        try {
                            if (p.length >= 4 && "APP".equals(p[0])) {
                                boolean active = "1".equals(p[1]);
                                int left = Integer.parseInt(p[2]);
                                int right = Integer.parseInt(p[3]);
                                boolean changed = active != selfUiEmbeddedActive
                                        || left != selfUiEmbeddedLeft
                                        || right != selfUiEmbeddedRight;
                                selfUiEmbeddedActive = active;
                                selfUiEmbeddedLeft = left;
                                selfUiEmbeddedRight = right;
                                if (changed) {
                                    log("selfui app state active=" + active
                                            + " left=" + left + " right=" + right);
                                }
                            } else if (p.length >= 9 && "CARD".equals(p[0])) {
                                boolean active = "1".equals(p[1]);
                                int left = Integer.parseInt(p[2]);
                                int top = Integer.parseInt(p[3]);
                                int right = Integer.parseInt(p[4]);
                                int bottom = Integer.parseInt(p[5]);
                                float scale = Float.parseFloat(p[6]);
                                float tx = Float.parseFloat(p[7]);
                                float ty = Float.parseFloat(p[8]);
                                boolean changed = active != selfUiCardActive
                                        || left != selfUiCardLeft
                                        || top != selfUiCardTop
                                        || right != selfUiCardRight
                                        || bottom != selfUiCardBottom
                                        || scale != selfUiCardScale
                                        || tx != selfUiCardTx
                                        || ty != selfUiCardTy;
                                selfUiCardActive = active;
                                selfUiCardLeft = left;
                                selfUiCardTop = top;
                                selfUiCardRight = right;
                                selfUiCardBottom = bottom;
                                selfUiCardScale = scale;
                                selfUiCardTx = tx;
                                selfUiCardTy = ty;
                                if (changed) {
                                    log("selfui card state active=" + active
                                            + " [" + left + "," + top + "-" + right + "," + bottom
                                            + "] scale=" + scale);
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                } catch (Throwable t) {
                    if (selfUiTouchSocket == sock) {
                        log("selfui app state reader: " + t);
                    }
                } finally {
                    if (selfUiTouchSocket == sock) {
                        selfUiEmbeddedActive = false;
                        selfUiCardActive = false;
                    }
                    if (r != null) {
                        try {
                            r.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        }, "selfui-app-state");
        th.setDaemon(true);
        th.start();
    }

    private static boolean connectSelfUiTouch() {
        try {
            int port = DEFAULT_SELFUI_TOUCH_PORT;
            try {
                File f = new File(SELFUI_TOUCH_PORT_FILE);
                if (f.exists()) {
                    java.io.FileInputStream fis = new java.io.FileInputStream(f);
                    byte[] buf = new byte[32];
                    int n = fis.read(buf);
                    fis.close();
                    if (n > 0) {
                        String s = new String(buf, 0, n, "UTF-8").trim();
                        int p = Integer.parseInt(s);
                        if (p > 0 && p <= 65535) port = p;
                    }
                }
            } catch (Throwable ignored) {
            }
            closeSelfUiTouch();
            java.net.Socket sock = new java.net.Socket();
            sock.connect(new java.net.InetSocketAddress("127.0.0.1", port), 300);
            sock.setTcpNoDelay(true);
            selfUiTouchSocket = sock;
            selfUiTouchOut = sock.getOutputStream();
            selfUiTouchPort = port;
            startSelfUiTouchStateReader(sock);
            final VirtualDisplay appVd = selfUiAppDisplay;
            final int appDid = selfUiAppDisplayId;
            if (appVd != null && appDid > 0) {
                Thread rebind = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            Bundle b = callSurfaceProviderExternal(
                                    "com.n.ocarhost.surface", "getAppSurface", null);
                            if (b != null && b.getBoolean("valid", false)) {
                                Surface s = (Surface) b.getParcelable("surface");
                                if (s != null && s.isValid()) {
                                    appVd.setSurface(s);
                                }
                            }
                            Bundle in = new Bundle();
                            in.putInt("displayId", appDid);
                            callSurfaceProviderExternal(
                                    "com.n.ocarhost.surface", "setAppDisplayId", in);
                            log("selfui app display rebound id=" + appDid);
                        } catch (Throwable t) {
                            log("selfui app display rebind failed: " + t);
                        }
                    }
                }, "selfui-app-rebind");
                rebind.setDaemon(true);
                rebind.start();
            }
            log("selfui touch forward connected port=" + port);
            return true;
        } catch (Throwable t) {
            if (!selfUiForwardErrorLogged) {
                selfUiForwardErrorLogged = true;
                log("selfui touch connect failed: " + t);
            }
            closeSelfUiTouch();
            return false;
        }
    }

    private static boolean tryForwardSelfUiTouch(int displayId, String rawLine) {
        if (!isSelfUiCarUiTop(displayId)) return false;
        return forwardSelfUiTouchLine(rawLine);
    }

    private static boolean forwardSelfUiTouchLine(String rawLine) {
        synchronized (selfUiTouchLock) {
            try {
                if (selfUiTouchOut == null || selfUiTouchSocket == null
                        || selfUiTouchSocket.isClosed()
                        || !selfUiTouchSocket.isConnected()) {
                    if (!connectSelfUiTouch()) return false;
                }
                selfUiTouchOut.write((rawLine + "\n").getBytes("UTF-8"));
                selfUiTouchOut.flush();
                return true;
            } catch (Throwable t) {
                if (!selfUiForwardErrorLogged) {
                    selfUiForwardErrorLogged = true;
                    log("selfui touch forward failed: " + t);
                }
                closeSelfUiTouch();
                try {
                    if (connectSelfUiTouch() && selfUiTouchOut != null) {
                        selfUiTouchOut.write((rawLine + "\n").getBytes("UTF-8"));
                        selfUiTouchOut.flush();
                        return true;
                    }
                } catch (Throwable ignored) {
                    closeSelfUiTouch();
                }
                return false;
            }
        }
    }

    private static String topPackageFromLine(String line) {
        if (line == null) return "";
        int idx = line.indexOf(" u0 ");
        if (idx < 0) return "";
        int slash = line.indexOf('/', idx + 4);
        if (slash < 0) return "";
        return line.substring(idx + 4, slash).trim();
    }

    private static android.os.IBinder getVirtualDisplayToken(VirtualDisplay vd) {
        try {
            java.lang.reflect.Field f = VirtualDisplay.class.getDeclaredField("mToken");
            f.setAccessible(true);
            Object token = f.get(vd);
            if (token instanceof android.os.IBinder) return (android.os.IBinder) token;
            if (token != null) {
                java.lang.reflect.Method m = token.getClass().getMethod("asBinder");
                Object b = m.invoke(token);
                if (b instanceof android.os.IBinder) return (android.os.IBinder) b;
            }
        } catch (Throwable t) {
            log("virtual display token unavailable: " + t);
        }
        return null;
    }

    private static void startDisplayPowerGuard(final int displayId,
                                               final android.os.IBinder displayToken,
                                               final android.view.Display targetDisplay) {
        try {
            Class<?> dmg = Class.forName("android.hardware.display.DisplayManagerGlobal");
            final Object global = dmg.getMethod("getInstance").invoke(null);
            final java.lang.reflect.Method req = dmg.getMethod(
                    "requestDisplayPower", int.class, int.class);
            java.lang.reflect.Method wakeM = null;
            java.lang.reflect.Method interM = null;
            android.os.PowerManager pmLocal = null;
            try {
                Class<?> at = Class.forName("android.app.ActivityThread");
                Object thr = at.getMethod("currentActivityThread").invoke(null);
                Context base = thr == null ? null
                        : (Context) at.getMethod("getSystemContext").invoke(thr);
                if (base != null && android.os.Process.myUid() == 2000) {
                    pmLocal = (android.os.PowerManager) createShellAttrContext(base)
                            .getSystemService(Context.POWER_SERVICE);
                } else if (base != null) {
                    pmLocal = (android.os.PowerManager)
                            base.getSystemService(Context.POWER_SERVICE);
                }
                wakeM = android.os.PowerManager.class.getMethod(
                        "wakeUp", long.class, int.class, String.class, int.class);
                interM = android.os.PowerManager.class.getMethod(
                        "isInteractive", int.class);
            } catch (Throwable ignored) {
            }
            final android.os.PowerManager pm = pmLocal;
            final java.lang.reflect.Method wakeUpDisplay = wakeM;
            final java.lang.reflect.Method isInteractiveDisplay = interM;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    boolean logged = false;
                    long lastBeat = 0;
                    while (true) {
                        try {
                            int state = targetDisplay == null
                                    ? android.view.Display.STATE_UNKNOWN
                                    : targetDisplay.getState();
                            boolean interactive = true;
                            if (pm != null && isInteractiveDisplay != null) {
                                try {
                                    interactive = Boolean.TRUE.equals(
                                            isInteractiveDisplay.invoke(pm, displayId));
                                } catch (Throwable ignored) {
                                }
                            }
                            boolean mainInteractive = true;
                            if (pm != null) {
                                try {
                                    mainInteractive = pm.isInteractive();
                                } catch (Throwable ignored) {
                                }
                            }
                            // Keep the cast display powered both when the
                            // virtual display itself drops to OFF/DOZE and
                            // while the phone main screen is off (ColorOS
                            // throttles non-default displays ~15-20 min after
                            // the main screen turns off; re-asserting power
                            // every second keeps the composition pipeline hot).
                            if (state == android.view.Display.STATE_OFF
                                    || state == android.view.Display.STATE_DOZE
                                    || !interactive || !mainInteractive) {
                                Object ok = req.invoke(global, displayId, 2);
                                if (!Boolean.TRUE.equals(ok)
                                        && pm != null && wakeUpDisplay != null) {
                                    try {
                                        wakeUpDisplay.invoke(pm,
                                                android.os.SystemClock.uptimeMillis(),
                                                2, "OcarCast:vd", displayId);
                                    } catch (Throwable ignored) {
                                    }
                                }
                                if (!logged) {
                                    log("display power guard kicked id=" + displayId
                                            + " state=" + state
                                            + " interactive=" + interactive
                                            + " mainInteractive=" + mainInteractive
                                            + " -> " + ok);
                                    logged = true;
                                }
                            }
                            long nowMs = android.os.SystemClock.uptimeMillis();
                            if (nowMs - lastBeat >= 30000) {
                                lastBeat = nowMs;
                                log("display power guard beat id=" + displayId
                                        + " state=" + state
                                        + " interactive=" + interactive
                                        + " mainInteractive=" + mainInteractive);
                            }
                        } catch (Throwable e) {
                            if (!logged) {
                                log("display power guard failed: " + e);
                                logged = true;
                            }
                        }
                        try {
                            Thread.sleep(1000);
                        } catch (InterruptedException ie) {
                            return;
                        }
                    }
                }
            }, "display-power-guard");
            t.setDaemon(true);
            t.start();
        } catch (Throwable t) {
            log("display power guard unavailable: " + t);
        }
    }

    private static void startDirectUi(final Context ctx, final Surface surface,
                                      final int w, final int h) {
        final CarUiRenderer ui = new CarUiRenderer();
        Bitmap textBitmap = null;
        try {
            runSh("am start --user 0 -n com.n.ocarhost/.CarUiActivity "
                    + "--ez renderBitmap true");
            Thread.sleep(500);
            textBitmap = BitmapFactory.decodeFile(
                    "/data/data/com.n.ocarhost/files/carui_text.png");
            log("self UI text bitmap=" + (textBitmap != null));
        } catch (Throwable t) {
            log("self UI text bitmap failed: " + t);
        }
        final Bitmap textFrame = textBitmap;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                boolean logged = false;
                while (true) {
                    try {
                        Canvas c = surface.lockCanvas(null);
                        if (c != null) {
                            if (textFrame != null) {
                                c.drawBitmap(textFrame, 0, 0, null);
                            } else if (ui.hasTypeface()) {
                                ui.draw(c, w, h);
                            } else {
                                ui.drawSimple(c, w, h);
                            }
                            surface.unlockCanvasAndPost(c);
                        }
                    } catch (Throwable e) {
                        if (!logged) {
                            log("direct canvas failed: " + e);
                            logged = true;
                        }
                    }
                    try {
                        Thread.sleep(33);
                    } catch (InterruptedException ie) {
                        return;
                    }
                }
            }
        }, "direct-car-ui");
        t.setDaemon(true);
        t.start();
        log("self UI direct canvas started");
    }

    private static void startSelfUiOverlay(Context ctx, int displayId, int w, int h) {
        try {
            DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
            android.view.Display display = dm.getDisplay(displayId);
            if (display == null) throw new IllegalStateException("display null " + displayId);
            Context dc = ctx.createDisplayContext(display);
            WindowManager wm = (WindowManager) dc.getSystemService(Context.WINDOW_SERVICE);
            View v = new com.n.ocarhost.carui.CarPlayDesktopView(dc, displayId);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    w, h, 0, 0,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_FULLSCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                    PixelFormat.TRANSLUCENT);
            lp.setTitle("CarUiOverlay");
            wm.addView(v, lp);
            log("self UI overlay added display=" + displayId + " " + w + "x" + h);
        } catch (Throwable t) {
            log("self UI overlay failed: " + t);
            log("self ui rc=" + runSh("am start --display " + displayId
                    + " -n com.n.ocarhost/.CarUiActivity"));
        }
    }

    private static Bundle callSurfaceProviderExternal(String authority,
                                                      String method,
                                                      Bundle extras) throws Exception {
        android.os.IBinder binder = (android.os.IBinder)
                Class.forName("android.os.ServiceManager")
                        .getMethod("getService", String.class)
                        .invoke(null, "activity");
        Object am = Class.forName("android.app.IActivityManager$Stub")
                .getMethod("asInterface", android.os.IBinder.class)
                .invoke(null, binder);
        android.os.IBinder token = new android.os.Binder();
        try {
            Method getCpe = am.getClass().getMethod(
                    "getContentProviderExternal", String.class, int.class,
                    android.os.IBinder.class, String.class);
            Object holder = getCpe.invoke(am, authority, 0, token, "*cmd*");
            if (holder == null) {
                throw new IllegalStateException(
                        "no provider holder for " + authority);
            }
            java.lang.reflect.Field providerField =
                    holder.getClass().getField("provider");
            Object provider = providerField.get(holder);
            if (provider == null) {
                throw new IllegalStateException(
                        "null IContentProvider for " + authority);
            }
            int myUid = android.os.Process.myUid();
            String callerPkg = (myUid == 2000) ? "com.android.shell"
                    : (myUid == 0 ? "root" : "com.n.ocarhost");
            android.content.AttributionSource attr =
                    new android.content.AttributionSource.Builder(myUid)
                            .setPackageName(callerPkg)
                            .build();
            Method call = null;
            for (Method m : provider.getClass().getMethods()) {
                if (m.getName().equals("call")
                        && m.getParameterCount() == 5
                        && m.getParameterTypes()[0]
                                == android.content.AttributionSource.class) {
                    call = m;
                    break;
                }
            }
            if (call == null) {
                throw new NoSuchMethodException("IContentProvider.call(5)");
            }
            return (Bundle) call.invoke(provider, attr, authority, method,
                    null, extras);
        } finally {
            try {
                Method remove = am.getClass().getMethod(
                        "removeContentProviderExternalAsUser", String.class,
                        android.os.IBinder.class, int.class);
                remove.invoke(am, authority, token, 0);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void startSelfUiAppDisplay(final Context ctx, final int dpi,
                                              final int frameRate) {
        Thread th = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (selfUiAppDisplay != null || selfUiAppDisplayId > 0) return;
                    Surface surface = null;
                    int appW = 0;
                    int appH = 0;
                    boolean errLogged = false;
                    long deadline = android.os.SystemClock.uptimeMillis() + 12000L;
                    while (android.os.SystemClock.uptimeMillis() < deadline) {
                        try {
                            Bundle b = callSurfaceProviderExternal(
                                    "com.n.ocarhost.surface", "getAppSurface",
                                    null);
                            if (b != null && !b.getBoolean("valid", false)) {
                                // Keep polling every 150ms until the app surface
                                // is published.
                            } else if (b != null) {
                                Surface s = (Surface) b.getParcelable("surface");
                                int w = b.getInt("width", 0);
                                int h = b.getInt("height", 0);
                                if (s != null && s.isValid() && w > 0 && h > 0) {
                                    surface = s;
                                    appW = w;
                                    appH = h;
                                    break;
                                }
                            }
                        } catch (Throwable t) {
                            if (!errLogged) {
                                errLogged = true;
                                log("selfui getAppSurface err: "
                                        + rootCause(t));
                            }
                        }
                        try {
                            Thread.sleep(150);
                        } catch (InterruptedException ie) {
                            return;
                        }
                    }
                    if (surface == null) {
                        log("selfui app surface unavailable after wait");
                        return;
                    }
                    DisplayManager dm = activeDisplayManager;
                    if (dm == null) {
                        dm = (DisplayManager) ctx.getSystemService(
                                Context.DISPLAY_SERVICE);
                    }
                    int appDpi;
                    if (appH >= 960) {
                        appDpi = 280;
                    } else if (appH >= 680) {
                        appDpi = 220;
                    } else {
                        appDpi = Math.max(160, Math.min(200, dpi > 0 ? dpi : 160));
                    }
                    log("selfui app adaptive density appH=" + appH
                            + " rawDpi=" + dpi + " appDpi=" + appDpi);
                    VirtualDisplay vd = createSelfUiAppVirtualDisplay(
                            dm, appW, appH, appDpi, frameRate, surface);
                    if (vd == null) {
                        log("selfui app virtual display create failed");
                        return;
                    }
                    selfUiAppDisplay = vd;
                    int did = vd.getDisplay().getDisplayId();
                    selfUiAppDisplayId = did;
                    applyDisplayImePolicyLocal(did);
                    runRootSh("wm set-ignore-orientation-request -d " + did + " true");
                    runRootSh("wm fixed-to-user-rotation -d " + did + " enabled");
                    log("selfui app ignoreOrientationRequest enabled on display=" + did);
                    try {
                        Bundle in = new Bundle();
                        in.putInt("displayId", did);
                        callSurfaceProviderExternal(
                                "com.n.ocarhost.surface", "setAppDisplayId",
                                in);
                    } catch (Throwable t) {
                        log("selfui setAppDisplayId failed: " + t);
                    }
                    log("selfui app virtual display created id=" + did
                            + " " + appW + "x" + appH + " dpi=" + appDpi);
                } catch (Throwable t) {
                    log("selfui app display thread failed: " + t);
                }
            }
        }, "selfui-app-display");
        th.setDaemon(true);
        th.start();
    }

    private static VirtualDisplay createSelfUiAppVirtualDisplay(
            DisplayManager dm, int w, int h, int dpi, int frameRate, Surface surface) {
        final int fPub = vdFlag("VIRTUAL_DISPLAY_FLAG_PUBLIC", 1 << 0);
        final int fPres = vdFlag("VIRTUAL_DISPLAY_FLAG_PRESENTATION", 1 << 1);
        final int fOwnC = vdFlag("VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY", 1 << 3);
        final int fTouch = vdFlag("VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH", 1 << 6);
        final int fTrust = vdFlag("VIRTUAL_DISPLAY_FLAG_TRUSTED", 1 << 10);
        final int fOwnGroup = vdFlag("VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP", 1 << 11);
        final int fAlwaysUnlocked = vdFlag("VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED", 1 << 12);
        if (virtualDevice != null) {
            Object dev = virtualDevice;
            int[] cands = new int[]{
                    fOwnC | fTouch | fTrust,
                    fPub | fOwnC | fTouch | fTrust,
                    fPres | fOwnC | fTouch | fTrust
            };
            java.util.concurrent.Executor ex = new java.util.concurrent.Executor() {
                @Override public void execute(Runnable r) { r.run(); }
            };
            try {
                Method createVd = dev.getClass().getMethod("createVirtualDisplay",
                        android.hardware.display.VirtualDisplayConfig.class,
                        java.util.concurrent.Executor.class,
                        VirtualDisplay.Callback.class);
                for (int f : cands) {
                    try {
                        android.hardware.display.VirtualDisplayConfig.Builder b =
                                new android.hardware.display.VirtualDisplayConfig.Builder(
                                        "OcarSelfUiApp", w, h, dpi)
                                        .setFlags(f)
                                        .setSurface(surface);
                        if (frameRate > 0) {
                            try {
                                b.getClass().getMethod(
                                                "setRequestedRefreshRate", float.class)
                                        .invoke(b, (float) frameRate);
                            } catch (Throwable t) {
                                log("selfui app requestedRefreshRate skipped: "
                                        + rootCause(t));
                            }
                        }
                        VirtualDisplay vd = (VirtualDisplay) createVd.invoke(
                                dev, b.build(), ex, null);
                        if (vd != null) {
                            log("selfui app vdm virtual display created id="
                                    + vd.getDisplay().getDisplayId());
                            return vd;
                        }
                    } catch (Throwable t) {
                        log("selfui app vdm create flags=0x"
                                + Integer.toHexString(f) + " failed: "
                                + rootCause(t));
                    }
                }
                log("selfui app vdm virtual display returned null");
            } catch (Throwable t) {
                log("selfui app vdm create failed: " + rootCause(t));
            }
        }
        if (dm == null) return null;
        int flags = fOwnC | fTouch | fTrust | fOwnGroup | fAlwaysUnlocked;
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            try {
                android.hardware.display.VirtualDisplayConfig.Builder b =
                        new android.hardware.display.VirtualDisplayConfig.Builder(
                                "OcarSelfUiApp", w, h, dpi)
                                .setFlags(flags)
                                .setSurface(surface);
                if (frameRate > 0) {
                    try {
                        b.getClass().getMethod("setRequestedRefreshRate", float.class)
                                .invoke(b, (float) frameRate);
                    } catch (Throwable t) {
                        log("selfui app requestedRefreshRate skipped: "
                                + rootCause(t));
                    }
                }
                VirtualDisplay vd = dm.createVirtualDisplay(b.build(), null, null);
                if (vd != null) return vd;
            } catch (Throwable t) {
                log("selfui app VDC create failed: " + rootCause(t));
            }
        }
        try {
            return dm.createVirtualDisplay("OcarSelfUiApp", w, h, dpi, surface, flags);
        } catch (Throwable t) {
            log("selfui app legacy create failed: " + rootCause(t));
            return null;
        }
    }

    private static void releaseSelfUiAppDisplay() {
        try {
            if (selfUiAppDisplay != null) {
                selfUiAppDisplay.release();
            }
        } catch (Throwable ignored) {
        }
        selfUiAppDisplay = null;
        selfUiAppDisplayId = -1;
        selfUiEmbeddedActive = false;
        selfUiCardActive = false;
    }

    private static void restartOcarLauncher(int displayId, int w, int h, int dpi) {
        String call = "content call --uri "
                + "content://com.oplus.ocar.OCarEntryProvider "
                + "--method startOCarLauncher "
                + "--extra android.activity.launchDisplayId:i:" + displayId
                + " --extra com.oplus.ocar.screenWidthPx:i:" + w
                + " --extra com.oplus.ocar.screenHeightPx:i:" + h
                + " --extra com.oplus.ocar.screenDpi:i:" + dpi
                + " --extra com.oplus.ocar.screenZoomLevel:i:1";
        log("restart OCar provider rc=" + runRootSh(call));
        try {
            Thread.sleep(1800);
        } catch (Throwable ignored) {
        }
        log("restart OCar launcher rc=" + runRootSh("am start --display " + displayId
                + " -n com.oplus.ocar/.launcher.OCarLauncherImprovedActivity"));
        runRootSh("sh " + RESTORE_RESOLUTION_SH);
    }

    private static volatile long lastEdgeExitMs = 0;

    private static void exitForegroundAppOnDisplay(final int displayId) {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastEdgeExitMs < 700) {
            return;
        }
        lastEdgeExitMs = now;
        try {
            String line = topActivityLine(displayId);
            String pkg = topPackageFromLine(line);
            log("edge swipe-up exit: display=" + displayId + " top=" + pkg);
            if (pkg.isEmpty() || pkg.equals("com.android.systemui")) {
                return;
            }
            if (pkg.equals("com.oplus.ocar") || pkg.equals("com.miui.carlink")
                    || pkg.equals("com.n.ocarhost")) {
                runRootSh("input -d " + displayId + " keyevent KEYCODE_BACK");
                return;
            }
            if ("selfui".equals(activeCastSource)
                    && !pkg.equals("com.android.systemui")
                    && !pkg.equals("com.n.ocarhost")) {
                runRootSh("am start --user 0 --display " + displayId
                        + " -n com.n.ocarhost/.CarUiActivity --ei displayId " + displayId
                        + " --es action home");
                log("selfui edge swipe-up: returned to CarUiActivity keeping " + pkg + " alive");
                return;
            }
            // Exit the foreground third-party app so Android naturally reveals
            // the exact previous page on displayId without forcing Home.
            runRootSh("am force-stop " + pkg);
            if (pkg.equals("com.autonavi.minimap")) {
                File flag = new File(AMAP_STOPPED_FLAG);
                if (flag.exists()) flag.delete();
            }
            Thread.sleep(250);
            String after = topPackageFromLine(topActivityLine(displayId));
            log("edge swipe-up exit done: exited=" + pkg + " nowTop=" + after);
            if (after.isEmpty()) {
                // Safety net only if the display became completely empty.
                if ("selfui".equals(activeCastSource)) {
                    log("edge swipe-up: display empty -> relaunch self UI");
                    runRootSh("am start --user 0 --display " + displayId
                            + " -n com.n.ocarhost/.CarUiActivity --ei displayId " + displayId);
                } else if ("carwith".equals(activeCastSource)) {
                    log("edge swipe-up: display empty -> relaunch CarWith launcher");
                    runRootSh("am start --display " + displayId
                            + " -n com.miui.carlink/com.carwith.launcher.home.HomeActivity");
                } else {
                    log("edge swipe-up: display empty -> relaunch OCar launcher");
                    runRootSh("am start --display " + displayId
                            + " -n com.oplus.ocar/.launcher.OCarLauncherImprovedActivity");
                }
            }
        } catch (Throwable t) {
            log("exitForegroundAppOnDisplay failed: " + t);
        }
    }

    private static void overlayBackAction(int displayId) {
        try {
            String line = topActivityLine(displayId);
            String pkg = topPackageFromLine(line);
            log("overlay back top=" + pkg);
            if (pkg.equals("com.autonavi.minimap")) {
                runSh("am force-stop com.autonavi.minimap");
                File flag = new File(AMAP_STOPPED_FLAG);
                if (flag.exists()) flag.delete();
                log("restart OCar after Amap");
                restartOcarLauncher(displayId, castW, castH, castDpi);
                return;
            }
            if (pkg.isEmpty() || pkg.equals("com.android.systemui") ||
                    pkg.equals("com.oplus.ocar")) {
                runSh("input -d " + displayId + " keyevent KEYCODE_BACK");
                return;
            }
            runSh("input -d " + displayId + " keyevent KEYCODE_BACK");
            Thread.sleep(350);
            String line2 = topActivityLine(displayId);
            String pkg2 = topPackageFromLine(line2);
            if (!pkg2.isEmpty() && !pkg2.equals("com.android.systemui")) {
                if (!pkg2.startsWith("com.oplus.ocar")) {
                    runSh("am force-stop " + pkg2);
                }
                log("restart OCar after back (" + pkg2 + ")");
                restartOcarLauncher(displayId, castW, castH, castDpi);
            }
        } catch (Throwable t) {
            log("overlayBackAction failed: " + t);
        }
    }

    private static void installBackOverlay(final Context sysCtx,
                                          final android.view.Display display,
                                          final int displayId) {
        Thread th = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Looper.prepare();
                    Context displayContext = sysCtx.createDisplayContext(display);
                    WindowManager wm = (WindowManager) displayContext
                            .getSystemService(Context.WINDOW_SERVICE);
                    final TextView btn = new TextView(displayContext);
                    btn.setText("←");
                    btn.setTextColor(Color.WHITE);
                    btn.setTextSize(22f);
                    btn.setGravity(Gravity.CENTER);
                    GradientDrawable bg = new GradientDrawable();
                    bg.setShape(GradientDrawable.OVAL);
                    bg.setColor(0xA0000000);
                    btn.setBackground(bg);
                    btn.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            new Thread(new Runnable() {
                                @Override
                                public void run() {
                                    overlayBackAction(displayId);
                                }
                            }).start();
                        }
                    });
                    int[] types = new int[]{
                            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                            2002, 2010};
                    boolean added = false;
                    for (int ty : types) {
                        try {
                            WindowManager.LayoutParams lp =
                                    new WindowManager.LayoutParams(56, 56, ty,
                                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                                                    | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                                            PixelFormat.TRANSLUCENT);
                            lp.gravity = Gravity.TOP | Gravity.START;
                            lp.x = 10;
                            lp.y = 10;
                            lp.setTitle("OcarBackButton");
                            wm.addView(btn, lp);
                            overlayView = btn;
                            added = true;
                            log("back overlay installed type=" + ty);
                            break;
                        } catch (Throwable e) {
                            log("back overlay type " + ty + " failed: " + e);
                        }
                    }
                    if (!added) return;
                    Looper.loop();
                } catch (Throwable t) {
                    log("back overlay thread failed: " + t);
                }
            }
        });
        th.setDaemon(true);
        th.start();
    }

    public static void main(String[] args) {
        try {
            android.os.Process.setThreadPriority(-10);
        } catch (Throwable ignored) {
        }
        int w = args.length > 0 ? Integer.parseInt(args[0]) : 1024;
        int h = args.length > 1 ? Integer.parseInt(args[1]) : 600;
        int dpi = args.length > 2 ? Integer.parseInt(args[2]) : 128;
        int bitrate = args.length > 3 ? Integer.parseInt(args[3]) : 6000000;
        int frameRate = args.length > 4 ? Integer.parseInt(args[4])
                : ((w >= 1280 && h >= 720) ? 60 : 30);
        if (frameRate < 24 || frameRate > 60) frameRate = 30;
        int iFrameInterval = args.length > 5 ? Integer.parseInt(args[5]) : 2;
        if (iFrameInterval < 1) iFrameInterval = 1;
        castW = w;
        castH = h;
        castDpi = dpi;
        try {
            Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
                @Override
                public void run() {
                    connectKeepAliveRunning = false;
                    try {
                        if (dummyDisplay != null) {
                            dummyDisplay.release();
                            dummyDisplay = null;
                        }
                    } catch (Throwable ignored) {
                    }
                    try {
                        if (dummyImageReader != null) {
                            dummyImageReader.close();
                            dummyImageReader = null;
                        }
                    } catch (Throwable ignored) {
                    }
                    try {
                        Object wl = displayWakeLock;
                        if (wl != null) {
                            wl.getClass().getMethod("release").invoke(wl);
                            displayWakeLock = null;
                        }
                    } catch (Throwable ignored) {
                    }
                    releaseSelfUiAppDisplay();
                    cleanupVdm();
                    try {
                        if ("carwith".equals(activeCastSource)) {
                            runRootSh("am force-stop com.miui.carlink");
                        } else {
                            runRootSh("am force-stop com.oplus.ocar; am force-stop com.oplus.linker; "
                                    + "sleep 0.3; sh " + RESTORE_RESOLUTION_SH
                                    + " >/dev/null 2>&1; am stopservice -n com.n.ocarhost/.OverlayService");
                        }
                        log("shutdown cleanup done");
                    } catch (Throwable ignored) {
                    }
                }
            }));
        } catch (Throwable ignored) {
        }
        try {
            log("start " + w + "x" + h + "@" + dpi + " bitrate=" + bitrate
                    + " fps=" + frameRate);
            savePhoneDisplayState();
            runRootSh("rm -f " + AMAP_STOPPED_FLAG);
            final boolean selfUiFlag = new File(SELF_UI_FLAG).exists();
            activeCastSource = resolveCastSource(selfUiFlag);
            log("cast source=" + activeCastSource);
            if ("carwith".equals(activeCastSource)
                    && !new File(SELF_UI_DIRECT_FLAG).exists()) {
                startDetachedExitGuard(android.os.Process.myPid());
                CarWithBridgeHost.run(w, h, frameRate, bitrate);
                return;
            }
            startDetachedExitGuard(android.os.Process.myPid());
            runRootSh("am force-stop com.oplus.ocar; am force-stop com.n.carplayui");

            MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", w, h);
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameInterval);
            // Smooth, sharp H.264 profile for mirroring: no B-frames, VBR bit
            // pacing, 2s IDR interval (paired with startup/5s safety sync
            // requests only), header on every sync frame, and repeat the last
            // frame after 1s when the virtual display is static (avoids
            // ~0.5 fps drops and watchdog timeouts without 2 Hz encode spam).
            String profileName = "High";
            String levelName = (w >= 1920 && h >= 1080)
                    ? "AVCLevel42"
                    : ((w >= 1280 && h >= 720) ? "AVCLevel4"
                            : "AVCLevel32");
            String bitrateModeName = "VBR";
            try {
                fmt.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
                fmt.setInteger(MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
                fmt.setInteger(MediaFormat.KEY_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
                fmt.setInteger(MediaFormat.KEY_LEVEL,
                        (w >= 1920 && h >= 1080)
                                ? MediaCodecInfo.CodecProfileLevel.AVCLevel42
                                : ((w >= 1280 && h >= 720)
                                        ? MediaCodecInfo.CodecProfileLevel.AVCLevel4
                                        : MediaCodecInfo.CodecProfileLevel.AVCLevel32));
                try {
                    fmt.setInteger(MediaFormat.KEY_LATENCY, 1);
                } catch (Throwable ignored) {
                }
                fmt.setInteger(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER,
                        1000000);
                fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, frameRate);
                fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
                fmt.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1);
            } catch (Throwable t) {
                log("optional encoder params skipped: " + t);
            }
            try {
                if (android.os.Build.VERSION.SDK_INT >= 31) {
                    fmt.setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, 28);
                    fmt.setInteger(MediaFormat.KEY_VIDEO_QP_P_MAX, 30);
                    fmt.setInteger(MediaFormat.KEY_VIDEO_QP_I_MIN, 12);
                    fmt.setInteger(MediaFormat.KEY_VIDEO_QP_P_MIN, 14);
                }
            } catch (Throwable t) {
                log("qp cap skipped: " + t);
            }
            try {
                if (android.os.Build.VERSION.SDK_INT >= 31) {
                    fmt.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, (float) frameRate);
                }
            } catch (Throwable t) {
                log("max-fps-to-encoder skipped: " + t);
            }
            try {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                }
            } catch (Throwable t) {
                log("low-latency key skipped: " + t);
            }
            codec = MediaCodec.createEncoderByType("video/avc");
            try {
                codec.configure(fmt, null, null,
                        MediaCodec.CONFIGURE_FLAG_ENCODE);
            } catch (Throwable t) {
                // Some encoders reject VBR or High profile at configure time;
                // fall back to encoder defaults (no profile/level/VBR keys)
                // instead of failing the cast.
                log("preferred encoder config rejected (" + t
                        + "), retrying safe defaults");
                try {
                    codec.release();
                } catch (Throwable ignored) {
                }
                fmt = MediaFormat.createVideoFormat("video/avc", w, h);
                fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
                fmt.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate);
                fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameInterval);
                try {
                    fmt.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
                    try {
                        fmt.setInteger(MediaFormat.KEY_LATENCY, 1);
                    } catch (Throwable ignored) {
                    }
                    fmt.setInteger(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER,
                            1000000);
                    fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, frameRate);
                    fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
                    fmt.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES,
                            1);
                } catch (Throwable ignored) {
                }
                try {
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                    }
                } catch (Throwable ignored) {
                }
                codec = MediaCodec.createEncoderByType("video/avc");
                codec.configure(fmt, null, null,
                        MediaCodec.CONFIGURE_FLAG_ENCODE);
                profileName = "default";
                levelName = "default";
                bitrateModeName = "default";
            }
            log("encoder config: profile=" + profileName + " level=" + levelName
                    + " bitrateMode=" + bitrateModeName
                    + " iFrameInterval=" + iFrameInterval
                    + " fps=" + frameRate);
            Surface inputSurface = codec.createInputSurface();
            codec.start();
            // Request one early IDR at startup, then only a 5s safety sync if
            // no keyframe has been emitted, so routine UI transitions are not
            // interrupted by redundant IDR requests.

            android.os.Looper.prepareMainLooper();
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("systemMain").invoke(null);
            Context ctx = (Context) at.getMethod("getSystemContext")
                    .invoke(thread);
            DisplayManager dm = (DisplayManager) ctx.getSystemService(
                    Context.DISPLAY_SERVICE);
            if (android.os.Process.myUid() != 0) {
                try {
                    final String pkg = android.os.Process.myUid() == 2000
                            ? "com.android.shell" : "com.n.ocarhost";
                    Context appCtx = new android.content.ContextWrapper(ctx) {
                        @Override
                        public String getPackageName() {
                            return pkg;
                        }
                    };
                    dm = (DisplayManager) appCtx.getSystemService(Context.DISPLAY_SERVICE);
                    try {
                        java.lang.reflect.Constructor<DisplayManager> ctor =
                                DisplayManager.class.getDeclaredConstructor(Context.class);
                        ctor.setAccessible(true);
                        dm = ctor.newInstance(appCtx);
                        log("display manager constructed with app context");
                    } catch (Throwable t) {
                        log("display manager ctor failed: " + t);
                    }
                    log("display manager app context uid=" + android.os.Process.myUid()
                            + " pkg=" + pkg);
                } catch (Throwable t) {
                    log("app display context failed: " + t);
                }
            }
            activeDisplayManager = dm;
            final boolean direct = new File(SELF_UI_DIRECT_FLAG).exists();
            rawOut = new FileOutputStream(FileDescriptor.out);
            if (direct) {
                startDirectUi(ctx, inputSurface, w, h);
            } else {
            // Resolve flags from the runtime framework instead of relying on
            // hard-coded AOSP numbers.  OWN_CONTENT_ONLY is essential: with
            // PUBLIC, DisplayManagerService adds AUTO_MIRROR and would
            // otherwise clear OWN_DISPLAY_GROUP, causing ALWAYS_UNLOCKED to be
            // ignored by VirtualDisplayAdapter.
            final int VIRTUAL_DISPLAY_FLAG_PUBLIC = vdFlag("VIRTUAL_DISPLAY_FLAG_PUBLIC", 1 << 0);
            final int VIRTUAL_DISPLAY_FLAG_PRESENTATION = vdFlag("VIRTUAL_DISPLAY_FLAG_PRESENTATION", 1 << 1);
            final int VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY = vdFlag("VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY", 1 << 3);
            final int VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH = vdFlag("VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH", 1 << 6);
            final int VIRTUAL_DISPLAY_FLAG_TRUSTED = vdFlag("VIRTUAL_DISPLAY_FLAG_TRUSTED", 1 << 10);
            final int VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP = vdFlag("VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP", 1 << 11);
            final int VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED = vdFlag("VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED", 1 << 12);
            final int VIRTUAL_DISPLAY_FLAG_OWN_FOCUS = vdFlag("VIRTUAL_DISPLAY_FLAG_OWN_FOCUS", 1 << 14);

            int flags =
                    VIRTUAL_DISPLAY_FLAG_PUBLIC
                    | VIRTUAL_DISPLAY_FLAG_PRESENTATION
                    | VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                    | VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH
                    | VIRTUAL_DISPLAY_FLAG_TRUSTED
                    | VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP
                    | VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED;
            // OWN_FOCUS is intentionally omitted while debugging touch:
            // input focus must stay dispatchable from the touch server.
            log("VirtualDisplay flags=0x" + Integer.toHexString(flags));
            final boolean selfUi = new File(SELF_UI_FLAG).exists();
            if (selfUi) {
                // Self-drawn UI owns its display; do not put it in the default
                // public display group, otherwise DisplayPowerController blanks
                // it when the phone's default display sleeps.
                flags &= ~VIRTUAL_DISPLAY_FLAG_PUBLIC;
                log("self UI flags without PUBLIC: " + flags);
            }
            int displayId = -1;
            final boolean useMirage = new File(USE_MIRAGE_FLAG).exists();
            if (useMirage) {
                try {
                    Class<?> mw = Class.forName(
                            "com.oplus.miragewindow.OplusMirageWindowManager");
                    Object mgr = mw.getMethod("getInstance").invoke(null);
                    Object id = mw.getMethod("createMirageDisplay", Surface.class)
                            .invoke(mgr, inputSurface);
                    displayId = ((Integer) id).intValue();
                    log("mirage display created id=" + displayId);
                    if (displayId <= 0) {
                        try {
                            Object existing = mw.getMethod("getDisplayIdForPackageName",
                                    String.class).invoke(mgr, "com.oplus.ocar");
                            int eid = ((Integer) existing).intValue();
                            if (eid <= 0) {
                                try {
                                    Class<?> dmg2 = Class.forName(
                                            "android.hardware.display.DisplayManagerGlobal");
                                    Object g2 = dmg2.getMethod("getInstance").invoke(null);
                                    int[] ids = (int[]) dmg2.getMethod("getDisplayIds")
                                            .invoke(g2);
                                    for (int id2 : ids) {
                                        android.view.Display d2 = dm.getDisplay(id2);
                                        if (d2 != null && d2.getName() != null
                                                && d2.getName().contains("Mirage")) {
                                            eid = id2;
                                            break;
                                        }
                                    }
                                } catch (Throwable t3) {
                                    log("mirage display scan failed: " + t3);
                                }
                            }
                            if (eid <= 0) {
                                try {
                                    String dump = runShOutput(
                                            "dumpsys display | grep -m1 'Mirage_car_display'");
                                    java.util.regex.Matcher mm = java.util.regex.Pattern
                                            .compile("displayId (\\d+)").matcher(dump);
                                    if (mm.find()) eid = Integer.parseInt(mm.group(1));
                                } catch (Throwable t4) {
                                    log("mirage dump scan failed: " + t4);
                                }
                            }
                            log("mirage existing id=" + eid);
                            if (eid > 0) {
                                mw.getMethod("setMirageDisplaySurfaceById",
                                        int.class, Surface.class)
                                        .invoke(mgr, eid, inputSurface);
                                displayId = eid;
                                log("mirage surface attached id=" + eid);
                            }
                        } catch (Throwable t2) {
                            log("mirage reuse failed: " + t2);
                        }
                    }
                } catch (Throwable t) {
                    log("mirage display create failed: " + t);
                }
            }
            boolean usedVdm = false;
            if (displayId <= 0 && !selfUi) {
                vdisplay = createVdmVirtualDisplay(ctx, w, h, dpi, frameRate, inputSurface);
                if (vdisplay != null) {
                    displayId = vdisplay.getDisplay().getDisplayId();
                    usedVdm = true;
                }
            }
            if (displayId <= 0) {
                vdisplay = dm.createVirtualDisplay("OcarCast", w, h, dpi,
                        inputSurface, flags);
                if (vdisplay == null) {
                    throw new IllegalStateException("createVirtualDisplay returned null");
                }
                displayId = vdisplay.getDisplay().getDisplayId();
            }
            int groupId = vdisplay == null ? -1 : readDisplayGroupId(vdisplay.getDisplay());
            writeText(DISPLAY_FILE, Integer.toString(displayId));
            writeText(PID_FILE, Integer.toString(android.os.Process.myPid()));
            log("virtual display id=" + displayId
                    + " mode=" + (usedVdm ? "VDM" : (useMirage ? "MIRAGE" : "LEGACY"))
                    + " displayGroupId=" + groupId
                    + " reqFlags=0x" + Integer.toHexString(flags)
                    + " actualFlags=0x"
                    + (vdisplay == null ? "n/a"
                    : Integer.toHexString(vdisplay.getDisplay().getFlags())));
            applyDisplayImePolicyLocal(displayId);
            startTouchServer(displayId);
            // Only hold a per-display wake lock when running on an independent
            // display group (VDM/Mirage) or legacy fallback; warn if groupId=0
            // because a screen-bright lock on group 0 keeps the phone main panel awake.
            if (usedVdm || groupId > 0) {
                acquireDisplayWakeLock(ctx, displayId);
                acquireCpuWakeLock(ctx);
                startDisplayKeepAlive(displayId);
            } else {
                log("display wake lock skipped for displayGroupId=" + groupId
                        + " (avoids keeping main screen awake)");
            }
            if (!useMirage) {
                startDisplayPowerGuard(displayId, getVirtualDisplayToken(vdisplay),
                        vdisplay == null ? null : vdisplay.getDisplay());
            }

            log("splash rc=" + runSh("am start --display " + displayId
                    + " -n com.n.ocarhost/.CarPlaySplashActivity"));
            if ("ocar".equals(activeCastSource)) {
                startResolutionGuard();
            }
            rawOut = new FileOutputStream(FileDescriptor.out);
            final int splashDisplayId = displayId;
            final DisplayManager keepAliveDm = dm;
            final int selfUiDpi = dpi;
            final int selfUiFps = frameRate;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        // Let the splash render and encode its first IDR before
                        // the next UI takes over the virtual display.
                        Thread.sleep(1600);
                        if ("selfui".equals(activeCastSource)) {
                            log("self UI mode: launching CarUiActivity on display "
                                    + splashDisplayId);
                            int rc = runRootSh("am start --user 0 --display "
                                    + splashDisplayId
                                    + " -n com.n.ocarhost/.CarUiActivity --ei displayId "
                                    + splashDisplayId);
                            if (rc != 0) {
                                log("self UI activity launch failed rc=" + rc
                                        + ", falling back to overlay");
                                startSelfUiOverlay(ctx, splashDisplayId, w, h);
                            }
                            startSelfUiAppDisplay(ctx, selfUiDpi, selfUiFps);
                            return;
                        }
                        if ("carwith".equals(activeCastSource)) {
                            log("carwith launcher rc=" + runRootSh(
                                    "am start --user 0 --display " + splashDisplayId
                                    + " -n com.miui.carlink/com.carwith.launcher.home.HomeActivity"));
                            new Thread(new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                        Thread.sleep(2500);
                                        runSh("input -d 0 keyevent KEYCODE_HOME");
                                    } catch (Throwable ignored) {
                                    }
                                }
                            }).start();
                            return;
                        }
                        String call = "content call --uri "
                                + "content://com.oplus.ocar.OCarEntryProvider "
                                + "--method startOCarLauncher "
                                + "--extra android.activity.launchDisplayId:i:" + splashDisplayId
                                + " --extra com.oplus.ocar.screenWidthPx:i:" + w
                                + " --extra com.oplus.ocar.screenHeightPx:i:" + h
                                + " --extra com.oplus.ocar.screenDpi:i:" + dpi
                                + " --extra com.oplus.ocar.screenZoomLevel:i:1";
                        log("provider rc=" + runRootSh(call));
                        Thread.sleep(2000);
                        log("launcher rc=" + runRootSh("am start --display " + splashDisplayId
                                + " -n com.oplus.ocar/.launcher.OCarLauncherImprovedActivity"));
                        new Thread(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    Thread.sleep(2500);
                                    runSh("input -d 0 keyevent KEYCODE_HOME");
                                } catch (Throwable ignored) {
                                }
                            }
                        }).start();
                        try {
                            startOverlayService(splashDisplayId);
                            startAmapExitMonitor(splashDisplayId);
                            startConnectKeepAlive(keepAliveDm);
                            // Only spawn WakeLockHost when running as uid 0 on a
                            // separate display group. When already running as
                            // shell uid 2000, acquireDisplayWakeLock +
                            // startDisplayPowerGuard run directly in-process.
                            if (android.os.Process.myUid() == 0) {
                                runSh("/system/bin/su 2000 -c 'CLASSPATH=/data/local/tmp/carplay/ocarhost.dex "
                                        + "/system/bin/app_process /system/bin "
                                        + "com.n.ocarhost.WakeLockHost " + splashDisplayId + "' "
                                        + ">/data/local/tmp/carplay/wakelock_host.out 2>&1 &");
                            }
                        } catch (Throwable t) {
                            log("startOverlayService failed: " + t);
                        }
                    } catch (Throwable t) {
                        log("delayed OCar start failed: " + t);
                    }
                }
            }, "ocar-delayed-start").start();
            }
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            byte[] sps = null;
            byte[] pps = null;
            long frames = 0;
            long lastKeyReq = 0;
            long lastIdrMs = 0;
            long lastEncLogMs = 0;
            long lastOutMs = 0;
            long lastFramesAtLog = 0;
            int keyReqLogs = 0;
            while (true) {
                long loopNow = android.os.SystemClock.uptimeMillis();
                if (loopNow - lastEncLogMs >= 5000) {
                    lastEncLogMs = loopNow;
                    log("enc frames=" + frames + " delta="
                            + (frames - lastFramesAtLog) + " idleMs="
                            + (lastOutMs == 0 ? 0 : loopNow - lastOutMs));
                    lastFramesAtLog = frames;
                }
                boolean needSync = false;
                String syncWhy = "";
                if (lastKeyReq == 0) {
                    // One early sync frame at startup.
                    needSync = true;
                    syncWhy = "startup";
                } else if (loopNow - lastKeyReq >= 5000
                        && (lastIdrMs == 0 || loopNow - lastIdrMs >= 5000)) {
                    // Safety net: never go longer than 5 seconds without an
                    // IDR so a static screen cannot starve the decoder.
                    needSync = true;
                    syncWhy = "safety";
                }
                if (needSync) {
                    lastKeyReq = loopNow;
                    try {
                        Bundle kb = new Bundle();
                        kb.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                        codec.setParameters(kb);
                        if (keyReqLogs++ < 5) {
                            log("keyframe request ok #" + keyReqLogs
                                    + " why=" + syncWhy);
                        }
                    } catch (Throwable t) {
                        if (keyReqLogs++ < 5) log("keyframe request failed: " + t);
                    }
                }
                int idx;
                try {
                    idx = codec.dequeueOutputBuffer(info, 100000);
                } catch (IllegalStateException ise) {
                    log("dequeue state: " + ise);
                    break;
                }
                if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) continue;
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = codec.getOutputFormat();
                    log("output format " + of);
                    if (of.containsKey("csd-0")) {
                        for (byte[] n : parseNals(byteBufferBytes(
                                of.getByteBuffer("csd-0")))) {
                            if (nalType(n) == 7) sps = n;
                            else if (nalType(n) == 8) pps = n;
                        }
                    }
                    if (of.containsKey("csd-1")) {
                        for (byte[] n : parseNals(byteBufferBytes(
                                of.getByteBuffer("csd-1")))) {
                            if (nalType(n) == 7) sps = n;
                            else if (nalType(n) == 8) pps = n;
                        }
                    }
                    continue;
                }
                if (idx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) continue;
                if (idx < 0) continue;
                try {
                    ByteBuffer out = codec.getOutputBuffer(idx);
                    boolean config = (info.flags
                            & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    if (out != null && info.size > 0) {
                        out.position(info.offset);
                        out.limit(info.offset + info.size);
                        byte[] data = new byte[info.size];
                        out.get(data);
                        List<byte[]> nals = parseNals(data);
                        for (byte[] n : nals) {
                            int t = nalType(n);
                            if (t == 7) sps = n;
                            else if (t == 8) pps = n;
                        }
                        if (!config && !nals.isEmpty()) {
                            boolean hasIdr = false;
                            boolean hasSps = false;
                            boolean hasPps = false;
                            for (byte[] n : nals) {
                                int t = nalType(n);
                                if (t == 5) hasIdr = true;
                                if (t == 7) hasSps = true;
                                if (t == 8) hasPps = true;
                            }
                            ByteArrayOutputStream au = new ByteArrayOutputStream();
                            if (hasIdr && sps != null && !hasSps) {
                                writeNal(au, sps);
                            }
                            if (hasIdr && pps != null && !hasPps) {
                                writeNal(au, pps);
                            }
                            for (byte[] n : nals) writeNal(au, n);
                            byte[] bytes = au.toByteArray();
                            try {
                                byte[] pkt = new byte[8 + bytes.length];
                                pkt[0] = 'O';
                                pkt[1] = 'C';
                                pkt[2] = 'F';
                                pkt[3] = '1';
                                int flen = bytes.length;
                                pkt[4] = (byte) ((flen >>> 24) & 0xff);
                                pkt[5] = (byte) ((flen >>> 16) & 0xff);
                                pkt[6] = (byte) ((flen >>> 8) & 0xff);
                                pkt[7] = (byte) (flen & 0xff);
                                System.arraycopy(bytes, 0, pkt, 8, flen);
                                rawOut.write(pkt);
                                rawOut.flush();
                            } catch (Throwable ioe) {
                                log("stdout closed: " + ioe);
                                break;
                            }
                            frames++;
                            long frameNow = android.os.SystemClock.uptimeMillis();
                            lastOutMs = frameNow;
                            if (hasIdr) {
                                lastIdrMs = frameNow;
                            }
                            if (frames == 1) {
                                log("frame 1 size=" + bytes.length + " idr="
                                        + hasIdr + " framing=OCF1");
                            } else if (frames <= 3) {
                                log("frame " + frames + " size=" + bytes.length
                                        + " idr=" + hasIdr);
                            }
                        }
                    }
                } finally {
                    codec.releaseOutputBuffer(idx, false);
                }
            }
        } catch (Throwable t) {
            log("FAIL " + t);
            t.printStackTrace(System.err);
            cleanup();
            System.exit(1);
        }
        cleanup();
        System.exit(0);
    }
}
