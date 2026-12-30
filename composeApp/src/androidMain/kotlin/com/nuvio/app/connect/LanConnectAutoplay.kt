package com.nuvio.app.connect

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Tracks the handoff the user can explicitly disarm; playback remains owned by the TV. */
internal object LanConnectAutoplay {
    private val _armedSession = MutableStateFlow<String?>(null)
    val armedSession = _armedSession.asStateFlow()

    fun remember(sessionId: String) { _armedSession.value = sessionId }

    fun clear() { _armedSession.value = null }
}
