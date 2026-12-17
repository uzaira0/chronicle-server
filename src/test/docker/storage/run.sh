#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
schema=../../../main/resources/db/storage
image=${1:-schema-bench-pg19:19.0.1-3}
network=(--network none)
if (( $# > 1 )); then network=(-p 127.0.0.1::5432); fi
password=$(openssl rand -hex 24)
cid=$(docker run --pull=never -d "${network[@]}" --memory=2g --memory-swap=2g --cpus=3 \
    --tmpfs /var/lib/postgresql/tde-keyring:uid=26,gid=26,mode=0700 \
    -e POSTGRES_USER=chronicle -e POSTGRES_PASSWORD="$password" \
    -e 'POSTGRES_INITDB_ARGS=--auth-host=scram-sha-256 --auth-local=trust --encoding=UTF8 --locale=C.UTF-8' \
    "$image" postgres -c wal_compression=zstd -c shared_preload_libraries=pg_tde,pg_stat_statements -c pg_tde.cipher=aes_256)
trap 'docker rm -fv "$cid" >/dev/null' EXIT
for attempt in {1..60}; do
    if docker exec "$cid" pg_isready -qh 127.0.0.1 -U chronicle; then break; fi
    if [[ $attempt == 60 ]]; then echo "PostgreSQL startup timed out" >&2; exit 1; fi
    sleep 1
done
sql() { docker exec -i "$cid" psql -Xq -U chronicle -v ON_ERROR_STOP=1 -1 -f -; }
sql <<'SQL'
CREATE EXTENSION pg_tde;
SELECT pg_tde_add_database_key_provider_file('fixture','/var/lib/postgresql/tde-keyring/test.per');
SELECT pg_tde_create_key_using_database_key_provider('fixture_key','fixture');
SELECT pg_tde_set_key_using_database_key_provider('fixture_key','fixture');
ALTER DATABASE chronicle SET default_table_access_method = tde_heap;
SQL
sql < control.sql
for file in "$schema"/V*.sql "$schema"/R*.sql "$schema"/R*.sql; do
    echo "Applying ${file##*/}"
    sql < "$file"
done
# A supplied JUnit runner owns this disposable fixture instead of the SQL scenarios.
if (( $# > 1 )); then
    shift
    port=$(docker port "$cid" 5432/tcp | cut -d: -f2)
    cd ../../../..
    SENSOR_FIXTURE_PORT="$port" SENSOR_FIXTURE_PASSWORD="$password" "$@"
    exit
fi
# Keep catalog output separate from test progress so reviewers can diff individual decisions.
{
    cat <<'SQL'
CREATE TEMP TABLE proposal (
    current_table text, current_column text, current_type text, proposed_table text NOT NULL,
    proposed_column text, proposed_type text, action text NOT NULL, expected_finding text NOT NULL,
    UNIQUE (current_table, current_column)
);
COPY proposal FROM STDIN WITH (FORMAT csv, HEADER MATCH, DELIMITER E'\t');
SQL
    cat proposed-columns.tsv
    echo '\.'
    cat compare-columns.sql
} | sql > "${COLUMN_REPORT:-/dev/null}"
sql < verify.sql
sql < weeks.sql
sql < stream_summaries.sql
sql < records.sql
sql < consent.sql
source consent_lease.sh
sql < coverage.sql
sql < usage_size.sql
