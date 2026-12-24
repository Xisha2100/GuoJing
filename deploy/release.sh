#!/usr/bin/env bash
# Dedicated host, immutable root-owned family release. No downgrade or authorization import.
set -euo pipefail
[[ $EUID -eq 0 ]]
exec 9>/run/lock/guojing-release.lock
flock -n 9
release=$(realpath "${1:?Usage: release.sh /opt/guojing/releases/ID [--rollback]}")
family_release() {
    [[ $1 =~ ^/opt/guojing/releases/[a-zA-Z0-9._-]+$ && -f "$1/uv.lock" &&
       -f "$1/migrations/versions/20261219_14_family_storage.py" &&
       -f "$1/src/guojing/operations/serve.py" && ! -e "$1/.git" ]]
}
family_release "$release"
sensitive=$(find "$release" -path "$release/.venv" -prune -o -type f \( \
    -name '.env' -o \( -name '.env.*' ! -name '.env.example' \) \
    -o -name 'local.properties' -o -name '*.jks' -o -name '*.keystore' \
    -o -name '*.key' -o -name '*.pem' -o -name '*.p12' -o -name '*.csr' \
    -o -name 'clients.map' -o -name 'ledger.json' -o -name '*.apk' \
    -o -name '*.db*' -o -name '*.sqlite*' \) -print -quit)
[[ -z "$sensitive" ]] || { printf 'Release contains local secrets or generated files\n' >&2; exit 1; }
old=
if [[ -L /opt/guojing/current ]]; then
    old=$(readlink -f /opt/guojing/current)
    family_release "$old" || { echo 'Migrate the old host separately.' >&2; exit 1; }
fi
[[ $old != "$release" ]]
[[ ${2:-} != --rollback || -n $old ]]
[[ $(stat -c '%U:%G:%a' /etc/guojing/clients.map) == root:guojing:640 ]]
[[ $(stat -c '%U:%G:%a' /etc/guojing/production.env) == root:guojing:640 ]]
[[ $(stat -c '%U:%G:%a' /var/lib/guojing/family) == guojing:guojing:700 ]]
grep -Fxq 'GUOJING_DATABASE_URL=sqlite:////var/lib/guojing/family/guojing.db' /etc/guojing/production.env
grep -Eq '^GUOJING_ENVIRONMENT=(production|staging)$' /etc/guojing/production.env
if grep -Eq '^GUOJING_(DEEPSEEK_API_KEY|ALERT_WEBHOOK)=.*REPLACE_' /etc/guojing/production.env; then
    echo 'Configure the model key and alert receiver before release.' >&2
    exit 1
fi
nginx -t
cd "$release"
UV_PYTHON_INSTALL_DIR=/opt/guojing/python uv sync --locked --no-dev --python 3.12.13
chmod -R a+rX "$release"
run_in() {
    local tree=$1
    shift
    (cd "$tree" && runuser -u guojing -- "$tree/.venv/bin/python" "$tree/deploy/with-env.py" "$@")
}
local_api() {
    curl --disable --noproxy '*' --unix-socket /run/guojing/api.sock --max-time 8 -sS "$@"
}
fail_closed() {
    trap - ERR
    if [[ -L /opt/guojing/current ]]; then
        run_in /opt/guojing/current /opt/guojing/current/.venv/bin/guojing-admin pause || true
    fi
    systemctl stop guojing || true
    printf 'Release failed. Verify API stopped before retrying a family release.\n' >&2
}
trap fail_closed ERR
if [[ -n "$old" ]]; then
    run_in "$old" "$old/.venv/bin/guojing-admin" pause
    run_in "$old" "$old/.venv/bin/guojing-admin" drain --timeout 125 || echo 'Stopping pending work.' >&2
fi
systemctl stop guojing
# Alembic validates the exact family schema even when switching back to a previous build.
run_in "$release" "$release/.venv/bin/alembic" upgrade head
run_in "$release" "$release/.venv/bin/guojing-admin" pause
run_in "$release" "$release/.venv/bin/python" -m guojing.operations.sandbox_check
ln -s "$release" /opt/guojing/current.next
mv -Tf /opt/guojing/current.next /opt/guojing/current
if [[ -n "$old" ]]; then
    ln -sfn "$old" /opt/guojing/previous
fi
systemctl enable --now guojing
healthy=0
for attempt in $(seq 1 20); do
    if local_api -f http://localhost/internal/status | "$release/.venv/bin/python" -c 'import json,sys; s=json.load(sys.stdin); sys.exit(not s["dependencies_ready"] or s["accepting"])'; then
        healthy=1
        break
    fi
    sleep 2
done
[[ $healthy == 1 ]]
[[ $(stat -c '%U:%G:%a' /run/guojing/api.sock) == guojing:guojing-proxy:660 ]]
# Probe as the actual gateway user. A root-only smoke test hides group mistakes.
runuser -u www-data -- curl --disable --noproxy '*' --unix-socket /run/guojing/api.sock \
    --max-time 8 -fsS http://localhost/health >/dev/null
runuser -u www-data -- test ! -r /etc/guojing/production.env
runuser -u www-data -- test ! -r /var/lib/guojing/family/guojing.db
for path in devices/activate agent/sessions; do
    code=$(local_api -o /dev/null -w '%{http_code}' -X POST "http://localhost/api/v1/$path")
    [[ $code == 403 ]]
done
systemctl enable --now guojing-monitor.timer
run_in "$release" "$release/.venv/bin/guojing-admin" resume
local_api -f http://localhost/ready >/dev/null
trap - ERR
printf 'Released %s. Verify public mTLS separately before issuing invitations.\n' "$release"
