#!/bin/bash
# Nightly copy of the database and settings: /root/pulse-daily, the last 14 are kept.
# Runs from pulse-backup.timer. Files are readable by root only.
set -euo pipefail
umask 077
DIR=/root/pulse-daily; T=$(date +%Y%m%d-%H%M); mkdir -p "$DIR"
cd /opt/pulse/server
docker compose exec -T postgres pg_dump -U pulse -d pulse -Fc < /dev/null > "$DIR/.new.dump"
docker compose exec -T postgres pg_restore --list < "$DIR/.new.dump" | grep -q 'TABLE DATA public users'
tar czf "$DIR/server-$T.tgz" -C /opt/pulse server
mv "$DIR/.new.dump" "$DIR/pulse-$T.dump"
# Old ones go only after a good new one
ls -1t "$DIR"/pulse-*.dump | tail -n +15 | xargs -r rm --
ls -1t "$DIR"/server-*.tgz | tail -n +15 | xargs -r rm --
echo "saved pulse-$T.dump"
