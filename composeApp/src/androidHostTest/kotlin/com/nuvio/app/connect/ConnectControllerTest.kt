package com.nuvio.app.connect

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

private class FakeConnectApi : ConnectApi {
    var directoryResult = DirectoryResult(
        receivers = listOf(
            ReceiverSummary(
                receiverId = "rcv_living", name = "Living Room", platform = "androidtv",
                presence = "online", status = "available", capabilities = ConnectCapabilities(),
            ),
            ReceiverSummary(
                receiverId = "rcv_offline", name = "Bedroom", platform = "androidtv",
                presence = "offline", status = "offline",
            ),
        ),
    )
    val calls = mutableListOf<String>()
    val acquireBodies = mutableListOf<JsonObject>()
    var rejectInteractiveAcquire: Throwable? = null
    var lastDirectoryControllerId: String? = "unset"
    val prepareBodies = mutableListOf<JsonObject>()
    val mediaReferenceBodies = mutableListOf<JsonObject>()
    val commandBodies = mutableListOf<JsonObject>()
    var directoryCalls = 0
    var mediaRefCounter = 0
    var registerMediaReferenceError: Throwable? = null

    var snapshot = ConnectSnapshot(
        revision = 4, stateRevision = 4, occupancyRevision = 2, generation = "gen_1",
        availability = "ready",
    )
    var acquireResult = LeaseResult(
        status = "granted",
        lease = LeaseInfo(leaseId = "lease_1", kind = "interactive", expiresAtMs = Long.MAX_VALUE / 4),
        occupancyRevision = 2, stateRevision = 5,
    )
    var prepareResult = PrepareResult(
        pendingId = "pnd_1", status = "prepared", expiresAtMs = 9_999_999_999_999L,
        decisionDeadlineMs = null, preparedExpiresAtMs = 9_999_999_999_999L,
        occupancyRevision = 2, stateRevision = 6,
    )
    var waitSnapshots: ArrayDeque<ConnectSnapshot> = ArrayDeque()
    var stateQueue: ArrayDeque<ConnectSnapshot> = ArrayDeque()
    var waitErrorOnce: Throwable? = null
    var waitCancels: Boolean = false
    var waitCalls = 0
    var commitResult = CommitResult(sessionId = "sess_1", itemId = "item_1", stateRevision = 8)
    var commitBodies = mutableListOf<JsonObject>()
    var commitError: Throwable? = null
    var failOpenAfterCommit: Boolean = false
    var commitConfirmsPlayback: Boolean = true
    var onCommit: (() -> Unit)? = null
    var lastTokenUsed: String? = null
    var claimToken: String? = "unused"
    var claimResult = GuestGrantResult(
        grantId = "grt_1", receiverId = "rcv_guest", generation = "gen_guest",
        receiverName = "Guest TV", guestLabel = "Guest", grantToken = "gg_secret_token",
        allowedActions = listOf("handoff", "local", "control"),
    )

    override suspend fun directory(accountToken: String, controllerId: String?): DirectoryResult {
        directoryCalls += 1
        calls += "directory"
        lastTokenUsed = accountToken
        lastDirectoryControllerId = controllerId
        return directoryResult
    }

    override suspend fun claimGuest(accountToken: String?, body: JsonObject): GuestGrantResult {
        calls += "claimGuest"
        claimToken = accountToken
        assertEquals("12345678", body["code"]?.jsonPrimitive?.content)
        return claimResult
    }

    override suspend fun acquire(token: String, body: JsonObject): LeaseResult {
        calls += "acquire"
        lastTokenUsed = token
        acquireBodies += body
        val purpose = body["purpose"]?.jsonPrimitive?.content
        if (purpose == null) rejectInteractiveAcquire?.let { throw it }
        if (purpose == "request") {
            return acquireResult.copy(lease = LeaseInfo(leaseId = "lease_req", kind = "request", expiresAtMs = Long.MAX_VALUE / 4))
        }
        return acquireResult
    }

    override suspend fun renew(token: String, body: JsonObject): LeaseResult = acquireResult.also { calls += "renew" }

    override suspend fun release(token: String, body: JsonObject) {
        calls += "release"
    }

    override suspend fun registerMediaReference(token: String, body: JsonObject): MediaReferenceResult {
        calls += "mediaReference"
        lastTokenUsed = token
        mediaReferenceBodies += body
        registerMediaReferenceError?.let { throw it }
        mediaRefCounter += 1
        return MediaReferenceResult(mediaRef = "mref_$mediaRefCounter", expiresAtMs = 9_999_999_999_999L)
    }

    override suspend fun prepare(token: String, body: JsonObject): PrepareResult {
        calls += "prepare"
        lastTokenUsed = token
        prepareBodies += body
        return prepareResult
    }

    override suspend fun commit(token: String, body: JsonObject): CommitResult {
        calls += "commit"
        commitBodies += body
        onCommit?.invoke()
        commitError?.let { throw it }
        snapshot = if (failOpenAfterCommit) {
            snapshot.copy(
                revision = snapshot.revision + 1,
                stateRevision = commitResult.stateRevision,
                availability = "ready",
                pending = null,
                current = null,
            )
        } else {
            snapshot.copy(
                revision = snapshot.revision + 1,
                stateRevision = commitResult.stateRevision,
                availability = "playing",
                pending = null,
                current = ConnectCurrentState(
                    sessionId = commitResult.sessionId,
                    itemId = commitResult.itemId,
                    state = if (commitConfirmsPlayback) "playing" else "opening",
                    watchConfirmed = commitConfirmsPlayback,
                ),
            )
        }
        return commitResult
    }

    override suspend fun cancel(token: String, body: JsonObject) {
        calls += "cancel"
    }

    override suspend fun command(token: String, body: JsonObject): CommandResult {
        calls += "command"
        commandBodies += body
        return CommandResult(accepted = true, status = "accepted", commandId = body["commandId"]?.jsonPrimitive?.content, seq = 9)
    }

    override suspend fun state(token: String, receiverId: String, controllerId: String?): ConnectSnapshot {
        calls += "state"
        lastTokenUsed = token
        if (receiverId == "rcv_guest" && token == "gg_secret_token") snapshot = snapshot.copy(generation = "gen_guest")
        if (stateQueue.isNotEmpty()) snapshot = stateQueue.removeFirst()
        return snapshot
    }

    override suspend fun waitState(token: String, body: JsonObject): StateResult {
        calls += "waitState"
        waitCalls += 1
        lastTokenUsed = token
        waitErrorOnce?.let { error ->
            waitErrorOnce = null
            throw error
        }
        if (waitCancels) awaitCancellation()
        val next = if (waitSnapshots.isNotEmpty()) waitSnapshots.removeFirst() else snapshot
        snapshot = next
        return StateResult(changed = true, snapshot = next)
    }

    override suspend fun operation(token: String, requestId: String, controllerId: String?): OperationResult {
        calls += "operation"
        return OperationResult(requestId = requestId, status = "pending")
    }

    override suspend fun revoke(token: String, body: JsonObject): RevokeResult {
        calls += "revoke"
        return RevokeResult(revoked = body["scope"]?.jsonPrimitive?.content ?: "")
    }
}

class ConnectControllerTest {
    private fun controller(
        api: FakeConnectApi,
        accountToken: String? = "acct_token_value",
        signedIn: Boolean = true,
        activeProfile: Int = 2,
        events: MutableList<String>? = null,
        onCutover: (suspend () -> Long?)? = null,
        onCutoverFailed: (suspend () -> Unit)? = null,
        onCutoverCommitted: (() -> Unit)? = null,
        localPlayback: ConnectLocalPlayback = ConnectLocalPlayback(),
        mediaSource: ConnectMediaSource? = null,
        confirmTimeoutMs: Long = 45_000L,
        confirmPollMs: Long = 250L,
        scope: CoroutineScope? = null,
    ) = ConnectController(
        api = api,
        scope = scope ?: kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob()),
        accountToken = { accountToken },
        signedIn = { signedIn },
        activeProfileId = { activeProfile },
        controllerId = "phone_test",
        installationId = "install_test_12345678",
        installationSecret = "sec_test_0123456789abcdef0123456789abcdef",
        nowMs = { 1_800_000_000_000L },
        localPlayback = { localPlayback },
        mediaSource = { mediaSource },
        onCutover = { events?.add("cutover"); onCutover?.invoke() },
        onCutoverFailed = { events?.add("restore"); onCutoverFailed?.invoke() },
        onCutoverCommitted = { events?.add("committed"); onCutoverCommitted?.invoke() },
        confirmTimeoutMs = confirmTimeoutMs,
        confirmPollMs = confirmPollMs,
    )

    @Test
    fun accountDirectoryThenGuestClaimKeepsTokenPrivateAndClearsDirectory() = runTest {
        val api = FakeConnectApi()
        val c = controller(api)
        c.openSheet()
        assertEquals(1, api.directoryCalls)
        assertEquals(2, c.snapshot().directory.size)
        assertEquals("acct_token_value", api.lastTokenUsed)

        c.pairGuest("1234 5678")
        assertEquals(ConnectMode.Guest, c.snapshot().mode)
        assertEquals("Guest", c.snapshot().guestLabel)
        assertEquals("rcv_guest", c.snapshot().selectedReceiver?.receiverId)
        assertEquals("gen_guest", c.snapshot().generation)
        assertTrue(c.snapshot().directory.isEmpty())
        assertFalse(c.snapshot().toString().contains("gg_secret_token"))
        assertEquals("acct_token_value", api.claimToken)

        c.refreshDirectory()
        assertEquals(1, api.directoryCalls, "Guest mode must not read the account directory")
        assertTrue(c.snapshot().directory.isEmpty())

        c.leaveGuest()
        assertEquals(ConnectMode.Account, c.snapshot().mode)
        assertNull(c.snapshot().selectedReceiver)
        assertTrue(c.snapshot().guestLabel == null)
    }

    @Test
    fun guestPairRestartsObserverAfterAuthFailure() = runTest {
        val api = FakeConnectApi()
        api.waitErrorOnce = ConnectApiException("AUTH_REQUIRED", "Sign in or pair again.")
        api.waitCancels = true
        val c = controller(api, scope = backgroundScope)
        c.updateForeground(true)
        c.openSheet()
        c.pairGuest("1234 5678")
        runCurrent()
        assertEquals(1, api.waitCalls)
        assertNull(c.snapshot().lease)

        // A new guest pairing must start the observer again after the auth failure stopped it.
        c.pairGuest("1234 5678")
        runCurrent()
        assertEquals(2, api.waitCalls)
    }

    @Test
    fun handoffWaitsForTvApprovalThenCutoverPrecedesCommit() = runTest {
        val api = FakeConnectApi()
        val events = mutableListOf<String>()
        api.onCommit = { events.add("commit") }
        api.prepareResult = api.prepareResult.copy(
            pendingId = "pnd_wait", status = "awaiting_consent",
            requiredApprovals = listOf("replacePlayback"), stateRevision = 6,
        )
        val ready = ConnectSnapshot(
            revision = 5, stateRevision = 5, occupancyRevision = 2, generation = "gen_1",
            availability = "ready",
        )
        val awaiting = ConnectSnapshot(
            revision = 7, stateRevision = 12, occupancyRevision = 2, generation = "gen_1",
            availability = "ready",
            pending = ConnectPendingState(pendingId = "pnd_wait", status = "awaiting_consent", approvalNeeded = true),
        )
        val prepared = ConnectSnapshot(
            revision = 8, stateRevision = 13, occupancyRevision = 2, generation = "gen_1",
            availability = "ready",
            pending = ConnectPendingState(pendingId = "pnd_wait", status = "prepared"),
        )
        api.stateQueue.addLast(ConnectSnapshot(revision = 4, stateRevision = 4, occupancyRevision = 2, generation = "gen_1", availability = "ready"))
        api.stateQueue.addLast(ready)
        api.stateQueue.addLast(awaiting)
        api.waitSnapshots.addLast(prepared)
        val c = controller(api, events = events)
        c.selectReceiver(api.directoryResult.receivers.first())
        val session = c.sendCurrentStream(
            ConnectTransferIntent(
                mode = "handoff",
                content = ConnectContent(kind = "episode", catalogId = "series-9", videoId = "series-9:s1e4", season = 1, episode = 4),
                positionMs = 1_122_000L,
                playing = true,
                preview = ConnectPreview(title = "Episode 4"),
                mediaRef = "item-ref-4",
            ),
        )
        assertNotNull(session)
        assertEquals("sess_1", session.sessionId)
        assertEquals("item_1", session.itemId)
        assertEquals(listOf("cutover", "commit", "committed"), events)
        assertEquals("13", api.commitBodies.single()["stateRevision"]?.jsonPrimitive?.content)
        val prepare = api.prepareBodies.single()
        assertEquals("handoff", prepare["mode"]?.jsonPrimitive?.content)
        assertEquals("2", prepare["profileId"]?.jsonPrimitive?.content)
        assertEquals("1122000", prepare["positionMs"]?.jsonPrimitive?.content)
        assertEquals("item-ref-4", prepare["mediaRef"]?.jsonPrimitive?.content)
        assertEquals("item_1", c.snapshot().activeSession?.itemId)
        assertNull(c.snapshot().pendingStatus)
    }

    @Test
    fun tvOpenFailureAfterCommitRestoresLocalPlayback() = runTest {
        val api = FakeConnectApi()
        val events = mutableListOf<String>()
        api.onCommit = { events.add("commit") }
        api.failOpenAfterCommit = true
        val c = controller(api, events = events, confirmTimeoutMs = 200L, confirmPollMs = 5L)
        c.selectReceiver(api.directoryResult.receivers.first())
        val error = assertFailsWith<ConnectApiException> {
            c.sendCurrentStream(
                ConnectTransferIntent(
                    mode = "handoff",
                    content = ConnectContent(kind = "movie", catalogId = "movie-1", videoId = "movie-1"),
                    positionMs = 42_000L,
                    playing = true,
                    preview = ConnectPreview(title = "Movie"),
                    mediaRef = "movie-ref",
                ),
            )
        }
        assertEquals("UNAVAILABLE", error.code)
        assertEquals(listOf("cutover", "commit", "restore"), events)
        assertNull(c.snapshot().activeSession)
        assertTrue(c.snapshot().error?.contains("restored") == true)
    }

    @Test
    fun fullHandoffOpenFailureNeverRestoresLocalPlayback() = runTest {
        val api = FakeConnectApi()
        val events = mutableListOf<String>()
        api.onCommit = { events.add("commit") }
        api.failOpenAfterCommit = true
        val c = controller(api, events = events, confirmTimeoutMs = 200L, confirmPollMs = 5L)
        c.selectReceiver(api.directoryResult.receivers.first())
        val error = assertFailsWith<ConnectApiException> {
            c.sendCurrentStream(
                ConnectTransferIntent(
                    mode = "handoff",
                    content = ConnectContent(kind = "movie", catalogId = "movie-1", videoId = "movie-1"),
                    positionMs = 42_000L,
                    playing = true,
                    preview = ConnectPreview(title = "Movie"),
                    mediaRef = "movie-ref",
                ),
                fullHandoff = true,
            )
        }
        assertEquals("UNAVAILABLE", error.code)
        assertEquals(listOf("cutover", "commit"), events)
        assertFalse(error.message.contains("restored"))
        assertFalse(api.calls.contains("command"), "Full handoff must not stop a slow TV")
    }

    @Test
    fun fullHandoffUnconfirmedDoesNotStopTvOrRestorePhone() = runTest {
        val api = FakeConnectApi()
        val events = mutableListOf<String>()
        api.onCommit = { events.add("commit") }
        api.commitConfirmsPlayback = false
        val c = controller(api, events = events, confirmTimeoutMs = 100L, confirmPollMs = 5L)
        c.selectReceiver(api.directoryResult.receivers.first())
        val error = assertFailsWith<ConnectApiException> {
            c.sendCurrentStream(
                ConnectTransferIntent(
                    mode = "handoff",
                    content = ConnectContent(kind = "movie", catalogId = "movie-1", videoId = "movie-1"),
                    positionMs = 0L,
                    playing = true,
                    preview = ConnectPreview(title = "Movie"),
                    mediaRef = "movie-ref",
                ),
                fullHandoff = true,
            )
        }
        assertEquals("UNAVAILABLE", error.code)
        assertEquals(listOf("cutover", "commit"), events)
        assertFalse(error.message.contains("restored"))
        assertFalse(api.calls.contains("command"), "A slow TV must not receive a stop")
    }

    @Test
    fun failedCommitRestoresLocalPlaybackAndCancelsRequest() = runTest {
        val api = FakeConnectApi()
        val events = mutableListOf<String>()
        api.onCommit = { events.add("commit") }
        api.commitError = ConnectApiException("UNAVAILABLE", "TV unreachable")
        val c = controller(api, events = events)
        c.selectReceiver(api.directoryResult.receivers.first())
        try {
            c.sendCurrentStream(
                ConnectTransferIntent(
                    mode = "handoff",
                    content = ConnectContent(kind = "movie", catalogId = "movie-1", videoId = "movie-1"),
                    positionMs = 42_000L,
                    playing = true,
                    preview = ConnectPreview(title = "Movie"),
                    mediaRef = "movie-ref",
                ),
            )
            fail("Expected commit failure")
        } catch (error: ConnectApiException) {
            assertEquals("UNAVAILABLE", error.code)
        }
        assertEquals(listOf("cutover", "commit", "restore"), events)
        assertTrue(api.calls.contains("cancel"), "A failed commit must release the prepared request")
        assertNull(c.snapshot().activeSession)
    }

    @Test
    fun declinedApprovalDoesNotCutOverOrCommit() = runTest {
        val api = FakeConnectApi()
        val events = mutableListOf<String>()
        api.prepareResult = api.prepareResult.copy(
            pendingId = "pnd_declined", status = "awaiting_consent",
            requiredApprovals = listOf("replacePlayback"), stateRevision = 6,
        )
        api.snapshot = ConnectSnapshot(
            revision = 5, stateRevision = 6, occupancyRevision = 2, generation = "gen_1",
            availability = "ready",
            pending = ConnectPendingState(pendingId = "pnd_declined", status = "awaiting_consent", approvalNeeded = true),
        )
        api.waitSnapshots.addLast(
            ConnectSnapshot(
                revision = 6, stateRevision = 7, occupancyRevision = 2, generation = "gen_1",
                availability = "ready",
                pending = ConnectPendingState(pendingId = "pnd_declined", status = "declined"),
            ),
        )
        val c = controller(api, events = events)
        c.selectReceiver(api.directoryResult.receivers.first())
        try {
            c.sendCurrentStream(
                ConnectTransferIntent(
                    mode = "handoff",
                    content = ConnectContent(kind = "movie", catalogId = "movie-1", videoId = "movie-1"),
                    positionMs = 0L,
                    playing = false,
                    preview = ConnectPreview(title = "Movie"),
                    mediaRef = "movie-ref",
                ),
            )
            fail("Expected declined approval to fail")
        } catch (error: ConnectApiException) {
            assertEquals("EXPIRED", error.code)
        }
        assertTrue(events.isEmpty(), "Cutover must not run when the TV declines")
        assertTrue(api.commitBodies.isEmpty(), "Commit must not run when the TV declines")
        assertNull(c.snapshot().activeSession)
    }

    @Test
    fun guestLocalPrepareNeverSendsHostProfileOrAccountToken() = runTest {
        val api = FakeConnectApi()
        api.snapshot = ConnectSnapshot(
            revision = 1, stateRevision = 2, occupancyRevision = 1, generation = "gen_guest",
            availability = "ready",
        )
        val c = controller(api, signedIn = false, accountToken = null, activeProfile = 7)
        c.pairGuest("12345678")
        assertNull(api.claimToken)
        c.playUsingTv(
            content = ConnectContent(kind = "live", stationId = "fixture:station-12", region = "fixture-west", feed = "main"),
            preview = ConnectPreview(title = "Host Live Channel"),
        )
        assertEquals("gg_secret_token", api.lastTokenUsed)
        val prepare = api.prepareBodies.single()
        assertFalse(prepare.containsKey("profileId"), "Unsigned guest must not send a profile index")
        assertFalse(prepare.containsKey("viewerRef"))
        assertEquals("local", prepare["mode"]?.jsonPrimitive?.content)
        assertFalse(prepare.containsKey("mediaRef"))
        assertEquals(0, api.directoryCalls)
    }

    @Test
    fun protocolBodiesMatchConnectV1Rules() {
        val acquire = ConnectBodies.acquire("rcv_1", "gen_1", "phone_1")
        assertEquals("1", acquire["v"]?.jsonPrimitive?.content)
        assertTrue(acquire["requestId"]?.jsonPrimitive?.content?.startsWith("acq-") == true)
        assertEquals("rcv_1", acquire["receiverId"]?.jsonPrimitive?.content)
        assertFalse(acquire.containsKey("profileId"))

        val next = ConnectNext(
            ref = "next-ref-5",
            content = ConnectContent(kind = "episode", catalogId = "series-9", videoId = "series-9:s1e5", season = 1, episode = 5),
            mediaRef = "next-media",
            preview = ConnectPreview(title = "Episode 5"),
        )
        val local = ConnectBodies.prepare(
            receiverId = "rcv_1", generation = "gen_1", controllerId = "phone_1", leaseId = "lease_1",
            mode = "local", occupancyRevision = 3,
            content = ConnectContent(kind = "live", stationId = "fixture:station-12", region = "fixture-west", feed = "main"),
            positionMs = 900L, mediaRef = "must-not-leak", next = next, preview = ConnectPreview(title = "Channel"),
        )
        assertEquals("local", local["mode"]?.jsonPrimitive?.content)
        assertFalse(local.containsKey("mediaRef"), "Local mode must not carry a media link")
        assertFalse(local.containsKey("next"), "Local mode must not carry a prepared next item")
        assertFalse(local.containsKey("positionMs"), "Local mode uses the TV position")
        assertFalse(local.toString().contains("must-not-leak"))

        val handoff = ConnectBodies.prepare(
            receiverId = "rcv_1", generation = "gen_1", controllerId = "phone_1", leaseId = "lease_1",
            mode = "handoff", occupancyRevision = 3,
            content = ConnectContent(kind = "episode", catalogId = "series-9", videoId = "series-9:s1e4", season = 1, episode = 4),
            positionMs = 1_122_000L, mediaRef = "item-ref-4", next = next,
            preview = ConnectPreview(title = "Episode 4"), profileId = 2,
        )
        assertEquals("handoff", handoff["mode"]?.jsonPrimitive?.content)
        assertEquals("1122000", handoff["positionMs"]?.jsonPrimitive?.content)
        assertEquals("2", handoff["profileId"]?.jsonPrimitive?.content)
        assertTrue(handoff.containsKey("mediaRef"))
        assertTrue(handoff.containsKey("next"))
        assertEquals("item-ref-4", handoff["mediaRef"]?.jsonPrimitive?.content)
        val content = handoff["content"] as JsonObject
        assertEquals("episode", content["kind"]?.jsonPrimitive?.content)
        assertEquals("4", content["episode"]?.jsonPrimitive?.content)

        val command = ConnectBodies.command(
            receiverId = "rcv_1", generation = "gen_1", controllerId = "phone_1", leaseId = "lease_1",
            action = "up", args = kotlinx.serialization.json.buildJsonObject { put("screenRevision", 1) },
        )
        assertFalse(command.containsKey("expectedSessionId"))
        assertEquals("up", command["action"]?.jsonPrimitive?.content)
        val commandId = command["commandId"]?.jsonPrimitive?.content
        assertTrue(commandId != null && commandId.startsWith("cmd-"))
    }

    @Test
    fun handoffCommitsFinalNativePositionAfterRelease() = runTest {
        val api = FakeConnectApi()
        val content = ConnectContent(kind = "movie", catalogId = "movie-1", videoId = "movie-1")
        val c = controller(api,
            localPlayback = ConnectLocalPlayback(content = content, positionMs = 42000L, playing = true),
            onCutover = { 69000L })
        c.selectReceiver(api.directoryResult.receivers.first())
        assertNotNull(c.sendCurrentStream(ConnectTransferIntent(mode = "handoff", content = content,
            positionMs = 42000L, playing = true, mediaRef = "movie-ref")))
        assertEquals("42000", api.prepareBodies.single()["positionMs"]?.jsonPrimitive?.content)
        assertEquals("69000", api.commitBodies.single()["positionMs"]?.jsonPrimitive?.content)
    }

    @Test
    fun stagedItemDoesNotUseAnotherPlayersFinalPosition() = runTest {
        val api = FakeConnectApi()
        val content = ConnectContent(kind = "movie", catalogId = "movie-1", videoId = "movie-1")
        val c = controller(api,
            localPlayback = ConnectLocalPlayback(content = content, positionMs = 42000L, staged = true),
            onCutover = { 69000L })
        c.selectReceiver(api.directoryResult.receivers.first())
        assertNotNull(c.sendCurrentStream(ConnectTransferIntent(mode = "handoff", content = content,
            positionMs = 42000L, playing = true, mediaRef = "movie-ref")))
        assertEquals("42000", api.commitBodies.single()["positionMs"]?.jsonPrimitive?.content)
    }

    @Test
    fun releaseFailureNeverCommitsNewPlayback() = runTest {
        val api = FakeConnectApi()
        val c = controller(api, onCutover = { error("Native engine has not closed") })
        c.selectReceiver(api.directoryResult.receivers.first())
        assertFailsWith<ConnectApiException> {
            c.sendCurrentStream(ConnectTransferIntent(mode = "handoff",
                content = ConnectContent(kind = "movie", catalogId = "movie-1", videoId = "movie-1"),
                positionMs = 42000L, playing = true, mediaRef = "movie-ref"))
        }
        assertTrue(api.commitBodies.isEmpty())
        assertTrue(api.calls.contains("cancel"))
    }

    @Test
    fun handoffRegistersActiveStreamThenPreparesWithServerMediaRef() = runTest {
        val api = FakeConnectApi()
        val source = ConnectMediaSource(
            url = "https://cdn.example.test/live/master.m3u8?token=abc",
            headers = mapOf(
                "Authorization" to "Bearer provider-secret",
                "X-Playback" to "1",
                "Cookie" to "drop-me",
            ),
        )
        val local = ConnectLocalPlayback(
            content = ConnectContent(kind = "movie", catalogId = "movie-1", videoId = "movie-1"),
            title = "Movie One",
            positionMs = 42_000L,
            playing = true,
            mediaRef = "local-item-handle",
        )
        val c = controller(api, localPlayback = local, mediaSource = source)
        c.selectReceiver(api.directoryResult.receivers.first())
        val session = c.sendCurrentStream()
        assertNotNull(session)
        assertEquals(1, api.mediaReferenceBodies.size)
        assertEquals(1, api.prepareBodies.size)
        assertTrue(api.calls.indexOf("mediaReference") < api.calls.indexOf("prepare"))
        val register = api.mediaReferenceBodies.single()
        val descriptor = register["descriptor"] as JsonObject
        assertEquals("hls", descriptor["kind"]?.jsonPrimitive?.content)
        assertEquals("https://cdn.example.test/live/master.m3u8?token=abc", descriptor["url"]?.jsonPrimitive?.content)
        val headers = descriptor["headers"] as JsonObject
        assertEquals("Bearer provider-secret", headers["Authorization"]?.jsonPrimitive?.content)
        assertEquals("1", headers["X-Playback"]?.jsonPrimitive?.content)
        assertFalse(headers.containsKey("Cookie"), "Only approved headers may leave the phone")
        assertEquals("movie-1", (register["content"] as JsonObject)["videoId"]?.jsonPrimitive?.content)
        assertEquals("acct_token_value", api.lastTokenUsed)

        val prepare = api.prepareBodies.single()
        assertEquals("mref_1", prepare["mediaRef"]?.jsonPrimitive?.content)
        assertEquals("42000", prepare["positionMs"]?.jsonPrimitive?.content)
        val visibleState = c.snapshot().toString()
        assertFalse(visibleState.contains("cdn.example.test"))
        assertFalse(visibleState.contains("provider-secret"))
        assertFalse(visibleState.contains("Authorization"))
    }

    @Test
    fun guestCredentialHeadersFailLocallyBeforeAnyServerRequest() = runTest {
        val api = FakeConnectApi()
        api.snapshot = ConnectSnapshot(
            revision = 1, stateRevision = 2, occupancyRevision = 1, generation = "gen_guest",
            availability = "ready",
        )
        val c = controller(
            api,
            signedIn = false,
            accountToken = null,
            localPlayback = ConnectLocalPlayback(
                content = ConnectContent(kind = "movie", catalogId = "movie-1", videoId = "movie-1"),
                title = "Movie One",
                positionMs = 1_000L,
                playing = true,
            ),
            mediaSource = ConnectMediaSource(
                url = "https://cdn.example.test/movie.m3u8",
                headers = mapOf("Authorization" to "Bearer provider-secret"),
            ),
        )
        c.pairGuest("12345678")
        val error = assertFailsWith<ConnectApiException> { c.sendCurrentStream() }
        assertEquals("UNSUPPORTED_MEDIA", error.code)
        assertTrue(error.message.contains("Play using TV"))
        assertTrue(api.mediaReferenceBodies.isEmpty(), "Credential headers must not be sent for a guest")
        assertTrue(api.prepareBodies.isEmpty())
        assertFalse(c.snapshot().toString().contains("provider-secret"))
    }

    @Test
    fun guestPublicStreamUsesGuestTokenXHeadersAndUserAgent() = runTest {
        val api = FakeConnectApi()
        api.snapshot = ConnectSnapshot(
            revision = 1, stateRevision = 2, occupancyRevision = 1, generation = "gen_guest",
            availability = "ready",
        )
        val c = controller(
            api,
            signedIn = false,
            accountToken = null,
            localPlayback = ConnectLocalPlayback(
                content = ConnectContent(kind = "movie", catalogId = "movie-1", videoId = "movie-1"),
                positionMs = 0L,
            ),
            mediaSource = ConnectMediaSource(
                url = "https://cdn.example.test/movie.mp4",
                headers = mapOf(
                    "X-Playback" to "ok", "User-Agent" to "RoosterTest/1",
                    "Authorization" to "", "Cookie" to "drop-me",
                ),
            ),
        )
        c.pairGuest("12345678")
        assertNotNull(c.sendCurrentStream())
        val descriptor = api.mediaReferenceBodies.single()["descriptor"] as JsonObject
        assertEquals("file", descriptor["kind"]?.jsonPrimitive?.content)
        val headers = descriptor["headers"] as JsonObject
        assertEquals(setOf("X-Playback", "User-Agent"), headers.keys)
        assertEquals("RoosterTest/1", headers["User-Agent"]?.jsonPrimitive?.content)
        assertEquals("gg_secret_token", api.lastTokenUsed)
        assertFalse(api.prepareBodies.single().containsKey("profileId"))
    }

    @Test
    fun mediaRulesRejectUnsafeAddressesAndCastHeaders() {
        val missing = assertFailsWith<ConnectApiException> {
            ConnectMediaRules.descriptorFor(null, isGuest = false)
        }
        assertEquals("INVALID_REQUEST", missing.code)
        val insecure = assertFailsWith<ConnectApiException> {
            ConnectMediaRules.descriptorFor(ConnectMediaSource("http://cdn.example.test/a.m3u8"), isGuest = false)
        }
        assertEquals("UNSUPPORTED_MEDIA", insecure.code)
        val embedded = assertFailsWith<ConnectApiException> {
            ConnectMediaRules.descriptorFor(ConnectMediaSource("https://user:pass@cdn.example.test/a.mp4"), isGuest = false)
        }
        assertEquals("UNSUPPORTED_MEDIA", embedded.code)
        assertEquals("hls", ConnectMediaRules.mediaKind("https://cdn.example.test/x/master.M3U8?token=1"))
        assertEquals("file", ConnectMediaRules.mediaKind("https://cdn.example.test/x/movie.mp4"))

        val lowerHeaders = ConnectMediaRules.descriptorFor(
            ConnectMediaSource(
                url = "https://cdn.example.test/x/master.m3u8",
                headers = mapOf(
                    "authorization" to "Bearer lower",
                    "referer" to "https://ref.example.test/",
                    "user-agent" to "RoosterTest/1",
                    "x-playback-id" to "7",
                    "cookie" to "drop",
                ),
            ),
            isGuest = false,
        ).headers
        assertEquals("Bearer lower", lowerHeaders["Authorization"])
        assertEquals("https://ref.example.test/", lowerHeaders["Referer"])
        assertEquals("RoosterTest/1", lowerHeaders["User-Agent"])
        assertEquals("7", lowerHeaders["X-Playback-Id"])
        assertFalse(lowerHeaders.containsKey("cookie"))
        val guestLowerError = assertFailsWith<ConnectApiException> {
            ConnectMediaRules.descriptorFor(
                ConnectMediaSource(
                    url = "https://cdn.example.test/x/master.m3u8",
                    headers = mapOf("authorization" to "Bearer lower"),
                ),
                isGuest = true,
            )
        }
        assertEquals("UNSUPPORTED_MEDIA", guestLowerError.code)
        val guestRefererError = assertFailsWith<ConnectApiException> {
            ConnectMediaRules.descriptorFor(
                ConnectMediaSource(
                    url = "https://cdn.example.test/x/master.m3u8",
                    headers = mapOf("Referer" to "https://ref.example.test/"),
                ),
                isGuest = true,
            )
        }
        assertEquals("UNSUPPORTED_MEDIA", guestRefererError.code)
        val guestAgentHeaders = ConnectMediaRules.descriptorFor(
            ConnectMediaSource(
                url = "https://cdn.example.test/x/master.m3u8",
                headers = mapOf("user-agent" to "RoosterTest/1", "x-playback-id" to "7", "cookie" to "drop"),
            ),
            isGuest = true,
        ).headers
        assertEquals(mapOf("User-Agent" to "RoosterTest/1", "X-Playback-Id" to "7"), guestAgentHeaders)

        val headerStream = ConnectMediaSource(
            url = "https://cdn.example.test/x/master.m3u8",
            headers = mapOf("Authorization" to "Bearer token"),
        )
        val castError = assertFailsWith<ConnectApiException> {
            ConnectMediaRules.castRequest(headerStream, title = "Movie", isLive = false, startPositionMs = 0L)
        }
        assertEquals("UNSUPPORTED_MEDIA", castError.code)
        val cast = ConnectMediaRules.castRequest(
            ConnectMediaSource("https://cdn.example.test/x/master.m3u8"),
            title = "Movie", isLive = false, startPositionMs = 42_000L,
        )
        assertEquals("application/x-mpegurl", cast.mimeType)
        assertEquals(42_000L, cast.startPositionMs)
    }

    @Test
    fun stateEnvelopeDecodesSnapshot() {
        val envelope = ConnectJson.parseToJsonElement(
            """{"snapshot":{"revision":7,"stateRevision":9,"occupancyRevision":3,"generation":"gen_1","availability":"available","current":null,"occupiedBy":"phone_other","pending":null,"guestGate":false,"pendingCount":0,"allowedActions":["navigate"]},"full":true,"serverTimeMs":1234}""",
        )
        val snapshot = decodeConnectSnapshot(envelope)
        assertEquals(7, snapshot.revision)
        assertEquals(9, snapshot.stateRevision)
        assertEquals("gen_1", snapshot.generation)
        assertEquals("available", snapshot.availability)
        assertEquals("phone_other", snapshot.occupiedBy)
        val direct = decodeConnectSnapshot(ConnectJson.parseToJsonElement("""{"revision":3,"availability":"ready"}"""))
        assertEquals(3, direct.revision)
        assertEquals("ready", direct.availability)
    }

    @Test
    fun extendedRemoteCommandsUseContractFieldNames() = runTest {
        val api = FakeConnectApi()
        api.snapshot = ConnectSnapshot(
            revision = 12, stateRevision = 12, occupancyRevision = 3, generation = "gen_1",
            availability = "playing",
            allowedActions = listOf("setRate", "setQuality", "setAudioTrack", "setSubtitleTrack", "dismissInfo"),
            current = ConnectCurrentState(
                sessionId = "sess_9", itemId = "item_9", state = "playing", positionMs = 60_000L,
                durationMs = 2_700_000L, nextOffered = true, trackRevision = 3,
                audioTrackId = "a-1", subtitleTrackId = "s-1",
                tracks = ConnectTracks(
                    audio = listOf(
                        ConnectTrack(id = "a-1", label = "English", language = "en", selected = true),
                        ConnectTrack(id = "a-2", label = "Hindi", language = "hi"),
                    ),
                    subtitles = listOf(ConnectTrack(id = "s-1", label = "English", language = "en", selected = true)),
                ),
            ),
        )
        val c = controller(api)
        c.selectReceiver(api.directoryResult.receivers.first())
        val tracks = c.snapshot().snapshot?.current?.tracks
        assertNotNull(tracks)
        assertEquals(2, tracks.audio.size)
        assertEquals("a-1", tracks.audio.first { it.selected }.id)

        c.setAudioTrack("a-2")
        c.setSubtitleTrack(null)
        c.setSubtitleTrack("s-1")
        c.setRate(1.5)
        c.setQuality("auto")
        c.dismissInfo()

        val actions = api.commandBodies.map { it["action"]?.jsonPrimitive?.content }
        assertEquals(listOf("setAudioTrack", "setSubtitleTrack", "setSubtitleTrack", "setRate", "setQuality", "dismissInfo"), actions)
        val audioArgs = api.commandBodies[0]["args"] as JsonObject
        assertEquals("a-2", audioArgs["trackId"]?.jsonPrimitive?.content)
        val offArgs = api.commandBodies[1]["args"] as JsonObject
        assertEquals(JsonNull, offArgs["trackId"])
        val subArgs = api.commandBodies[2]["args"] as JsonObject
        assertEquals("s-1", subArgs["trackId"]?.jsonPrimitive?.content)
        val rateArgs = api.commandBodies[3]["args"] as JsonObject
        assertEquals("1.5", rateArgs["rate"]?.jsonPrimitive?.content)
        val qualityArgs = api.commandBodies[4]["args"] as JsonObject
        assertEquals("auto", qualityArgs["qualityId"]?.jsonPrimitive?.content)
        assertTrue((api.commandBodies[5]["args"] as JsonObject).isEmpty())
        assertTrue(api.commandBodies.all { it["expectedSessionId"]?.jsonPrimitive?.content == "sess_9" })
        assertTrue(api.commandBodies.all { it["expectedItemId"]?.jsonPrimitive?.content == "item_9" })
    }

    @Test
    fun remoteCommandsSendExplicitStateAndExpectedItem() = runTest {
        val api = FakeConnectApi()
        api.snapshot = ConnectSnapshot(
            revision = 9, stateRevision = 10, occupancyRevision = 3, generation = "gen_1",
            availability = "playing",
            current = ConnectCurrentState(
                sessionId = "sess_9", itemId = "item_9", state = "playing", positionMs = 60_000L,
                durationMs = 2_700_000L, preview = ConnectPreview(title = "Episode 4"),
            ),
        )
        val c = controller(api)
        c.selectReceiver(api.directoryResult.receivers.first())
        c.setPlaying(false)
        c.seekBy(-10_000L)
        c.stopPlayback()
        assertEquals(3, api.commandBodies.size)
        val pause = api.commandBodies[0]
        assertEquals("setPlaying", pause["action"]?.jsonPrimitive?.content)
        assertEquals("false", pause["args"]?.let { (it as JsonObject)["playing"]?.jsonPrimitive?.content })
        assertEquals("sess_9", pause["expectedSessionId"]?.jsonPrimitive?.content)
        assertEquals("item_9", pause["expectedItemId"]?.jsonPrimitive?.content)
        assertEquals("phone_test", pause["controllerId"]?.jsonPrimitive?.content)
        val seek = api.commandBodies[1]
        assertEquals("seekTo", seek["action"]?.jsonPrimitive?.content)
        assertEquals("50000", (seek["args"] as JsonObject)["positionMs"]?.jsonPrimitive?.content)
        val stop = api.commandBodies[2]
        assertEquals("stop", stop["action"]?.jsonPrimitive?.content)
        assertEquals("sess_9", stop["expectedSessionId"]?.jsonPrimitive?.content)
        val ids = api.commandBodies.mapNotNull { it["commandId"]?.jsonPrimitive?.content }
        assertEquals(3, ids.toSet().size)
        val requestIds = api.commandBodies.mapNotNull { it["requestId"]?.jsonPrimitive?.content }
        assertEquals(3, requestIds.toSet().size)
    }

    @Test
    fun liveHandoffSendsLiveEdgePositionAndSafeIds() = runTest {
        val api = FakeConnectApi()
        val local = ConnectLocalPlayback(
            content = ConnectContent(kind = "live", stationId = "pl-1|news.hd|News Türkiye 1", feed = "main"),
            title = "News",
            positionMs = 123_456L,
            playing = true,
        )
        val c = controller(
            api,
            localPlayback = local,
            mediaSource = ConnectMediaSource(url = "https://cdn.example.test/live/master.m3u8"),
        )
        c.selectReceiver(api.directoryResult.receivers.first())
        assertNotNull(c.sendCurrentStream())
        val expectedStation = "pl-1_news.hd_News_T_rkiye_1"
        val reference = api.mediaReferenceBodies.single()["content"] as JsonObject
        assertEquals(expectedStation, reference["stationId"]?.jsonPrimitive?.content)
        val prepare = api.prepareBodies.single()
        assertEquals(expectedStation, (prepare["content"] as JsonObject)["stationId"]?.jsonPrimitive?.content)
        // The service rejects any non-zero position for live TV.
        assertEquals("0", prepare["positionMs"]?.jsonPrimitive?.content)
        assertEquals("0", api.commitBodies.single()["positionMs"]?.jsonPrimitive?.content)
    }

    @Test
    fun guestOnBusyTvFallsBackToRequestLeaseAndPromotesAfterCommit() = runTest {
        val api = FakeConnectApi()
        api.snapshot = ConnectSnapshot(
            revision = 1, stateRevision = 2, occupancyRevision = 1, generation = "gen_guest",
            availability = "ready",
        )
        api.rejectInteractiveAcquire = ConnectApiException("NOT_ALLOWED", "Use a request-only connection on a busy TV.")
        val c = controller(api, signedIn = false, accountToken = null)
        c.pairGuest("12345678")
        assertNotNull(
            c.playUsingTv(
                content = ConnectContent(kind = "live", stationId = "fixture:station-12", feed = "main"),
                preview = ConnectPreview(title = "Host Live Channel"),
            ),
        )
        assertEquals(listOf(null, "request"), api.acquireBodies.map { it["purpose"]?.jsonPrimitive?.content })
        assertEquals("lease_req", api.prepareBodies.single()["leaseId"]?.jsonPrimitive?.content)
        assertEquals("lease_req", api.commitBodies.single()["leaseId"]?.jsonPrimitive?.content)
        assertEquals("interactive", c.snapshot().lease?.kind)
    }

    @Test
    fun wireIdsLanguagesAndProfileNameAreNormalised() {
        assertEquals("pl-1_news.hd_News_T_rkiye_1", ConnectIds.safe("pl-1|news.hd|News Türkiye 1"))
        assertEquals("id_stalker_42", ConnectIds.safe("id|stalker|42"))
        assertEquals("x-foo", ConnectIds.safe("-foo"))
        assertEquals("a_b", ConnectIds.safe("a || b"))
        assertNull(ConnectIds.safe("   "))
        assertTrue((ConnectIds.safe("x".repeat(200)) ?: "").length == 96)
        assertEquals("en", ConnectIds.language("English"))
        assertEquals("en-us", ConnectIds.language("en_US"))
        assertEquals("pt-br", ConnectIds.language("PT-br"))
        assertEquals("und", ConnectIds.language("und-x"))
        assertNull(ConnectIds.language("not a language"))
        assertEquals(47, ConnectIds.text("Profile ".repeat(20))?.length)
        assertNull(ConnectIds.text("\u0001\u0002"))

        val prepare = ConnectBodies.prepare(
            receiverId = "rcv_1", generation = "gen_1", controllerId = "phone_1", leaseId = "lease_1",
            mode = "handoff", occupancyRevision = 1,
            content = ConnectContent(kind = "live", stationId = "pl|live channel", feed = "main"),
            positionMs = 0L, mediaRef = "mref_1", audioLanguage = "English", profileName = "Long profile ".repeat(10),
        )
        assertEquals("en", prepare["audioLanguage"]?.jsonPrimitive?.content)
        assertTrue((prepare["profileName"]?.jsonPrimitive?.content ?: "").length <= 48)
        assertEquals("pl_live_channel", (prepare["content"] as JsonObject)["stationId"]?.jsonPrimitive?.content)
        val claim = ConnectBodies.guestClaim("phone_1", "sec_test_0123456789abcdef0123456789abcdef", code = "12345678", profileName = "p".repeat(90))
        assertTrue((claim["profileName"]?.jsonPrimitive?.content ?: "").length <= 48)
    }

    @Test
    fun directoryNamesThisControllerSoBlockedTvsAreReported() = runTest {
        val api = FakeConnectApi()
        val c = controller(api)
        c.openSheet()
        assertEquals("phone_test", api.lastDirectoryControllerId)
    }

    @Test
    fun fullHandoffTurnsOnWithConnectionAndEndsOrSeparates() = runTest {
        val api = FakeConnectApi()
        val c = controller(api)
        assertFalse(c.snapshot().handoffActive)
        c.selectReceiver(api.directoryResult.receivers.first())
        assertTrue(c.snapshot().handoffActive, "Selecting a TV turns full handoff on")
        c.endHandoff()
        assertFalse(c.snapshot().handoffActive)
        assertNotNull(c.snapshot().selectedReceiver, "Ending handoff keeps the TV for the remote")
        c.startHandoff()
        assertTrue(c.snapshot().handoffActive)

        c.separateFromTv()
        assertFalse(c.snapshot().handoffActive)
        assertNull(c.snapshot().selectedReceiver)

        c.pairGuest("12345678")
        assertTrue(c.snapshot().handoffActive, "A guest pairing turns full handoff on")
        c.separateFromTv()
        assertFalse(c.snapshot().handoffActive)
        assertNull(c.snapshot().selectedReceiver)
        assertEquals(ConnectMode.Account, c.snapshot().mode)
    }

    @Test
    fun directoryCollapsesStaleDuplicateReceivers() {
        val stale = ReceiverSummary(
            receiverId = "rcv_old", name = "AOSP TV on x86", platform = "android", product = "sdk_gphone",
            presence = "offline", status = "offline", lastContactAtMs = 100L,
        )
        val live = stale.copy(
            receiverId = "rcv_new", presence = "online", status = "available", lastContactAtMs = 200L,
        )
        val otherOnline = stale.copy(
            receiverId = "rcv_other", presence = "online", status = "available", lastContactAtMs = 300L,
        )
        assertEquals(listOf("rcv_new"), collapseDuplicateReceivers(listOf(live, stale)).map { it.receiverId })
        assertEquals(listOf("rcv_old"), collapseDuplicateReceivers(listOf(stale)).map { it.receiverId })
        assertEquals(
            listOf("rcv_new", "rcv_other"),
            collapseDuplicateReceivers(listOf(live, otherOnline)).map { it.receiverId },
        )
    }
}
