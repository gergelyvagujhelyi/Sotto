# Post-quantum ratchet: design

Status: in the app since 0.9.0, for new and existing chats, and required in new sessions since the version after
0.9.1. No independent cryptographer has reviewed Sotto's
part of it yet (step 4 below).

## Summary

- Sotto's Double Ratchet stays as it is. Signal's Sparse Post-Quantum Ratchet (SPQR) runs beside it,
  and each message's key is made from both. Signal calls this the Triple Ratchet.
- **Use Signal's own Rust code, not a version of ours.** The parts most likely to go wrong are done
  there, and partly machine-checked.
- It adds 296 bytes to a message, about 530 characters as sent. No relay change.
- Recovery isn't instant: if both write about equally, half the simulated chats needed 9 to 17 messages
  from each person or fewer (see "How fast it recovers").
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
  The AGPL then applies to that part. Sotto's source is already public. The README says so.
- **Cost:** the app gets its first Rust code: a JNI library for arm64-v8a and armeabi-v7a, about 0.9 MB in
  the APK for both, and Rust in CI and on the build machine.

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
k1..k8 = the keys of 8 calls of spqr.send, or spqr.recv on the 8 pieces in order
pq_mk = k1 || k2 || ... || k8          (256 bytes)
mk    = the keys are present ? HKDF-SHA256(ikm = ec_mk, salt = pq_mk, info = "Sotto-triple-ratchet-v1", length = 32)
                             : ec_mk
```

`RatchetHeader` gets one optional field, `pq`: exactly 8 SPQR messages ("pieces"), in order, each with its
length, in base64. The header is already the encryption's associated data and is covered by both
signatures, so the relay can't change or remove it. All 8 pieces have a key or none has (none: until the
other phone has shown it has the ratchet). If one of them fails, or is empty, the message fails.

Receiving runs both ratchets on copies and commits both only if the message opens.

### Late messages

Today a message may come up to 7 days late, with any number of others in between. SPQR's own memory is
shorter: it forgets the keys of an epoch once the next but one begins, and 8 pieces per message make
epochs short. Messages from both people that came in between before a late one no longer opened (200
chats per line, `examples/late.rs`):

| Who writes | 1 piece: fewest / median | 4 pieces | 8 pieces |
|---|---|---|---|
| taking turns | 88 / 130 | 24 / 36 | 16 / 20 |
| about 3 in a row | 91 / 160 | 30 / 58 | 19 / 44 |
| one person 5 times as much | 192 / 357 | 52 / 103 | 20 / 60 |

So Sotto keeps more itself, without changing Signal's code:

- When a message shows that others before it are missing (the Double Ratchet skips keys), the SPQR state
  from just before it is **set aside**, with the numbers of the missing messages.
- A late message is opened with the state set aside for it. That state stays as it is: like any state, it opens
  each of them whether or not the others came.
- A set-aside state is deleted once its messages have come, or with their `ec_mk` after 7 days. At most
  1 MB per chat is kept, enough for about 140 short gaps. Beyond that the oldest go, those of replaced
  sessions first.
- A message that comes after its state was dropped is lost, and shown as one that couldn't be opened. It
  doesn't count towards a session reset: nothing is out of step.
- The 7 days need a clean-up of their own, by the clock. Today old skipped keys go only when the same
  session opens another message, so in a chat that fell silent they'd stay, and the states with them.

Tested in the library: missing messages open after 1,000 others. The price: while a message is missing, a
stolen phone also gives away that older state. With recordings **and** a quantum computer, its thief could
open messages from its last epochs, which would otherwise be safe. A question for the outside reviewer.

### Storage

- `RatchetState` gets the SPQR state as bytes, and the stored record becomes format 3 (prekeys bring
  format 2). Formats 1 and 2 are still read.
- Those bytes are secret: wiped after use on the Kotlin side. Signal's code doesn't wipe its own copies, so
  our library wipes all memory it frees (`src/wipe.rs`). What was on the stack isn't covered.
- Going back to an older app loses the sessions, which then have to be set up again.
- SPQR keeps up to 2,000 keys for late messages by default. Sotto allows 256 skipped messages, which take
  2,048 keys with 8 pieces, so the library sets the limit to 4,096. With 256 missing the state was 79 KB,
  otherwise at most about 6.

### Errors

A failure in SPQR counts as a failed decryption (except for a late message whose state was dropped, above): the state isn't changed, and after three the existing
session reset takes over. A panic in Rust is caught at the JNI border and becomes an exception.

## How fast it recovers

SPQR sends an ML-KEM exchange in 32-byte pieces, one per message. My count from the sizes in the spec:

- one side sends about 39 pieces (header and key), the other about 35 (ciphertext)
- so one new key takes around 40 messages from each person
- Signal's spec says recovery is complete after **two** such keys: roughly 80 messages from each

If one person never replies, it never recovers. Reactions, unsends and group copies count, as they go
through the same sessions.

**Sotto can go faster.** Signal keeps messages tiny; Sotto doesn't need to. Each Sotto message can
carry several SPQR messages, say 8: `send` is called 8 times, and the 8 keys all go into `mk`. To SPQR
this looks like 8 ordinary messages that arrive together.

**Simulated** with Signal's code, v1.7.1 (`native/spqr/examples/recovery.rs`). One phone's ratchet state is copied at
a random moment. The copy then follows every message, with its own randomness, and is assumed to know every
X25519 key. It opens a message if it knows the epoch its keys come from, even when it can no longer follow
the exchange. Counted: messages from both people together until the copy opens no more. 300 runs per line:

| Who writes | Pieces per message | Half recovered after | 95% after | Slowest |
|---|---|---|---|---|
| taking turns | 1 / 4 / 8 | 121 / 33 / 17 | 166 / 43 / 23 | 172 / 44 / 24 |
| about 3 in a row | 1 / 4 / 8 | 141 / 50 / 34 | 206 / 77 / 57 | 261 / 104 / 87 |
| one person 5 times as much | 1 / 4 / 8 | 335 / 95 / 52 | 466 / 147 / 93 | 578 / 194 / 125 |
| about 3 in a row, 10% lost | 1 / 4 / 8 | 161 / 56 / 36 | 227 / 83 / 59 | 248 / 110 / 87 |

- Every run recovered. A copy that also knew the phone's later randomness was never shut out (20 of 20), as
  it should be.
- What counts is how often the conversation changes sides. A chat where one person writes most is the
  slowest; more pieces help least when people write several messages in a row.
- **Take 8.** That is 296 bytes per message (37 each). The header is base64 twice (the field, then the whole
  header JSON), so about 530 characters as sent. The relay allows 4,096, and a first message already uses
  about 2,200 of that.
- On the Note 9 (`examples/speed.rs`), a message's 8 pieces took about 0.2 ms to make or read, and 0.9 ms with
  256 messages missing; the 32-bit build 0.4 and 1.3. The slowest single one took 11 ms.

The simulation shows how soon the keys move on. It doesn't show that sending 8 pieces at once is safe: that
use isn't Signal's, and it is a question for the outside reviewer.

## Older versions and existing chats

**Required** (step 6): since the version after 0.9.1 all our new sessions start with keys, and one that begins
without the ratchet is read but never answered in. Running chats that haven't moved go on and are moved as below,
now offered as soon as the contact has prekeys. The rest of this section says how it was up to then.

**New sessions.** SPQR has version negotiation built in. A new app starts with "version 1, lowest 0":
until the other side has replied, no post-quantum key is mixed in. If the reply carries `pq`, both
continue with it; if it doesn't, that session goes on as today. Old apps ignore the unknown field.

**Existing chats.** A running session can't gain a second ratchet, because the two phones never hold
the same secret at the same moment. So:

1. New apps add `pqv: 1` to message headers in sessions without the ratchet. Old apps ignore it.
2. When a phone has seen that from a contact, and its own identity key is the lower of the two (today's
   tie rule), it looks up the contact's keys and makes a new session from their prekeys. Its messages go on in the
   running session and carry an offer (`move`): the new session's first message, with nothing in it. No message
   waits for the lookup. If it fails, it's tried again an hour later at the earliest.
3. The contact builds the new session from the offer and writes its next message there. That answer moves the
   first phone too.
4. The old session stays receive-only for messages on their way, as already happens.

This happens **once** per contact. Nothing is written in the new session before it's answered, so an offer that
can't be used (the contact has deleted those prekeys) costs nothing: the message that brought it opens all the
same. A new offer replaces it after two weeks, if the contact has written in another session than that one since: until then they may
have taken it up and not written yet. Offers are numbered and the latest counts, so
that answers and offers that cross still end in one session.

The keys are checked as for any new session, and there's no offer without prekeys, so the chat never moves to keys
weaker than those it has. `pqv`, pieces and offers count only in a message that opened, and the encryption and the
signatures cover them. By holding messages or keys back the relay can put the move off.

An offer makes each of those messages about 3 KB larger until the answer comes.

In a session from before the ratchet, pieces that come are ignored: they do come if a phone updates while the
other still waits for the first answer. They show that the other has it, so a move follows.

**No going back.** A phone remembers which contacts have the ratchet: any whose pieces or `pqv` came in a
message that opened. This lasts until the contact's keys are replaced by ones the old keys didn't endorse (a new phone, an app
set up again). With such a contact:

- Our new sessions start with keys (lowest version 1). A session they began without pieces dates from before they
  updated and comes late: it's read, but never answered in. (At first it was to be refused. That lost such messages
  and gained nothing: only the contact's own keys can start one.) Sessions from before the ratchet stay readable
  until they're retired.
- **A session that began with keys has them in every message.** It did if we started it so, or if a message
  that still carries the session's set-up data has keys. The session record keeps that, and our library then
  neither takes nor sends a message without them. Signal's code alone would: it takes a message sent before the
  ratchet was settled at any time while it keeps its first epoch.
- A session the contact began *without* keys is still opened: they may not have heard from us yet, or both may
  have started at once, and such a message can come late. Our answers in it have keys.

The relay can't use that last rule. The pieces are part of the signed header, so nobody can take them out of
a message, or keys out of a session, without the contact's own keys. When everyone has updated, a later release
requires the ratchet everywhere.

## Tests

- Signal's own test suite, in our CI, for the version we pin
- old and new apps in every combination, with 0.8.1's own session code (a copy in the tests, `ratchet081`)
- messages lost, repeated, late (also after 1,000 others) and out of order; both starting at once; thousands of random runs
- recovery: copy a phone's state, continue the chat, and show that the copy, *given every X25519
  private key*, stops opening messages; count how many it took
- a failed or forged message changes neither ratchet; the app killed between any two steps
- set-aside states are gone after 7 days, also in silent chats and old sessions
- group chats with many members; time and storage on the Note 9
- a removed or changed `pq` or `pqv` is refused

## Order of work

1. ~~Simulate recovery with 1, 4 and 8 pieces per message.~~ Done: 8.
2. ~~The Rust library, its JNI border and the CI build, not used by the app yet.~~ Done: `native/spqr`.
3. ~~The combined ratchet and its tests, with new sessions only.~~ Done: `PostQuantum.kt`, `DoubleRatchet.kt`,
   `RatchetSessionManager.kt`.
4. **Outside review.** Still to do. It was planned before the first release; 0.9.0 came out without it.
5. ~~Release, with the one-time switch for existing chats.~~ Done: 0.9.0.
6. ~~Require it once everyone has updated.~~ Done for new sessions; running chats move over.

## Open points

- Who does the outside review, and what it may cost.

## Sources

- [Double Ratchet spec](https://signal.org/docs/specifications/doubleratchet/), sections 5 to 8
- [ML-KEM Braid spec](https://signal.org/docs/specifications/mlkembraid/)
- [SparsePostQuantumRatchet](https://github.com/signalapp/SparsePostQuantumRatchet): `lib.rs`, `chain.rs`, README
- Sotto: `DoubleRatchet.kt`, `RatchetSessionManager.kt`, `RatchetState.kt`, `RatchetHeader.kt`, `schemas.py`
