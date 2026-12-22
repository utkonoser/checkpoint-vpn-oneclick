package com.checkpointvpn.oneclick.vpn

interface NativeCallbacks {
    fun establishTun(specJson: String): Int
    fun onStateChanged(state: String, detail: String)
}

object NativeBridge {
    @Volatile
    private var loaded = false

    fun ensureLoaded(dataDir: String) {
        if (!loaded) {
            synchronized(this) {
                if (!loaded) {
                    System.loadLibrary("snxandroid")
                    nativeInit(dataDir)
                    loaded = true
                }
            }
        }
    }

    external fun nativeInit(dataDir: String)
    external fun nativeSetOnline(online: Boolean)
    external fun nativeDiscoverLoginTypes(server: String, ignoreCert: Boolean): String
    external fun nativeConnect(configJson: String, callbacks: NativeCallbacks): String?
    external fun nativeDisconnect()
}
