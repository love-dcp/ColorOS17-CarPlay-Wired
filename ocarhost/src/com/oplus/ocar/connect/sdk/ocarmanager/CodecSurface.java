package com.oplus.ocar.connect.sdk.ocarmanager;

import android.os.Parcel;
import android.os.Parcelable;
import android.view.Surface;

/** Wire-compatible sender-side shadow of OCar's CodecSurface. */
public class CodecSurface implements Parcelable {
    public Surface surface;
    public DisplayCodecSize size;

    public CodecSurface(Surface surface, DisplayCodecSize size) {
        this.surface = surface;
        this.size = size;
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel out, int flags) {
        out.writeParcelable(surface, flags);
        size.writeToParcel(out, flags);
    }
}
