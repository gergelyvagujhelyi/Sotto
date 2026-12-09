package com.sotto.app.domain.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A call that never rang on the other phone (#126): the caller's app sends this once the call is
 * over, like a reaction (ratchet-encrypted, signed, stored as no message). The relay keeps a call's
 * offer for 2 minutes only; this waits on it like any message, so a phone that was off or offline
 * for longer still learns it was called. The receiver records the call as missed, unless it is in
 * its history already (it rang there).
 *
 * Older Sottos (0.7.7 and later) don't know this kind: like any payload of a newer Sotto, they
 * show "This message needs a newer Sotto" in the chat (UnknownPayload).
 */
object MissedCallPayload {
    private const val PREFIX = "\u0001sotto/missed-call/v1:"

    /** A call id as the caller makes it (CallManager.initiateCall): a UUID, a dot, the time it started. */
    private val CALL_ID = Regex("^[0-9a-fA-F-]{36}\\.[0-9]{1,15}$")

    fun encode(callId: String): String = PREFIX + buildJsonObject { put("call", callId) }.toString()

    fun isMissedCall(plaintext: String): Boolean = plaintext.startsWith(PREFIX)

    /** The id of the call [plaintext] tells of; null when it isn't such a notice, or is malformed. */
    fun decode(plaintext: String): String? {
        if (!isMissedCall(plaintext)) return null
        return runCatching {
            val obj = Json.parseToJsonElement(plaintext.removePrefix(PREFIX)) as JsonObject
            (obj["call"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { CALL_ID.matches(it) }
        }.getOrNull()
    }
}
