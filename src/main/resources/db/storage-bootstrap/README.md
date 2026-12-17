# Fresh PG19 storage

Use a new, isolated PostgreSQL 19 cluster with a separate data directory and
keyring. Configure the database's pg_tde key and set its default table access
method to `tde_heap` before connecting. Provision `chronicle_app` and
`chronicle_admin` with the platform's `docker/init-db-roles.sql` and the
`chronicle` NOLOGIN role. Run the following as the offline database superuser
from the server checkout, with the connection set through libpq.

```sh
bash src/main/resources/db/storage-bootstrap/install.sh
```

The command uses one transaction. It rejects existing application relations,
creates the control tables, generates a new participant token key in PostgreSQL,
applies the ordered storage scripts, then records `pg19-1`. The application can
read the baseline column. Reapplying the role initialization script after this
step would restore broad default grants.

Never run this command on a restored database. A V17 restore needs its original
participant token key and the separate historical conversion. Both paths read
`storage.list` relative to `db/`. The PG19 identity is independent of Flyway's
service migration history. It does not authorize historical cutover.

## Reproduce the controls

From the server checkout, use the local image from the
[storage fixture](../../../../test/docker/storage/README.md). The first command
runs an unseeded framework and Flyway bootstrap through V17 and applies the
transition's staging and control SQL. It compares the public schema dump,
excluding Flyway history and the archive, against the checked-in definitions.
The second command exercises the fresh installer on a separate empty database.

```sh
set -o pipefail
src/test/docker/storage/derive-fresh.sh | diff -u src/main/resources/db/storage-bootstrap/controls.sql -
src/test/docker/storage/run-fresh.sh
```
