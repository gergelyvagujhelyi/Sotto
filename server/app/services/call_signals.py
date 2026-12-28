"""Call signal types the relay forwards between phones (REST and WebSocket alike)."""

ALLOWED_SIGNAL_TYPES = frozenset({
    "call_offer", "call_answer", "call_ice_candidate",
    "call_hangup", "call_busy", "call_reject", "call_ringing",
    # Mid-call ICE restart (renegotiation after a network change). Older apps ignore
    # signal types they don't know, so forwarding it to them is harmless.
    "call_ice_restart",
    # Verifying a contact by call: a six-digit code both phones show (commit, then reveal;
    # ADR-31). End-to-end encrypted like every other call signal; older apps ignore it.
    "call_verify",
    # Group calls (docs/group-calls.md): the ring, and everything else the phones in one tell each
    # other, whose kind and group are inside the encryption. Older apps ignore both.
    "group_ring", "group_call",
})

# What makes a phone ring: watched until its app answers, kept for it, and followed by a push.
RINGING_SIGNAL_TYPES = frozenset({"call_offer", "group_ring"})
