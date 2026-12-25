# Rotating prekeys for first messages: design

Status: in the app since 0.9.0, and required since the version after 0.9.1 (step 4 below). First of three steps; the
[post-quantum ratchet](post-quantum-ratchet.md) and [fresh call keys](fresh-call-keys.md) follow.

## Summary

- Each phone publishes a temporary key pair, replaces it weekly, and deletes the private half about
  40 days after replacing it. New chats start from it instead of only from the long-term keys.
- Then someone who recorded a chat's first messages and later steals the phone's long-term keys can't
  open them, once that prekey is deleted.
- It follows Signal's PQXDH, without one-time prekeys (see "Left out").
- It needs a relay change: one table, one endpoint, one optional field in the key bundle.
- Chats that have been answered don't change; one still unanswered may start again from a prekey. This matters for new and reset chats, and for the one-time
  session change the ratchet needs.

## Today

`SK = HKDF(X25519(IK_A, IK_B) || ML-KEM to B's long-term key)`, and B's identity key is also the first
ratchet key. Until B's first reply, B's long-term keys are therefore enough to open every message A sent.

## Keys and publishing

A prekey set is `(id, created, SPK, PQSPK)`: a random 64-bit id, the time, an X25519 key and an
ML-KEM-768 key. Both long-term signing keys, Ed25519 and ML-DSA-65, sign:

```
LP("Sotto-prekey-v1") || LP(user id) || LP(fingerprint) || LP(id) || LP(created) || LP(SPK) || LP(PQSPK)
```

The id is 16 lowercase hex characters, `created` 8 bytes big-endian (epoch ms), and the keys are the
bytes as sent, encoding included. `server/tests/fixtures/prekey_payload.json` has an example for both sides.

The fingerprint ties the set to the account's keys, the ones people verify in person.

**Replacing**, at app start and in the periodic sync, when the current set is 7 days old (or at once if its
private keys can't be read):

1. Make the new set and store its private keys.
2. Upload it. If the reply is lost, upload the same set again.
3. Once the relay confirms, note the time on the old set. Delete its private keys 40 days after that,
   but only right after the relay has accepted an upload (the current set goes again if no new one is
   due): it refuses a phone whose clock is wrong, and a wrong date must not delete keys too early.

**Looking at our own bundle**, at each app start and once a day: the app compares the set the relay hands
out with its own. Only one signed by the account's keys counts.

- **One it made and the current one:** nothing to do.
- **None, or an earlier one:** the relay lost the current set; it goes again.
- **A later one it didn't make:** someone else may have the account's keys. A card above the chat list
  says so and leads to Settings, where they can get new ones. The app's own next set goes out at once,
  dated after the other one.

If the relay refuses the set, sending it again doesn't help:

- **400, dated in the future:** the phone's clock was more than a day ahead when it made the set. Nobody
  has seen that set, so the app drops it and makes one with the right time, later than the last set the
  relay accepted. A key change always makes its own set.
- **409, not newer:** the relay holds a later set. If the app was sending an earlier set of its own again, it
  makes a new one at once, dated after the relay's. If that is refused too, the next run looks again.

A set the relay had taken is kept when it's refused later: others may have used it. So is one that got no
answer the first time and a 409 later. Its 40 days start then.

The 40 days count from the replacement, not from when the set was made. A phone that is switched off
for three months doesn't replace its set, so it still has the private keys for messages waiting for it.

**Changing long-term keys** (`rotateIdentityKeys`): the request carries a new set signed by the new
keys, and the relay replaces both in one transaction. Otherwise the bundle would hold prekeys that
don't match its keys.

## Starting a chat

Adding a contact by share code starts a session too (`IdentityRepositoryImpl.addContact`), and that answer
carries no prekeys. So the app fetches the contact's bundle first, checks that it holds the same keys, and
starts from that. If the fetch fails, the contact is added without a session, and the first message makes it.

A looks up B's bundle as today (`ContactKeyVerifier`), checks both signatures on the prekeys against the
keys it trusts for B, and makes a one-time X25519 pair `EK`.

```
SK = HKDF-SHA256(
  ikm  = X25519(IK_A, SPK_B) || X25519(EK_A, IK_B) || X25519(EK_A, SPK_B) || ML-KEM secret to PQSPK_B,
  salt = "Sotto-v3-session",
  info = "prekey-establishment" || LP(IK_A) || LP(IK_B) || LP(EK_A) || LP(SPK_B) || LP(PQSPK_B) || LP(prekey id)
         || LP(ML-KEM ciphertext),
  length = 32)
A: DoubleRatchet.initAlice(SK, SPK_B)      B: DoubleRatchet.initBob(SK, SPK_B pair)
```

ML-KEM (FIPS 203) makes its secret from a random value and the public key, not from the ciphertext, so the
ciphertext goes into `info` too: both sides then agree on everything that was exchanged.

`SPK_B` is also B's first ratchet key, in place of the identity key. `EK_A`'s private key is wiped as
soon as `SK` exists.

`SessionInit` gets three optional fields: `prekeyId` and `ephemeralKey`, or `noPrekeys` if none were offered (0.9.0 and 0.9.1 only); `kemCiphertext` then belongs to
`PQSPK_B`. The init is still sent with every message until B replies. The header
then takes about 2,200 characters as sent (its JSON goes in base64 once more); the relay allows 4,096.

Session tags, replay checks, both starting at once, and the rule that nothing is kept unless the message
opens all stay as they are.

### A chat nobody has answered

A's session can wait a long time for B's first reply, with every message still pointing at the prekey it
began with. If B never got the early ones, a later one could name a prekey B has deleted. So: **before
sending in an unanswered session, A looks up B's prekeys again if the last look was over 7 days ago.** If
they changed, A starts a new session. If the lookup fails, A sends nothing yet and tries again, as for a new session.

That gives the 40 days: at most 7 days on a replaced prekey, plus 30 days waiting on the relay, plus a
margin of 3. A group message's copies are sealed once and may wait in the outbox. One sealed for prekeys
is therefore sealed again when it is sent more than 2 days later, once the app has asked the relay which
messages arrived: one that did isn't sent again. The relay keeps those receipts for 30 days and at most
1,000 per account, so without one a copy that arrived can go out twice. The recipient ignores a message it
still has; a reaction, or a message deleted there meanwhile, would show again.

## What the relay could try

| The relay... | Result |
|---|---|
| Swaps the prekeys | Refused: the signatures don't match |
| Hands out an old set | A remembers the newest `created` it has seen per contact and refuses older ones. For a new contact the message may not open, which is only disruption |
| Hides the prekeys | A refuses to start without them, and says the contact has to update: it can't tell the two apart |
| Refuses a set, keeps it and hands it out later | The owner may see the warning about someone else's keys although nobody has them. A false alarm. First messages sent to that set can't be opened, as if the relay had dropped them |

Up to 0.9.1, A started with a new contact from the long-term keys if the relay hid the prekeys.

The newest `created` a contact remembers belongs to one fingerprint: when the keys change, it starts over.
That this contact publishes prekeys is remembered apart from it and survives a key change, or the relay
could hide the new set right after one.

If the phone's clock is wrong, `created` is wrong too. A new set always gets a time later than the last
one the relay accepted.

## Older versions

| Starts the chat | Other phone | Result |
|---|---|---|
| new | new | prekeys |
| new | old, publishes none | refused: "needs to update Sotto first" |
| old | new | read, but never answered in: the answer starts a session from their prekeys, once they have some. Without the ratchet in the chat that was running, nothing more is sent there either, as they may have lost it, unless they write in it again |

The relay has to be updated before the app: on one from before prekeys, two phones that know of each other's
post-quantum ratchet can't start a new session. An old app ignores the new bundle field. After updating,
going back to an older app isn't supported: it couldn't open chats started from a prekey.

**Required** since the version after 0.9.1: no new session without prekeys. A session begun without them is read,
not refused: only messages already sent would be lost. One of ours that began without them and wasn't answered
is replaced before the next message. If the relay hides the prekeys of a phone with the new version from one on 0.9.0 or 0.9.1,
that one may go on in the session it began, which the other only reads, until it updates or looks the prekeys
up again after a week: all of it is read, but its messages start from the long-term keys that long. Chats already running stay, also one received before the update, and those without the ratchet move to a session from
prekeys with the [post-quantum ratchet](post-quantum-ratchet.md).

## Relay

- Migration 015, table `prekeys`: user id (primary key), prekey id, created, both keys, both signatures.
  One row per account, replaced on upload, deleted with the account.
- `PUT /v1/identity/me/prekeys`, signed in: checks key types and sizes, both signatures, and that
  `created` is later than the stored one (409 if not) and at most a day ahead of the relay's clock. The
  same set again is fine. 10 uploads an hour per account.
- `GET /v1/identity/{id}/keys` returns an optional `prekeys` object.
- `PUT /v1/identity/me/keys` accepts the new set even if it isn't newer than the stored one: a thief's
  set dated ahead mustn't stop the owner from changing keys. The one-day limit still applies. A rotation by an old app deletes the old row.
  With a set, the request's `fid` (or none) replaces the account's push target.
- The relay learns one new thing: when a phone last replaced its prekeys. It already knows when the
  account was last active. **Other people learn it too**: whoever can look up the account's keys sees
  `created`, so about once a week a moment the phone was on, and that it has been off if the set is much
  older than 7 days. With `KEY_LOOKUP_AUTH` that is the relay's members, otherwise anyone who has the
  user id. Accepted: contacts need the date to refuse old sets.

## App

- `KeyManager`: keeps the private keys in a `SecretStore`, two files per set, wiped after use.
- `PrekeyManager`: replace, upload, delete; one run at a time, and never during a key rotation.
- `ContactKeyVerifier`: checks the prekeys and puts them in `VerifiedKeys` / `PeerKeys`.
- `RatchetSessionManager`: session v3 beside v2; the session record keeps the prekey id and when
  the peer's prekeys were last looked up (record format 2).
- `ContactEntity`: newest `created` seen, and whether this contact has ever published prekeys, which
  makes them required (database migration).
- A key change also carries the phone's push registration, so the relay replaces both at once.
- SECURITY.md, in the same PR, and the comments in `CallManager.kt` that promise too much (docs/fresh-call-keys.md, step 0).

## What it doesn't do

- First messages from about the last 40 days stay readable to someone who takes the phone's keys,
  because their prekeys are still there.
- Someone holding the long-term keys can still pose as that person.
- Someone who can take keys from the phone can usually read the chats stored on it. The gain is for
  messages that were deleted or had disappeared.

## Left out

- **One-time prekeys**, which would shorten the 40 days to "until the first message arrives". They need
  a stock on the relay that can run out or be drained. They can be added later as another optional field.
- **Regular new sessions** in running chats: each would be weaker until the next reply.
- **Calls**: call signals keep today's keys, see the call design.

## Tests

- App and relay: both sides reach the same `SK`; test vectors shared between Kotlin and Python for the
  signed payload
- with A's and B's long-term keys and the recorded messages but not the prekey, `SK` can't be recomputed
- each kind of tampering in the relay table above; every row of the version table
- replacing: stopped at each step, lost reply, clock moved back, phone off for 90 days
- an unanswered chat after 8 and 60 days; both starting at once, with one or both on v3
- key rotation with prekeys, and stopped halfway
- groups: a member who isn't a contact
- on phones: a new chat in each direction, and one started while the other phone was off

## Order of work

1. Relay: migration, endpoint, tests. Safe to deploy alone; nothing uses it yet.
2. App: make, publish, replace and delete prekeys. Also accept v3 sessions, but don't start them.
3. App, next release: start v3 sessions. By then phones that publish prekeys can also accept them.
4. ~~Require them.~~ Done.

Steps 2 and 3 can be one release, because a phone publishes prekeys only if it can accept them.
Recommended: one release.

## Sources

- [PQXDH spec](https://signal.org/docs/specifications/pqxdh/), sections 3 and 4
- Sotto: `RatchetSessionManager.kt`, `ContactKeyVerifier.kt`, `KeyManager.kt`,
  `MessageRepositoryImpl.encryptFor`, `server/app/routers/identity.py`, `schemas.py`
