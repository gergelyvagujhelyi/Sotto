package com.sotto.app.domain.model

enum class CallDirection { OUTGOING, INCOMING }

/** How a connected call's audio travels. */
enum class CallPath {
    /** Straight between the phones: both turned on direct calls. */
    DIRECT,
    /** Through the relay's TURN server. */
    RELAYED,
}

enum class CallStatus {
    RINGING,
    CONNECTING,
    CONNECTED,
    ENDED,
    FAILED,
    /** ICE connection failed because no TURN relay was available. */
    NO_RELAY,
    REJECTED,
    BUSY,
    /** Recipient could not be reached (offline / signal not delivered). */
    UNAVAILABLE,
    /**
     * Connected, then nothing arrived from the other phone for a minute: it's off, out of reach,
     * or Sotto stopped on it. Ended so the call doesn't go on with nobody there.
     */
    PEER_GONE,
    /** The phone has no internet connection, so the call couldn't start. */
    NO_NETWORK,
    /** The other phone's Sotto is older than 0.9.0: it has no one-time keys for the call's audio. */
    PEER_OUTDATED,
    ;

    /** The call is over. Its end screen may still show for a moment, but a new call can start. */
    val isOver: Boolean
        get() = this != RINGING && this != CONNECTING && this != CONNECTED
}

/** Where comparing a code in this call stands (CallVerification, ADR-31). */
data class CallVerifyState(val step: Step, val code: List<VerifyEmoji>? = null) {
    enum class Step {
        /** We asked; waiting for the other phone to ask too. */
        WAITING,
        /** The other person asked to compare a code. */
        ASKED,
        /** Both asked; the code is being worked out. */
        EXCHANGING,
        /** Read [code], seven emoji, to each other. */
        CODE,
        /** The user said the codes match: marked verified by call. */
        MATCHED,
        /** The user said they differ, or the other phone broke the exchange. */
        DIFFERENT,
        /** This call can't be verified (not a saved contact, or keys unknown). */
        UNAVAILABLE,
    }
}

/** How it stands with one person in a group call. */
data class GroupCallPerson(val userId: String, val name: String, val status: Status, val muted: Boolean = false) {
    enum class Status { RINGING, CONNECTING, CONNECTED, RECONNECTING }
}

/** What a group call has besides a call between two (docs/group-calls.md). */
data class GroupCallInfo(
    /** Who rang; the user for a call they started or joined. */
    val ringerId: String,
    val ringerName: String,
    /** The others: in the call, or being rung. */
    val people: List<GroupCallPerson> = emptyList(),
    /** It ended for this phone because every place is taken. */
    val full: Boolean = false,
)

data class CallState(
    val callId: String,
    val peerId: String,
    val peerDisplayName: String,
    val direction: CallDirection,
    val status: CallStatus,
    val startedAt: Long = System.currentTimeMillis(),
    val connectedAt: Long? = null,
    val isMuted: Boolean = false,
    /** Where the call's audio can go, and where it goes now (null before the call has audio). */
    val audioRoutes: List<AudioRoute> = emptyList(),
    val audioRoute: AudioRoute? = null,
    /** True when no TURN relay server is available (STUN-only fallback). */
    val relayUnavailable: Boolean = false,
    /** True when the caller is not a known contact (fetched on demand). */
    val isNewContact: Boolean = false,
    /** An incoming call from a contact the user added or accepted, not a message request's or group's stranger. */
    val fromTrusted: Boolean = false,
    /** The call was answered locally or by the peer; media may still fail to connect. */
    val answered: Boolean = false,
    /** True when the call uses hybrid PQC (ML-KEM-768 + X25519). */
    val pqcEstablished: Boolean = false,
    /**
     * Connected before, and the call says its connection is lost ("Reconnecting…", the beeps).
     * The work to get a connection back also runs while this is false: a loss is only said once
     * it shows (CallManager, ConnectionLoss).
     */
    val reconnecting: Boolean = false,
    /**
     * Connected, but nothing has arrived from the other phone for a while: its audio stopped, so
     * it may be off or out of reach. Shown until its audio comes back; the call ends after a
     * minute ([CallStatus.PEER_GONE]). Unlike [reconnecting], a connection that only looks back
     * doesn't clear it.
     */
    val peerUnreachable: Boolean = false,
    /** How the audio travels once connected; null until known. */
    val path: CallPath? = null,
    /** Both phones have high-quality calls on: the voice goes at the higher bitrate ("HD"). */
    val highQuality: Boolean = false,
    /** Louder is on: the other person's voice is lifted more than levelling alone does (ADR-23). */
    val louder: Boolean = false,
    /** Comparing a code to verify the contact by call; null when nobody asked. */
    val verify: CallVerifyState? = null,
    /** Set for a group's call: [peerId] is then the group's id and [peerDisplayName] its title. */
    val group: GroupCallInfo? = null,
) {
    val isSpeakerOn: Boolean get() = audioRoute?.kind == AudioRouteKind.SPEAKER
}
