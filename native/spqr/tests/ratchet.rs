use rand::{rngs::StdRng, Rng, SeedableRng};
use sotto_spqr::ratchet::*;

const K: usize = 8;

struct Chat { st: [Vec<u8>; 2], rng: StdRng }

impl Chat {
    fn new(seed: u64, known: [bool; 2]) -> Self {
        let secret = [7u8; 32];
        Chat { st: [start(true, known[0], &secret).unwrap(), start(false, known[1], &secret).unwrap()], rng: StdRng::seed_from_u64(seed) }
    }
    fn send(&mut self, who: usize) -> (Vec<Vec<u8>>, Vec<Vec<u8>>) {
        let s = send(self.st[who].clone(), false, K, &mut self.rng).unwrap();
        self.st[who] = s.state;
        (s.pieces, s.keys)
    }
    fn get(&mut self, who: usize, pieces: &[Vec<u8>]) -> Vec<Vec<u8>> {
        let r = receive(self.st[who].clone(), false, pieces).unwrap();
        self.st[who] = r.state;
        r.keys
    }
}

#[test]
fn both_sides_get_the_same_keys_and_never_one_twice() {
    let mut c = Chat::new(1, [true, true]);
    let mut seen = std::collections::HashSet::new();
    for _ in 0..600 {
        let who = c.rng.random_range(0..2);
        let (pieces, keys) = c.send(who);
        assert_eq!((pieces.len(), keys.len()), (K, K));
        if c.rng.random_bool(0.1) { continue; } // lost
        assert_eq!(c.get(1 - who, &pieces), keys);
        for k in keys { assert_eq!(k.len(), 32); assert!(seen.insert(k)); }
    }
}

#[test]
fn keys_start_once_the_other_phone_has_shown_it_has_the_ratchet() {
    let mut c = Chat::new(2, [false, false]);
    let first = c.send(0);
    let second = c.send(0);
    assert!(first.1.is_empty() && second.1.is_empty());
    assert_eq!(status(&c.st[0]).unwrap(), Status::Open);
    // Out of order, and one of them after the answer.
    assert_eq!(c.get(1, &second.0), second.1);
    assert_eq!(status(&c.st[1]).unwrap(), Status::On);
    let answer = c.send(1);
    assert_eq!(answer.1.len(), K);
    assert_eq!(c.get(1, &first.0), first.1);
    assert_eq!(c.get(0, &answer.0), answer.1);
    assert_eq!(status(&c.st[0]).unwrap(), Status::On);
    let next = c.send(0);
    assert_eq!(next.1.len(), K);
    assert_eq!(c.get(1, &next.0), next.1);
}

#[test]
fn a_phone_without_the_ratchet_turns_it_off_unless_its_required() {
    // An older app sends nothing; the caller hands that in as an empty piece.
    let off = receive(Chat::new(3, [false, false]).st[0].clone(), false, &[vec![]]).unwrap();
    assert_eq!(status(&off.state).unwrap(), Status::Off);
    assert!(off.keys.is_empty());
    let sent = send(off.state.clone(), false, K, &mut StdRng::seed_from_u64(3)).unwrap();
    assert!(send(off.state, true, K, &mut StdRng::seed_from_u64(3)).is_err());
    assert!(sent.keys.is_empty() && sent.pieces.iter().all(|p| p.is_empty()));
    assert!(receive(Chat::new(3, [true, true]).st[0].clone(), true, &[vec![]]).is_err());
}

#[test]
fn a_message_without_keys_is_refused_where_the_ratchet_is_required() {
    let mut c = Chat::new(7, [true, false]);
    let before = c.send(1);
    assert!(before.1.is_empty() && before.0.iter().all(|p| !p.is_empty()));
    assert!(matches!(receive(c.st[0].clone(), true, &before.0), Err(Failure::NoKeys)));
    // Nor once the chat goes on, when Signal's code would still take it.
    for _ in 0..3 { let (p, _) = c.send(0); c.get(1, &p); let (p, _) = c.send(1); c.get(0, &p); }
    assert_eq!(status(&c.st[0]).unwrap(), Status::On);
    assert!(receive(c.st[0].clone(), false, &before.0).unwrap().keys.is_empty());
    assert!(matches!(receive(c.st[0].clone(), true, &before.0), Err(Failure::NoKeys)));
}

/// Once it knows, a phone's new sessions have keys from their first message.
#[test]
fn a_session_started_by_a_phone_that_knows_has_keys_at_once() {
    let mut c = Chat::new(9, [false, false]);
    let (first, _) = c.send(0);
    c.get(1, &first); // from here the second knows
    let (answer, keys) = c.send(1);
    assert_eq!(keys.len(), K);
    c.get(0, &answer);
    let secret = [8u8; 32];
    let s = send(start(true, true, &secret).unwrap(), false, K, &mut c.rng).unwrap();
    let r = receive(start(false, true, &secret).unwrap(), true, &s.pieces).unwrap();
    assert_eq!((r.keys.len(), r.keys), (K, s.keys));
}

/// Both start at once, before either knows. One's first message comes after all the rest.
#[test]
fn a_first_message_from_before_the_other_phone_knew_opens_however_late() {
    let mut c = Chat::new(11, [false, false]);
    let own = start(true, false, &[9; 32]).unwrap();
    let late = send(own, false, K, &mut c.rng).unwrap();
    for _ in 0..200 { for w in 0..2 { let (p, k) = c.send(w); assert_eq!(c.get(1 - w, &p), k); } }
    let r = receive(start(false, true, &[9; 32]).unwrap(), false, &late.pieces).unwrap();
    assert!(r.keys.is_empty() && late.keys.is_empty());
    // What is sent in that session from here on has keys.
    assert_eq!(send(r.state, true, K, &mut c.rng).unwrap().keys.len(), K);
}

/// One that knows starts with keys; the other, which doesn't, still opens that.
#[test]
fn a_phone_that_doesnt_know_yet_opens_a_session_started_with_keys() {
    let mut c = Chat::new(10, [true, false]);
    for _ in 0..3 { let (p, k) = c.send(0); assert_eq!(k.len(), K); assert_eq!(c.get(1, &p), k); }
    let (p, k) = c.send(1);
    assert_eq!(k.len(), K);
    assert_eq!(c.get(0, &p), k);
}

#[test]
fn an_empty_piece_among_others_doesnt_turn_the_ratchet_off() {
    let mut c = Chat::new(8, [false, false]);
    let (pieces, _) = c.send(1);
    for i in 0..K {
        let mut bad = pieces.clone();
        bad[i].clear();
        assert!(matches!(receive(c.st[0].clone(), false, &bad), Err(Failure::MixedKeys)));
    }
}

#[test]
fn two_hundred_and_fifty_six_late_messages_still_open() {
    let mut c = Chat::new(4, [true, true]);
    let late: Vec<_> = (0..256).map(|_| c.send(0)).collect();
    let newest = c.send(0);
    assert_eq!(c.get(1, &newest.0), newest.1);
    for (pieces, keys) in late.iter().rev() { assert_eq!(&c.get(1, pieces), keys); }
    // Each only once.
    assert!(receive(c.st[1].clone(), true, &late[0].0).is_err());
}

/// Signal's chain forgets an epoch's keys once the next but one begins (examples/late.rs). A state
/// kept from before the first later message still opens what was missing then.
#[test]
fn a_state_kept_from_before_a_gap_opens_the_missing_messages_whenever_they_come() {
    let mut c = Chat::new(6, [true, true]);
    for _ in 0..30 { for w in 0..2 { let (p, _) = c.send(w); c.get(1 - w, &p); } }
    let missing: Vec<_> = (0..5).map(|_| c.send(0)).collect();
    let mut kept = c.st[1].clone();
    for _ in 0..500 { for w in 0..2 { let (p, _) = c.send(w); c.get(1 - w, &p); } }
    for (pieces, keys) in missing.iter().rev() {
        assert!(receive(c.st[1].clone(), true, pieces).is_err());
        let r = receive(kept, true, pieces).unwrap();
        assert_eq!(&r.keys, keys);
        kept = r.state;
    }
}

#[test]
fn damaged_input_is_an_error_and_never_a_panic() {
    let mut c = Chat::new(5, [true, true]);
    for _ in 0..40 { for w in 0..2 { let (p, _) = c.send(w); c.get(1 - w, &p); } }
    let (pieces, _) = c.send(0);
    let mut rng = StdRng::seed_from_u64(55);
    for _ in 0..3000 {
        let mut bad = pieces.clone();
        let i = rng.random_range(0..K);
        match rng.random_range(0..3) {
            0 => { let at = rng.random_range(0..bad[i].len()); bad[i][at] ^= 1 << rng.random_range(0..8); }
            1 => { let to = rng.random_range(0..bad[i].len()); bad[i].truncate(to); }
            _ => bad[i] = (0..rng.random_range(0..60)).map(|_| rng.random()).collect(),
        }
        // An accepted change gives other keys or a state that's dropped with the message; the
        // message's own encryption, which covers the pieces, is what refuses it.
        let _ = receive(c.st[1].clone(), true, &bad);
    }
    assert!(receive(c.st[1].clone(), true, &[]).is_err());
    assert!(receive(c.st[1].clone(), true, &vec![vec![]; MAX_PIECES + 1]).is_err());
    assert!(send(c.st[0].clone(), true, 0, &mut rng).is_err());
    assert!(send(c.st[0].clone(), true, MAX_PIECES + 1, &mut rng).is_err());
    assert!(start(true, true, &[1; 31]).is_err());
    assert!(status(&vec![0xff; 40]).is_err());
}
