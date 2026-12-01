# Review a collection stop recorded during clock disagreement

Chronicle honors an authorized pause, archive, processing block, withdrawal or erasure when it is requested. If the elapsed JVM clock and PostgreSQL clock disagree while a boundary is recorded, the study or participant row links to the first affected audit event. Its mobile status and collection uploads retry until that scope is reviewed. Other studies, and other participants when only one participant was affected, can resume when the clocks agree. A genuine erasure continues to signal ERASED to the device.

An operator with database ownership and audit access can use [capture-clock-review.sql](../src/main/resources/operators/capture-clock-review.sql) through the existing private database maintenance connection. The default is a read-only preview. Pass the exact study UUID and, for a participant-level dispute, the existing participant ID. The preview prints the original audit event and the current state. Use the study scope if the study row itself carries the dispute. A participant's hold can coexist with a study hold.

```sh
psql -X -v study_id="$STUDY_ID" -v participant_id="$PARTICIPANT_ID" \
  -f src/main/resources/operators/capture-clock-review.sql
```

Omit `participant_id` for a study-level dispute. Corroborate the audit event and all affected starts and ends against independent clocked evidence, including any later changes to the same scope. The disputed database timestamps, elapsed JVM estimate, and the fact that clocks agree today do not establish when the original action happened. If PostgreSQL already merged closed ranges, reconstruct the complete closed multirange from verified transitions and any unaffected ranges. Preserve the status, stop generation, and whether each stop is still open. Record independently verified instants as ISO timestamps with offsets.

Before applying, verify that PostgreSQL and the running server agree with an independent UTC source. Supply a fresh reading from that source, the exact JSON state and original event UUID printed by preview, a reference to the retained verification record, and the corrected publication fields. In a study correction those fields are `cutoff` and `closed_windows`. In a participant correction include `hard_stop` and `blocked_at` as well. Use JSON null for an absent timestamp and PostgreSQL's `tstzmultirange` text for the complete window set. Exclude raw participant identifiers from the evidence reference and avoid keeping them in shared command history.

```sh
psql -X -v study_id="$STUDY_ID" -v participant_id="$PARTICIPANT_ID" \
  -v apply=true -v event_id="$EVENT_ID" -v expected_state="$EXPECTED_STATE" \
  -v corrected_times="$CORRECTED_TIMES" -v evidence_ref="$EVIDENCE_REF" \
  -v reference_time="$REFERENCE_TIME" -f src/main/resources/operators/capture-clock-review.sql
```

The transaction checks the exact scope, original audit event, revision, stored boundary fields, and independent reference time. It aborts if the scope changed, an erasure applies, PostgreSQL loses clock agreement, or the one-row update cannot be confirmed. The review takes a bounded lock against writes to the target table while replacing the normalized ranges. It restores the timestamp trigger before commit and records the operator, original audit event and verification reference in the append-only audit. A failed transaction changes neither the marker nor recorded boundaries. On a retry, take another preview. A successful correction makes the corrected windows available immediately and preserves the original audit record.

Without independent evidence of the historical boundaries, the hold remains. Ordinary pause/resume and archive/unarchive leave the hold in force. An explicit current Mark not enrolled still stops collection and clears local queues on Android version 88. Genuine withdrawal and erasure keep their existing effects. If future collection is necessary, a researcher can arrange fresh consent and a new enrollment on a separate device or app profile where supported, using an unaffected participant or study scope. Retain the original device and its enrollment data for review. This preserves the unresolved history without transferring its queues into the new enrollment. Clients already offline can keep capturing under their cached status while the server holds uploads from the disputed scope.
