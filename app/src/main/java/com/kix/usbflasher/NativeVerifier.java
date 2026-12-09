package com.kix.usbflasher;

public final class NativeVerifier {
    static {
        System.loadLibrary("kixverify");
    }

    private NativeVerifier() {
    }

    public static native boolean sameBytes(byte[] first, byte[] second);
}
