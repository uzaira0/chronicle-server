ARG PROD_POSTGRES_IMAGE=percona/percona-distribution-postgresql:18.7.1-2@sha256:f4749a863c836416261ad31f5b2af77a4841c39314dff92310f8a8dd08e86638
FROM ${PROD_POSTGRES_IMAGE} AS build
USER root
# Percona ships PostgreSQL 18.7.1-4.2.el9 in this image and publishes the 18.7.1-4.1.el9 headers in its EL9
# release repository. Require the same PostgreSQL package version and verify the extensions on the runtime
# image. gcc, make, perl and redhat-rpm-config come from the base; git and patch from UBI.
ARG PG_DEVEL_REPO=https://repo.percona.com/ppg-18.7/yum/release/9/RPMS
ARG PG_VERSION=18.7.1
ARG PG_DEVEL_BUILD=18.7.1-4.1.el9
ARG PG_DEVEL_SHA256_X86_64=bf50db14ee485c0b5a4178a7f2c6a3eed61532b40a332be8e533671350c2f4ae
ARG PG_DEVEL_SHA256_AARCH64=f67f6c543b04f0ae28aa8b996fb98bf5f76aa27997ee4696dabd8294d4ad8f63
RUN arch="$(uname -m)" \
 && case "$arch" in \
      x86_64) sum="$PG_DEVEL_SHA256_X86_64" ;; \
      aarch64) sum="$PG_DEVEL_SHA256_AARCH64" ;; \
      *) echo "pgtap test image: no pinned percona-postgresql18-devel for $arch" >&2; exit 1 ;; \
    esac \
 && server="$(rpm -q --qf '%{VERSION}' percona-postgresql18-server)" \
 && curl -fsSL --retry 5 --retry-all-errors --connect-timeout 20 --max-time 300 \
      -o /root/devel.rpm "$PG_DEVEL_REPO/$arch/percona-postgresql18-devel-$PG_DEVEL_BUILD.$arch.rpm" \
 && echo "$sum  /root/devel.rpm" | sha256sum -c - \
 && headers="$(rpm -qp --qf '%{VERSION}' /root/devel.rpm)" \
 && if [ "$server" != "$PG_VERSION" ] || [ "$headers" != "$PG_VERSION" ]; then \
      echo "pgtap test image: server package version $server and headers package version $headers must both be $PG_VERSION" >&2; exit 1; \
    fi \
 && microdnf -y install git patch \
 && rpm -i --nodeps /root/devel.rpm \
 && postgres_version="$(/usr/pgsql-18/bin/postgres --version)" \
 && pg_config_version="$(/usr/pgsql-18/bin/pg_config --version)" \
 && if [ "$postgres_version" != "postgres (PostgreSQL) ${pg_config_version#PostgreSQL }" ]; then \
      echo "pgtap test image: pg_config reports '$pg_config_version' but the server reports '$postgres_version'" >&2; exit 1; \
    fi \
 && rm /root/devel.rpm \
 && microdnf clean all
ENV PATH=/usr/pgsql-18/bin:$PATH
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
