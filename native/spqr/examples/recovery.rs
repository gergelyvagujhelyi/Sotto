//! How soon a chat recovers once a phone's ratchet state was copied (docs/post-quantum-ratchet.md).
//! The copy follows every message with its own randomness. It opens a message if it knows the
//! chain of that message's epoch, also when it can no longer follow the exchange itself.
//!   cargo run --release --example recovery -- 600     (chats per line)
use rand::{rngs::StdRng, Rng, SeedableRng};
use prost::Message;
use spqr::*;
use std::{collections::HashMap, time::Instant};

fn start(d: Direction) -> SerializedState {
    initial_state(Params { direction: d, version: Version::V1, min_version: Version::V1, auth_key: &[7u8; 32], chain_params: ChainParams::default() }).unwrap()
}

/// Who writes next: 0 or 1.
fn next(pattern: &str, i: usize, last: usize, rng: &mut StdRng) -> usize {
    match pattern {
        "alternating" => i % 2,
        "bursts" => if rng.random_bool(0.3) { 1 - last } else { last }, // about 3 in a row
        "one-sided" => if rng.random_bool(1.0 / 6.0) { 1 } else { 0 },  // 5 to 1
        _ => unreachable!(),
    }
}

struct Outcome { from_a: usize, from_b: usize, total: usize }

/// The newest epoch of a state's chain, and the root its next one is made from. Each root is made
/// from the one before and the epoch's secret: the same root means knowing every secret up to it.
fn newest(state: &SerializedState) -> Option<(u64, Vec<u8>)> {
    let chain = proto::pq_ratchet::PqRatchetState::decode(state.as_slice()).unwrap().chain?;
    Some((chain.current_epoch, chain.next_root))
}

/// The epoch whose chain a piece's key comes from: the piece names the one being agreed on.
fn key_epoch(piece: &[u8]) -> u64 {
    let (mut epoch, mut shift) = (0u64, 0);
    for b in &piece[1..] { // after the version
        epoch |= u64::from(b & 0x7f) << shift;
        if b & 0x80 == 0 { break; }
        shift += 7;
    }
    epoch - 1
}

/// One phone's state is copied at a random moment; how many messages can the copy still open?
fn trial(pattern: &str, k: usize, loss: f64, seed: u64, control: bool) -> Option<Outcome> {
    let mut rng = StdRng::seed_from_u64(seed);
    let mut thief_rng = StdRng::seed_from_u64(seed ^ 0xdead_beef_0000);
    let mut own = [StdRng::seed_from_u64(seed ^ 0xa1), StdRng::seed_from_u64(seed ^ 0xb2)];
    let mut st = [start(Direction::A2B), start(Direction::B2A)];
    let warm = 400 / k + rng.random_range(0..(400 / k));
    let victim = rng.random_range(0..2usize);
    let mut copy: Option<SerializedState> = None;
    let mut real: HashMap<u64, Vec<u8>> = HashMap::new();
    let mut known = 0;
    let (mut sent, mut opened) = ([0usize; 2], Outcome { from_a: 0, from_b: 0, total: 0 });
    let limit = warm + 4000 / k + 400;
    let mut last = 0;
    for i in 0..limit {
        if i == warm {
            copy = Some(st[victim].clone());
            known = newest(&st[victim]).unwrap().0;
            if control { thief_rng = own[victim].clone(); }
        }
        let who = next(pattern, i, last, &mut rng);
        last = who;
        let lost = rng.random_bool(loss);
        let mut all = true;
        for _ in 0..k {
            let s = send(&st[who], &mut own[who]).unwrap();
            st[who] = s.state;
            if !lost {
                let r = recv(&st[1 - who], &s.msg).unwrap();
                st[1 - who] = r.state;
                assert_eq!(r.key, s.key);
            }
            assert!(s.key.is_some());
            real.extend(st.iter().filter_map(newest));
            if let Some(c) = copy.as_mut() {
                if who == victim {
                    if let Ok(x) = send(c, &mut thief_rng) { *c = x.state; }
                } else if !lost {
                    if let Ok(x) = recv(c, &s.msg) { *c = x.state; }
                }
                let (epoch, root) = newest(c).unwrap();
                if real.get(&epoch) == Some(&root) { known = known.max(epoch); }
                all &= key_epoch(&s.msg) <= known;
            }
        }
        if copy.is_some() {
            sent[who] += 1;
            // A lost message counts too: the relay may have it.
            if all { opened = Outcome { from_a: sent[0], from_b: sent[1], total: sent[0] + sent[1] }; }
        }
    }
    // Still opening near the end: it never recovered in this run.
    if opened.total + 100 > sent[0] + sent[1] { None } else { Some(opened) }
}

fn pct(v: &mut Vec<usize>, p: f64) -> usize { v.sort(); v[((v.len() - 1) as f64 * p) as usize] }

fn main() {
    let n: u64 = std::env::args().nth(1).map(|x| x.parse().unwrap()).unwrap_or(40);
    println!("pattern      loss k | messages until recovered, both people together: median 95% max | each (A, B) median | never");
    let t0 = Instant::now();
    for (pattern, loss) in [("alternating", 0.0), ("bursts", 0.0), ("one-sided", 0.0), ("bursts", 0.1)] {
        for k in [1usize, 4, 8] {
            let hs: Vec<_> = (0..6u64).map(|t| std::thread::spawn(move || {
                (0..n).filter(|i| i % 6 == t).map(|i| trial(pattern, k, loss, 1000 + i, false)).collect::<Vec<_>>()
            })).collect();
            let r: Vec<Option<Outcome>> = hs.into_iter().flat_map(|h| h.join().unwrap()).collect();
            let never = r.iter().filter(|x| x.is_none()).count();
            let ok: Vec<&Outcome> = r.iter().flatten().collect();
            let mut t: Vec<usize> = ok.iter().map(|o| o.total).collect();
            let mut a: Vec<usize> = ok.iter().map(|o| o.from_a).collect();
            let mut b: Vec<usize> = ok.iter().map(|o| o.from_b).collect();
            if t.is_empty() { println!("{pattern:12} {loss:.1} {k} | none recovered"); continue; }
            println!("{pattern:12} {loss:.1} {k} | {:4} {:4} {:4} | {:3} {:3} | {never}/{}", pct(&mut t, 0.5), pct(&mut t, 0.95), pct(&mut t, 1.0), pct(&mut a, 0.5), pct(&mut b, 0.5), r.len());
        }
    }
    let c = (0..20).filter(|i| trial("bursts", 4, 0.0, 9000 + i, true).is_none()).count();
    println!("control, copy knows the phone's randomness too: never shut out in {c}/20");
    // Sizes and time, alternating.
    let mut rng = StdRng::seed_from_u64(5);
    let mut st = [start(Direction::A2B), start(Direction::B2A)];
    let (mut msg, mut state, mut ts, mut tr) = (vec![], vec![], 0u128, 0u128);
    let mut slow = 0u128;
    for i in 0..4000 {
        let w = i % 2;
        let t = Instant::now(); let s = send(&st[w], &mut rng).unwrap(); let d = t.elapsed().as_micros(); ts += d; slow = slow.max(d);
        let t = Instant::now(); let r = recv(&st[1 - w], &s.msg).unwrap(); let d = t.elapsed().as_micros(); tr += d; slow = slow.max(d);
        st[w] = s.state; st[1 - w] = r.state;
        msg.push(s.msg.len()); state.push(st[w].len());
    }
    println!("one piece: {} bytes median, {} max; state: {} bytes median, {} max; send {} us, recv {} us on average, slowest {} us",
        pct(&mut msg, 0.5), pct(&mut msg, 1.0), pct(&mut state, 0.5), pct(&mut state, 1.0), ts / 4000, tr / 4000, slow);
    println!("took {:?}", t0.elapsed());
}
