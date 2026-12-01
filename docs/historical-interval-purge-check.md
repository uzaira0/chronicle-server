# Check for intervals left by a completed purge

`./chronicle deletion-status STUDY_UUID OPERATION_UUID` checks the saved operation and tombstone. A verified result describes the erasure rule that produced that proof. It does not inspect current telemetry. [Self-host deletion status](../../selfhost/docs/UNINSTALL-DATA-DELETION.md)

For an authorized verification on a database copy or in an approved administrative session, bind the two IDs to the read-only query. Use a role with verified visibility of the scoped erasure tables and telemetry. A role whose row-level permissions hide rows cannot prove their absence. [Read-only query](historical-interval-purge-check.sql)

```sh
psql -X -v ON_ERROR_STOP=1 -v study_id=STUDY_UUID -v operation_id=OPERATION_UUID -f historical-interval-purge-check.sql
```

The query emits counts for network, health, sleep and Screen Time intervals under the operation's original recorded cutoff. It uses the operation's own `started_at`, even if a subsequent purge advanced the participant's current replay fence. It returns no participant identifiers or telemetry values. An empty result means the scoped operation and cutoff could not be verified from the visible ledger. A false time-order flag means the saved start is outside the recorded request-to-completion interval.

The counts compare recorded observation timestamps. Matching proof and plausible recorded times do not establish that the database and device clocks were correct. A record captured after a purge by a phone with a wrong clock can still match these predicates. The supported owner command refuses already-completed operations. A new purge has a new cutoff and can remove valid later data. Keep this check read-only. A historical correction would require case-specific evidence of both the authorized cutoff and the actual capture order, such as independently verified time provenance or a durable capture generation on both sides of the purge.
