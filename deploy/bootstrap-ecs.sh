#!/usr/bin/env bash
# Run as root on a fresh Ubuntu 24.04 x86_64 ECS. Does not purchase or expose a server.
set -euo pipefail
[[ $EUID -eq 0 && $(uname -m) == x86_64 ]]
. /etc/os-release
[[ $ID == ubuntu && $VERSION_ID == 24.04 ]]
[[ ! -e /opt/guojing/current && ! -e /etc/guojing/production.env ]]
# Dedicated family host only. Do not change the host's swap or crash policy in this script.
awk 'NR > 1 {exit 1}' /proc/swaps || { echo 'Disable swap before provisioning.' >&2; exit 1; }
awk '/^[|]/ {exit 1}' /proc/sys/kernel/core_pattern || {
    echo 'Disable piped crash collection before provisioning.' >&2; exit 1;
}
apt-get update
apt-get install -y ca-certificates curl gnupg nginx certbot python3-certbot-dns-rfc2136 uidmap dbus-user-session slirp4netns git xz-utils
systemctl disable --now nginx
if [[ $(readlink -f /etc/nginx/sites-enabled/default) == /etc/nginx/sites-available/default ]]; then
    unlink /etc/nginx/sites-enabled/default
fi
install -m 0755 -d /etc/apt/keyrings
curl --fail --silent --show-error https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
chmod a+r /etc/apt/keyrings/docker.asc
cat > /etc/apt/sources.list.d/docker.sources <<'APT'
Types: deb
URIs: https://download.docker.com/linux/ubuntu
Suites: noble
Components: stable
Signed-By: /etc/apt/keyrings/docker.asc
APT
apt-get update
apt-get install -y docker-ce docker-ce-cli containerd.io docker-ce-rootless-extras
systemctl disable --now docker.service docker.socket
id guojing >/dev/null 2>&1 || useradd --user-group --create-home --home-dir /var/lib/guojing --shell /bin/bash guojing
groupadd -f --system guojing-proxy
usermod --append --groups guojing-proxy www-data
install -d -o guojing -g guojing -m 0700 /var/lib/guojing/family
install -d -o root -g guojing -m 0750 /etc/guojing /opt/guojing /opt/guojing/releases /opt/guojing/python
install -o root -g guojing -m 0640 /dev/null /etc/guojing/clients.map
uid=$(id -u guojing)
install -d /etc/systemd/system/user@.service.d
cat > /etc/systemd/system/user@.service.d/guojing-delegate.conf <<'UNIT'
[Service]
Delegate=cpu cpuset io memory pids
UNIT
systemctl daemon-reload
loginctl enable-linger guojing
systemctl restart "user@$uid.service"
runuser -l guojing -c "XDG_RUNTIME_DIR=/run/user/$uid dockerd-rootless-setuptool.sh install"
work=$(mktemp -d)
archive=uv-x86_64-unknown-linux-gnu.tar.gz
url=https://github.com/astral-sh/uv/releases/download/0.11.19
curl --fail --silent --show-error --location "$url/$archive" -o "$work/$archive"
curl --fail --silent --show-error --location "$url/$archive.sha256" -o "$work/$archive.sha256"
digest=$(awk 'NR == 1 {print $1}' "$work/$archive.sha256")
[[ $digest =~ ^[0-9a-fA-F]{64}$ ]]
(cd "$work" && printf '%s  %s\n' "$digest" "$archive" | sha256sum --check - && tar -xzf "$archive")
install -m 0755 "$work/uv-x86_64-unknown-linux-gnu/uv" /usr/local/bin/uv
UV_PYTHON_INSTALL_DIR=/opt/guojing/python uv python install 3.12.13
chmod -R a+rX /opt/guojing/python
install -m 0644 "$(dirname "$0")"/systemd/guojing* /etc/systemd/system/
install -D -m 0644 "$(dirname "$0")/systemd/nginx-family.conf" /etc/systemd/system/nginx.service.d/family.conf
systemctl daemon-reload
printf 'Rootless Docker socket: unix:///run/user/%s/docker.sock\n' "$uid"
printf 'Next: configure DNS-01, client CA, mTLS gateway, production.env and pinned image before release.\n'
