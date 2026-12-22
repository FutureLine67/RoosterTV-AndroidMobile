package com.nuvio.app.connect

/**
 * Platform bridge to the standard Google Cast route chooser and Default Media Receiver.
 * Cast never uses Connect grants, host profiles or account state.
 */
expect object ConnectCastPlatform {
    fun isAvailable(): Boolean
    fun castOrOpenChooser(request: ConnectCastRequest): Boolean
    fun disconnect()
}
