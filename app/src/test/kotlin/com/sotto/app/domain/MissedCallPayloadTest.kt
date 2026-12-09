package com.sotto.app.domain

import com.sotto.app.domain.model.DirectPayload
import com.sotto.app.domain.model.FilePayload
import com.sotto.app.domain.model.FileUpdatePayload
import com.sotto.app.domain.model.MediaPayload
import com.sotto.app.domain.model.MissedCallPayload
import com.sotto.app.domain.model.ProfilePayload
import com.sotto.app.domain.model.ReactionPayload
import com.sotto.app.domain.model.ReplyPayload
import com.sotto.app.domain.model.UnknownPayload
import com.sotto.app.domain.model.UnsendPayload
import com.sotto.app.group.GroupPacketCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MissedCallPayloadTest {

    @Test
    fun `a notice names the call that didn't ring`() {
        val encoded = MissedCallPayload.encode(CALL)
        assertTrue(MissedCallPayload.isMissedCall(encoded))
        assertEquals(CALL, MissedCallPayload.decode(encoded))
    }

    /**
     * What Sotto 0.7.7 to 0.7.51 do with it (MessageRepositoryImpl.processPendingMessage): it is
     * none of the kinds they know, so it is a payload of a newer Sotto, shown as a note saying so.
     */
    @Test
    fun `older apps take it for a newer Sotto's payload, never for text`() {
        val encoded = MissedCallPayload.encode(CALL)
        assertTrue(UnknownPayload.isUnknown(encoded))
        assertFalse(GroupPacketCodec.isGroup(encoded))
        assertFalse(ProfilePayload.isProfile(encoded))
        assertFalse(DirectPayload.isDirect(encoded))
        assertFalse(FileUpdatePayload.isUpdate(encoded))
        assertFalse(UnsendPayload.isUnsend(encoded))
        assertFalse(ReactionPayload.isReaction(encoded))
        assertNull(MediaPayload.decode(encoded))
        assertNull(FilePayload.decode(encoded))
        assertNull(ReplyPayload.decode(encoded))
    }

    @Test
    fun `anything but a call id as the caller makes it is dropped`() {
        fun notice(json: String) = "\u0001sotto/missed-call/v1:$json"
        assertNull(MissedCallPayload.decode(notice("""{"call": "call-1"}""")))
        assertNull(MissedCallPayload.decode(notice("""{"call": "$CALL.1"}""")))
        assertNull(MissedCallPayload.decode(notice("""{"call": 5}""")))
        assertNull(MissedCallPayload.decode(notice("""{}""")))
        assertNull(MissedCallPayload.decode(notice("not json")))
        assertNull(MissedCallPayload.decode("Missed call"))
    }

    private companion object {
        const val CALL = "3f2b5c1e-1111-4222-8333-944455556666.1765300000000"
    }
}
