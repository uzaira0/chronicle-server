#!/usr/bin/env bash
# Rehearse a fresh install with no application data or V17 archive.
set -euo pipefail
cd "$(dirname "$0")/../../../.."
db="$PWD/src/main/resources/db"
(
    cd "$db"
    export LC_ALL=C
    printf '%s\n' storage/V*.sql storage/R*.sql storage-bootstrap/identity.sql | diff -u storage-bootstrap/storage.list -
)
database=chronicle_fresh
checkpoint=false
if [[ ${1:-} == --checkpoint ]]; then
    shift
    if (( $# == 0 )); then echo "--checkpoint requires a test runner" >&2; exit 2; fi
    checkpoint=true
fi
export POSTGRES_PASSWORD
POSTGRES_PASSWORD=$(openssl rand -hex 24)
network=(--network none)
if [[ $# -gt 0 ]]; then network=(-p 127.0.0.1::5432); fi
cid=$(docker run --pull=never -d "${network[@]}" --mount "type=bind,source=$db,target=/db,readonly" --memory=2g --memory-swap=2g --cpus=3 \
    --tmpfs /var/lib/postgresql/tde-keyring:uid=26,gid=26,mode=0700 \
    -e POSTGRES_USER=fresh_owner -e POSTGRES_DB="$database" -e POSTGRES_PASSWORD \
    -e 'POSTGRES_INITDB_ARGS=--auth-host=scram-sha-256 --auth-local=trust --encoding=UTF8 --locale=C.UTF-8' \
    schema-bench-pg19:19.0.1-3 postgres -c shared_preload_libraries=pg_tde,pg_stat_statements -c pg_tde.cipher=aes_256)
trap 'docker rm -fv "$cid" >/dev/null' EXIT
for attempt in {1..75}; do
    if docker exec "$cid" pg_isready -qh 127.0.0.1 -U fresh_owner -d "$database"; then break; fi
    if [[ $attempt == 75 ]]; then echo "PostgreSQL startup timed out" >&2; exit 1; fi
    sleep 1
done
sql() { docker exec -i "$cid" psql -Xq -U fresh_owner -d "$database" -v ON_ERROR_STOP=1 -1 -f - >&2; }
sql <<'SQL'
CREATE EXTENSION pg_tde;
SELECT pg_tde_add_database_key_provider_file('fixture','/var/lib/postgresql/tde-keyring/test.per');
SELECT pg_tde_create_key_using_database_key_provider('fixture_key','fixture');
SELECT pg_tde_set_key_using_database_key_provider('fixture_key','fixture');
CREATE ROLE chronicle NOLOGIN;
ALTER DATABASE chronicle_fresh SET default_table_access_method = tde_heap;
SQL
sql < ../docker/init-db-roles.sql
install_fresh() { docker exec "$cid" bash /db/storage-bootstrap/install.sh -U fresh_owner -d "$database"; }
# Reject a privileged role without altering it. Accept an unused recovery role.
sql <<<"CREATE ROLE chronicle_maintenance NOLOGIN CREATEDB"
if install_fresh >/dev/null 2>&1; then
    echo 'Fresh install accepted a privileged partition owner' >&2
    exit 1
fi
sql <<<"ALTER ROLE chronicle_maintenance NOCREATEDB"
install_fresh
if install_fresh >/dev/null 2>&1; then
    echo 'Fresh install accepted an existing database' >&2
    exit 1
fi
# Restore must start with empty controls. Run before the visibility checks insert any studies.
if "$checkpoint"; then
    python3 -IB ../tests/security/storage-schema-dump.py "$cid" fresh_owner "$database"
    export RESTORE_TEST_PASSWORD
    RESTORE_TEST_PASSWORD=$(openssl rand -hex 24)
    sql <<<"ALTER ROLE chronicle_app PASSWORD '$RESTORE_TEST_PASSWORD';"
    port=$(docker port "$cid" 5432/tcp | cut -d: -f2)
    RESTORE_FRESH_PORT="$port" "$@" com.openlattice.chronicle.services.delete.RestoreStorageLayoutTest
    exit
fi
{
    cat <<'SQL'
CREATE TEMP TABLE proposal (
    current_table text, current_column text, current_type text, proposed_table text,
    proposed_column text, proposed_type text, action text, expected_finding text
);
COPY proposal FROM STDIN WITH (FORMAT csv, HEADER MATCH, DELIMITER E'\t');
SQL
    cat src/test/docker/storage/proposed-columns.tsv
    echo '\.'
    cat src/test/docker/storage/fresh.sql
} | sql
sql < src/test/docker/storage/participant-alerts.sql
sql < src/test/docker/storage/consent-recovery.sql
sql < src/test/docker/storage/study-erasure.sql
# Optional JUnit runner and class names share this disposable cluster after the SQL checks.
if [[ $# -gt 0 ]]; then
    STORAGE_FRESH_CONTAINER="$cid" STORAGE_FRESH_PORT=$(docker port "$cid" 5432/tcp | cut -d: -f2) "$@"
fi
echo 'Encrypted PG19 fresh bootstrap passed'
