#!/bin/sh
set -eu
# Accept a 256-bit hexadecimal secret only; avoid configuration injection/newlines.
secret=$(cat /run/secrets/redis_queue_password)
case "$secret" in *[!0-9a-fA-F]*|'') echo 'Invalid queue secret format' >&2; exit 1;; esac
[ "${#secret}" -eq 64 ] || { echo 'Queue secret must be 64 hex characters' >&2; exit 1; }
umask 077
printf 'requirepass %s\n' "$secret" > /tmp/queue-auth.conf
chown redis:redis /tmp/queue-auth.conf
unset secret
exec /usr/local/bin/docker-entrypoint.sh redis-server /usr/local/etc/redis/queue.conf --include /tmp/queue-auth.conf
