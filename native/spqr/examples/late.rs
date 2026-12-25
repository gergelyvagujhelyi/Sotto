//! How many messages can come in before a late one and it still opens: one message is kept back
//! while the chat goes on. Signal's chain keeps an epoch's keys only until the next but one.
//!   cargo run --release --example late -- 200     (chats per line)
use rand::{rngs::StdRng, Rng, SeedableRng};
use sotto_spqr::ratchet::*;

fn run(pattern: &str, k: usize, seed: u64) -> usize {
    let mut rng = StdRng::seed_from_u64(seed);
    let secret = [7u8; 32];
    let mut st = [start(true, true, &secret).unwrap(), start(false, true, &secret).unwrap()];
    let (mut last, mut kept) = (0usize, None);
    let warm = 400 / k + rng.random_range(0..400 / k);
    let mut after = 0;
    for i in 0..100_000 {
        let who = match pattern {
            "alternating" => i % 2,
            "bursts" => if rng.random_bool(0.3) { 1 - last } else { last },
            _ => usize::from(rng.random_bool(1.0 / 6.0)),
        };
        last = who;
        let s = send(std::mem::take(&mut st[who]), true, k, &mut rng).unwrap();
        st[who] = s.state;
        if i >= warm && kept.is_none() { kept = Some((who, s.pieces)); continue; }
        st[1 - who] = receive(std::mem::take(&mut st[1 - who]), true, &s.pieces).unwrap().state;
        if let Some((from, pieces)) = &kept {
            if receive(st[1 - from].clone(), true, pieces).is_err() { return after; }
            after += 1;
        }
    }
    unreachable!()
}

fn main() {
    let n: u64 = std::env::args().nth(1).map_or(200, |a| a.parse().unwrap());
    println!("messages in between (both people) that a late one survives: fewest / 5% / median");
    for pattern in ["alternating", "bursts", "one-sided"] {
        for k in [1usize, 2, 3, 4, 8] {
            let threads: Vec<_> = (0..6).map(|t| std::thread::spawn(move || (0..n).filter(|i| i % 6 == t).map(|i| run(pattern, k, 77 + i)).collect::<Vec<_>>())).collect();
            let mut r: Vec<_> = threads.into_iter().flat_map(|t| t.join().unwrap()).collect();
            r.sort();
            println!("{pattern:12} {k} | {:4} {:4} {:4}", r[0], r[r.len() / 20], r[r.len() / 2]);
        }
    }
}
