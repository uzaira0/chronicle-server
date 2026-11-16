ARG PROD_POSTGRES_IMAGE=percona/percona-distribution-postgresql:18.7.1-1@sha256:25b6ee7e12e0fb6eb57001b6a89023168b03ae33827e834beb69139b3c092ce7
FROM ${PROD_POSTGRES_IMAGE} AS build
USER root
# The 18.7.1-1 base has microdnf and rpm but no dnf, and only the UBI repositories are configured in it. gcc,
# make, perl and redhat-rpm-config are already in the base; git and patch come from UBI. The server headers
# (percona-postgresql18-devel) come from Percona's release repository as the exact build of the server in the
# base, one file per platform, pinned by SHA-256. Both files carry Percona's packaging key 9334A25F8507EFA5
# (rpmkeys --checksig, 2026-11-16). A base with another server build fails here: change the version and both
# hashes together with PROD_POSTGRES_IMAGE.
ARG PG_DEVEL_REPO=https://repo.percona.com/ppg-18.7/yum/release/9/RPMS
ARG PG_DEVEL_BUILD=18.7.1-1.1.el9
ARG PG_DEVEL_SHA256_X86_64=25b3937b7dc5109b6eca1490b73ad8a140a52e5a5cdb14ea38b64515a013a721
ARG PG_DEVEL_SHA256_AARCH64=7a3a5125c86affd5de37d0e557461e103955e55d8695b661ae8180d8fd70aa31
RUN arch="$(uname -m)" \
 && case "$arch" in \
      x86_64) sum="$PG_DEVEL_SHA256_X86_64" ;; \
      aarch64) sum="$PG_DEVEL_SHA256_AARCH64" ;; \
      *) echo "pgtap test image: no pinned percona-postgresql18-devel for $arch" >&2; exit 1 ;; \
    esac \
 && server="$(rpm -q --qf '%{VERSION}-%{RELEASE}' percona-postgresql18-server)" \
 && if [ "$server" != "$PG_DEVEL_BUILD" ]; then \
      echo "pgtap test image: the base has server build $server, the pinned headers are $PG_DEVEL_BUILD" >&2; exit 1; \
    fi \
 && microdnf -y install git patch \
 && curl -fsSL --retry 5 --retry-all-errors --connect-timeout 20 --max-time 300 \
      -o /root/devel.rpm "$PG_DEVEL_REPO/$arch/percona-postgresql18-devel-$PG_DEVEL_BUILD.$arch.rpm" \
 && echo "$sum  /root/devel.rpm" | sha256sum -c - \
 && rpm -i --nodeps /root/devel.rpm \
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
