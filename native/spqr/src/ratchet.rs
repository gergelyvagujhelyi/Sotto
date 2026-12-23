//! What Sotto needs of Signal's ratchet: several of its messages ("pieces") go with one of ours.

use rand::{CryptoRng, Rng};
use spqr::{ChainParams, CurrentVersion, Direction, Error, Params, SerializedState, Version};

/// More pieces in one message than this is an error, sent or received.
pub const MAX_PIECES: usize = 16;

/// Keys kept for messages that come late, in each of Signal's epochs: Sotto keeps 256 skipped
/// messages, here with up to MAX_PIECES keys each.
const LATE_KEYS: u32 = 256 * MAX_PIECES as u32;

#[derive(Debug)]
pub enum Failure {
    Ratchet(Error),
    Pieces(usize),
    /// Some pieces of one message had a key, or anything in them, and others not: no honest phone
    /// does that.
    MixedKeys,
    /// A message without a key where the other phone is known to have the ratchet.
    NoKeys,
    Secret,
}

impl From<Error> for Failure {
    fn from(e: Error) -> Self {
        Failure::Ratchet(e)
    }
}

impl std::fmt::Display for Failure {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Failure::Ratchet(e) => write!(f, "{e}"),
            Failure::Pieces(n) => write!(f, "{n} pieces"),
            Failure::MixedKeys => write!(f, "only some pieces are complete"),
            Failure::NoKeys => write!(f, "no key, but the session requires one"),
            Failure::Secret => write!(f, "the secret isn't 32 bytes"),
        }
    }
}

/// How far the two phones have settled whether they use the ratchet.
#[derive(Debug, PartialEq, Clone, Copy)]
pub enum Status {
    /// The other phone doesn't have it: this session goes on without.
    Off = 0,
    /// Nothing of the other phone's came in yet. There are keys all the same in a session started
    /// as `known`.
    Open = 1,
    On = 2,
}

/// The first state of a session. `known`: the other phone has shown it has the ratchet, by any
/// pieces of its own that came before. Then keys are there from the first message, and a message
/// without the ratchet is refused. An empty state is one where the ratchet is off.
pub fn start(initiator: bool, known: bool, secret: &[u8]) -> Result<SerializedState, Failure> {
    if secret.len() != 32 {
        return Err(Failure::Secret);
    }
    Ok(spqr::initial_state(Params {
        direction: if initiator { Direction::A2B } else { Direction::B2A },
        version: Version::V1,
        min_version: if known { Version::V1 } else { Version::V0 },
        auth_key: secret,
        chain_params: ChainParams { max_ooo_keys: LATE_KEYS, ..ChainParams::default() },
    })?)
}

pub fn status(state: &SerializedState) -> Result<Status, Failure> {
    Ok(match spqr::current_version(state)? {
        CurrentVersion::NegotiationComplete(Version::V0) => Status::Off,
        CurrentVersion::NegotiationComplete(_) => Status::On,
        CurrentVersion::StillNegotiating { .. } => Status::Open,
    })
}

pub struct Sent {
    pub state: SerializedState,
    pub pieces: Vec<Vec<u8>>,
    /// One per piece, or empty: whether there are any decides if they're mixed in, not [`Status`].
    pub keys: Vec<Vec<u8>>,
}

/// `required`: as for [`receive`]; never sends a message without keys then.
pub fn send<R: Rng + CryptoRng>(state: SerializedState, required: bool, pieces: usize, rng: &mut R) -> Result<Sent, Failure> {
    if pieces == 0 || pieces > MAX_PIECES {
        return Err(Failure::Pieces(pieces));
    }
    let mut out = Sent { state, pieces: Vec::with_capacity(pieces), keys: Vec::with_capacity(pieces) };
    for _ in 0..pieces {
        let s = spqr::send(&out.state, rng)?;
        out.state = s.state;
        out.pieces.push(s.msg);
        out.keys.extend(s.key);
    }
    all_or_none(&out.keys, pieces)?;
    if required && out.keys.is_empty() {
        return Err(Failure::NoKeys);
    }
    Ok(out)
}

pub struct Received {
    pub state: SerializedState,
    pub keys: Vec<Vec<u8>>,
}

/// The new state is the caller's to keep or drop: only once the message itself has opened.
/// `required`: the session began with keys, so every message of it has them and one without is
/// refused. (Signal's code alone takes one without at any time while it keeps epoch 0.)
pub fn receive(state: SerializedState, required: bool, pieces: &[Vec<u8>]) -> Result<Received, Failure> {
    if pieces.is_empty() || pieces.len() > MAX_PIECES {
        return Err(Failure::Pieces(pieces.len()));
    }
    // An empty piece says "no ratchet here" and turns it off: never one among others.
    if pieces.len() > 1 && pieces.iter().any(|p| p.is_empty()) {
        return Err(Failure::MixedKeys);
    }
    let mut out = Received { state, keys: Vec::with_capacity(pieces.len()) };
    for piece in pieces {
        let r = spqr::recv(&out.state, piece)?;
        out.state = r.state;
        out.keys.extend(r.key);
    }
    all_or_none(&out.keys, pieces.len())?;
    if required && out.keys.is_empty() {
        return Err(Failure::NoKeys);
    }
    Ok(out)
}

fn all_or_none(keys: &[Vec<u8>], pieces: usize) -> Result<(), Failure> {
    if keys.is_empty() || keys.len() == pieces { Ok(()) } else { Err(Failure::MixedKeys) }
}
