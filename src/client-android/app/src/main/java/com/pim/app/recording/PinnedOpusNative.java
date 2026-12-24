package com.pim.app.recording;

import androidx.annotation.Keep;

@Keep
final class PinnedOpusNative {
    static {
        System.loadLibrary("opus");
        System.loadLibrary("pim_opus_jni");
    }

    private PinnedOpusNative() {}

    static native long create();

    static native int lookahead(long handle);

    static native String version();

    static native byte[] encode(long handle, short[] frame);

    static native void destroy(long handle);
}
