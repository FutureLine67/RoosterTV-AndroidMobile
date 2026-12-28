package com.nuvio.app.features.player

/** Completes only after the captured native player has closed its media engine. */
interface PlayerReleaseAcknowledgement {
    suspend fun awaitRelease()
}
