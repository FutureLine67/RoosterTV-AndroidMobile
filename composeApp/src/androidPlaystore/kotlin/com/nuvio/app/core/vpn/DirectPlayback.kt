@file:Suppress("UNUSED_PARAMETER")

package com.nuvio.app.core.vpn

import android.content.Context
import com.nuvio.vpn.android.VpnPlaybackProtection

internal suspend fun awaitVpnForPlayback(context: Context, source: String) = Unit
internal suspend fun awaitNativeVpnProxy(context: Context): VpnPlaybackProtection.NativeProxy? = null
