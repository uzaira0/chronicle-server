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

## Collection clock disagreements

V7 adds nullable audit references to study and participant rows. A new disputed
boundary stays on hold until its exact scope and recorded intervals receive
[operator review](../../../../../docs/capture-clock-review.md). Existing rows
have no audit reference when the migration runs.

## Blank usage-event time zones

V8 owns the rule for an Android usage event stored with a blank `timezone`: it takes
the same participant's nearest-in-time recorded zone, else the study time zone, else
UTC. The table has no device column, so the participant is the scope. The migration
fills stored rows and reports the count; ingest applies the same function to each
stored batch. A filled zone is stored like a recorded one.
