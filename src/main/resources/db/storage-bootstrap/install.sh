#!/usr/bin/env bash
# Offline PG19 only. Pass the connection options to psql. A missing script aborts the entire transaction.
set -euo pipefail
cd "$(dirname "$0")/.."
files=(-f storage-bootstrap/fresh.sql)
while IFS= read -r file; do
    files+=(-f "$file")
done < storage-bootstrap/storage.list
exec psql -X -1 -v ON_ERROR_STOP=1 "$@" "${files[@]}"
