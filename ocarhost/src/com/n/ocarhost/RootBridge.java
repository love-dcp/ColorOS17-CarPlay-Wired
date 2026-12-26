package com.n.ocarhost;

import android.content.AttributionSource;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.view.Surface;

import com.oplus.ocar.connect.sdk.ocarmanager.CodecSurface;
import com.oplus.ocar.connect.sdk.ocarmanager.DisplayCodecSize;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Runs as uid 0 (app_process) and calls the exported ContentProviders directly
 * through IActivityManager.getContentProviderExternal (the same mechanism as
 * /system/bin/content), so no app-process registration is needed.
 */
public class RootBridge {
    private static final String TAG = "OCARHOST";
    private static final int USER_ID = 0;

    private static Object activityManager;
    private static Method getContentProviderExternal;
    private static Method removeContentProviderExternalAsUser;
    private static Constructor<AttributionSource> attributionCtor;
    private static IBinder token;

    public static void main(String[] args) {
        int rc = 0;
        try {
            init();
            run(args);
        } catch (Throwable t) {
            System.out.println(TAG + " FAIL " + t);
            t.printStackTrace(System.out);
            rc = 1;
        }
        System.out.println(TAG + " EXIT " + rc);
        System.out.flush();
        System.exit(rc);
    }

    @SuppressWarnings("unchecked")
    private static void init() throws Exception {
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "activity");
        Class<?> stub = Class.forName("android.app.IActivityManager$Stub");
        activityManager = stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
        getContentProviderExternal = activityManager.getClass().getMethod(
                "getContentProviderExternal", String.class, int.class, IBinder.class, String.class);
        try {
            removeContentProviderExternalAsUser = activityManager.getClass().getMethod(
                    "removeContentProviderExternalAsUser", String.class, IBinder.class, int.class);
        } catch (NoSuchMethodException e) {
            removeContentProviderExternalAsUser = null;
        }
        attributionCtor = AttributionSource.class.getDeclaredConstructor(
                int.class, String.class, String.class);
        attributionCtor.setAccessible(true);
        token = new Binder();
    }

    private static Bundle providerCall(String authority, String method, String arg, Bundle extras)
            throws Exception {
        Object holder = getContentProviderExternal.invoke(activityManager, authority, USER_ID,
                token, null);
        if (holder == null) throw new IllegalStateException("no provider holder for " + authority);
        Field providerField = holder.getClass().getField("provider");
        Object provider = providerField.get(holder);
        if (provider == null) throw new IllegalStateException("null IContentProvider for " + authority);
        AttributionSource attr = attributionCtor.newInstance(0, "root", null);
        Method call = null;
        for (Method m : provider.getClass().getMethods()) {
            if (m.getName().equals("call") && m.getParameterCount() == 5
                    && m.getParameterTypes()[0] == AttributionSource.class) {
                call = m;
                break;
            }
        }
        if (call == null) throw new NoSuchMethodException("IContentProvider.call(5)");
        Bundle res = (Bundle) call.invoke(provider, attr, authority, method, arg, extras);
        if (removeContentProviderExternalAsUser != null) {
            try {
                removeContentProviderExternalAsUser.invoke(activityManager, authority, token,
                        USER_ID);
            } catch (Throwable ignored) {
            }
        }
        return res;
    }

    private static void run(String[] args) throws Exception {
        // 1. Obtain the Surface owned by HostActivity through its provider.
        Bundle sb = null;
        for (int i = 0; i < 80; i++) {
            sb = providerCall("com.n.ocarhost.surface", "getSurface", null, null);
            if (sb != null && sb.getBoolean("valid", false)) break;
            Thread.sleep(200);
        }
        if (sb == null || !sb.getBoolean("valid", false)) {
            throw new IllegalStateException("SurfaceProvider returned no valid surface: " + sb);
        }
        Surface surface = sb.getParcelable("surface");
        int sw = sb.getInt("width");
        int sh = sb.getInt("height");
        System.out.println(TAG + " surface=" + surface + " valid="
                + (surface != null && surface.isValid()) + " size=" + sw + "x" + sh);
        if (surface == null) throw new IllegalStateException("null Surface");

        int w = sw > 0 ? sw : 1280;
        int h = sh > 0 ? sh : 720;
        DisplayCodecSize dcs = new DisplayCodecSize(0, false, false, w, h, 320,
                w, h, 1.0d, false, false);
        CodecSurface cs = new CodecSurface(surface, dcs);

        Bundle ex = new Bundle();
        ex.putString("com.oplus.ocar.carId", "carplay");
        ex.putParcelable("com.oplus.ocar.codecSurface", cs);
        ex.putDoubleArray("com.oplus.ocar.landscapeMaxCodecSize", new double[]{1280.0d, 720.0d});
        ex.putDoubleArray("com.oplus.ocar.portraitMaxCodecSize", new double[]{720.0d, 1280.0d});
        ex.putBoolean("com.oplus.ocar.supportDirectEncode", false);
        ex.putSerializable("com.oplus.ocar.fusionResolution", new int[][]{{1280, 720}});
        ex.putBoolean("com.oplus.ocar.supportDisplayResize", false);
        ex.putInt("com.oplus.ocar.castChannelType", 0);
        ex.putInt("com.oplus.ocar.sww", w);
        ex.putInt("com.oplus.ocar.swh", h);
        ex.putInt("com.oplus.ocar.screenFps", 30);
        ex.putString("com.oplus.ocar.displayOwner", "com.oplus.ocar");
        ex.putInt("com.oplus.ocar.nightMode", -1);

        String auth = "com.oplus.ocar.OCarEntryProvider";
        System.out.println(TAG + " mode before=" + providerCall(auth, "getRunningMode", null, null));

        Bundle r1 = providerCall(auth, "initCarFusionMode", null, ex);
        System.out.println(TAG + " initCarFusionMode=" + r1);
        Thread.sleep(800);

        Bundle r2 = providerCall(auth, "initCarFusionDisplay", null, ex);
        System.out.println(TAG + " initCarFusionDisplay=" + r2);
        int displayId = r2 != null ? r2.getInt("displayId", -1) : -1;

        Bundle ex2 = new Bundle(ex);
        ex2.putInt("android.activity.launchDisplayId", displayId);
        Bundle r3 = providerCall(auth, "startCarFusionLauncher", null, ex2);
        System.out.println(TAG + " startCarFusionLauncher=" + r3 + " displayId=" + displayId);

        Thread.sleep(500);
        System.out.println(TAG + " mode after=" + providerCall(auth, "getRunningMode", null, null));
    }
}
