package com.oplus.ocar.connect.sdk.ocarmanager;

import android.os.Parcel;
import android.os.Parcelable;

/** Wire-compatible sender-side shadow of OCar's DisplayCodecSize (only writeToParcel is used). */
public class DisplayCodecSize implements Parcelable {
    public int windowType;
    public boolean rotatedWhenCompat;
    public boolean isMirror;
    public int width;
    public int height;
    public int dpi;
    public int codecWidth;
    public int codecHeight;
    public double scale;
    public boolean fixedOrientation;
    public boolean insetsSource;

    public DisplayCodecSize(int windowType, boolean rotatedWhenCompat, boolean isMirror,
                            int width, int height, int dpi, int codecWidth, int codecHeight,
                            double scale, boolean fixedOrientation, boolean insetsSource) {
        this.windowType = windowType;
        this.rotatedWhenCompat = rotatedWhenCompat;
        this.isMirror = isMirror;
        this.width = width;
        this.height = height;
        this.dpi = dpi;
        this.codecWidth = codecWidth;
        this.codecHeight = codecHeight;
        this.scale = scale;
        this.fixedOrientation = fixedOrientation;
        this.insetsSource = insetsSource;
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel out, int flags) {
        out.writeInt(windowType);
        out.writeInt(rotatedWhenCompat ? 1 : 0);
        out.writeInt(isMirror ? 1 : 0);
        out.writeInt(width);
        out.writeInt(height);
        out.writeInt(dpi);
        out.writeInt(codecWidth);
        out.writeInt(codecHeight);
        out.writeDouble(scale);
        out.writeInt(fixedOrientation ? 1 : 0);
        out.writeInt(insetsSource ? 1 : 0);
    }
}
