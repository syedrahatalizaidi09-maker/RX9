package com.rx9.proxy;

/**
 * JNI bridge to the hev-socks5-tunnel (tun2socks) engine.
 * The native library registers these methods on the class
 * com/rx9/proxy/TProxyService (PKGNAME + CLSNAME in Application.mk).
 */
public final class TProxyService {
    static {
        System.loadLibrary("hev-socks5-tunnel");
    }

    private TProxyService() {}

    public static native boolean TProxyStartService(String configPath, int fd);
    public static native boolean TProxyStopService();
    public static native boolean TProxyIsRunning();
    public static native long[] TProxyGetStats();
}
