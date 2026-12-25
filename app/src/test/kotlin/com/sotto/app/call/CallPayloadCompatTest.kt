package com.sotto.app.call

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Test

/** Apps of different versions must understand each other's call payloads. */
class CallPayloadCompatTest {
    /** What apps up to 0.5.7 decode. */
    @Serializable
    private data class OldSdpPayload(val sdp: String)

    @Test
    fun `an older app's offer decodes with no flags`() {
        val payload = CallPayloadJson.decodeFromString<SdpPayload>("""{"sdp":"v=0"}""")
        assertEquals(SdpPayload("v=0"), payload)
        assertEquals(0, payload.caps)
        assertEquals(0, payload.direct)
    }

    @Test
    fun `flags are only written when set`() {
        assertEquals("""{"sdp":"v=0"}""", CallPayloadJson.encodeToString(SdpPayload("v=0")))
        assertEquals("""{"sdp":"v=0","direct":1}""", CallPayloadJson.encodeToString(SdpPayload("v=0", direct = 1)))
    }

    @Test
    fun `an older app reads a payload with flags`() {
        val json = CallPayloadJson.encodeToString(SdpPayload("v=0", caps = 1, direct = 1))
        assertEquals(OldSdpPayload("v=0"), CallPayloadJson.decodeFromString<OldSdpPayload>(json))
    }

    /** What 0.8.1 decodes. */
    @Serializable
    private data class SdpPayload081(val sdp: String, val caps: Int = 0, val direct: Int = 0, val quality: Int = 0)

    @Test
    fun `0_8_1 reads an offer with fresh keys, and there is no call with its own payloads`() {
        val fresh = FreshKeys(1, "eA==", "a2Vt")
        val json = CallPayloadJson.encodeToString(SdpPayload("v=0", caps = 1, quality = 1, fresh = fresh))
        assertEquals("""{"sdp":"v=0","caps":1,"quality":1,"fresh":{"v":1,"x":"eA==","kem":"a2Vt"}}""", json)
        assertEquals(SdpPayload081("v=0", caps = 1, quality = 1), CallPayloadJson.decodeFromString<SdpPayload081>(json))
        assertEquals(fresh, CallPayloadJson.decodeFromString<SdpPayload>(json).fresh)
        val old = CallPayloadJson.encodeToString(SdpPayload081("v=0", caps = 1))
        assertEquals(fresh, CallPayloadJson.decodeFromString<SdpPayload>(json).requireFresh())
        org.junit.Assert.assertThrows(OutdatedCallException::class.java) { CallPayloadJson.decodeFromString<SdpPayload>(old).requireFresh() }
    }
}
