# Fresh keys for each call: design

Status: built on 2026-12-24 (steps 0 to 3 below), not released yet. Step 4, requiring it, is left.

## Summary

- Up to 0.8.1 Sotto's own call encryption uses keys derived from the two accounts' long-term keys. Someone who
  recorded a call's signals and later got the called phone's long-term private keys could work out that
  call's key.
- The audio has a second layer underneath, WebRTC's DTLS-SRTP, with one-time keys. From the library's
  source, that layer has been post-quantum too since Sotto 0.7.60 (WebRTC 150.7871.10), when both
  phones have it. Confirmed on 2026-12-24: a handshake captured between two copies of the app on an
  emulator negotiated DTLS 1.3 with X25519MLKEM768.
- So this change is a second safeguard, not the fix for an open hole. It makes Sotto's own layer
  enough by itself, whatever WebRTC does or changes later.
- It needs one new field in the offer and one in the answer. No relay change, no database change.
- **Recommendation: build the rotating prekeys for first messages before this.** Those messages have
  no second end-to-end layer: under Sotto's encryption there is only TLS, which ends at the relay.

## Before (up to 0.8.1)

`CallKeyDerivation.derive` computes the call secret from:

- X25519 between the two identity keys (the same for every call between these two accounts), and
- an ML-KEM-768 secret, fresh for each call but encapsulated to the callee's long-term key. The
  ciphertext travels with the offer, so that long-term key opens it later.

`deriveCallKey` and `deriveMediaKey` then mix in the call id, which the relay sees. That separates
calls from each other; it isn't forward secrecy.

| Attacker has | Sotto's layer | DTLS-SRTP underneath |
|---|---|---|
| Recorded traffic only | safe | safe |
| Recorded traffic, later the called phone's long-term keys | **opens** | safe |
| The same and a quantum computer, both phones on 0.7.60+ | **opens** | safe, if X25519MLKEM768 was negotiated |
| The same, a phone older than 0.7.60 | **opens** | opens |
| Long-term keys *before* the call, and control of the relay | can pose as that person | same |

The last row stays true with this design: fresh keys protect past calls, not calls made after a theft.

## The exchange

Both messages are the existing `SdpPayload`, already encrypted and signed with Ed25519 and ML-DSA.
It gets one optional field, `fresh`.

1. **Offer.** The caller makes a one-time X25519 pair `(xC, XC)` and a one-time ML-KEM-768 pair
   `(kC, KC)`, and sends `fresh = {v: 1, x: XC, kem: KC}`.
2. **Accept.** Only when the user accepts, the callee makes `(xB, XB)`, encapsulates to `KC` to get
   `(ct, ssK)`, computes `ssX = X25519(xB, XC)` and derives the keys below. It sends
   `fresh = {v: 1, x: XB, kem: ct, mac: tag}` in the answer.
3. **Answer.** The caller decapsulates `ct`, computes the same `ssX`, derives the keys and checks `tag`.

```
transcript = SHA-256( LP("Sotto-call-fresh-v1") || LP(callId)
                      || LP(caller fingerprint) || LP(callee fingerprint)
                      || LP(XC) || LP(KC) || LP(XB) || LP(ct) )
secret     = shake256Kdf(ikm = LP(today's media key) || LP(ssX) || LP(ssK),
                         salt = transcript, info = "Sotto-call-fresh-v1", length = 64)
media key  = secret[0:32]
tag        = shake256Kdf(ikm = secret[32:64], salt = transcript, info = "callee-confirm", length = 32)
```

`LP` is the length prefix already used for signatures; `shake256Kdf` is the existing KMAC256.

- **Today's key stays in the mix**, so the result is never weaker than now, even if the new part had
  a flaw.
- **The tag** is there because ML-KEM doesn't report a wrong ciphertext: it returns another secret.
  Without it a mismatch would be a connected call with no sound. Compared in constant time.
- **Refused:** wrong lengths, an ML-KEM key that isn't ML-KEM-768, an all-zero X25519 result, an
  unknown `v`.

### What it covers

Only the audio. The offer and answer have to travel before the fresh key exists. ICE candidates and
the verify-by-phone steps could move to it, but signals arrive out of order, are resent, and can come
before the answer, so two keys in use at once would bring back the kind of call-setup bugs fixed in
0.7.63. They stay as they are. So the called phone's long-term keys, stolen
later, still open recorded signals. These hold mostly network addresses. In a direct call some of them
are ones the relay doesn't see otherwise: each phone's address on its own network, and its public IPv6
address (the relay is reached over IPv4 only).

### Installing the key

`setupWebRtc` keeps installing today's key first, so there is never an engine without one. The fresh
key then replaces it at index 0 with `setSharedKey`:

- callee: before `handleRemoteOffer`;
- caller: after the tag is checked, before `handleRemoteAnswer`.

Audio can't flow before the caller applies the answer, so no audio should use the old key. In the
library's source `SetSharedKey` also updates cryptors that already exist. **Checked on 2026-12-24** in calls between
two copies of the app, on an emulator and on a Galaxy Note 9: with the replacement on both sides each
decrypts the other's audio; in a build whose caller skips it, neither does.

An ICE restart changes the network path, not the key: the fresh key lasts for the whole call.

### Lifetime of the one-time keys

- They live in `CallLink`, in memory only. The existing `_pending…KemCiphertext` fields are shared by
  all calls; when both people call at once, two calls overlap, so these mustn't be.
- The caller's are wiped once the answer is processed, and on every way a call can end.
- The callee makes its own only on accept: a declined or missed call creates none.
- Sotto killed while ringing loses them, and the call with it, as today.

As elsewhere in the app, the arrays are wiped, but copies inside libraries can outlive that a while.

## Older versions

| Caller | Callee | Result |
|---|---|---|
| new | new | fresh key |
| new | old | the old app ignores `fresh` and answers without it: today's key |
| old | new | no `fresh` in the offer: today's key |

**Can the relay force today's key? No.** `fresh` is inside the encrypted and signed payload, so
removing it breaks the signature. A missing field therefore means the other app is old. Only someone
with that person's private keys could leave it out, and they could pose as them anyway. That's why
there is no remembered "this contact had fresh keys" flag.

Two rules make this hold, each with a test:

- a callee that gets a valid `fresh` always answers with one;
- a `fresh` that is present but wrong ends the call. It never falls back.

As today, none of this helps with a contact whose keys were swapped at first contact. That is what
verifying in person or by phone is for.

**Making it required.** The relay already records each account's app version. Once every account
has the new version, a later release refuses calls without `fresh` and says which side has to update.

## Cost

- Offer: about 2.2 KB more on the wire (an ML-KEM key is about 1.6 KB in base64, then encrypted and
  encoded again). Answer: about 2.1 KB more. The relay's limit is 64 KB per payload.
- One ML-KEM key generation and one X25519 for the caller before the offer, and one encapsulation and
  one X25519 for the callee on accept. On a Galaxy Note 9 (debug
  build, 2026-12-24): 8 to 62 ms before the offer, 6 to 140 ms on accept, 6 to 90 ms when
  the answer arrives; the first call after a start is the slowest.

## Tests

Unit tests:

- both sides get the same key; two calls between the same people get different ones
- with both accounts' long-term keys and all signals, but no one-time key, the media key can't be
  recomputed from the inputs
- changing any transcript field, `ct` or `tag` ends the call
- all three rows of the version table, with payloads as 0.8.0 writes them
- everything is wiped after answer, decline, hangup, timeout, failure, and when both call at once
- a repeated answer doesn't derive again

On phones: new to new, both directions with 0.8.0, relayed and direct, Wi-Fi to mobile during a call,
both calling at once, and an answer that arrives late.

Done by 2026-12-24, all with two copies on one device and a direct path: new to new, both directions with
0.8.1, and a wrong tag, which ends the call on both. **Left for two real phones:** a relayed call, Wi-Fi to
mobile during a call, both calling at once, and a late answer.

## Order of work

0. **Check and correct (small, worth doing now).** Log `tlsVersion` and `dtlsCipher` from WebRTC's
   stats in Diagnostics. DTLS 1.3 is needed for the post-quantum exchange but doesn't prove it: the
   stats have no field for the group, so proof takes a packet capture of a test call's handshake.
   The comments in `CallManager.kt` and SECURITY.md are already right.
1. **Derivation and tests**, not connected to calls yet.
2. **Prove the key replacement** on two phones.
3. **Offer and answer**, with today's key for older apps. Release.
4. **Require it** once everyone has updated.

## Decision

2026-12-23: the prekeys come first, then the [post-quantum ratchet](post-quantum-ratchet.md), then this.
Step 0's handshake was captured with the rest, on 2026-12-24.

## Sources

- Sotto: `CallKeyDerivation.kt`, `CallManager.kt` (`sendSignal`, `ensureSessionKeys`,
  `deriveMediaKey`, `acceptCall`, `processAnswerPayload`), `WebRtcEngine.kt`, `schemas.py`.
- Post-quantum DTLS on by default: [webrtc-sdk/webrtc 996e4d8ed](https://github.com/webrtc-sdk/webrtc/commit/996e4d8ed),
  2026-12-04, an ancestor of the commit
  [150.7871.10](https://github.com/webrtc-sdk/android/releases/tag/v150.7871.10) was built from.
- `SetSharedKey`: `api/crypto/frame_crypto_transformer.h` on the `m150_release` branch.
