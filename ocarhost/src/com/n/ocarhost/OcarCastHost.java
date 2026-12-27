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

    private static OutputStream rawOut;
    private static VirtualDisplay vdisplay;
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
    private static Object touchInputManager;
    private static Method touchInjectMethod;
    private static Method touchSetDisplayIdMethod;
    private static boolean touchInjectWithDisplay = false;
    private static long touchDownTime = 0;
    private static boolean touchInjectorTried = false;
    private static int touchInjectFailures = 0;

    private static void log(String s) {
        try {
            System.err.println(TAG + " " + s);
            System.err.flush();
        } catch (Throwable ignored) {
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
        String cmd = "nohup sh -c 'while kill -0 " + helperPid
                + " 2>/dev/null; do sleep 2; done; "
                + "am force-stop com.oplus.ocar; "
                + "am force-stop com.oplus.linker; "
                + "sleep 0.4; sh " + RESTORE_RESOLUTION_SH
                + " >/dev/null 2>&1; "
                + "am stopservice -n com.n.ocarhost/.OverlayService; "
                + "echo \"$(date) helper " + helperPid
                + " exited, restored\" >> "
                + "/data/local/tmp/carplay/resolution_guard.log' "
                + ">/dev/null 2>&1 &";
        runSh(cmd);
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
                            BufferedReader br = new BufferedReader(
                                    new InputStreamReader(s.getInputStream(),
                                            "UTF-8"));
                            String line;
                            while ((line = br.readLine()) != null) {
                                String[] p = line.trim().split(" +");
                                if (p.length < 3) continue;
                                int action;
                                if ("DOWN".equals(p[0])) action = MotionEvent.ACTION_DOWN;
                                else if ("MOVE".equals(p[0])) action = MotionEvent.ACTION_MOVE;
                                else if ("UP".equals(p[0])) action = MotionEvent.ACTION_UP;
                                else if ("CANCEL".equals(p[0])) action = MotionEvent.ACTION_CANCEL;
                                else continue;
                                float x = Float.parseFloat(p[1]);
                                float y = Float.parseFloat(p[2]);
                                injectTouchMotion(displayId, action, x, y,
                                        p[0]);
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

    private static void injectTouchMotion(int displayId, int action,
                                          float x, float y, String actionName) {
        boolean ok = false;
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
                        try {
                            touchInjectMethod = im.getMethod("injectInputEvent",
                                    android.view.InputEvent.class,
                                    int.class, int.class);
                            touchInjectWithDisplay = true;
                        } catch (NoSuchMethodException nsme) {
                            touchInjectMethod = im.getMethod("injectInputEvent",
                                    android.view.InputEvent.class, int.class);
                            touchSetDisplayIdMethod =
                                    android.view.InputEvent.class
                                            .getMethod("setDisplayId",
                                                    int.class);
                        }
                        log("touch injector ready=" + (touchInputManager != null));
                    } catch (Throwable t) {
                        log("touch injector init failed: " + t);
                    }
                }
            }
            if (touchInputManager != null && touchInjectMethod != null &&
                    (touchInjectWithDisplay || touchSetDisplayIdMethod != null)) {
                long now = android.os.SystemClock.uptimeMillis();
                synchronized (OcarCastHost.class) {
                    if (action == MotionEvent.ACTION_DOWN ||
                            action == MotionEvent.ACTION_CANCEL ||
                            touchDownTime == 0) {
                        touchDownTime = now;
                    }
                }
                MotionEvent ev = MotionEvent.obtain(touchDownTime, now, action,
                        x, y, 0);
                try {
                    Object r;
                    if (touchInjectWithDisplay) {
                        r = touchInjectMethod.invoke(touchInputManager, ev,
                                0, displayId);
                    } else {
                        touchSetDisplayIdMethod.invoke(ev, displayId);
                        r = touchInjectMethod.invoke(touchInputManager, ev, 0);
                    }
                    ok = Boolean.TRUE.equals(r);
                } finally {
                    ev.recycle();
                }
            }
        } catch (Throwable t) {
            if (touchInjectFailures++ < 5) log("touch inject failed: " + t);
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

    private static void cleanup() {
        try {
            runSh("am stopservice -n com.n.ocarhost/.OverlayService");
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
        return runShOutput("dumpsys activity activities | grep -A10 'Display #"
                + displayId + " ' | grep -m1 topResumedActivity");
    }

    private static String topPackageFromLine(String line) {
        if (line == null) return "";
        int idx = line.indexOf(" u0 ");
        if (idx < 0) return "";
        int slash = line.indexOf('/', idx + 4);
        if (slash < 0) return "";
        return line.substring(idx + 4, slash).trim();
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
        log("restart OCar provider rc=" + runSh(call));
        try {
            Thread.sleep(1800);
        } catch (Throwable ignored) {
        }
        log("restart OCar launcher rc=" + runSh("am start --display " + displayId
                + " -n com.oplus.ocar/.launcher.OCarLauncherImprovedActivity"));
        runSh("sh " + RESTORE_RESOLUTION_SH);
    }

    private static void overlayBackAction(int displayId) {
        try {
            String line = topActivityLine(displayId);
            String pkg = topPackageFromLine(line);
            log("overlay back top=" + pkg);
            if (pkg.equals("com.autonavi.minimap")) {
                runSh("am force-stop com.autonavi.minimap");
                File flag = new File(AMAP_STOPPED_FLAG);
                if (flag.exists()) {
                    flag.delete();
                    log("restart OCar after Amap");
                    restartOcarLauncher(displayId, castW, castH, castDpi);
                }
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
            if (!pkg2.isEmpty() && !pkg2.startsWith("com.oplus.ocar") &&
                    !pkg2.equals("com.android.systemui")) {
                runSh("am force-stop " + pkg2);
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
                                                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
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
        int w = args.length > 0 ? Integer.parseInt(args[0]) : 1024;
        int h = args.length > 1 ? Integer.parseInt(args[1]) : 600;
        int dpi = args.length > 2 ? Integer.parseInt(args[2]) : 128;
        int bitrate = args.length > 3 ? Integer.parseInt(args[3]) : 6000000;
        int frameRate = args.length > 4 ? Integer.parseInt(args[4])
                : ((w >= 1280 && h >= 720) ? 60 : 30);
        if (frameRate != 30 && frameRate != 60) frameRate = 30;
        castW = w;
        castH = h;
        castDpi = dpi;
        try {
            Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        runSh("am force-stop com.oplus.ocar; am force-stop com.oplus.linker; "
                                + "sleep 0.3; sh " + RESTORE_RESOLUTION_SH
                                + " >/dev/null 2>&1; am stopservice -n com.n.ocarhost/.OverlayService");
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
            runSh("rm -f " + AMAP_STOPPED_FLAG);
            startDetachedExitGuard(android.os.Process.myPid());
            runSh("am force-stop com.oplus.ocar; am force-stop com.n.carplayui");

            MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", w, h);
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            // Low-latency H.264 profile for mirroring: no B-frames, CBR bit
            // pacing, header on every sync frame, and repeat the last frame
            // when the virtual display is static (avoids ~0.5 fps drops and
            // head-unit watchdog timeouts).
            try {
                fmt.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
                fmt.setInteger(MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
                fmt.setInteger(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER,
                        500000);
                fmt.setInteger(MediaFormat.KEY_OPERATING_RATE,
                        Short.MAX_VALUE);
                fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
                fmt.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1);
            } catch (Throwable t) {
                log("optional encoder params skipped: " + t);
            }
            try {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                }
            } catch (Throwable t) {
                log("low-latency key skipped: " + t);
            }
            codec = MediaCodec.createEncoderByType("video/avc");
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            Surface inputSurface = codec.createInputSurface();
            codec.start();
            // 画面切换后尽快给出新的 IDR，避免车机/WinPlay 在 P 帧上继续
            // 解码旧参考帧造成糊屏/马赛克。每 1 秒请求一次同步帧。
            Thread keyframeRequester = new Thread(new Runnable() {
                @Override
                public void run() {
                    while (true) {
                        try {
                            Thread.sleep(1000);
                            Bundle p = new Bundle();
                            p.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                            codec.setParameters(p);
                        } catch (Throwable t) {
                            break;
                        }
                    }
                }
            }, "ocar-keyframe");
            keyframeRequester.setDaemon(true);
            keyframeRequester.start();

            android.os.Looper.prepareMainLooper();
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("systemMain").invoke(null);
            Context ctx = (Context) at.getMethod("getSystemContext")
                    .invoke(thread);
            DisplayManager dm = (DisplayManager) ctx.getSystemService(
                    Context.DISPLAY_SERVICE);
            // PUBLIC(1) | PRESENTATION(2) | ALWAYS_UNLOCKED(64) |
            // TOUCH(128) | OWN_FOCUS(256) | TRUSTED(512) |
            // DESTROY_CONTENT_ON_REMOVAL(2048)
            int flags = 1 | 2 | 64 | 128 | 256 | 512 | 2048 | 4096;
            vdisplay = dm.createVirtualDisplay("OcarCast", w, h, dpi,
                    inputSurface, flags);
            if (vdisplay == null) {
                throw new IllegalStateException("createVirtualDisplay returned null");
            }
            int displayId = vdisplay.getDisplay().getDisplayId();
            writeText(DISPLAY_FILE, Integer.toString(displayId));
            writeText(PID_FILE, Integer.toString(android.os.Process.myPid()));
            log("virtual display id=" + displayId);
            startTouchServer(displayId);

            String call = "content call --uri "
                    + "content://com.oplus.ocar.OCarEntryProvider "
                    + "--method startOCarLauncher "
                    + "--extra android.activity.launchDisplayId:i:" + displayId
                    + " --extra com.oplus.ocar.screenWidthPx:i:" + w
                    + " --extra com.oplus.ocar.screenHeightPx:i:" + h
                    + " --extra com.oplus.ocar.screenDpi:i:" + dpi
                    + " --extra com.oplus.ocar.screenZoomLevel:i:1";
            log("provider rc=" + runSh(call));
            startResolutionGuard();
            Thread.sleep(2000);
            log("launcher rc=" + runSh("am start --display " + displayId
                    + " -n com.oplus.ocar/.launcher.OCarLauncherImprovedActivity"));
            // OCar's cast startup may also bring a phone-side link page to
            // the main display; put the physical phone screen back on HOME
            // without disturbing the virtual cast display.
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
                startOverlayService(displayId);
                startAmapExitMonitor(displayId);
            } catch (Throwable t) {
                log("startOverlayService failed: " + t);
            }

            rawOut = new FileOutputStream(FileDescriptor.out);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            byte[] sps = null;
            byte[] pps = null;
            long frames = 0;
            while (true) {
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
                                rawOut.write(bytes);
                                rawOut.flush();
                            } catch (Throwable ioe) {
                                log("stdout closed: " + ioe);
                                break;
                            }
                            frames++;
                            if (frames <= 3 || frames % 120 == 0) {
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
