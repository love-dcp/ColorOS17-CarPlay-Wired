package com.n.ocarhost;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Parcelable;
import android.util.Log;
import android.view.Surface;

/** Exposes the HostActivity SurfaceView Surface (binder object) to the root bridge. */
public class SurfaceProvider extends ContentProvider {
    private static final String TAG = "OCarHost";
    private static volatile Surface current;
    private static volatile int width;
    private static volatile int height;

    private static volatile Surface appSurface;
    private static volatile int appWidth;
    private static volatile int appHeight;
    private static volatile int appDisplayId = -1;

    /** Optional listener notified when the embedded-app virtual display id changes. */
    public interface AppDisplayListener {
        void onAppDisplayIdChanged(int displayId);
    }
    private static volatile AppDisplayListener appDisplayListener;

    public static void setAppDisplayListener(AppDisplayListener l) {
        appDisplayListener = l;
    }

    public static void setAppSurface(Surface s, int w, int h) {
        appSurface = s;
        appWidth = w;
        appHeight = h;
        Log.i(TAG, "SurfaceProvider.setAppSurface " + w + "x" + h
                + " valid=" + (s != null && s.isValid()));
    }

    public static void clearAppSurface(Surface s) {
        if (s == null || appSurface == s) {
            appSurface = null;
            appWidth = 0;
            appHeight = 0;
        }
    }

    public static int getAppDisplayId() {
        return appDisplayId;
    }

    public static int getAppWidth() {
        return appWidth;
    }

    public static int getAppHeight() {
        return appHeight;
    }

    public static void setAppDisplayId(int did) {
        appDisplayId = did;
        AppDisplayListener l = appDisplayListener;
        if (l != null) {
            try {
                l.onAppDisplayIdChanged(did);
            } catch (Throwable ignored) {
            }
        }
    }

    static void setSurface(Surface s, int w, int h) {
        current = s;
        width = w;
        height = h;
    }

    static void clearSurface(Surface s) {
        if (s == null || current == s) {
            current = null;
            width = 0;
            height = 0;
        }
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Bundle out = new Bundle();
        if ("getSurface".equals(method)) {
            Surface s = current;
            if (s != null && s.isValid()) {
                out.putParcelable("surface", (Parcelable) s);
                out.putInt("width", width);
                out.putInt("height", height);
                out.putBoolean("valid", true);
            } else {
                out.putBoolean("valid", false);
            }
        } else if ("getAppSurface".equals(method)) {
            Surface s = appSurface;
            if (s != null && s.isValid()) {
                out.putParcelable("surface", (Parcelable) s);
                out.putInt("width", appWidth);
                out.putInt("height", appHeight);
                out.putBoolean("valid", true);
            } else {
                out.putBoolean("valid", false);
            }
        } else if ("setAppDisplayId".equals(method)) {
            int did = extras != null ? extras.getInt("displayId", -1) : -1;
            setAppDisplayId(did);
            out.putBoolean("ok", true);
        } else if ("getAppDisplayId".equals(method)) {
            out.putInt("displayId", appDisplayId);
        }
        Log.i(TAG, "SurfaceProvider.call " + method + " valid=" + out.getBoolean("valid"));
        return out;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
