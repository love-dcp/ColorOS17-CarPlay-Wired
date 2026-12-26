package io.github.shaonialife.cardeck.protocol;

/**
 * Minimal Java mirror of the native cardeck_protocol JNI bridge used by the
 * wireless iAP2 sender. Only the wireless session primitives are declared.
 */
public final class NativeBridge {
    public interface EventSink {
        void onEvent(int msgId, byte[] bytes);
    }

    public interface TransportSender {
        void send(byte[] bytes);
    }

    public static final NativeBridge INSTANCE = new NativeBridge();

    private static volatile boolean loaded = false;

    private NativeBridge() {
    }

    public static synchronized boolean ensureLoaded() {
        if (loaded) return true;
        try {
            System.loadLibrary("cardeck_protocol");
            loaded = true;
        } catch (Throwable t) {
            try {
                System.load("/data/local/tmp/carplay/libcardeck_protocol.so");
                loaded = true;
            } catch (Throwable t2) {
                android.util.Log.e("CarPlayWireless",
                        "cardeck_protocol load failed", t2);
            }
        }
        return loaded;
    }

    public static boolean isLoaded() {
        return loaded;
    }

    public native String nativeVersion();

    public native long nativeSessionCreate(long deviceEndpoint);

    public native void nativeSessionBtAttached(long handle);

    public native int nativeSessionFeed(long handle, byte[] bytes);

    public native int nativeSessionTick(long handle);

    public native int nativeSessionLinkReady(long handle);

    public native int nativeSessionPeerMaxControl(long handle);

    public native void nativeSessionSetEventSink(long handle, EventSink sink);

    public native void nativeSetTransport(long handle, TransportSender sender);

    public native void nativeSessionFlowStart(long handle, byte[] deviceName,
                                              byte[] bluetoothMac, byte[] language,
                                              int tzOffsetMinutes, int dst,
                                              int wirelessAllowed, int carplayPaired);

    public native void nativeSessionDestroy(long handle);

    public native String nativeSessionTakeEvents(long handle, int kind);
}
