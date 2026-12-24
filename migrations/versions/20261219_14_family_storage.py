"""Keep only authorization, usage, pending reservations and operational state."""

from alembic import op

revision = "20261219_14"
down_revision = "20260927_13"
branch_labels = None
depends_on = None


def upgrade() -> None:
    # env.py permits this transition only within a fresh bootstrap. Reject offline
    # SQL generation as it could otherwise be replayed on a populated older store.
    if op.get_context().as_sql:
        raise RuntimeError("family bootstrap requires an online empty database")
    connection = op.get_bind()
    for name in (
        "guidance_steps",
        "agent_runs",
        "agent_sessions",
        "devices",
        "device_invitations",
        "run_reservations",
        "daily_usage",
        "operations",
    ):
        if connection.exec_driver_sql(f'SELECT 1 FROM "{name}" LIMIT 1').first() is not None:
            raise RuntimeError("family bootstrap requires a fresh database, preserve the old file")
    for name in ("guidance_steps", "agent_runs", "agent_sessions"):
        op.drop_table(name)


def downgrade() -> None:
    raise RuntimeError("family storage cannot be downgraded to a content-persisting schema")
