package com.nuvio.app.features.livetv.stalker

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun routesAgree(route: String, portalUrl: String, mediaUrl: String): Boolean =
    route == "DIRECT" && portalUrl.toHttpUrlOrNull() != null && mediaUrl.toHttpUrlOrNull() != null
