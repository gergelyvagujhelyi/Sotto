"""Signatures as the Sotto app makes them must verify on the relay, whatever ML-DSA library it runs.

Every other test signs with pqcrypto itself, so a library update that changed how signatures
are made or checked would pass them all and still refuse every phone. These were made with
Bouncy Castle 1.87, the app's library, the way the app signs (BouncyCastlePqcProvider.sign:
ML-DSA-65 on the key's seed, with randomness, over the bytes as given) for a key encoded as
the app sends it (X.509/SPKI, 1974 bytes). Made 2026-12-14, before moving pqcrypto to 1.0.
"""

import base64
import json
from pathlib import Path

import pytest

from app.auth import _extract_mldsa_raw_pk, _verify_mldsa_signature

VECTORS = json.loads((Path(__file__).parent / "fixtures" / "app_mldsa65_signatures.json").read_text())
PUBLIC_KEY = _extract_mldsa_raw_pk(base64.b64decode(VECTORS["public_key_spki"]))


def test_the_apps_public_key_is_read():
    assert PUBLIC_KEY is not None and len(PUBLIC_KEY) == 1952


@pytest.mark.parametrize("vector", VECTORS["signatures"], ids=lambda v: v["message"])
def test_a_signature_made_by_the_app_verifies(vector):
    assert _verify_mldsa_signature(PUBLIC_KEY, vector["message"].encode(), base64.b64decode(vector["signature"]))


def test_a_signature_on_another_message_is_refused():
    first, second = VECTORS["signatures"]
    assert not _verify_mldsa_signature(PUBLIC_KEY, second["message"].encode(), base64.b64decode(first["signature"]))


def test_a_changed_signature_is_refused():
    vector = VECTORS["signatures"][0]
    signature = bytearray(base64.b64decode(vector["signature"]))
    signature[100] ^= 1
    assert not _verify_mldsa_signature(PUBLIC_KEY, vector["message"].encode(), bytes(signature))


def test_a_cut_signature_is_refused():
    vector = VECTORS["signatures"][0]
    assert not _verify_mldsa_signature(PUBLIC_KEY, vector["message"].encode(), base64.b64decode(vector["signature"])[:-1])
