package chat.untethered.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.matrix.rustcomponents.sdk.EventEncryptionInfo
import org.matrix.rustcomponents.sdk.RoomMessageLikeEvent
import org.matrix.rustcomponents.sdk.RoomStateEvent
import org.matrix.rustcomponents.sdk.ShieldState
import uniffi.ruma_events.messageLikeEventTypeFromString
import uniffi.ruma_events.stateEventTypeFromString

@RunWith(AndroidJUnit4::class)
class CallInvitationTest {
    @Test
    fun onlyFreshAddressedEncryptedRingsOfferAnAnswer() {
        val now = System.currentTimeMillis()
        val me = "@listener:example.org"
        val caller = "@caller:example.org"
        val body =
            JSONObject()
                .put("notification_type", "ring")
                .put("m.call.intent", "audio")
                .put("m.mentions", JSONObject().put("user_ids", JSONArray().put(me)))
                .put("sender_ts", now)
                .put("lifetime", 45_000)
                .put(
                    "m.relates_to",
                    JSONObject().put("rel_type", "m.reference").put("event_id", "\$member"),
                )
        val encryption =
            EventEncryptionInfo(caller, "CALLER", null, null, ShieldState.None, ShieldState.None)
        val ring =
            RoomMessageLikeEvent(
                messageLikeEventTypeFromString(CALL_RING),
                "\$ring",
                caller,
                now.toULong(),
                body.toString(),
                encryption,
            )
        fun parse(event: RoomMessageLikeEvent) = CallSignal.offer("!dm:example.org", me, event)
        assertEquals("\$member", parse(ring)?.membership)
        // A phone whose clock is behind receives rings from its future. They ring
        // for their own lifetime, no longer; a clock further off can't call at all.
        val ahead = parse(ring.copy(timestamp = (now + 21_000).toULong(),
            contentJson = body.put("sender_ts", now + 21_000).toString()))
        assertEquals("\$member", ahead?.membership)
        assertTrue(checkNotNull(ahead).expires <= System.currentTimeMillis() + 45_000)
        assertNull(parse(ring.copy(timestamp = (now + 90_000).toULong())))
        body.put("sender_ts", now)
        assertNull(parse(ring.copy(encryptionInfo = null)))
        assertNull(parse(ring.copy(sender = me)))
        assertNull(parse(ring.copy(contentJson = body.put("sender_ts", now - 60_000).toString())))
        body
            .put("sender_ts", now)
            .put("m.mentions", JSONObject().put("user_ids", JSONArray().put(caller)))
        assertNull(parse(ring.copy(contentJson = body.toString())))
    }

    @Test
    fun aRingEndsWithItsCallerOrAnAnswerElsewhereButNotWithARenewal() {
        val now = System.currentTimeMillis()
        val me = "@listener:example.org"
        val caller = "@caller:example.org"
        val ring = CallOffer("!dm:example.org", "\$ring", caller, "\$member", now + 45_000, false,
            device = "CALLER", created = now)
        fun member(user: String, device: String, created: Long?, event: String = "\$member",
            expires: Long = 300_000) =
            RoomStateEvent(
                stateEventTypeFromString(CALL_MEMBER),
                "_${user}_${device}_m.call",
                user,
                JSONObject().put("application", "m.call").put("device_id", device)
                    .put("created_ts", created).put("expires", expires).toString(),
                event,
                now.toULong(),
            )
        fun rings(vararg members: RoomStateEvent) =
            CallSignal.stillRinging(ring, me, "PHONE", members.toList())
        val calling = member(caller, "CALLER", now)
        assertTrue(rings(calling))
        // Renewed, also by a client that first names the start when it renews.
        assertTrue(rings(member(caller, "CALLER", now, "\$renewed", 340_000)))
        assertTrue(rings(member(caller, "CALLER", null)))
        // Hung up, hung up and called again, or still in a call on another device only.
        assertFalse(rings())
        assertFalse(rings(calling.copy(contentJson = "{}")))
        assertFalse(rings(member(caller, "CALLER", now + 10_000, "\$again")))
        assertFalse(rings(member(caller, "TABLET", now)))
        // Answered on another device. This phone's own last call doesn't count, nor
        // does one that another device never left, nor another member of a group DM.
        assertFalse(rings(calling, member(me, "DESKTOP", now + 5_000)))
        assertTrue(rings(calling, member(me, "PHONE", now - 5_000)))
        assertTrue(rings(calling, member(me, "DESKTOP", now - 900_000)))
        assertTrue(rings(calling, member("@third:example.org", "THIRD", now)))
    }

    @Test
    fun onlyYourOwnDeclineEndsYourRing() {
        val me = "@listener:example.org"
        val body = JSONObject().put("m.relates_to",
            JSONObject().put("rel_type", "m.reference").put("event_id", "\$ring"))
        val decline = RoomMessageLikeEvent(messageLikeEventTypeFromString(CALL_DECLINE), "\$decline",
            me, 0uL, body.toString(), null)
        assertEquals("\$ring", CallSignal.declined(me, decline))
        assertNull(CallSignal.declined(me, decline.copy(sender = "@third:example.org")))
        assertNull(CallSignal.declined(me, decline.copy(contentJson = "{}")))
    }
}
