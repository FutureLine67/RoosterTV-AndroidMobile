package com.nuvio.app.features.livetv.stalker

import com.nuvio.vpn.android.VpnPlaybackProtection

internal fun routesAgree(route: String, portalUrl: String, mediaUrl: String): Boolean {
    val mode = com.nuvio.vpn.core.ProtectionMode.valueOf(route.substringBefore(':'))
    val portal = VpnPlaybackProtection.playbackRoute(java.net.URI(portalUrl), mode)
    val media = VpnPlaybackProtection.playbackRoute(java.net.URI(mediaUrl), mode)
    return portal != com.nuvio.vpn.core.StreamRoutePolicy.Route.BLOCK && portal == media
}
