"""Auth tokens: the freshness window, and the ML-DSA signature every account must add."""

import base64

import pytest

from app import config
from app.auth import TOKEN_MAX_AGE_MS, verify_token
from tests.auth_helpers import fresh_ts_ms, generate_ed25519_keypair, mldsa_sign_b64, pqc_keys_for


def _token(priv, user_id: str, ts_ms: int, with_mldsa: bool = True) -> str:
    """Ed25519 + ML-DSA-65 (the account's own) over ``<user_id>.<ts_ms>``; Ed25519 only without."""
    payload = f"{user_id}.{ts_ms}"
    sig = base64.b64encode(priv.sign(payload.encode())).decode()
    token = f"{payload}.{sig}"
    if with_mldsa:
        token += "." + mldsa_sign_b64(pqc_keys_for(priv).mldsa_private, payload.encode())
    return token


def _keys():
    """(Ed25519 private key, Ed25519 public b64, ML-DSA-65 public b64) of a new account."""
    priv, pub = generate_ed25519_keypair()
    return priv, pub, pqc_keys_for(priv).mldsa_public_b64


def _now() -> int:
    return fresh_ts_ms()


def test_window_is_five_minutes_each_way():
    priv, pub, pqc_pub = _keys()
    assert TOKEN_MAX_AGE_MS == 5 * 60 * 1000
    assert verify_token(_token(priv, "u1", _now() - 4 * 60_000), pub, pqc_pub) == "u1"
    assert verify_token(_token(priv, "u1", _now() + 4 * 60_000), pub, pqc_pub) == "u1"
    with pytest.raises(ValueError, match="expired"):
        verify_token(_token(priv, "u1", _now() - 6 * 60_000), pub, pqc_pub)
    with pytest.raises(ValueError, match="expired"):
        verify_token(_token(priv, "u1", _now() + 6 * 60_000), pub, pqc_pub)


def test_token_without_mldsa_signature_is_refused():
    """A 3-part (Ed25519-only) token is refused, so nobody can sign in without ML-DSA-65."""
    priv, pub, pqc_pub = _keys()
    assert verify_token(_token(priv, "u1", _now()), pub, pqc_pub) == "u1"
    with pytest.raises(ValueError, match="Malformed"):
        verify_token(_token(priv, "u1", _now(), with_mldsa=False), pub, pqc_pub)
    # An empty fourth part is no signature either.
    with pytest.raises(ValueError, match="ML-DSA-65 signature required"):
        verify_token(_token(priv, "u1", _now(), with_mldsa=False) + ".", pub, pqc_pub)


def test_account_without_mldsa_key_cannot_sign_in():
    """No classical-only accounts: one without a stored ML-DSA-65 key is refused outright."""
    priv, pub, _ = _keys()
    with pytest.raises(ValueError, match="no ML-DSA-65 key"):
        verify_token(_token(priv, "u1", _now()), pub, "")
    with pytest.raises(ValueError):
        verify_token(_token(priv, "u1", _now(), with_mldsa=False), pub, "")


def test_mldsa_signature_by_another_key_is_refused():
    priv, pub, _ = _keys()
    _, _, other_pqc_pub = _keys()
    with pytest.raises(ValueError, match="Invalid ML-DSA-65 signature"):
        verify_token(_token(priv, "u1", _now()), pub, other_pqc_pub)


@pytest.fixture
def single_use_tokens(monkeypatch):
    monkeypatch.setattr(config, "AUTH_SINGLE_USE_TOKENS", True)


def test_replays_are_allowed_until_the_relay_turns_single_use_tokens_on():
    """The default, so a deploy doesn't lock out phones on older versions."""
    priv, pub, pqc_pub = _keys()
    token = _token(priv, "u1", _now())
    assert verify_token(token, pub, pqc_pub) == "u1"
    assert verify_token(token, pub, pqc_pub) == "u1"


def test_a_token_is_refused_the_second_time(single_use_tokens):
    """A token copied off the wire (or out of a log) can't be used again inside its window."""
    priv, pub, pqc_pub = _keys()
    token = _token(priv, "u1", _now())
    assert verify_token(token, pub, pqc_pub) == "u1"
    with pytest.raises(ValueError, match="already used"):
        verify_token(token, pub, pqc_pub)


def test_a_fresh_token_still_works_after_a_refused_replay(single_use_tokens):
    priv, pub, pqc_pub = _keys()
    ts = _now()
    token = _token(priv, "u1", ts)
    verify_token(token, pub, pqc_pub)
    with pytest.raises(ValueError):
        verify_token(token, pub, pqc_pub)
    assert verify_token(_token(priv, "u1", ts + 1), pub, pqc_pub) == "u1"
