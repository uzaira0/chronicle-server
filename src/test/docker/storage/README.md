# Encrypted storage fixture

The service still uses `db/migration` through V17. Keep `db/storage` and
`db/storage-transition` outside the active Flyway locations. Their scripts
operate on disposable databases only. Storage has its own version numbers.
The empty fixture provides minimal control tables. The second fixture restores
a populated V17 database before changing the controls.

From the server checkout with Docker running, build the pinned image once and run
the disposable test.

```sh
docker build -t schema-bench-pg19:19.0.1-3 src/test/docker/storage
src/test/docker/storage/run.sh
```

The test creates a network-isolated PostgreSQL 19 container with a temporary key,
applies the storage SQL, reapplies both generated dictionaries, tests the application
role and removes the container and its anonymous volumes. The SQL files beginning
with `R__` come from the platform's `scripts/generate-chronicle-contracts.py`.
Keep storage codes stable. Retire sources by marking them inactive.

## Measure Screen Time downloads

Run both classes through the same JUnit 4 runner on the compiled test
classpath with the native sensor library. The script provides a disposable
encrypted database. Without its port, these classes skip the database checks.

```sh
src/test/docker/storage/run-fresh.sh "${runner[@]}" \
  com.openlattice.chronicle.services.download.FreshResearchExportTest \
  com.openlattice.chronicle.services.download.FreshScreenTimeExportPlanTest
```

The first class checks corrections, incomplete quarters and survey backfills.
The second uses synthetic readings with row security active. It leaves the
18 streams and three devices without refreshed statistics. The day case
has 27,775 repeated captures across 198 uploads. The month case selects
two participants with four readings per hour. Check the capture visits,
temporary blocks and output counts alongside the SQL and CSV timings.
The comparison with the previous hourly query uses stable labels and
monotonic readings, where both queries should return identical rows.

## Replay captured sensor data and recovery checkpoints

Supply a JUnit 4 runner on the compiled test classpath with the native sensor
library. These modes expose only a random loopback port and remove the disposable
database on exit. Use absolute paths for private test captures outside Git.

```sh
export SENSOR_DEVICE_PROOF=/private/fixture/words
export SENSOR_HOUR_PROOF=/private/fixture/hour
src/test/docker/storage/run.sh schema-bench-pg19:19.0.1-3 "${runner[@]}" \
    com.openlattice.chronicle.storage.SensorDeviceReplayTest
src/test/docker/storage/run-fresh.sh --checkpoint "${runner[@]}"
```

The first directory holds `words-original.pb`, `words-replay.pb` and
`words-oracle.tsv` with 501 triples of hexadecimal axis words. The second holds
`index.tsv` and one numbered protobuf and TSV pair per burst. The last column of
each sample is the nanosecond offset. Each missing environment variable skips
its case. Require the burst count and at least 3,600 seconds of accelerometer
samples plus light readings in the log before crediting the hour. These
checks cover the parser, writer and database reads. HTTP delivery is separate.

Run checkpoint mode from the server submodule of the platform checkout.
It uses the platform's `tests/security/storage-schema-dump.py` to check that
the actual schema from pg_dump passes the restore validator, including
comments stored inside function bodies. It then runs
`RestoreStorageLayoutTest` on fresh encrypted controls
before the visibility fixture creates studies. It replays version 9 continuity
records and checks the version 8 compatibility path.

## Rehearse a populated restore

Run `src/test/docker/storage/run-transition.sh` from the server checkout inside
the platform repository. It uses the local PG19 image above, the pinned PG18.7
image from the migration corpus and the server's offline Gradle dependencies.
For a precompiled test classpath, pass a JUnit 4 runner command as arguments.
The script appends each test class name and sets the loopback port and random
test password. The target runner needs the native sensor codec.

Set `STORAGE_MIGRATION_TEST=11` to rehearse the published 2026.12.7 Flyway
history and three sensor rows. The isolated PG19 owner rejects altered versions
and checksums, rolls back V12–V17 when staging fails, then retries and checks
the archived rows and enrollment view access. Set `STORAGE_MIGRATION_TEST=1`
to rehearse conversion, interruptions and retries from V17. Both use the
production offline installer. Neither grants release approval.

With neither option set, the script runs these SQL and export checks.

1. Bootstrap the PG18 service schema and migrate to V17. Seed 28 synthetic
   observations, participant pings, a diary summary and both device types.
2. Stream a custom dump into a separate PG19 cluster with a temporary key.
   Compare hashes of sorted JSONB rows and sequence state across the restore.
3. Stage the 22 observation tables and Screen Time view under `chronicle_v17`
   before reusing any names. Compare the original binary fields before and
   after staging. Check control values, grants, owner enforcement and sequences.
4. Load synthetic sensor evidence. Roll back an import, repeat two committed
   imports and read the original UUIDs, timestamps and axis bits as the app.
5. Import Screen Time, upload diagnostics and four inline usage events. Exercise
   richer retries, changed receipts, both diagnostic erasure namespaces and
   distinct events with null IDs.
6. Add one Android battery sample on the restored target. Supply synthetic
   capture evidence for this sample and 17 other families. Compare each exported
   row with its V17 binary representation. Test a missing clock, an unknown code,
   a non-UTC offset, restaging, changed targets and purges. Run leased deletion
   across all families in a savepoint, then restore the test data.
7. Query `chronicle_v17.unresolved` as the offline owner. Of 29 observations,
   27 have mappings and two historical battery observations lack proof. Both
   must remain unresolved. A missing sensor position invalidates its whole capture.

The script removes its own containers and anonymous volumes on exit. These checks
use supplied evidence. Production authentication, reconciliation of unmatched
rows, disposal of the restricted archive under the study's retention rules
and verification of all consumers remain mandatory before cutover.

## Check the column decisions

[The inventory](proposed-columns.tsv) preserves the 808 source entries and nine
additions from the December 9 column map. It includes five further control fields
identified in review. It incorporates the December 12 decision
to keep the six captured package strings inline. Sensor type resolves through
`streams.source_id`. Android usage joins the study UUID through the stream.

Set `COLUMN_REPORT` to a new output path when running the fixture to save the
per-column TSV. The test compares the observed finding with each reviewed row.
Review a changed result against the writer, reader and export before updating
that row. A matching name and type says nothing about values. Join and projection
checks establish physical inputs only. The separate [service rehearsal](../../kotlin/com/openlattice/chronicle/upgrades/StorageColumnContract.kt)
checks the real V17 catalog, applies the [control changes](../../../main/resources/db/storage-transition/controls.sql)
and surrogate keys in one transaction, rolls it back and compares the original catalog.
On a disposable PG19 restore, run the same control changes after staging the V17
observations and before storage V1. The transition clears the restoring role's
public-schema default grants so storage can grant access explicitly. Running
`init-db-roles.sql` again would restore broad defaults for future objects.
After installing storage and its dictionaries, the [role check](controls-transition.sql)
uses the restored seed to test study isolation and partition maintenance without
granting the caller access to settings. Run it in a transaction with `psql -1`.
The Flyway corpus also runs the two read-only [V17 profiles](../../../main/resources/db/storage-preflight)
and their rollback-only fixtures. The identity profile counts original and missing
IDs across 22 tables. It cannot infer who produced a row. The retirement profile
checks buffer contents and ID seeds. A clean result still requires evidence that
old writers, readers and replay paths have retired. See [the decisions](DECISIONS.md).

## What the checks cover

* A device and stream belong to the same participant and study. The application
  role cannot see another study's uploads, events or bursts, read partitions
  directly, change the source dictionary or allocate weeks for another study.
* Sensor studies get the current UTC Sunday week and two more. The fixture runs
  in America/Santiago, inserts on either side of a boundary and checks repeat
  creation, disabled sensors and an unrelated table occupying a reserved name.
  A separate transaction exercises 415, 416 and 520 weeks, rejects an additional
  week and rolls back the temporary partitions.
* The withdrawal test checks stopped writes and worker authorization against a
  simulated deletion ledger. A second connection holds the participant lock
  past the lease deadline. The worker must abort without removing observations.
* On Percona 19.0.1 with pg_tde 2.3, letting ATTACH create indexes returned false
  from pg_tde_is_encrypted for both indexes of the first leaf. Build them with
  INCLUDING INDEXES before attachment. Check the leaf, its indexes, TOAST and its
  index in the creation transaction. A mismatch aborts the operation.
* A burst may span at most 30 seconds. Usage event IDs must be UUIDv7 with the
  event millisecond, clamped to zero before 1970. Unknown OEM event codes survive.

## Usage size comparison

The test loads the two boundary cases and 100,000 ordered synthetic events from
one stream across 100 packages. It projects those events into the V17 column
layout with all six surviving indexes, using the same synthetic record IDs as text
in the older layout. It retains distinct interaction labels for the same code.
The two receipts report two and 100,000 stored events respectively.
Both tables use tde_heap. The shared timestamp and repeated values
favor index deduplication. Index page splits can change the result between runs.

| Layout | Table bytes | Index bytes | Total bytes | Bytes per event |
| --- | ---: | ---: | ---: | ---: |
| V17 fixture | 27,344,896 | 21,692,416 | 49,037,312 | 490.36 |
| New usage table | 20,529,152 | 4,079,616 | 24,608,768 | 246.08 |

The matched-ID run saved 49.8% overall and 81.2% in indexes. Earlier 55.8–55.9%
measurements used different IDs and omitted the retained interaction label. This excludes shared tables, other
families, WAL, backups and retention. The sensor payload bytes are placeholders.
A writer must still check the upload and stream in one transaction and serialize
retries across weeks. The partitioned primary key alone only catches an exact
repeat. No codec, client, export, erasure or upgrade result follows from this test.
