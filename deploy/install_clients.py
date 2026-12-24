"""Install only literal, unique serial / installation pairs with the gateway stopped."""

import argparse
import grp
import os
import re
import subprocess
import tempfile
from pathlib import Path

ROW = re.compile(
    r"([1-7][0-9A-F]{39}) ([0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12});"
)
TARGET = Path("/etc/guojing/clients.map")


def validate(data: bytes) -> None:
    serials: set[str] = set()
    installations: set[str] = set()
    if len(data) > 2 * 79 or (data and not data.endswith(b"\n")):
        raise ValueError("Invalid client map length")
    for line in data.decode("ascii").split("\n")[:-1]:
        pair = ROW.fullmatch(line)
        if not pair or pair[1] in serials or pair[2] in installations:
            raise ValueError("Expected unique literal serial and installation pairs")
        serials.add(pair[1])
        installations.add(pair[2])


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("map", type=Path)
    args = parser.parse_args()
    if os.geteuid() != 0:
        parser.error("Run as root")
    with args.map.open("rb") as stream:
        data = stream.read(159)
    validate(data)
    state = subprocess.check_output(
        ["systemctl", "show", "-p", "ActiveState", "--value", "nginx"], text=True
    )
    if state.strip() != "inactive":
        parser.error("Stop the dedicated nginx service and verify old workers exited first")
    with tempfile.NamedTemporaryFile(dir=TARGET.parent, delete=False) as out:
        out.write(data)
        out.flush()
        os.fchown(out.fileno(), 0, grp.getgrnam("guojing").gr_gid)
        os.fchmod(out.fileno(), 0o640)
        os.fsync(out.fileno())
    os.replace(out.name, TARGET)
    print(f"Installed {len(data.splitlines())} client(s). Verify nginx -t before starting.")


if __name__ == "__main__":
    main()
