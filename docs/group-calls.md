# Group calls

Voice calls in a group, for up to 4 people at once.

## What the user sees

- **Start:** the phone icon in the group chat's top bar. Every active member's phone rings: "Astrid is calling the group".
- **Who gets in:** the first three to answer. Once four are in, the other phones stop ringing and say the call is full.
- **In the call:** a tile for each person with their name, who is speaking, and their own state (Ringing, Connecting, Reconnecting, Muted). Mute, sound output and Leave are where they are in a call between two.
- **In the chat:** while a call goes on, a bar shows who is in it, with Join, or Full. Whoever declined, missed it or left can come in that way.
- **Leaving:** the call goes on for the others. It ends when one person is left, after a short wait for somebody to come back.
- **One person's bad connection** shows on their tile only. The call itself says "Reconnecting" only when everyone is lost.
- **History:** one line in the chat for each call: missed, or how long it lasted.
- A phone already in a call isn't rung: it gets the bar and a missed call line.
- If only the phone that gives out seats loses someone in a full call, it may give their seat away while the others still hear them. The others keep who they hear, and connect to the newcomer only once there's a place.
- A phone that is off for more than two minutes gets no missed call line if the call is over by the time it's back: the relay keeps signals no longer. (A call between two leaves a message for this.)

## How it works

**Connections.** Each phone holds an encrypted connection to every other phone in the call. There is no media server, so nothing that carries the sound can decrypt it. The phone's microphone is opened once and shared by all connections.

**When a network changes.** The phone that called restarts the connection. The one that answered asks it to (`again`), as only one side may offer. Two people who lost each other for good while both still hear a third try again up to three times, when the one who gives out seats next tells who is in the call.

**When someone is just gone.** Their phone may have died. ICE can say "connected" for a moment after every restart with nobody there, so each phone also watches that audio arrives (muted phones send silence). After 10 seconds without any the person counts as lost, and after 30 more they're dropped.

**When signals get lost.** The relay may write to a phone's connection that is already dead. So each side sends what set a connection up again, the very same bytes, after 5, 11 and 19 seconds if it isn't up by then; a phone that has had a signal ignores it. The one who gives out seats tells the whole group again every 90 seconds who is in the call, so a phone that was off, or whose app was restarted, gets the bar too. That someone left or cancelled is tried for two minutes, so it still goes out when their network comes back; it's kept on disk, for the app may be ended before that.

**Members whose keys are missing.** When someone joins, each phone looks their keys up at the relay. If that fails, the member stays *pending* there and could neither ring that phone nor be rung by it. So the keys are fetched before a call starts or rings (at most 3 seconds, side by side), when a pending member's signal comes in, and while the group's chat is open (`PendingMembers`). Only keys that match the fingerprint the admin vouched for are taken. The relay allows 300 lookups a minute per address (`KEY_LOOKUP_RATE_LIMIT`), apart from the limit for sign-ups and share codes.

**Keys.** Each connection has its own keys, made as in a call between two: the accounts' keys plus one-time X25519 and ML-KEM keys (`FreshCallKeys`). There is no shared group key, so nothing has to be changed when someone leaves. A member's keys are used only if they match the fingerprint in the group's signed roster. All of them, the ML-KEM key too, are stored on the phone; the relay is asked only for a missing one, or when a signature doesn't fit.

**Who may take part.** Active members on the roster this phone holds. A member removed during a call is disconnected by each phone as it takes the new roster. A ring from someone blocked is ignored.

**Seats.** Two people can answer at the same moment when one place is left, so one phone decides: the one longest in the call gives out seats. If it doesn't answer, the next one does, also for someone who blocked the first or whom the first can't hear yet.

**Two calls at once.** If two members start a call at the same moment, every phone keeps the one with the smaller id. The other starter comes into that one by itself. Someone who starts a call because their phone doesn't know of the one going on (its app was restarted, say) is told of it by those in it, and comes over.

**Joining.** The one who joins makes the offer to everyone already in. Two phones therefore never call each other at once.

**The bar.** Phones in the call tell all members when somebody joins or is lost, and whoever leaves tells them all too, so the bar goes even if everyone leaves at the same moment. A phone that shows the bar asks again when the chat opens and every so often while it is open. With no answer the bar goes, so a phone that died can't leave it standing.

**Addresses.** As in a call between two: a connection goes direct only if both turned direct calls on and each added or accepted the other. All others go through the relay, so members who only share a group never see each other's IP address.

**In the app.** A group call shows itself through the same `CallState` as a call between two, with the people in it added. Ringing, the notifications, the full-screen setting, the bar back to the call, the sound output and the tones are therefore the same code. `CallManager` keeps that state and hands a group call's work to `call/group/`:

- `GroupCallRoom`: who is in, seats, who calls whom (rules only).
- `GroupCallPayload`: the messages between phones and their checks.
- `GroupSignalBox`: encrypts and opens them. Each has its own ML-KEM ciphertext, so a phone that comes in late needs none of the earlier ones.
- `GroupCallSession`: one call as this phone takes part in it, without Android, network or sound.
- `WebRtcGroupLink`: the connection to one other person.
- `GroupCalls`: checks and sends the signals, and ties the above together.
- `CallAudio` (in `WebRtcEngine.kt`): the one microphone and speaker that all of the call's connections use.

## The relay

- New signal types for ringing and for the call's state. The group is named only inside the encrypted part.
- Ringing wakes a phone with a push. Today's limit of 10 calls a minute is too low for a group of 32, so rings get their own limits: 62 a minute, and 5 to one phone. The other signals of group calls have a limit of 600 a minute, and their own places among the signals kept for a phone out of reach, so they never push out another call.
- The relay has to be updated before the app. Phones on an older Sotto ignore the new signals and don't ring. As they don't confirm the ring either, the relay takes their connection for dead and they connect again, once per ring.

## Data

A fully relayed call takes about 30 MB an hour for each voice sent to one other person (estimated from about 60 MB for a call between two). That is 6 voices with three people (180 MB an hour) and 12 with four (360 MB an hour). The relay's free 1 GB a month lasts about 5.5 and 3 hours. Direct connections don't count.

## Not in the first version

Video, more than 4 people, adding someone from outside the group, comparing a code during a group call.
