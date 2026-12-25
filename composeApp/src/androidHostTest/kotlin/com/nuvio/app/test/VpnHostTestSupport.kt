package com.nuvio.app.test

import android.content.Context
import org.robolectric.RuntimeEnvironment

/** Prepare the full-build VPN client for host HTTP tests; no-op for the Play Store stub. */
internal fun initializeVpnHostHttp() {
    val context: Context = RuntimeEnvironment.getApplication()
    runCatching {
        val protection = Class.forName("com.nuvio.vpn.android.VpnPlaybackProtection")
        protection.getDeclaredMethod("initialize", Context::class.java)
            .apply { isAccessible = true }.invoke(null, context)
        // Populate the cache used by calls made from the main thread.
        protection.getDeclaredMethod("settings").apply { isAccessible = true }.invoke(null)
    }
    com.nuvio.vpn.android.VpnPlaybackProtection.setActiveUserProfile(1)
}
