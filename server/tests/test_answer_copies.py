"""AnswerCopies: the callee's answer and candidates, kept for the caller's next socket."""

import json

from app.services.answer_copies import AnswerCopies


def _signal(kind: str, call_id: str = "c1", sender: str = "bob", size: int = 10) -> str:
    return json.dumps({"type": kind, "sender_id": sender, "call_id": call_id, "encrypted_payload": "e" * size})


def _store(**limits) -> AnswerCopies:
    return AnswerCopies(**{"ttl": 120, "per_caller": 3, "per_sender": 10_000, "total": 100_000, **limits})


def test_one_callee_cant_fill_the_store_for_everyone():
    copies = _store(per_sender=3 * len(_signal("call_answer", "c0", "mallory", size=100)))
    for i in range(5):
        copies.keep(f"caller{i}", "mallory", _signal("call_answer", f"c{i}", "mallory", size=100))
    assert copies.callers() == ["caller0", "caller1", "caller2"]
    assert copies.keep("alice", "bob", _signal("call_answer", size=100))  # another callee still fits


def test_an_answer_takes_its_callers_candidates_place_when_the_store_is_full():
    answer = _signal("call_answer", size=100)
    ice = [_signal("call_ice_candidate", size=100 + i) for i in range(3)]
    copies = _store(total=sum(map(len, ice)) + 5)
    for c in ice:
        assert copies.keep("alice", "bob", c)
    assert copies.keep("alice", "bob", answer)  # the oldest candidate made room
    assert [p for _, p in copies["alice"]] == ice[1:] + [answer]
    assert copies.bytes == copies.sender_bytes("bob") == sum(len(p) for _, p in copies["alice"])


def test_a_candidate_doesnt_push_out_an_answer():
    answers = [_signal("call_answer", f"c{i}") for i in range(3)]
    copies = _store()
    for a in answers:
        copies.keep("alice", "bob", a)
    assert not copies.keep("alice", "bob", _signal("call_ice_candidate"))
    assert [p for _, p in copies["alice"]] == answers


def test_take_and_put_back_keep_the_counts():
    copies = _store()
    copies.keep("alice", "bob", _signal("call_answer"))
    copies.keep("alice", "bob", _signal("call_ice_candidate"))
    taken = copies.take("alice")
    assert copies.bytes == 0 and copies.sender_bytes("bob") == 0 and "alice" not in copies
    copies.put_back("alice", taken[1:])
    assert [p for _, p in copies["alice"]] == [taken[1][1]]
    assert copies.bytes == copies.sender_bytes("bob") == len(taken[1][1])
