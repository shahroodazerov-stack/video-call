#!/bin/sh
# Certbot deploy hook: copies a renewed certificate to where the sandboxed gateway can read it. The units run as a
# dynamic user, which cannot enter /etc/letsencrypt. The gateway picks the new files up within a minute, without a
# restart.
#
#   groupadd --system aether-tls
#   install -m 0755 deploy/certbot-deploy-hook.sh /etc/letsencrypt/renewal-hooks/deploy/aether
#   certbot certonly --standalone --key-type ecdsa --reuse-key -d chat.example.com
#   # first copy, by hand (renewals run the hook themselves):
#   RENEWED_LINEAGE=/etc/letsencrypt/live/chat.example.com /etc/letsencrypt/renewal-hooks/deploy/aether
#
# Keep --reuse-key: apps that pin the gateway's public key stop connecting when a renewal changes it.
# With several certificates on the box, set AETHER_TLS_DOMAIN here to the gateway's so others are ignored.
set -eu
: "${RENEWED_LINEAGE:?run by certbot, or set it to /etc/letsencrypt/live/<domain>}"
AETHER_TLS_DOMAIN=${AETHER_TLS_DOMAIN:-}
if [ -n "$AETHER_TLS_DOMAIN" ] && [ "${RENEWED_LINEAGE##*/}" != "$AETHER_TLS_DOMAIN" ]; then
    exit 0
fi
dir=${AETHER_TLS_DIR:-/var/lib/aether-tls}
group=${AETHER_TLS_GROUP:-aether-tls}

install -d -m 0750 -g "$group" "$dir"
for name in fullchain.pem privkey.pem; do
    install -m 0640 -g "$group" "$RENEWED_LINEAGE/$name" "$dir/.$name"
done
# Renames are atomic; should the gateway look between the two, the pair does not match and it keeps the old one.
for name in fullchain.pem privkey.pem; do
    mv -f "$dir/.$name" "$dir/$name"
done
