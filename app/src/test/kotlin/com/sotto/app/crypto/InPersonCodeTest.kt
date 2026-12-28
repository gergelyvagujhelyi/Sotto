package com.sotto.app.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InPersonCodeTest {

    private val code = InPersonCode("0123456789abcdef", ByteArray(32) { (it * 5).toByte() })

    @Test
    fun `a code reads back as itself, from text and from bytes`() {
        assertEquals(code, InPersonCode.parse(code.encode()))
        assertEquals(code, InPersonCode.parse(code.toBytes()))
        assertEquals(code, InPersonCode.parse("  ${code.encode()}\n"))
        assertTrue(code.encode().startsWith("sotto-verify:1:0123456789abcdef:"))
    }

    @Test
    fun `it carries the whole fingerprint, not a share code's 96 bits`() {
        assertEquals(64, code.fingerprintHex.length)
    }

    @Test
    fun `anything else is no code`() {
        val fp = code.encode().substringAfterLast(':')
        assertNull(InPersonCode.parse("AbCdEfGhIjKlMnOp")) // a share code
        assertNull(InPersonCode.parse("sotto-verify:2:0123456789abcdef:$fp")) // another version
        assertNull(InPersonCode.parse("sotto-verify:1:0123456789ABCDEF:$fp")) // not a user id
        assertNull(InPersonCode.parse("sotto-verify:1:0123456789abcde:$fp"))
        assertNull(InPersonCode.parse("sotto-verify:1:0123456789abcdef:${fp.dropLast(2)}")) // short fingerprint
        assertNull(InPersonCode.parse("sotto-verify:1:0123456789abcdef:not base64!"))
        assertNull(InPersonCode.parse("sotto-verify:1:0123456789abcdef:$fp:extra"))
        assertNull(InPersonCode.parse(""))
    }

    @Test
    fun `a live code carries its time and signature and reads back`() {
        val live = code.copy(issuedAt = 1_800_000_000, signature = ByteArray(64) { 7 })
        // Compact: QR alphanumeric characters only, so the QR code stays small.
        assertTrue(live.encode().startsWith("SV3:"))
        assertTrue(live.encode().all { it in "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567:" || it.isDigit() })
        assertEquals(live, InPersonCode.parse(live.encode()))
        assertTrue(InPersonCode.parse(live.encode())!!.isLive)
    }

    @Test
    fun `a live code with a missing or broken part is no code`() {
        val fp = code.encode().substringAfterLast(':')
        val sig = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(64))
        assertNull(InPersonCode.parse("sotto-verify:2:0123456789abcdef:$fp:1800000000"))
        assertNull(InPersonCode.parse("sotto-verify:2:0123456789abcdef:$fp:soon:$sig"))
        assertNull(InPersonCode.parse("sotto-verify:2:0123456789abcdef:$fp:1800000000:${sig.dropLast(4)}"))
    }

    @Test
    fun `a 0_7_11 live code still reads`() {
        val b64 = java.util.Base64.getUrlEncoder().withoutPadding()
        val sig = ByteArray(64) { 7 }
        val old = "sotto-verify:2:0123456789abcdef:${b64.encodeToString(code.fingerprint)}:1800000000:${b64.encodeToString(sig)}"
        assertEquals(code.copy(issuedAt = 1_800_000_000, signature = sig), InPersonCode.parse(old))
    }

    @Test
    fun `the signed bytes are the ones the relay checks`() {
        // The same values and bytes as in the relay's test_e2e_member_codes.py.
        val payload = InPersonCode.livePayload("0123456789abcdef", ByteArray(32) { it.toByte() }, 1_800_000_000)
        assertEquals(
            "536f74746f2d6c6976652d636f64652d7631" +
                "0000001030313233343536373839616263646566" +
                "00000020000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f" +
                "000000006b49d200",
            payload.joinToString("") { "%02x".format(it) },
        )
    }
}
