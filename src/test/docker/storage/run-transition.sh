#!/usr/bin/env bash
# Disposable V17 → encrypted PG19 rehearsal. The caller can supply a compiled JUnit runner.
set -euo pipefail
cd "$(dirname "$0")/../../../.."
fixture="$PWD/src/test/docker/storage"
db="$PWD/src/main/resources/db"
database=chronicle_migration_test
export POSTGRES_PASSWORD
POSTGRES_PASSWORD=$(openssl rand -hex 24)
start() {
    docker run --pull=never -d -p 127.0.0.1::5432 --memory=2g --memory-swap=2g --cpus=3 \
        -e POSTGRES_USER=testuser -e POSTGRES_DB="$database" -e POSTGRES_PASSWORD \
        -e 'POSTGRES_INITDB_ARGS=--auth-host=scram-sha-256 --auth-local=trust --encoding=UTF8 --locale=C.UTF-8' "$@"
}
old=$(start percona/percona-distribution-postgresql@sha256:f4749a863c836416261ad31f5b2af77a4841c39314dff92310f8a8dd08e86638)
trap 'docker rm -fv "$old" ${new:+"$new"} >/dev/null' EXIT
new=$(start --mount "type=bind,source=$fixture,target=/preflight,readonly" \
    --mount "type=bind,source=$db/storage-transition,target=/transition,readonly" \
    --tmpfs /var/lib/postgresql/tde-keyring:uid=26,gid=26,mode=0700 \
    schema-bench-pg19:19.0.1-3 postgres -c wal_compression=zstd \
    -c shared_preload_libraries=pg_tde,pg_stat_statements -c pg_tde.cipher=aes_256)
for id in "$old" "$new"; do
    for attempt in {1..75}; do
        if docker exec "$id" pg_isready -qh 127.0.0.1 -U testuser -d "$database"; then break; fi
        if [[ $attempt == 75 ]]; then echo "PostgreSQL startup timed out" >&2; exit 1; fi
        sleep 1
    done
done
sql() { docker exec -i "$1" psql -Xq -U testuser -d "${2:-$database}" -v ON_ERROR_STOP=1 -1 -f -; }
if [[ $# == 0 ]]; then
    set -- ./gradlew --offline test --rerun --tests
    STORAGE_EXPORT_TEST=1
fi
STORAGE_V17_PORT=$(docker port "$old" 5432/tcp | cut -d: -f2) \
    "$@" com.openlattice.chronicle.upgrades.StorageTransitionTest
{
    if [[ ${STORAGE_MIGRATION_TEST:-0} =~ ^(1|11)$ ]]; then echo "SET LOCAL chronicle.sensor_fixture_only = on;"; fi
    cat "$fixture/seed-v17.sql"
    if [[ ${STORAGE_MIGRATION_TEST:-0} == 1 ]]; then cat "$fixture/resend-v17.sql"; fi
} | sql "$old"
sql "$new" postgres < ../docker/init-db-roles.sql
sql "$new" <<'SQL'
CREATE ROLE chronicle;
CREATE EXTENSION pg_tde;
SELECT pg_tde_add_database_key_provider_file('fixture','/var/lib/postgresql/tde-keyring/test.per');
SELECT pg_tde_create_key_using_database_key_provider('fixture_key','fixture');
SELECT pg_tde_set_key_using_database_key_provider('fixture_key','fixture');
ALTER DATABASE chronicle_migration_test SET default_table_access_method = tde_heap;
SQL
docker exec "$old" pg_dump -U testuser -d "$database" -Fc |
    docker exec -i "$new" pg_restore -U testuser -d "$database" -1 --no-table-access-method --exit-on-error
# Compare every source table before changing its shape. Only hashes leave the containers.
snapshot() {
    docker exec -i "$1" psql -XqAt -U testuser -d "$database" -v ON_ERROR_STOP=1 -f - <<'SQL'
SET timezone = 'UTC';
SELECT format('SELECT %L, count(*), sha256(convert_to(coalesce(string_agg(h, '''' ORDER BY h COLLATE "C"), ''''), ''UTF8''))
               FROM (SELECT encode(sha256(convert_to(to_jsonb(t)::text, ''UTF8'')), ''hex'') h FROM public.%I t) rows',
              tablename, tablename)
FROM pg_tables WHERE schemaname = 'public' ORDER BY tablename COLLATE "C"
\gexec
SELECT format('SELECT %L, last_value, is_called FROM public.%I', sequencename, sequencename)
FROM pg_sequences WHERE schemaname = 'public' ORDER BY sequencename COLLATE "C"
\gexec
SQL
}
original=$(snapshot "$old")
restored=$(snapshot "$new")
if [[ -z "$original" || "$original" != "$restored" ]]; then
    echo 'Restored V17 rows or sequence state differ' >&2
    exit 1
fi
if [[ ${STORAGE_MIGRATION_TEST:-0} =~ ^(1|11)$ ]]; then
    # Exercise the offline connection guard independently of the disposable database name.
    sql "$new" postgres <<< 'ALTER DATABASE chronicle_migration_test RENAME TO chronicle_offline_test;'
    STORAGE_SOURCE_ID=$(docker exec "$old" psql -XqAt -U testuser -d "$database" -c 'SELECT system_identifier FROM pg_control_system()') \
    STORAGE_TARGET_PORT=$(docker port "$new" 5432/tcp | cut -d: -f2) \
        "$@" com.openlattice.chronicle.storage.HistoricalMigrationTest
    exit
fi
for file in "$fixture/consent-v17.sql" "$fixture/controls-before.sql" "$fixture/stage-v17.sql" "$db/storage-transition/controls.sql" \
    "$db/storage"/V*.sql "$db/storage"/R*.sql "$db/storage"/R*.sql \
    "$fixture/consent-transition.sql" "$fixture/controls-after.sql" "$fixture/controls-transition.sql" "$db/storage-transition/usage.sql" \
    "$db/storage-transition/sensors.sql" "$fixture/sensor-evidence.sql"; do
    echo "Applying ${file##*/}"
    sql "$new" < "$file"
done
STORAGE_TARGET_PORT=$(docker port "$new" 5432/tcp | cut -d: -f2) \
    "$@" com.openlattice.chronicle.storage.HistoricalSensorImportTest
for family in screen-time diagnostics records exports; do
    sql "$new" < "$db/storage-transition/$family.sql"
done
for test in screen-time-transition diagnostics-transition record-seed record-transition usage-transition; do
    echo "Checking $test"
    sql "$new" < "$fixture/$test.sql"
done
sql "$new" < "$db/storage-transition/unresolved.sql"
sql "$new" < "$fixture/unresolved.sql"
sql "$new" < "$fixture/study-erasure.sql"
sql "$new" <<'SQL'
DO $$
BEGIN
    IF (SELECT count(*) FROM public.historical_sensor_samples) <> 3
       OR (SELECT count(*) FROM public.android_sensor_bursts) <> 2 THEN
        RAISE EXCEPTION 'Incomplete sensor import';
    END IF;
    IF EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
               WHERE n.nspname IN ('public', 'chronicle_v17') AND c.relkind IN ('r','i')
               AND public.pg_tde_is_encrypted(c.oid) IS DISTINCT FROM true) THEN
        RAISE EXCEPTION 'Unencrypted relation on restored target';
    END IF;
END $$;
SQL
if [[ ${STORAGE_EXPORT_TEST:-0} == 1 ]]; then
    STORAGE_TARGET_PORT=$(docker port "$new" 5432/tcp | cut -d: -f2) \
    STORAGE_V17_PORT=$(docker port "$old" 5432/tcp | cut -d: -f2) \
        "$@" com.openlattice.chronicle.services.download.StorageExportTransitionTest
fi
echo 'Encrypted transition rehearsal passed'
