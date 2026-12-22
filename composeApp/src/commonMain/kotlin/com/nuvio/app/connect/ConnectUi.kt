package com.nuvio.app.connect

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog

/**
 * Global entry for Rooster TV Connect. It stays above individual screens so both "Play on TV"
 * and the separate "Rooster TV Remote" are reachable without choosing media first.
 */
@Composable
fun ConnectOverlayHost(modifier: Modifier = Modifier) {
    val controller = ConnectRuntime.controller
    val ui by controller.ui.collectAsState()
    var code by remember { mutableStateOf("") }

    DisposableEffect(ui.sheetVisible) {
        if (ui.sheetVisible) controller.startObserving() else controller.stopObserving()
        onDispose { }
    }

    Box(modifier = modifier) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            tonalElevation = 6.dp,
            shadowElevation = 4.dp,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    onClick = {
                        controller.launch {
                            openSheet()
                            ui.remoteVisible // no media request
                        }
                    },
                ) { Text("Play on TV") }
                TextButton(
                    onClick = {
                        controller.showRemote()
                        controller.launch {
                            if (controller.ui.value.mode == ConnectMode.Account) refreshDirectory()
                        }
                    },
                ) { Text("Remote") }
            }
        }
    }

    if (ui.sheetVisible) {
        Dialog(onDismissRequest = {
            controller.closeSheet()
            controller.stopObserving()
        }) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                tonalElevation = 4.dp,
                modifier = Modifier.fillMaxWidth().heightIn(max = 640.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Rooster TV Connect", style = MaterialTheme.typography.titleLarge)
                        TextButton(onClick = {
                            controller.closeSheet()
                            controller.stopObserving()
                        }) { Text("Close") }
                    }
                    if (ui.busy) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(modifier = Modifier.width(20.dp).height(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Working...")
                        }
                    }
                    ui.error?.let { message ->
                        Text(message, color = MaterialTheme.colorScheme.error)
                    }
                    ui.notice?.let { message ->
                        Text(message, style = MaterialTheme.typography.bodyMedium)
                    }
                    Spacer(Modifier.height(8.dp))

                    if (ui.mode == ConnectMode.Guest) {
                        Text(
                            "Guest access: ${ui.guestLabel ?: "Guest"}. Watch data belongs to your profile.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        OutlinedButton(onClick = { controller.launch { leaveGuest() } }) {
                            Text("Leave guest mode")
                        }
                        Spacer(Modifier.height(8.dp))
                    }

                    Text("TVs on this account", style = MaterialTheme.typography.titleMedium)
                    if (ui.mode == ConnectMode.Account && !ui.signedIn) {
                        Text("Sign in on this phone to find your account TVs automatically.")
                    }
                    if (ui.directory.isEmpty() && ui.mode == ConnectMode.Account) {
                        Text("No account TVs found yet. Open Rooster TV on the TV and sign in there.")
                    }
                    ui.directory.forEach { receiver ->
                        val selected = ui.selectedReceiver?.receiverId == receiver.receiverId
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(receiver.name.ifBlank { "Rooster TV" })
                                val detail = buildString {
                                    append(receiver.platform.ifBlank { "TV" })
                                    if (receiver.presence.isNotBlank()) append(" | ").append(receiver.presence)
                                    append(" | ").append(receiver.status.ifBlank { "unknown" })
                                    if (selected) append(" | selected")
                                }
                                Text(detail, style = MaterialTheme.typography.bodySmall)
                            }
                            OutlinedButton(
                                onClick = { controller.launch { selectReceiver(receiver) } },
                                enabled = !ui.busy && !receiver.blocked,
                            ) { Text(if (selected) "Selected" else "Select") }
                        }
                    }
                    if (ui.mode == ConnectMode.Account && ui.signedIn) {
                        TextButton(onClick = { controller.launch { refreshDirectory() } }) { Text("Refresh list") }
                    }

                    Spacer(Modifier.height(8.dp))
                    Text("Pair as guest", style = MaterialTheme.typography.titleMedium)
                    Text("Enter the 8-digit code shown on the TV. This access is temporary.")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = code,
                            onValueChange = { value -> code = value.filter { it.isDigit() }.take(8) },
                            label = { Text("TV code") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(
                            onClick = { controller.launch { pairGuest(code) } },
                            enabled = !ui.busy && code.length == 8,
                        ) { Text("Pair") }
                    }

                    val selected = ui.selectedReceiver
                    if (selected != null) {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            "Selected TV: ${selected.name.ifBlank { "Rooster TV" }}",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        ui.snapshot?.let { snapshot ->
                            Text("State: ${snapshot.availability.ifBlank { "unknown" }} | revision ${snapshot.revision}")
                            snapshot.current?.let { current ->
                                val title = current.preview?.title?.takeIf { it.isNotBlank() } ?: "TV playback"
                                Text("Now: $title | ${current.state ?: "unknown"} | ${formatConnectTime(current.positionMs)}")
                            }
                            snapshot.occupiedBy?.let { busyBy -> Text("Occupied by: $busyBy") }
                            snapshot.pending?.let { pending ->
                                Text("Request: ${pending.status ?: "pending"}")
                            }
                        }
                        if (ui.waitingForApproval) {
                            Text("Waiting for approval on the TV. The TV keeps playing until someone approves.")
                            val pendingId = ui.snapshot?.pending?.pendingId
                            if (pendingId != null) {
                                TextButton(onClick = { controller.launch { cancelPending() } }) { Text("Cancel request") }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { controller.launch { sendCurrentStream() } },
                                enabled = !ui.busy,
                            ) { Text("Send this stream") }
                            OutlinedButton(
                                onClick = { controller.launch { playUsingTv() } },
                                enabled = !ui.busy,
                            ) { Text("Play using TV") }
                        }
                        ui.localPlayback.title?.let { title ->
                            Text(
                                "Phone item: $title at ${formatConnectTime(ui.localPlayback.positionMs)}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        if (ui.mode == ConnectMode.Guest) {
                            Text(
                                "Play using TV needs approval on the TV. Guest watch data stays with the guest.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    Text("Rooster TV Remote", style = MaterialTheme.typography.titleMedium)
                    Text("The remote works without playing anything on the phone.")
                    val readyForRemote = ui.selectedReceiver != null
                    if (!readyForRemote) {
                        Text("Select a TV or pair with a code first.")
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(onClick = { controller.launch { navigate("up") } }, enabled = !ui.busy) { Text("Up") }
                            OutlinedButton(onClick = { controller.launch { navigate("down") } }, enabled = !ui.busy) { Text("Down") }
                            OutlinedButton(onClick = { controller.launch { navigate("left") } }, enabled = !ui.busy) { Text("Left") }
                            OutlinedButton(onClick = { controller.launch { navigate("right") } }, enabled = !ui.busy) { Text("Right") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(onClick = { controller.launch { navigate("select") } }, enabled = !ui.busy) { Text("Select") }
                            OutlinedButton(onClick = { controller.launch { navigate("back") } }, enabled = !ui.busy) { Text("Back") }
                            OutlinedButton(onClick = { controller.launch { navigate("appHome") } }, enabled = !ui.busy) { Text("Home") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(onClick = { controller.launch { setPlaying(true) } }, enabled = !ui.busy) { Text("Play") }
                            OutlinedButton(onClick = { controller.launch { setPlaying(false) } }, enabled = !ui.busy) { Text("Pause") }
                            OutlinedButton(onClick = { controller.launch { seekBy(-10_000L) } }, enabled = !ui.busy) { Text("-10s") }
                            OutlinedButton(onClick = { controller.launch { seekBy(10_000L) } }, enabled = !ui.busy) { Text("+10s") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(onClick = { controller.launch { stopPlayback() } }, enabled = !ui.busy) { Text("Stop") }
                            OutlinedButton(onClick = { controller.launch { goLive() } }, enabled = !ui.busy) { Text("Go live") }
                            OutlinedButton(onClick = { controller.launch { showInfo() } }, enabled = !ui.busy) { Text("Info") }
                            OutlinedButton(onClick = { controller.launch { dismissInfo() } }, enabled = !ui.busy) { Text("Close info") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(onClick = { controller.launch { cancelNext() } }, enabled = !ui.busy) { Text("Cancel next") }
                            OutlinedButton(onClick = { controller.launch { setRate(0.5) } }, enabled = !ui.busy) { Text("0.5x") }
                            OutlinedButton(onClick = { controller.launch { setRate(1.0) } }, enabled = !ui.busy) { Text("1x") }
                            OutlinedButton(onClick = { controller.launch { setRate(1.5) } }, enabled = !ui.busy) { Text("1.5x") }
                            OutlinedButton(onClick = { controller.launch { setRate(2.0) } }, enabled = !ui.busy) { Text("2x") }
                        }
                        if (ui.snapshot?.allowedActions?.contains("setQuality") == true) {
                            OutlinedButton(
                                onClick = { controller.launch { setQuality("auto") } },
                                enabled = !ui.busy,
                            ) { Text("Auto quality") }
                        }
                        ui.snapshot?.current?.let { current ->
                            if (current.nextOffered) {
                                Text(
                                    "The TV is offering the next episode. It will not advance until the TV confirms.",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            current.tracks?.audio?.takeIf { it.isNotEmpty() }?.let { tracks ->
                                Text("Audio track on the TV", style = MaterialTheme.typography.labelLarge)
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    tracks.forEach { track ->
                                        val label = track.label?.takeIf { it.isNotBlank() }
                                            ?: track.language?.takeIf { it.isNotBlank() }
                                            ?: track.id
                                        if (track.selected) {
                                            Button(onClick = {}, enabled = false) { Text(label) }
                                        } else {
                                            OutlinedButton(
                                                onClick = { controller.launch { setAudioTrack(track.id) } },
                                                enabled = !ui.busy,
                                            ) { Text(label) }
                                        }
                                    }
                                }
                            }
                            current.tracks?.subtitles?.takeIf { it.isNotEmpty() }?.let { tracks ->
                                Text("Subtitles on the TV", style = MaterialTheme.typography.labelLarge)
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    OutlinedButton(
                                        onClick = { controller.launch { setSubtitleTrack(null) } },
                                        enabled = !ui.busy,
                                    ) { Text("Off") }
                                    tracks.forEach { track ->
                                        val label = track.label?.takeIf { it.isNotBlank() }
                                            ?: track.language?.takeIf { it.isNotBlank() }
                                            ?: track.id
                                        if (track.selected) {
                                            Button(onClick = {}, enabled = false) { Text(label) }
                                        } else {
                                            OutlinedButton(
                                                onClick = { controller.launch { setSubtitleTrack(track.id) } },
                                                enabled = !ui.busy,
                                            ) { Text(label) }
                                        }
                                    }
                                }
                            }
                        }
                        ui.lastCommand?.let { line -> Text(line, style = MaterialTheme.typography.bodySmall) }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(onClick = { controller.launch { disconnectPhone() } }, enabled = !ui.busy) { Text("Disconnect phone") }
                            if (ui.mode == ConnectMode.Account) {
                                OutlinedButton(onClick = { controller.launch { endGuestSession() } }, enabled = !ui.busy) { Text("End guest session") }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(onClick = { controller.launch { refreshSnapshot() } }, enabled = !ui.busy && ui.mode == ConnectMode.Account || !ui.busy) { Text("Refresh state") }
                            if (ui.mode == ConnectMode.Account) {
                                OutlinedButton(onClick = { controller.launch { renewLease() } }, enabled = !ui.busy) { Text("Renew control") }
                                OutlinedButton(onClick = { controller.launch { blockThisPhoneOnReceiver() } }, enabled = !ui.busy) { Text("Block this phone") }
                                OutlinedButton(onClick = { controller.launch { removeSelectedReceiver() } }, enabled = !ui.busy) { Text("Remove TV") }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatConnectTime(ms: Long): String {
    val totalSeconds = (ms.coerceAtLeast(0L)) / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0) "$hours:${minutes.toString().padStart(2, '0')}:${seconds.toString().padStart(2, '0')}"
    else "$minutes:${seconds.toString().padStart(2, '0')}"
}
