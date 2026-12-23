"""Prekeys: one signed set of temporary keys per account (docs/prekeys.md).

Revision ID: 015
Revises: 014
Create Date: 2026-12-23
"""
from typing import Sequence, Union

from alembic import op
import sqlalchemy as sa

revision: str = "015"
down_revision: Union[str, None] = "014"
branch_labels: Union[str, Sequence[str], None] = None
depends_on: Union[str, Sequence[str], None] = None


def upgrade() -> None:
    op.create_table(
        "prekeys",
        sa.Column("user_id", sa.String(32), primary_key=True),
        sa.Column("prekey_id", sa.String(16), nullable=False),
        sa.Column("created_ms", sa.BigInteger(), nullable=False),
        sa.Column("x25519_key", sa.Text(), nullable=False),
        sa.Column("mlkem_key", sa.Text(), nullable=False),
        sa.Column("signature", sa.Text(), nullable=False),
        sa.Column("pqc_signature", sa.Text(), nullable=False),
    )


def downgrade() -> None:
    op.drop_table("prekeys")
