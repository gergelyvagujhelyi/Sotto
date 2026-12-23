//! Time and size of 8 pieces per message, also with 256 messages missing. Built for a phone and run
//! there over adb (README.md).
use rand::{rngs::StdRng, SeedableRng};
use sotto_spqr::ratchet::*;
use std::time::Instant;

fn main() {
    let mut rng = StdRng::seed_from_u64(9);
    let mut st = [start(true, true, &[7; 32]).unwrap(), start(false, true, &[7; 32]).unwrap()];
    for missing in [0, 256] {
        for _ in 0..missing { st[0] = send(std::mem::take(&mut st[0]), true, 8, &mut rng).unwrap().state; }
        let (mut sending, mut receiving, mut size) = (vec![], vec![], 0);
        for i in 0..if missing > 0 { 8 } else { 2000 } {
            let who = i % 2;
            let t = Instant::now();
            let s = send(st[who].clone(), true, 8, &mut rng).unwrap();
            sending.push(t.elapsed().as_micros());
            let t = Instant::now();
            st[1 - who] = receive(st[1 - who].clone(), true, &s.pieces).unwrap().state;
            receiving.push(t.elapsed().as_micros());
            st[who] = s.state;
            size = size.max(st[0].len()).max(st[1].len());
        }
        for v in [&mut sending, &mut receiving] { v.sort(); }
        println!("{missing} missing: send {} us median, {} most; receive {} median, {} most; state at most {size} bytes",
            sending[sending.len() / 2], sending[sending.len() - 1], receiving[receiving.len() / 2], receiving[receiving.len() - 1]);
    }
}
