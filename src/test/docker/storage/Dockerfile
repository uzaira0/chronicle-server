# Benchmark copy of docker/hetzner/percona/Dockerfile (the image published as chronicle-selfhost-postgres),
# moved from Percona 18.6.1-4 to Percona Distribution for PostgreSQL 19.0.1-3 (pg_tde 2.3.0).
# Base: Percona's official image on Docker Hub, pinned by index digest (pushed 2026-12-07).
#
# Kept from the deployment Dockerfile: the base, the version assertion on the server package, the
# telemetry-absent assertions, the HEALTHCHECK and USER 26.
# Left out, because they change no storage behaviour and need downloads outside Percona/Docker Hub:
# the curl 8.21.0 source rebuild (curl.se) and the pinned python3 upgrade (Oracle Linux repos).
FROM docker.io/percona/percona-distribution-postgresql:19.0.1-3@sha256:2af146d94fab086733f5e338b8b58322ff499ec288512d3afd7c341985918b8e

USER 0

SHELL ["/bin/bash", "-o", "pipefail", "-c"]

RUN test "$(rpm -q --qf '%{VERSION}-%{RELEASE}' percona-postgresql19-server)" = '19.0.1-7.1.el9' \
    && test "$(rpm -q --qf '%{VERSION}' percona-pg_tde19)" = '2.3.0' \
    && ! rpm -q percona-telemetry-agent \
    && ! rpm -q percona-pg-telemetry19 \
    && ! test -e /usr/bin/percona-telemetry-agent \
    && ! test -e /usr/pgsql-19/lib/percona_pg_telemetry.so

LABEL org.opencontainers.image.revision="percona-19.0.1-3-schema-bench-20261208"

HEALTHCHECK --interval=10s --timeout=5s --start-period=30s --retries=12 \
    CMD pg_isready -h 127.0.0.1 -U "${POSTGRES_USER:-postgres}" -d "${POSTGRES_DB:-postgres}" || exit 1

USER 26
