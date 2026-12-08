# Fresh schema and future migrations

`V1__fresh_schema.sql` replaces V1–V135 and their data backfills. It supports
fresh installations only.

Startup first runs the role bootstrap and rhizome's registered table definitions.
Flyway records that framework bootstrap at version 0, then applies V1. V1 completes
the framework tables and creates service tables, functions, views, constraints,
indexes, triggers, row-security policies, grants, and the canary sentinel study.
Role provisioning stays in the deployment bootstrap; the migration runner supplies
the `chronicle` NOLOGIN placeholder for development and tests.

V1 was derived from schema-only dumps of the framework bootstrap and the complete
V1–V135 chain on the production Percona image. Framework objects already present
are completed rather than recreated. Historical ledger rows and data repairs are
omitted. Fresh deletion schedules require an operation link and previous status.
Storage access methods and tablespaces follow the deployment defaults.

Keep Flyway's versioned migration mechanism. Add future schema changes as V2 and
higher; do not fold them into V1 after the reset release is published. Versions
need not be contiguous: V2 was withdrawn before any release shipped it. Migration
errors and checksum failures abort startup. Migration connections clear the
server's statement, lock, and idle-transaction timeouts.

Run `scripts/local-ci.sh migration-safety selfhost-restore contract-drift engineering`
from the enclosing checkout. Destructive SQL requires a leading
`-- chronicle:destructive-approved <reason>` comment describing the decision.

## Screen Time captures

After the device status response advertises `X-Chronicle-Screen-Time-Capture-Sequence: 1`,
a device can send `captureSequenceGeneration` and `captureSequence` together. The
device assigns a positive sequence once per queued row, keeps the row ID and sequence
on retry, and starts a new generation if its sequence counter resets. The server scopes
record IDs by study, participant and enrolled device. Legacy captures deduplicate by content.

Exports use sequence to choose the newest revision within one generation. Across
generations and legacy captures, source order is unknown and the projection falls
back to the recorded capture time. Delta intervals continue to use recorded times.
The raw `timezone` is the time zone the device recorded with the capture. The raw
CSV and JSON print every timestamp in that zone, and the delta view carries it as
`source_timezone`.

Screen Time totals cannot be clipped at a collected-data purge cutoff. Erasure and
subsequent uploads use the earliest covered instant. Erasure removes a bucket that
crosses the cutoff. A later submission of that bucket returns the existing row
refusal before committing any row in the batch. A bucket wholly after the cutoff
can be collected separately.

## Blank usage-event time zones

V8 owns the rule for an Android usage event stored with a blank `timezone`: it takes
the same participant's nearest-in-time recorded zone, else the study time zone, else
UTC. A filled zone is stored like a recorded one. V13 carries the authenticated device
into new records and uses the nearest recorded zone from the same device for blank
legacy zones. Legacy rows with unknown device still use the participant's events.
A modern event with a blank zone retains that blank value.

## Per-platform collection sources

V11 moves the DataCollection setting to version 3 (an `android` and an `ios` section of per-platform source ids,
[design](../../../../../docs/design/per-platform-collection-sources.md)). `chronicle_collection_source_id_map_v3()`
records the old module id to source id mapping; the migration applies it to every study setting (at its own
`settingsVersion`), every collection acknowledgment (which gains `platform` and `build`) and every bound enrollment
receipt. The settings-revision ledger keeps its version 2 rows as issued: readers translate them with
`chronicle_collection_settings_v3()`, and the ledger trigger accepts a candidate equal to the translated revision.
Each acknowledgment row is rewritten by `chronicle_collection_decision_v3()` (platform, build and source ids) and
each receipt by `chronicle_collection_receipt_v3()`. Restore continuity reads a checkpoint captured before V11 (its
acknowledgment table has no `platform` column) through the same three functions, so a 2026.12.4 backup restored into
a V11 server ends in the state an in-place upgrade reaches (`PreV11BackupRestoreTest`). A revision the restore
replays from the checkpoint keeps its original `issued_at`: the ledger trigger takes it from the checkpoint's own row,
which only the restore can create, as `chronicle_record_capture_cutoff()` imports an earlier database's stop.
On an iPhone the old `usage_events` decision becomes `ios_screen_time` and `battery_telemetry` becomes `ios_battery`;
no other old id names an iOS source, so the study settings turn `ios_battery` off and mirror Screen Time only.

Each iOS source other than Screen Time has its own table (`ios_screen_state_events`, `ios_motion_activity`,
`ios_pedometer`, `ios_battery`, `ios_network_path_events`, `ios_sound_classification`, `ios_user_identification`),
keyed by the phone's record id per participant, with the device time and zone as captured. iOS rows of
`battery_telemetry` move to `ios_battery`, each under the record id `chronicle_collection_ios_battery_record_v3()` gives
its sample id; a selfhost rollback to 2026.12.4 uses the same function to tell a moved row from one recorded after the
update. `connectivity_state_events` and `health_metrics` have no device column and
no iOS table to receive them; the migration log counts their rows of iPhone-only participants, which stay.

## Removal of collection clock disputes

V12 removes the two audit references added in V7. The recorded capture boundaries
and audit history remain readable, along with historical Android upload diagnostics.

## Android usage identity

The Android upload endpoint requires a version-2 occurrence ID and a boolean
`uncertainReread` flag. The Android app assigns both at capture, including on its
initial poll and during clock recovery. Storage binds it to the authenticated device on its upload-buffer
row and uses that device and UUID as the occurrence identity within a study participant.
The research export carries the original `client_event_id` text, the `random_device_id`
the row is stored under and the `uncertain_reread` flag. Every version-2 row has both. A
legacy row stored with its known device has a device and no flag; a row stored before V13
has neither. `usage_identity_version` stays in storage.

Legacy rows retain exact-ID and logical deduplication within their known device or
unknown-device group. If a known-device legacy insert matches the ID or full receipt of a
historical unknown-device row, the existing receipt remains in place and the drainer logs
the count. The migration leaves existing rows and pending buffer payloads intact.

The self-host updater fences participant ingress and stops all application writers before
Flyway runs. Rollback restores the pre-update database before starting the previous
binary. The released Android drainer's old zone-function call fails on V13 and rolls
back its claim before reaching the old global cleanup. The candidate Flyway runner rejects
schemas newer than the migrations it ships. Older binaries can still start if someone
bypasses the updater and launches them against the upgraded database because their Flyway
configuration ignores future versions. Keep the installed launcher as the entrypoint.

## Android sensor indexes

V16 drops `android_sensor_data_study_id_idx` and `android_sensor_data_random_device_id_idx`. The sample-id primary
key serves the upload receipt. The framework bootstrap's `(study_id, participant_id, sample_timestamp)` index can
serve the export, participant erasure and purge, and the study row count: `SensorIndexMigrationTest` forbids
sequential scans and checks that each of those plans reads it. No query filters sensor rows by device, and `study_id`
leads that index.

V16 stops before dropping anything when that index is missing, partial, built on expressions, not a btree, not yet
valid, has fewer than three key columns (`INCLUDE` columns are not search keys), or is one of the two indexes V16
drops. The owner migration command (`FlywayMigrationCommand`) creates it before Flyway runs; running the Flyway CLI
alone against a database the command never bootstrapped stops at V15.

To recover when V16 stops, look at the index under the framework's name,
`android_sensor_data_study_id_participant_id_sample_timestamp_id` (PostgreSQL's 63-character form of the name the
bootstrap gives it; `\d android_sensor_data` lists it):
- Missing: rerun the migration command. Its bootstrap creates the index before Flyway runs, and V16 applies.
- Present but invalid (an interrupted concurrent build leaves it so) or on other columns (an `INCLUDE` index, other
  key columns, a partial index): the bootstrap's `CREATE INDEX ... IF NOT EXISTS` skips any index already under that
  name, so rerunning alone stops again. Drop it with
  `DROP INDEX CONCURRENTLY android_sensor_data_study_id_participant_id_sample_timestamp_id;`, then rerun the migration
  command.

Leave `android_sensor_data_study_id_idx` and `android_sensor_data_random_device_id_idx` in place: V16 drops them
itself, and its `DROP INDEX` fails if either is gone. `SensorIndexMigrationTest` runs both recoveries.

Without forcing a plan, on 1,000,000 encrypted rows (Percona PostgreSQL 18.4.2 with `pg_tde`, 250,000 rows in the
study, three runs each, before V16 and after):

| Query | Before V16 | After V16 |
|-------|------------|-----------|
| Study row count | parallel index-only scan of the study index, 22.5, 23.4, 31.0 ms | parallel index-only scan of the composite index, 32.6, 19.9, 36.7 ms |
| Whole-study export, one day | bitmap scan of the study index, then sort, 219, 185, 179 ms | parallel sequential scan, then sort, 167, 156, 159 ms |
| One participant, one sensor, one day | bitmap scan of the composite index, 45 ms | the same plan, 66 ms (one run each) |

## Foreign-key indexes

V17 indexes the five foreign keys V1 declares without an index that leads with their columns:
`data_deletion_audit_outbox (operation_id, study_id)`, `participant_form_sessions (access_code_id)`,
`participant_form_submission_receipts (access_code_id)`, `study_deletion_schedule (operation_id, study_id)` and
`study_participants (candidate_id)`. Each index covers exactly its key's columns in the key's order. Without them a
delete or key change on the referenced row scans the referencing table, and the deployment's schema postcondition
check (`scripts/verify-schema-postconditions.sh`, check 6: every public foreign key has a valid, non-partial,
non-expression index whose leading key columns are the key's columns) fails. The tables are pilot-sized, so V17 builds
the indexes inside Flyway's transaction while the updater fences writers.

V17 stops, and commits nothing, when one of the five keys is missing or still has no usable index afterwards.
`CREATE INDEX IF NOT EXISTS` skips a name that is already taken, so an index under one of V17's names on other columns,
partial or invalid stops it: inspect it (`\d <table>`), `DROP INDEX CONCURRENTLY` it, and rerun the migration command.
`ForeignKeyIndexMigrationTest` checks every public foreign key on a fresh install and on a V16 database, and the
recovery.

## Query statistics

V17 also installs `pg_stat_statements` in the public schema of the application database
(`CREATE EXTENSION IF NOT EXISTS`), where the deployment's schema postcondition check 7 reads
`public.pg_stat_statements`. Both Compose files preload the library (`shared_preload_libraries`). The extension is not
trusted; the migration runs as `POSTGRES_USER`, which the image's entrypoint makes the cluster's bootstrap superuser on
every shipped path (the `migrate` service of `docker/docker-compose.traefik.yml` and of `selfhost/docker-compose.yml`,
through `selfhost/backend-entrypoint.sh --migrate`). It revokes `pg_stat_statements_reset` from the runtime roles,
which the public schema's default privileges otherwise give every new function. V17 stops when the extension exists in
another schema: `ALTER EXTENSION pg_stat_statements SET SCHEMA public`, then rerun the migration command.
