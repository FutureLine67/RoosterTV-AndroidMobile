package com.nuvio.app.connect

import android.net.Network
import android.net.nsd.NsdManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException

internal suspend fun handoffToLanReceiver(
    discovery: NsdManager,
    receiver: LanConnectPairedReceiver,
    network: Network,
    intent: ConnectTransferIntent,
    source: ConnectMediaSource
) {
    require(source.headers.isEmpty()) { "This source requires headers the local receiver does not yet support." }
    val content = intent.content
    val contentType = when (content.kind) {
        "movie" -> "movie"
        "episode" -> "series"
        "live" -> "live"
        else -> throw IOException("This item cannot be handed off locally yet.")
    }
    reconnectLanReceiver(discovery, network, receiver).use { client ->
        val response = withContext(Dispatchers.IO) {
            client.command("openItem", JSONObject()
                .put("title", intent.preview?.title ?: "RoosterTV")
                .put("contentType", contentType)
                .put("contentId", requireNotNull(if (content.kind == "live") content.stationId else content.catalogId))
                .put("videoId", content.videoId)
                .put("season", content.season)
                .put("episode", content.episode)
                .put("streamUrl", source.url)
                .put("positionMs", if (content.kind == "live") 0L else intent.positionMs))
        }
        if (response.optString("status") != "opening") throw IOException("The TV declined the local handoff.")
        val sessionId = response.getString("sessionId")
        val itemId = response.getString("itemId")
        repeat(40) {
            delay(250)
            val current = withContext(Dispatchers.IO) {
                client.command("state", JSONObject()).optJSONObject("current")
            }
            if (current?.optString("sessionId") == sessionId && current.optString("itemId") == itemId) {
                if (current.optBoolean("firstFrame")) return
                if (current.optString("state") == "error") throw IOException("The TV could not play the source.")
            }
        }
        throw IOException("The TV did not confirm playback.")
    }
}
