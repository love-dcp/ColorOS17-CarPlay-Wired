package com.n.ocarhost;

import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;

/**
 * Tiny persistent root helper launched via app_process.
 * Reads "DOWN|MOVE|UP|CANCEL x y" lines from stdin and injects touch
 * events into the requested display through InputManager(Global).
 */
public final class TouchInjectHost {

    public static void main(String[] args) throws Exception {
        final int displayId = args.length > 0 ? Integer.parseInt(args[0]) : 0;
        Object inputManager = null;
        Method injectMethod = null;
        Method setDisplayIdMethod = null;
        try {
            try {
                Class<?> im = Class.forName(
                        "android.hardware.input.InputManagerGlobal");
                inputManager = im.getMethod("getInstance").invoke(null);
                injectMethod = im.getMethod("injectInputEvent",
                        android.view.InputEvent.class, int.class);
            } catch (Throwable t) {
                Class<?> im = Class.forName(
                        "android.hardware.input.InputManager");
                inputManager = im.getMethod("getInstance").invoke(null);
                injectMethod = im.getMethod("injectInputEvent",
                        android.view.InputEvent.class, int.class);
            }
            setDisplayIdMethod = MotionEvent.class
                    .getMethod("setDisplayId", int.class);
        } catch (Throwable t) {
            System.err.println("TOUCHHOST init failed: " + t);
            System.exit(1);
        }
        if (inputManager == null || injectMethod == null
                || setDisplayIdMethod == null) {
            System.err.println("TOUCHHOST init incomplete");
            System.exit(1);
        }

        System.err.println("TOUCHHOST ready display=" + displayId);
        System.err.flush();

        long downTime = 0;
        int okCount = 0;
        int failCount = 0;
        BufferedReader br = new BufferedReader(
                new InputStreamReader(System.in, "UTF-8"));
        String line;
        while ((line = br.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty()) continue;
            String[] parts = line.split("\\s+");
            if (parts.length < 3) continue;

            String actionName = parts[0].toUpperCase();
            int action;
            if ("DOWN".equals(actionName)) {
                action = MotionEvent.ACTION_DOWN;
            } else if ("MOVE".equals(actionName)) {
                action = MotionEvent.ACTION_MOVE;
            } else if ("UP".equals(actionName)) {
                action = MotionEvent.ACTION_UP;
            } else if ("CANCEL".equals(actionName)) {
                action = MotionEvent.ACTION_CANCEL;
            } else {
                continue;
            }

            float x;
            float y;
            try {
                x = Float.parseFloat(parts[1]);
                y = Float.parseFloat(parts[2]);
            } catch (NumberFormatException nfe) {
                continue;
            }

            long now = SystemClock.uptimeMillis();
            if (action == MotionEvent.ACTION_DOWN) {
                downTime = now;
            }
            if (downTime == 0) {
                downTime = now;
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
            coords[0].pressure = (action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_CANCEL) ? 0.0f : 1.0f;
            coords[0].size = 1.0f;
            coords[0].touchMajor = 40.0f;
            coords[0].touchMinor = 40.0f;
            coords[0].toolMajor = 40.0f;
            coords[0].toolMinor = 40.0f;

            MotionEvent ev = null;
            try {
                ev = MotionEvent.obtain(downTime, now, action, 1, props,
                        coords, 0, 0, 1.0f, 1.0f, 0, 0,
                        InputDevice.SOURCE_TOUCHSCREEN, 0);
                setDisplayIdMethod.invoke(ev, displayId);
                Object r = injectMethod.invoke(inputManager, ev, 0);
                if (Boolean.TRUE.equals(r)) {
                    if (okCount++ < 5) {
                        System.err.println("TOUCHHOST ok action="
                                + actionName + " display=" + displayId);
                        System.err.flush();
                    }
                } else {
                    if (failCount++ < 5) {
                        System.err.println("TOUCHHOST inject=false action="
                                + actionName + " display=" + displayId);
                        System.err.flush();
                    }
                }
            } catch (Throwable t) {
                if (failCount++ < 5) {
                    System.err.println("TOUCHHOST inject failed action="
                            + actionName + ": " + t);
                    System.err.flush();
                }
            } finally {
                if (ev != null) ev.recycle();
            }
        }
        System.exit(0);
    }
}
