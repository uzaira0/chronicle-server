ARG PROD_POSTGRES_IMAGE=percona/percona-distribution-postgresql:19.0.1-3@sha256:2af146d94fab086733f5e338b8b58322ff499ec288512d3afd7c341985918b8e
FROM ${PROD_POSTGRES_IMAGE} AS build
USER root
# The image supplies gcc, make, perl and redhat-rpm-config. Install git and patch
# from UBI and require the exact Percona server build for the PGXS headers.
ARG PG_DEVEL_REPO=https://repo.percona.com/ppg-19.0/yum/release/9/RPMS
ARG PG_DEVEL_BUILD=19.0.1-7.1.el9
ARG PG_DEVEL_SHA256_X86_64=c0fef4caa45e9b1bba5ade049e045cc39e7ef4185af5effa3f565fb9f569baab
ARG PG_DEVEL_SHA256_AARCH64=da81ca375584a23de03369844219dcd1ad85a0e60aec8f39af7c9006cdd17426
RUN arch="$(uname -m)" \
 && case "$arch" in \
      x86_64) sum="$PG_DEVEL_SHA256_X86_64" ;; \
      aarch64) sum="$PG_DEVEL_SHA256_AARCH64" ;; \
      *) echo "pgtap test image: no pinned percona-postgresql19-devel for $arch" >&2; exit 1 ;; \
    esac \
 && server="$(rpm -q --qf '%{VERSION}-%{RELEASE}' percona-postgresql19-server)" \
 && curl -fsSL --retry 5 --retry-all-errors --connect-timeout 20 --max-time 300 \
      -o /root/devel.rpm "$PG_DEVEL_REPO/$arch/percona-postgresql19-devel-$PG_DEVEL_BUILD.$arch.rpm" \
 && echo "$sum  /root/devel.rpm" | sha256sum -c - \
 && headers="$(rpm -qp --qf '%{VERSION}-%{RELEASE}' /root/devel.rpm)" \
 && if [ "$server" != "$PG_DEVEL_BUILD" ] || [ "$headers" != "$PG_DEVEL_BUILD" ]; then \
      echo "pgtap test image: server package version $server and headers package version $headers must both be $PG_DEVEL_BUILD" >&2; exit 1; \
    fi \
 && microdnf -y install git patch \
 && rpm -i --nodeps /root/devel.rpm \
 && postgres_version="$(/usr/pgsql-19/bin/postgres --version)" \
 && pg_config_version="$(/usr/pgsql-19/bin/pg_config --version)" \
 && if [ "$postgres_version" != "postgres (PostgreSQL) ${pg_config_version#PostgreSQL }" ]; then \
      echo "pgtap test image: pg_config reports '$pg_config_version' but the server reports '$postgres_version'" >&2; exit 1; \
    fi \
 && rm /root/devel.rpm \
 && microdnf clean all
ENV PATH=/usr/pgsql-19/bin:$PATH
RUN git clone -q --depth 1 --branch v1.3.4 https://github.com/theory/pgtap.git /src/pgtap \
 && test "$(git -C /src/pgtap rev-parse HEAD)" = 968eb53a33114e83042b3bdb0c664b5b80cf8bdf \
 && git clone -q --depth 1 --branch v2.10.12 https://github.com/okbob/plpgsql_check.git /src/plpgsql_check \
 && test "$(git -C /src/plpgsql_check rev-parse HEAD)" = fb4c0aa1a969fbf927a01b18316f4e500a4c9110 \
 && make -s -C /src/pgtap with_llvm=no CFLAGS='-O2 -g -fPIC' \
 && make -s -C /src/pgtap with_llvm=no CFLAGS='-O2 -g -fPIC' install DESTDIR=/out \
 && make -s -C /src/plpgsql_check USE_PGXS=1 with_llvm=no CFLAGS='-O2 -g -fPIC' \
 && make -s -C /src/plpgsql_check USE_PGXS=1 with_llvm=no CFLAGS='-O2 -g -fPIC' install DESTDIR=/out

FROM ${PROD_POSTGRES_IMAGE}
USER root
COPY --from=build /out/ /
USER 26
