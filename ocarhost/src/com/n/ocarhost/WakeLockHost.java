package com.n.ocarhost;

import android.content.Context;
import android.content.ContextWrapper;
import android.os.Process;

/**
 * Shell-UID display keeper: holds a per-display SCREEN_BRIGHT wake lock and
 * requests display power when the panel timeout drops the display-off token.
 * Kept separate from OcarCastHost so the display is still created by the root
 * helper (ColorOS strips OWN_DISPLAY_GROUP for shell-owned virtual displays).
 */
public final class WakeLockHost {
    public static void main(String[] args) {
        try {
            if (args.length < 1) return;
            final int displayId = Integer.parseInt(args[0]);
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Object at = atClass.getMethod("systemMain").invoke(null);
            Context base = (Context) atClass.getMethod("getSystemContext").invoke(at);
            Context ctx = new ContextWrapper(base) {
                @Override public String getPackageName() { return "com.android.shell"; }
                @Override public String getOpPackageName() { return "com.android.shell"; }
            };
            android.os.PowerManager pm = (android.os.PowerManager)
                    ctx.getSystemService(Context.POWER_SERVICE);
            java.lang.reflect.Method m = android.os.PowerManager.class
                    .getMethod("newWakeLock", int.class, String.class, int.class);
            Object wl = m.invoke(pm, android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK,
                    "OcarCast:shell:" + displayId, displayId);
            wl.getClass().getMethod("setReferenceCounted", boolean.class).invoke(wl, false);
            wl.getClass().getMethod("acquire").invoke(wl);
            log("wake lock acquired display=" + displayId);

            Class<?> dmg = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object global = dmg.getMethod("getInstance").invoke(null);
            java.lang.reflect.Method req = dmg.getMethod("requestDisplayPower", int.class, int.class);
            long until = System.currentTimeMillis() + 6L * 3600L * 1000L;
            while (System.currentTimeMillis() < until) {
                try {
                    req.invoke(global, displayId, 2);
                } catch (Throwable t) {
                    if (System.currentTimeMillis() % 10000 < 3000) log("request power: " + t);
                }
                Thread.sleep(3000);
            }
            wl.getClass().getMethod("release").invoke(wl);
        } catch (Throwable t) {
            log("failed: " + t);
        }
    }

    private static void log(String s) {
        try {
            java.io.FileWriter w = new java.io.FileWriter(
                    "/data/local/tmp/carplay/wakelock.log", true);
            w.write(new java.util.Date() + " " + s + "\n");
            w.close();
        } catch (Throwable ignored) { }
    }
}
