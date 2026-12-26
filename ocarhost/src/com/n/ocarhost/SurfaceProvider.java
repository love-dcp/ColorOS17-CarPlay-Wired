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
