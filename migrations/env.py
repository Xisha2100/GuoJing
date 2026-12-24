"""Alembic runtime configuration using the same settings as the API."""

from logging.config import fileConfig

from alembic import context
from sqlalchemy import engine_from_config, inspect, pool

from guojing.core.config import Settings
from guojing.infrastructure.persistence.database import (
    enable_sqlite_wal,
    ensure_sqlite_parent_exists,
)
from guojing.infrastructure.persistence.models import Base
from guojing.infrastructure.runtime import SCHEMA_HEAD

config = context.config
if config.config_file_name is not None:
    fileConfig(config.config_file_name, disable_existing_loggers=False)

config.set_main_option("sqlalchemy.url", Settings().database_url)
target_metadata = Base.metadata


def run_migrations_online() -> None:
    """Run migrations transactionally against the configured database."""
    ensure_sqlite_parent_exists(config.get_main_option("sqlalchemy.url"))
    connectable = engine_from_config(
        config.get_section(config.config_ini_section, {}),
        prefix="sqlalchemy.",
        poolclass=pool.NullPool,
    )
    # Check before changing journal mode or running any historical drop statements.
    with connectable.connect() as connection:
        tables = set(inspect(connection).get_table_names())
        if tables and (
            tables != {*Base.metadata.tables, "alembic_version"}
            or connection.exec_driver_sql("SELECT version_num FROM alembic_version").scalars().all()
            != [SCHEMA_HEAD]
        ):
            raise RuntimeError("family bootstrap requires a fresh database, preserve the old file")
    enable_sqlite_wal(connectable)
    with connectable.connect() as connection:
        context.configure(
            connection=connection,
            target_metadata=target_metadata,
            render_as_batch=connection.dialect.name == "sqlite",
        )
        with context.begin_transaction():
            context.run_migrations()
    connectable.dispose()


if context.is_offline_mode():
    raise RuntimeError("family migration requires an online database check")
else:
    run_migrations_online()
