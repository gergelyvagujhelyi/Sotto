"""Ed25519 + ML-DSA-65 authentication helpers for tests.

Every account on the relay has both post-quantum keys, so every test account
does too: ``generate_ed25519_keypair`` also makes the account's ML-KEM-768 and
ML-DSA-65 keys (real ones, from pqcrypto) and remembers them by its Ed25519
key. ``pqc_bootstrap_fields`` gives the keys a sign-up sends, and
``make_auth_header`` signs a 4-part token with both private keys.
"""

import base64
import time
from dataclasses import dataclass, field

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey


@dataclass
class PqcKeys:
    """One account's post-quantum keys: ML-KEM-768 and ML-DSA-65."""

    mlkem_public_b64: str
    mldsa_public_b64: str
    mldsa_private: bytes = field(repr=False)

    def bootstrap_fields(self) -> dict:
        return {
            "pqc_encapsulation_key": self.mlkem_public_b64,
            "pqc_signing_key": self.mldsa_public_b64,
        }


def new_identity_key_b64() -> str:
    """A new X25519 identity key, public part, as the app sends it (SPKI)."""
    from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey

    return base64.b64encode(X25519PrivateKey.generate().public_key().public_bytes(
        serialization.Encoding.DER,
        serialization.PublicFormat.SubjectPublicKeyInfo,
    )).decode()


def generate_pqc_keys() -> PqcKeys:
    from pqcrypto.kem.ml_kem_768 import keygen as kem_keygen
    from pqcrypto.sign.ml_dsa_65 import keygen as dsa_keygen

    kem_pub, _ = kem_keygen()
    dsa_pub, dsa_priv = dsa_keygen()
    return PqcKeys(
        mlkem_public_b64=base64.b64encode(kem_pub).decode(),
        mldsa_public_b64=base64.b64encode(dsa_pub).decode(),
        mldsa_private=dsa_priv,
    )


def mldsa_sign_b64(mldsa_private: bytes, message: bytes) -> str:
    from pqcrypto.sign.ml_dsa_65 import sign
    return base64.b64encode(sign(mldsa_private, message)).decode()


def pqc_rotation_fields(keys: PqcKeys) -> dict:
    """A rotation's new post-quantum keys (both always required), with the new
    ML-DSA-65 key's proof of possession, as the app sends them."""
    return {
        **keys.bootstrap_fields(),
        "pqc_key_proof": mldsa_sign_b64(keys.mldsa_private, keys.mldsa_public_b64.encode("utf-8")),
    }


# The post-quantum keys of each test account, by its raw Ed25519 public key.
_pqc_keys_by_ed: dict[bytes, PqcKeys] = {}


def _ed_pub_raw(private_key: Ed25519PrivateKey) -> bytes:
    return private_key.public_key().public_bytes(
        serialization.Encoding.Raw,
        serialization.PublicFormat.Raw,
    )


def pqc_keys_for(private_key: Ed25519PrivateKey) -> PqcKeys:
    """The post-quantum keys that go with this Ed25519 key (made on first use)."""
    raw = _ed_pub_raw(private_key)
    if raw not in _pqc_keys_by_ed:
        _pqc_keys_by_ed[raw] = generate_pqc_keys()
    return _pqc_keys_by_ed[raw]


def set_pqc_keys(private_key: Ed25519PrivateKey, keys: PqcKeys) -> None:
    """Pair this Ed25519 key with [keys] (a rotation that keeps the old PQ keys)."""
    _pqc_keys_by_ed[_ed_pub_raw(private_key)] = keys


def pqc_bootstrap_fields(private_key: Ed25519PrivateKey) -> dict:
    """``pqc_encapsulation_key`` and ``pqc_signing_key`` for a sign-up."""
    return pqc_keys_for(private_key).bootstrap_fields()


def generate_ed25519_keypair() -> tuple:
    """Generate an account's keys. Returns (private_key, public_key_b64).

    Its post-quantum keys come with it: see ``pqc_keys_for``.
    """
    private_key = Ed25519PrivateKey.generate()
    pqc_keys_for(private_key)
    return private_key, base64.b64encode(_ed_pub_raw(private_key)).decode()


_last_ts_ms = 0


def fresh_ts_ms() -> int:
    """A token timestamp no earlier token from these tests has used.

    The relay accepts each (user, timestamp) once, as the app gives every token its
    own timestamp; tests making two tokens in the same millisecond must too.
    """
    global _last_ts_ms
    _last_ts_ms = max(int(time.time() * 1000), _last_ts_ms + 1)
    return _last_ts_ms


def make_classical_token(private_key: Ed25519PrivateKey, user_id: str) -> str:
    """A 3-part token signed with Ed25519 only (the relay refuses these)."""
    payload = f"{user_id}.{fresh_ts_ms()}"
    sig_b64 = base64.b64encode(private_key.sign(payload.encode("utf-8"))).decode()
    return f"{payload}.{sig_b64}"


def make_token(private_key: Ed25519PrivateKey, user_id: str, mldsa_private: bytes = b"") -> str:
    """A 4-part token: Ed25519 and ML-DSA-65 signatures over ``<user_id>.<ts>``.

    The ML-DSA-65 key defaults to the one paired with [private_key].
    """
    token = make_classical_token(private_key, user_id)
    payload = token.rsplit(".", 1)[0]
    mldsa_private = mldsa_private or pqc_keys_for(private_key).mldsa_private
    return f"{token}.{mldsa_sign_b64(mldsa_private, payload.encode('utf-8'))}"


def make_auth_header(private_key: Ed25519PrivateKey, user_id: str) -> dict:
    """Create an Authorization header with a signed (Ed25519 + ML-DSA-65) Bearer token."""
    return {"Authorization": f"Bearer {make_token(private_key, user_id)}"}


def make_classical_auth_header(private_key: Ed25519PrivateKey, user_id: str) -> dict:
    """An Authorization header with a 3-part, Ed25519-only token (refused)."""
    return {"Authorization": f"Bearer {make_classical_token(private_key, user_id)}"}


# Placeholders for envelopes and call signals: the relay checks they are there
# but doesn't verify them (the recipient does).
FAKE_PQC_SIGNATURE = base64.b64encode(b"mldsa65-signature").decode()
FAKE_KEM_CIPHERTEXT = base64.b64encode(b"mlkem768-ciphertext").decode()
