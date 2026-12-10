package com.nuvio.app.features.livetv.record

import platform.Foundation.NSString
import platform.Foundation.create

/** Recordings aren't built for iOS yet: nothing is written, nothing is scheduled. */
internal actual object RecordingPlatform {
    actual fun composeUnicode(text: String): String = NSString.create(string = text).precomposedStringWithCanonicalMapping

    actual val available: Boolean get() = false
    actual fun recordingsRoot(): String = ""
    actual fun storageChoices(): List<RecordingStorageChoice> = emptyList()
    actual fun usableSpaceAt(path: String): Long = 0
    actual fun sameRecordingStorage(a: String, b: String): Boolean = false
    actual suspend fun moveRecording(recording: LiveTvRecording, destinationId: String, current: () -> Boolean,
        progress: (Long, Long) -> Unit, publish: (String) -> Boolean): RecordingMoveResult =
        error("Recording moves are not supported on this platform")
    actual fun listRecordingDirs(): List<String> = emptyList()
    actual fun ownsRecordingDirectory(path: String, id: String): Boolean = false
    actual fun readText(path: String): String? = null
    actual fun writeText(path: String, text: String) {}
    actual fun replaceText(path: String, expected: String, text: String): Unit =
        throw UnsupportedOperationException("Recording isn't available on this device")
    actual fun exists(path: String): Boolean = false
    actual fun deleteDir(path: String) {}
    actual fun dirSize(path: String): Long = 0L
    actual fun fileSize(path: String): Long = 0L
    actual fun usableSpace(): Long = 0L
    actual fun playUrl(path: String): String = path
    actual suspend fun download(url: String, headers: Map<String, String>, path: String, append: Boolean, shouldStop: () -> Boolean, mediaPolicy: com.nuvio.app.features.livetv.stalker.StalkerMediaPolicy?, onProgress: (Long) -> Unit) {
        error("Recording isn't available on this platform yet")
    }
    actual suspend fun fetchText(url: String, headers: Map<String, String>, mediaPolicy: com.nuvio.app.features.livetv.stalker.StalkerMediaPolicy?): String = error("Recording isn't available on this platform yet")
    actual suspend fun fetchTextAt(url: String, headers: Map<String, String>, mediaPolicy: com.nuvio.app.features.livetv.stalker.StalkerMediaPolicy?): Pair<String, String> = error("Recording isn't available on this platform yet")
    actual fun keepAlive(active: Boolean) {}
    actual fun scheduleAlarm(id: String, atMs: Long) {}
    actual fun scheduleCalendarAlarm(id: String, atMs: Long, current: () -> Boolean): Boolean = false

    actual fun cancelAlarm(id: String) {}
    actual fun canScheduleExact(): Boolean = false
    actual fun requestExactAlarms() {}
    actual fun notificationsAllowed(): Boolean = false
    actual fun notify(id: String, title: String, text: String) {}
    actual fun notifyReminder(id: String, title: String, text: String, openUrl: String?, important: Boolean) {}
    actual fun cancelNotification(id: String) {}
    actual fun online(): Boolean = true
}
