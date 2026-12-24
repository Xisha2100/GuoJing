#!/usr/bin/env bash
# Fresh dedicated Ubuntu host. No HTTP-01 or anonymous enrollment endpoint.
set -euo pipefail
[[ $EUID -eq 0 ]]
domain=${1:?Usage: install-ingress.sh DOMAIN CERTIFICATE_EMAIL CLIENT_CA_PEM}
email=${2:?Certificate renewal contact required}
ca=${3:?Public client CA required}
[[ $domain =~ ^[a-z0-9][a-z0-9.-]+\.[a-z]{2,}$ ]]
[[ $(systemctl show -p ActiveState --value nginx) == inactive ]]
[[ -f /etc/guojing/clients.map ]]
[[ -z "$(find /etc/nginx/sites-enabled /etc/nginx/conf.d -mindepth 1 -print -quit)" ]]
dns=/etc/guojing/rfc2136.ini
[[ ! -L $dns && $(stat -c '%u:%a' "$dns") == 0:600 ]]
# Only a single public CA certificate may be installed. Never copy a private key.
[[ $(grep -c '^-----BEGIN ' "$ca") == 1 ]]
openssl verify -check_ss_sig -CAfile "$ca" "$ca"
openssl x509 -in "$ca" -noout -ext basicConstraints | grep -Eq 'CA:TRUE, pathlen:0'
openssl x509 -in "$ca" -out /etc/guojing/client-ca.pem
chown root:root /etc/guojing/client-ca.pem
chmod 0644 /etc/guojing/client-ca.pem
certbot certonly --dns-rfc2136 --dns-rfc2136-credentials "$dns" \
    --cert-name "$domain" -d "$domain" --email "$email" --agree-tos --non-interactive
sed "s/API_DOMAIN/$domain/g" "$(dirname "$0")/nginx.conf.template" > /etc/nginx/sites-available/guojing
ln -s /etc/nginx/sites-available/guojing /etc/nginx/sites-enabled/guojing
install -d /etc/letsencrypt/renewal-hooks/deploy
cat > /etc/letsencrypt/renewal-hooks/deploy/guojing-nginx <<'HOOK'
#!/bin/sh
set -eu
nginx -t
if systemctl is-active --quiet nginx; then systemctl reload nginx; fi
HOOK
chmod 0755 /etc/letsencrypt/renewal-hooks/deploy/guojing-nginx
nginx -t
systemctl enable --now nginx certbot.timer
