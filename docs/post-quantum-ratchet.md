# Post-quantum ratchet: design

Status: proposal, 2026-12-23. The owner has decided to have it. Nothing here is built.

## Summary

- Sotto's Double Ratchet stays as it is. Signal's Sparse Post-Quantum Ratchet (SPQR) runs beside it,
  and each message's key is made from both. Signal calls this the Triple Ratchet.
- **Use Signal's own Rust code, not a version of ours.** The parts most likely to go wrong are done
  there, and partly machine-checked.
- It adds about 40 bytes to a message, before encoding. No relay change.
- Recovery isn't instant: with Signal's standard settings, roughly 80 messages from each person.
  Sotto can probably cut that to about 10 (see "How fast it recovers").
- It comes after the prekeys, because turning it on restarts each chat's session once.

## What it adds

| Attacker has | Today | With this |
|---|---|---|
| Recorded messages and a quantum computer | safe: each session starts with ML-KEM-768 | safe |
| A copy of a chat's keys, then recordings of later messages | safe after the next replies (X25519) | same |
| The same **and** a quantum computer | **all later messages in that session open** | safe once the ratchet has moved on |
| Long-term keys, and control of the relay | can pose as that person | same |
| Continuing access to the phone | reads everything | same |

## Why Signal's code

[SparsePostQuantumRatchet](https://github.com/signalapp/SparsePostQuantumRatchet), v1.7.1 today.

- Its CI proves it can't panic and that its field arithmetic is correct (hax and F*). ProVerif models
  cover the protocol. That isn't a proof of the whole program, or of our use of it.
- The interface suits Sotto: `initial_state`, `send`, `recv`. State goes in as bytes and comes back as
  new bytes, so it fits decryption that only commits when a message authenticates.
- **Licence:** AGPL-3.0-only. Sotto is GPL-3.0, and section 13 of the GPLv3 allows combining the two.
  The AGPL then applies to that part. Sotto's source is already public. The README has to say so.
- **Cost:** the app gets its first Rust code. That means a small JNI library for arm64-v8a and
  armeabi-v7a, and Rust in CI and on the build machine (not installed on this Mac today).

Writing it in Kotlin on Bouncy Castle was rejected: Bouncy Castle's normal ML-KEM interface doesn't
split encapsulation in two the way the protocol needs, and nobody would have checked the result.

## How it works

### Starting a session

The session secret `SK` is made as today and still starts the Double Ratchet. The second ratchet gets
its own secret:

```
SK_pq = HKDF-SHA256(ikm = SK, salt = "Sotto-spqr-v1", info = "post-quantum-ratchet", length = 32)
initiator: initial_state(direction = A2B, auth_key = SK_pq)
responder: initial_state(direction = B2A, auth_key = SK_pq)
```

Signal's spec expands the secret into two new keys. Here `SK` itself has to stay the Double Ratchet's,
or a new app couldn't start a chat with an old one. Point for the outside reviewer.

### Each message

```
ec_mk = today's message key
pq_mk = key from spqr.send / spqr.recv
mk    = pq_mk is present ? HKDF-SHA256(ikm = ec_mk, salt = pq_mk, info = "Sotto-triple-ratchet-v1", length = 32)
                         : ec_mk
```

`RatchetHeader` gets one optional field, `pq`: SPQR's message, in base64. The header is already the
encryption's associated data and is covered by both signatures, so the relay can't change or remove it.

Receiving runs both ratchets on copies and commits both only if the message opens. Skipped message
keys keep `ec_mk`; SPQR keeps its own. Both are needed, so today's 7-day limit still holds.

### Storage

- `RatchetState` gets the SPQR state as bytes, and the stored record becomes format 3 (prekeys bring
  format 2). Formats 1 and 2 are still read.
- Those bytes are secret: wiped after use on the Kotlin side. Whether the Rust side wipes its own
  copies has to be checked.
- Going back to an older app loses the sessions, which then have to be set up again.
- SPQR keeps up to 2,000 keys for late messages by default (about 72 KB). Sotto allows 256 skipped
  messages, so a lower limit fits. To be set from tests.

### Errors

A failure in SPQR counts as a failed decryption: the state isn't changed, and after three the existing
session reset takes over. A panic in Rust is caught at the JNI border and becomes an exception.

## How fast it recovers

SPQR sends an ML-KEM exchange in 32-byte pieces, one per message. My count from the sizes in the spec:

- one side sends about 39 pieces (header and key), the other about 35 (ciphertext)
- so one new key takes around 40 messages from each person
- Signal's spec says recovery is complete after **two** such keys: roughly 80 messages from each

If one person never replies, it never recovers. Reactions, unsends and group copies count, as they go
through the same sessions.

**Sotto can go faster.** Signal keeps messages tiny; Sotto doesn't need to. Each Sotto message could
carry several SPQR messages, say 8: `send` is called 8 times, and the 8 keys all go into `mk`. To SPQR
this looks like 8 ordinary messages that arrive together.

- Recovery in roughly 10 messages from each person.
- About 300 bytes per message. The header is base64 twice (the field, then the whole header JSON), so
  that is about 530 characters as sent. The relay allows 4,096, and a first message already uses about
  2,200 of that.
- This use isn't Signal's, so it needs a simulation first and the outside reviewer's attention.

## Older versions and existing chats

**New sessions.** SPQR has version negotiation built in. A new app starts with "version 1, lowest 0":
until the other side has replied, no post-quantum key is mixed in. If the reply carries `pq`, both
continue with it; if it doesn't, that session goes on as today. Old apps ignore the unknown field.

**Existing chats.** A running session can't gain a second ratchet, because the two phones never hold
the same secret at the same moment. So:

1. New apps add `pqv: 1` to their ordinary message headers. Old apps ignore it.
2. When a phone has seen that from a contact, and its own identity key is the lower of the two (today's
   tie rule), it starts a new session with the next message it sends.
3. The old session stays receive-only for messages on their way, as already happens.

This happens **once** per contact. A new session is weaker until the first reply, which is why the
prekeys come first.

**No going back.** Once a contact has used it, new sessions with them require it (lowest version 1),
as Sotto already does for ML-KEM. When everyone has updated, a later release requires it everywhere.

## Tests

- Signal's own test suite, in our CI, for the version we pin
- old and new apps in every combination, with real 0.8.x headers and stored states
- messages lost, repeated, late and out of order; both starting at once; thousands of random runs
- recovery: copy a phone's state, continue the chat, and show that the copy, *given every X25519
  private key*, stops opening messages; count how many it took
- a failed or forged message changes neither ratchet; the app killed between any two steps
- group chats with many members; time and storage on the Note 9
- a removed or changed `pq` or `pqv` is refused

## Order of work

1. Simulate recovery with 1, 4 and 8 pieces per message. No app change.
2. The Rust library, its JNI border and the CI build, not used by the app yet.
3. The combined ratchet and its tests, with new sessions only.
4. **Outside review.** Before any release. This is the one part I'd not ship on my review alone.
5. Release; then the one-time switch for existing chats in a second release.
6. Require it once everyone has updated.

## Open points

- Who does the outside review, and what it may cost.
- 1, 4 or 8 pieces per message: after the simulation.
- How much the library adds to the APK: after step 2.

## Sources

- [Double Ratchet spec](https://signal.org/docs/specifications/doubleratchet/), sections 5 to 8
- [ML-KEM Braid spec](https://signal.org/docs/specifications/mlkembraid/)
- [SparsePostQuantumRatchet](https://github.com/signalapp/SparsePostQuantumRatchet): `lib.rs`, `chain.rs`, README
- Sotto: `DoubleRatchet.kt`, `RatchetSessionManager.kt`, `RatchetState.kt`, `RatchetHeader.kt`, `schemas.py`
