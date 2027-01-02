#!/bin/sh
set -eu
cd "$(dirname "$0")"
export AUDIT_PASSWORD="$(openssl rand -hex 24)"
export POSTGRES_PASSWORD="$AUDIT_PASSWORD"
container=$(docker run -d --rm -e POSTGRES_PASSWORD -e POSTGRES_DB=audit \
    -p 127.0.0.1::5432 postgres:17-alpine)
trap 'docker stop "$container" >/dev/null' EXIT
port=$(docker port "$container" 5432/tcp)
export AUDIT_PORT="${port##*:}"
tries=0
until docker exec "$container" pg_isready -h 127.0.0.1 -U postgres -d audit >/dev/null; do
    tries=$((tries + 1))
    [ "$tries" -lt 60 ] || exit 1
    sleep 1
done
# Isolate the replica suite from other consumers. Only the disposable worker role loses access.
docker exec "$container" createdb -U postgres replicas
docker exec -i "$container" psql -X -v ON_ERROR_STOP=1 -U postgres -d replicas <<'SQL'
\getenv password POSTGRES_PASSWORD
CREATE ROLE replica_a LOGIN PASSWORD :'password';
SQL
for version in 1 2 3; do
    docker exec "$container" createdb -U postgres "upgrade$version"
done
mvn "$@" test
