"""Single-process family API. systemd owns the private RuntimeDirectory."""

import os
import socket
import stat
from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path

import uvicorn

from guojing.infrastructure.runtime import API_SOCKET


@contextmanager
def listener(path: Path) -> Iterator[socket.socket]:
    """Bind only in a service-owned directory and never unlink another listener."""
    directory = path.parent.lstat()
    if (
        not stat.S_ISDIR(directory.st_mode)
        or directory.st_uid != os.geteuid()
        or directory.st_gid != os.getegid()
        or directory.st_mode & 0o027
    ):
        raise RuntimeError("unsafe family API socket directory")
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as sock:
        sock.bind(str(path))
        try:
            path.chmod(0o660)
            sock.listen(32)
            yield sock
        finally:
            path.unlink(missing_ok=True)


def main() -> None:
    from guojing.main import app

    if not app.state.settings.deployed:
        raise RuntimeError("family server requires staging or production settings")
    config = uvicorn.Config(
        app,
        access_log=False,
        proxy_headers=False,
        workers=1,
        ws="none",
        loop="asyncio",
        timeout_graceful_shutdown=10,
    )
    server = uvicorn.Server(config)
    with listener(API_SOCKET) as sock:
        server.run(sockets=[sock])
    if not server.started:
        raise RuntimeError("family API failed to start")


if __name__ == "__main__":
    main()
