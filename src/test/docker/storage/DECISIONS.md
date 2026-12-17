# Storage decisions for the V17 transition

The [column inventory](proposed-columns.tsv) assigns one disposition to each of the
808 V17 source columns. The original nine additions plus five identified during review
bring the total to 822. A disposition describes what must happen to a value. It grants
no permission to erase data or switch Flyway locations.

## What changed after review

The outstanding 487 comprised 411 controls and 76 proposed removals. Of the 411,
410 belong in the service rehearsal. Keep the device model recorded at capture on
each Screen Time observation. Of the 76, retain 32 controls, carry or transform six
observation fields, and make 38 conditional on the checks below. Review of the
previously mapped fields identified further identity and attribution requirements.
The final categories below count each entry once.

| Evidence | Entries | Interpretation |
|---|---:|---|
| Service control rehearsal | 447 | 399 outside the record fixture plus 48 in its simplified controls. Check 49 target tables on the actual bootstrap, then roll back. |
| Record fixture | 303 | 213 direct matches, 54 join inputs, 36 projection inputs. These checks cover physical fields and types. |
| Original identities and attribution | 34 | Conversion blocked pending a lossless mapping and replay test. |
| Conditional retirement | 38 | Keep the source until its specific test passes. |

### Controls

* Keep the whole of `participant_stats` and `time_use_diary_summarized`.
  A duplicate-only upload can advance last ping. Recalculating unique dates
  cannot recover it. Restored diary summaries have a reader but no general
  rebuilder. Require equality of ping instants, dates and summarized downloads.
* Retain study lifecycle history and default filtered apps. Preserve deletion-step
  study scope, receipt access-code references and idempotency keys, reconciliation
  time, deletion-outbox actor and webhook creator. These carry authorization,
  operational history or attribution independently of audit detail.
* Keep `audit`, `study_settings_audit`, `participant_collection_acknowledgment` and
  `study_lifecycle_events` under those names. V17 erasure discovery excludes them
  by name. Verify exclusions with a leased deletion worker before activation.
  Preserve the ordered hex ACL, textual principal and JSON representation.
  Reject invalid UUIDs or truncated JSON before conversion. Exercise the unique
  deletion event index and all readers before switching column names.
* Keep device type spelling, including unknowns, separate from lowercase build
  platform. Preserve raw acknowledgment device text. Retain webhook HTTP status
  as an integer including zero. The old user expiration field stores profile
  write time in milliseconds.
* The five additional fields are study and device surrogate keys plus nullable
  model, OS version and activation time. Restore keys and reseed sequences before
  writes. Bind an activation attempt once per study. Never invent old times.
* Receipt provenance codes are 1 legacy unsigned, 2 signed locally, 3 verified
  after restore. Require a key for 2 and 3. A key reference alone cannot prove
  consent continuity. Bind an erasure operation to its winning cutoff atomically.
  A timestamp alone cannot authorize phone cleanup.

### Record conversion

* Retain the original numeric range and precision. This revision corrected 41
  target fields, including wide Android integers, iOS step counts and doubles,
  and text episode IDs. The fixtures cover boundary values. A clean schema
  comparison alone cannot establish round-trip fidelity.
* The [identity profile](../../../main/resources/db/storage-preflight/identity.sql)
  reports counts for 34 fields. It keeps even parseable IDs unresolved until
  conversion proves the original identity and attribution.

* Keep the original source row until its exact identifier, including NULL or
  non-UUID text, is durably mapped to the new internal key. Persist that mapping
  in the same transaction as the write and reuse it on retry. Scope it to the
  original study, participant, source and device where known. Prove that retry
  stores no additional rows and exports reproduce original values. Never derive
  client identity from the timestamp of a UUIDv7.
* Rows with no trustworthy device, platform or build remain in their V17 source
  with normal withdrawal, retention and export rules. This includes the ten
  device-less Android source tables and historical battery rows, including iOS
  and unknown values. Never attach a current device, fabricate a build or
  silently omit an unmatched row. An unresolved row blocks cutover.
* The offline owner compares historical battery downloads through
  `chronicle_v17.reconciled_battery_telemetry`. Reconstruct validated mappings
  from the replacement. Preserve the original fields only for rows that
  cannot bind to an Android device because the device ID is missing or the
  platform is unknown or different. Both binding records must be absent. A damaged binding, blocked participant or
  purge cutoff must prevent a successful comparison. The application has no
  access to this comparison. An exact match cannot authorize attribution.
* For the 18 ordinary observation families, require a captured UTC offset and
  nanosecond remainder for each non-null measurement time. The V17 source name
  identifies each clock pair in the offline evidence. Keep the assigned identity
  separate from replaceable evidence so restaging cannot create another record.
  Verify the reconstructed original and the new target before marking it mapped.
* Match the 143 known labels for 28 coded fields exactly. Preserve case, array
  order, and distinct historical spellings. Unknown labels require review.
  Health units are open text. Keep them verbatim after the fixed-width fields.
* Keep diagnostic erasure keys in their original namespace. Check them before
  allocating any new identifier. Reconcile repeat reports by original event ID
  with the earliest first occurrence and latest last occurrence. The proposed
  insert-only, timestamp-keyed table cannot implement this merge on its own.
  Require a replay test against a prior erasure and a retry with an earlier start.
* Preserve the usage label separately from the numeric code, including unknown
  codes and historical synonyms. Carry nullable identity version and uncertainty.
  Unknown zone provenance is code 3. Keep arbitrary notification categories and
  diagnostic error names as text. Encode every sensor axis, including the fifth,
  and retain the original sample identity and ordering.
* Keep Screen Time labels as exact nullable values within the stream. Validate
  the old labels hash against those values before replacing it with the item
  reference. Preserve pre-sequence deduplication, order and same-time corrections.
  For schema-1 retries with richer schema-2 data, fill only missing fields under
  the original key without changing order. The fixture tests duplicates and
  order. A scoped completion writer and export comparison remain required.

### Retirement conditions

| Source | Columns | Evidence required before removal |
|---|---:|---|
| `audit_buffer` | 15 | Redirect every writer in the same transaction. Prove idempotency, reader parity and zero residual rows. |
| `upload_buffer` | 7 | Drain accepted work and reconcile every rejected or quarantined row, including AndroidSensorRejected. Block on any residual row. |
| `base_long_ids`, `chronicle_usage_stats`, `webhook_deliveries.response_body` | 13 | Prove both tables empty, the response field entirely NULL and all consumers retired. |
| `id_gen` | 3 | Remove mapstore dependencies. Require zero rows or exactly one original seed per partition 0 through 65535 with msb 0 and lsb −9223372036854775808. |

The [retirement profile](../../../main/resources/db/storage-preflight/retirement.sql)
tests the data conditions only. Synthetic cases exercise incomplete and changed
seed sets and restricted visibility. No successful profile authorizes a drop.

The comparison verifies classification and inventory coverage. It does not execute
these retirement conditions on an installation. The service rehearsal and encrypted
record fixture are separate tests. Neither exercises a full production conversion.
