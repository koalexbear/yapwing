package chat.untethered.android

import android.app.Application
import android.content.Intent
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel as UpdateChannel
import org.json.JSONObject
import org.matrix.rustcomponents.sdk.*
import uniffi.matrix_sdk_ui.TimelineEventShieldStateCode
import uniffi.ruma_events.messageLikeEventTypeFromString
import uniffi.ruma_events.stateEventTypeFromString

internal enum class CallEntry {
    Voice, Video, Join, JoinMuted;

    val joinOnly get() = this == Join || this == JoinMuted
}

internal class CallController(
    private val app: Application,
    private val client: Client,
    private val scope: CoroutineScope,
    private val changed: () -> Unit,
    private val notify: (String) -> Unit,
    private val quiet: () -> Boolean,
) {
    var active by mutableStateOf<AndroidCall?>(null)
        private set

    var offer by mutableStateOf<CallOffer?>(null)
        private set

    private val watches = mutableMapOf<String, List<TaskHandle>>()
    // Rooms whose first call we looked up, and the rings we have seen.
    private val caughtUp = mutableSetOf<String>()
    private val heard = mutableSetOf<String>()
    // Rings declined on another of our devices, maybe before we heard them here.
    private val declined = mutableSetOf<String>()
    private var expiry: Job? = null

    fun rooms(channels: List<Channel>) {
        val dms =
            channels
                .filter {
                    it.direct &&
                        !it.invited &&
                        it.encryption == uniffi.matrix_sdk_base.EncryptionState.ENCRYPTED
                }
                .map { it.id }
                .toSet()
        for (id in watches.keys - dms) watches.remove(id)?.forEach {
            it.cancel()
            it.close()
        }
        for (id in dms - watches.keys) client.getRoom(id)?.use { room ->
            watches[id] = listOf(
                room.subscribeToMessageLikeEvents(
                    messageLikeEventTypeFromString(CALL_RING),
                    object : RoomMessageLikeEventsListener {
                        override fun onEvent(event: RoomMessageLikeEvent) {
                            val ring =
                                runCatching { CallSignal.offer(id, client.userId(), event) }
                                    .getOrNull() ?: return
                            scope.launch { hear(ring) }
                        }
                    },
                ),
                room.subscribeToMessageLikeEvents(
                    messageLikeEventTypeFromString(CALL_DECLINE),
                    object : RoomMessageLikeEventsListener {
                        override fun onEvent(event: RoomMessageLikeEvent) {
                            val ring = CallSignal.declined(client.userId(), event) ?: return
                            scope.launch {
                                declined += ring
                                if (offer?.event == ring) {
                                    expiry?.cancel()
                                    offer = null
                                }
                            }
                        }
                    },
                ),
            )
        }
        if (offer?.room !in dms) offer = null
        caughtUp.retainAll(dms)
        for (channel in channels) if (channel.id in dms && channel.hasCall && caughtUp.add(channel.id))
            scope.launch { missedRing(channel.id)?.let { hear(it) } }
    }

    private suspend fun hear(ring: CallOffer) {
        if (heard.add(ring.event)) incoming(ring)
    }

    /**
     * The ring of a call that began before we listened in its room. A new DM and its
     * first call can arrive in one sync, whose events pass before [rooms] has the DM.
     */
    private suspend fun missedRing(id: String): CallOffer? =
        try {
            matrixIo {
                client.getRoom(id)?.use { room ->
                    val me = client.userId()
                    val answered =
                        room.stateEvents(stateEventTypeFromString(CALL_MEMBER)).any {
                            it.sender == me &&
                                JSONObject(it.contentJson).optString("application") == "m.call"
                        }
                    if (answered) return@use null
                    room.timeline().use { it.ring(id, me) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    internal suspend fun incoming(ring: CallOffer) {
        fun canRing() =
            ring.room in watches &&
                ring.event !in declined &&
                active == null &&
                offer == null &&
                ring.expires > System.currentTimeMillis() &&
                !quiet()
        if (!canRing()) return
        val checked = validateCallOffer(client, ring)
        if (checked == null || !canRing()) return
        offer = checked
        expiry?.cancel()
        expiry =
            scope.launch {
                withTimeoutOrNull(checked.expires - System.currentTimeMillis()) {
                    untilOver(client, checked)
                }
                if (offer == checked) offer = null
            }
    }

    companion object {
        /** The ring that a push named, when an earlier sync already took its event. */
        internal suspend fun pushedRing(client: Client, room: Room, event: String): CallOffer? =
            try {
                matrixIo {
                    val isRing =
                        room.loadOrFetchEvent(event).use {
                            (it.content() as? TimelineEventContent.MessageLike)?.content is
                                MessageLikeEventContent.RtcNotification
                        }
                    if (!isRing) null
                    else
                        room.around(event, 0u)
                            .use { it.ring(room.id(), client.userId()) }
                            ?.takeIf { it.event == event }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }

        /**
         * Waits until [ring]'s caller leaves the call or another of our devices joins it.
         * If we can't tell, keeps waiting: the ring's own lifetime ends it.
         */
        internal suspend fun untilOver(client: Client, ring: CallOffer) =
            try {
                matrixIo {
                    client.getRoom(ring.room)?.use { room ->
                        val members = stateEventTypeFromString(CALL_MEMBER)
                        val changes = UpdateChannel<Unit>(UpdateChannel.CONFLATED)
                        val listener =
                            room.subscribeToStateEvents(
                                members,
                                object : RoomStateEventsListener {
                                    override fun onUpdate(events: List<RoomStateEvent>) {
                                        changes.trySend(Unit)
                                    }
                                },
                            )
                        try {
                            while (
                                CallSignal.stillRinging(
                                    ring,
                                    client.userId(),
                                    client.deviceId(),
                                    room.stateEvents(members),
                                )
                            )
                                changes.receive()
                        } finally {
                            listener.cancel()
                            listener.close()
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                awaitCancellation()
            }

        internal suspend fun validateCallOffer(client: Client, ring: CallOffer): CallOffer? =
            try {
                matrixIo {
                    if (
                        ring.expires <= System.currentTimeMillis() ||
                            client.encryption().use {
                                it.waitForE2eeInitializationTasks()
                                it.verificationState()
                            } != VerificationState.VERIFIED
                    )
                        return@matrixIo null
                    val rules =
                        client
                            .accountData("m.push_rules")
                            ?.let(::JSONObject)
                            ?.optJSONObject("global")
                    if (
                        Preferences.objects(rules?.optJSONArray("override")).any {
                            it.optString("rule_id") == ".m.rule.master" && it.optBoolean("enabled")
                        }
                    )
                        return@matrixIo null
                    client.getRoom(ring.room)?.use { room ->
                        val info = room.roomInfo()
                        try {
                            if (
                                room.membership() != Membership.JOINED ||
                                    !room.isEncrypted() ||
                                    !(info.isDirect || info.isDm)
                            )
                                return@use null
                        } finally {
                            info.destroy()
                        }
                        if (
                            ring.roomMention &&
                                !room.getPowerLevels().use {
                                    it.canUserTriggerRoomNotification(ring.caller)
                                }
                        )
                            return@use null
                        val members = room.stateEvents(stateEventTypeFromString(CALL_MEMBER))
                        val member =
                            members.find {
                                it.sender == ring.caller &&
                                    (it.eventId == ring.membership ||
                                        ring.device != null &&
                                            it.stateKey ==
                                                "_${ring.caller}_${ring.device}_m.call" &&
                                            JSONObject(it.contentJson).optLong("created_ts", -1) ==
                                                ring.created)
                            } ?: return@use null
                        val data = JSONObject(member.contentJson)
                        val device = data.optString("device_id")
                        if (
                            device.isBlank() ||
                                device == "*" ||
                                data.optString("application") != "m.call" ||
                                member.stateKey != "_${ring.caller}_${device}_m.call"
                        )
                            return@use null
                        // A cold notification may outlive the caller. The local
                        // store can still contain the join until sync catches up.
                        val current =
                            MatrixEndpoint(client)
                                .json(
                                    "GET",
                                    listOf(
                                        "rooms",
                                        ring.room,
                                        "state",
                                        CALL_MEMBER,
                                        member.stateKey,
                                    ),
                                )
                        if (
                            current.optString("application") != "m.call" ||
                                current.optString("device_id") != device ||
                                current.optLong("created_ts") != data.optLong("created_ts") ||
                                current.optString("call_id", "?") != ""
                        )
                            return@use null
                        ring.copy(
                            device = device,
                            created = data.optLong("created_ts", member.timestamp?.toLong() ?: 0),
                        ).takeIf {
                            CallSignal.stillRinging(it, client.userId(), client.deviceId(), members)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
    }

    fun begin(channel: Channel, answer: CallOffer?, entry: CallEntry) {
        if (
            active != null ||
                (answer != null &&
                    (offer != answer ||
                        answer.room != channel.id ||
                        answer.expires <= System.currentTimeMillis()))
        )
            return
        expiry?.cancel()
        offer = null
        val call =
            AndroidCall(app, client, channel, answer, entry) { message ->
                app.stopService(Intent(app, VoiceService::class.java))
                VoiceService.hangup = null
                VoiceService.stopShare = null
                active = null
                (app as Untethered).ongoingCall = null
                changed()
                message?.let(notify)
            }
        try {
            VoiceService.hangup = { token ->
                if (call.token == token && active === call) call.end()
            }
            VoiceService.stopShare = { token ->
                if (call.token == token && active === call) call.screen(null)
            }
            app.startForegroundService(
                Intent(app, VoiceService::class.java).putExtra("call", call.token)
            )
            active = call
            (app as Untethered).ongoingCall = call
            changed()
            call.start(scope)
        } catch (_: Exception) {
            app.stopService(Intent(app, VoiceService::class.java))
            active = null
            (app as Untethered).ongoingCall = null
            VoiceService.hangup = null
            VoiceService.stopShare = null
            changed()
            notify("Couldn’t start a foreground voice call.")
        }
    }

    fun decline() {
        val invitation = offer ?: return
        expiry?.cancel()
        offer = null
        scope.launch {
            try {
                matrixIo {
                    client.getRoom(invitation.room)?.use { it.declineCall(invitation.event) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notify("Couldn’t send the decline.")
            }
        }
    }

    fun close() {
        watches.values.flatten().forEach {
            it.cancel()
            it.close()
        }
        watches.clear()
        offer = null
        expiry?.cancel()
        active?.end()
    }
}

/** The latest ring in the first part of this timeline that has one. */
private suspend fun Timeline.ring(room: String, me: String): CallOffer? {
    val updates = UpdateChannel<List<CallOffer>>(UpdateChannel.UNLIMITED)
    val listener =
        addListener(
            object : TimelineListener {
                override fun onUpdate(diff: List<TimelineDiff>) {
                    updates.trySend(
                        diff.flatMap { it.items() }
                            .mapNotNull { runCatching { it.ring(room, me) }.getOrNull() }
                    )
                }
            }
        )
    return try {
        withTimeoutOrNull(3_000) {
            var ring: CallOffer? = null
            while (ring == null) ring = updates.receive().lastOrNull()
            ring
        }
    } finally {
        listener.cancel()
        listener.close()
    }
}

private fun TimelineDiff.items(): List<TimelineItem> =
    when (this) {
        is TimelineDiff.Reset -> values
        is TimelineDiff.Append -> values
        is TimelineDiff.PushBack -> listOf(value)
        is TimelineDiff.PushFront -> listOf(value)
        is TimelineDiff.Insert -> listOf(value)
        is TimelineDiff.Set -> listOf(value)
        else -> emptyList()
    }

private fun TimelineItem.ring(room: String, me: String): CallOffer? = use {
    val item = asEvent() ?: return null
    try {
        val content = item.content as? TimelineItemContent.RtcNotification ?: return null
        val event = item.eventOrTransactionId as? EventOrTransactionId.EventId ?: return null
        // The same bar as a live ring: encrypted, by the sender it names.
        val shield = item.lazyProvider.getShields(false)
        val code = (shield as? ShieldState.Red)?.code ?: (shield as? ShieldState.Grey)?.code
        if (
            me in content.declinedBy ||
                code == TimelineEventShieldStateCode.SENT_IN_CLEAR ||
                code == TimelineEventShieldStateCode.MISMATCHED_SENDER
        )
            return null
        val json = JSONObject(item.lazyProvider.latestJson() ?: return null)
        if (json.optString("type") != CALL_RING) return null
        CallSignal.offer(
            room,
            me,
            event.eventId,
            item.sender,
            item.timestamp.toLong(),
            json.getJSONObject("content"),
        )
    } finally {
        item.destroy()
    }
}
