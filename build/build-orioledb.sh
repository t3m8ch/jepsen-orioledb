#!/usr/bin/env bash
set -euo pipefail

: "${LAB_POSTGRES_REF:?}" "${LAB_ORIOLEDB_REF:?}"
: "${LAB_PG_CONFIGURE:?}" "${LAB_CFLAGS:?}" "${LAB_RUNTIME_PACKAGES:?}"
[[ $(dpkg --print-architecture) == amd64 ]]

prefix=/opt/jepsen/pgsql
pgdata=/work/smoke-data
jobs=${LAB_BUILD_JOBS:-4}

cleanup() {
  local result=$?
  if [[ -s $pgdata/postmaster.pid ]]; then
    "$prefix/bin/pg_ctl" -D "$pgdata" -m immediate -w stop || true
  fi
  if (( result != 0 )); then
    cat /out/smoke.log /work/diagnostics/*log* >&2 2>/dev/null || true
  fi
}

trap cleanup EXIT

expected=$(awk -F': ' '/^17: / {print $2}' /work/orioledb/.pgtags)
if [[ $expected != "$LAB_POSTGRES_REF" ]]; then
  echo "OrioleDB $LAB_ORIOLEDB_REF expects PostgreSQL 17 ref '$expected' in .pgtags, got '$LAB_POSTGRES_REF'" >&2
  exit 1
fi

cd /work/orioledb
patch_sha256=
force_undo_patch_sha256=
if [[ $LAB_TRACE_EVICTIONS == 1 ]]; then
  patches=(/work/patches/orioledb-eviction-trace.patch /work/patches/orioledb-undo-buffer-stats.patch)
  for patch in "${patches[@]}"; do
    git apply --check "$patch"
    git apply "$patch"
  done
  # Match the ordered patch bytes hashed by the Jepsen launcher.
  patch_sha256=$(cat "${patches[@]}" | sha256sum | cut -d ' ' -f 1)
fi
if [[ $LAB_FORCE_UNDO_EVICTION == 1 ]]; then
  patch=/work/patches/orioledb-force-undo-eviction.patch
  git apply --check "$patch"
  git apply "$patch"
  force_undo_patch_sha256=$(sha256sum "$patch" | cut -d ' ' -f 1)
fi
mode=${LAB_INSTRUMENTATION:-none}
flags=(USE_PGXS=1 IS_DEV=1 PG_CONFIG="$prefix/bin/pg_config")
server="$prefix/bin/postgres"
if [[ $mode != none ]]; then
  server="$server-$mode"
  install -m 755 /usr/local/bin/instrumented-postgres.sh "$server"
  export LAB_DIAGNOSTICS_DIR=/work/diagnostics
  mkdir "$LAB_DIAGNOSTICS_DIR"
  cflags="$("$prefix/bin/pg_config" --cflags_sl) -Werror"
  if [[ $mode == sanitize ]]; then
    LAB_RUNTIME_PACKAGES+=" libasan8 libubsan1"
    # Debian 12 GCC warns about lockNo in OrioleDB 1.10.3's descr.c under ASan.
    cflags+=" -Wno-error=maybe-uninitialized"
    flags+=("CFLAGS_SL=$cflags -fno-omit-frame-pointer -fsanitize=alignment -fsanitize=address -fsanitize=undefined -fno-sanitize-recover=all -fno-sanitize=nonnull-attribute -fstack-protector"
            "LDFLAGS_SL=-lubsan -fsanitize=address -fsanitize=undefined -lasan")
  else
    cp valgrind.supp "$prefix/"
    flags+=("CFLAGS_SL=$cflags -coverage -fprofile-update=atomic -flto")
    export PGCTLTIMEOUT=3000
  fi
fi
make -j "$jobs" "${flags[@]}" install

# Fail for any missing shared library, including the extension's dependencies.
ldd "$prefix/bin/postgres" "$prefix/lib/orioledb.so" >/out/ldd.txt
if grep -q 'not found' /out/ldd.txt; then
  cat /out/ldd.txt >&2
  exit 1
fi
if [[ $mode == sanitize ]]; then
  grep -q 'libasan.so' /out/ldd.txt
  grep -q 'libubsan.so' /out/ldd.txt
fi

# Smoke test

"$prefix/bin/initdb" -D "$pgdata" --locale=C --encoding=UTF8
cat >>"$pgdata/postgresql.conf" <<'CONF'
shared_preload_libraries = 'orioledb'
listen_addresses = ''
unix_socket_directories = '/work'
CONF

"$prefix/bin/pg_ctl" -D "$pgdata" -p "$server" -l /out/smoke.log -w start
"$prefix/bin/psql" -h /work -d postgres -v ON_ERROR_STOP=1 <<'SQL'
CREATE EXTENSION orioledb;
CREATE TABLE smoke (id int PRIMARY KEY, value text) USING orioledb;
INSERT INTO smoke VALUES (1, 'ok');
SELECT * FROM smoke;
SQL

if [[ $LAB_FORCE_UNDO_EVICTION == 1 ]]; then
  PATH="$prefix/bin:$PATH" PGHOST=/work PGDATABASE=postgres \
    psql -X -v ON_ERROR_STOP=1 -f /work/smoke/force-undo-eviction.sql
else
  [[ $("$prefix/bin/psql" -h /work -d postgres -Atc \
    "SELECT to_regprocedure('orioledb_force_undo_eviction(text)') IS NULL") == t ]]
fi

"$prefix/bin/pg_ctl" -D "$pgdata" -m fast -w stop
"$prefix/bin/pg_ctl" -D "$pgdata" -p "$server" -l /out/smoke.log -w start
[[ $("$prefix/bin/psql" -h /work -d postgres -Atc 'SELECT value FROM smoke WHERE id = 1') == ok ]]
"$prefix/bin/pg_ctl" -D "$pgdata" -m fast -w stop

if [[ $mode == valgrind ]]; then
  grep -q 'Command: .*/postgres ' "$LAB_DIAGNOSTICS_DIR"/pid-*.log
  if grep -E 'Process terminating|ERROR SUMMARY: [1-9]' "$LAB_DIAGNOSTICS_DIR"/pid-*.log; then
    exit 1
  fi
elif [[ $mode == sanitize ]] && compgen -G "$LAB_DIAGNOSTICS_DIR/*san.log.*" >/dev/null; then
  exit 1
fi

# Build facts travel with the installation and are collected through LogFiles.
packages='{}'
for name in $LAB_RUNTIME_PACKAGES; do
  version=$(dpkg-query -W -f='${Version}' "$name")
  packages=$(jq --arg name "$name" --arg version "$version" '. + {($name): $version}' <<<"$packages")
done

postgres_sha=$(git -C /work/postgres rev-parse HEAD)
orioledb_sha=$(git -C /work/orioledb rev-parse HEAD)
jq -n --arg postgres_sha "$postgres_sha" --arg orioledb_sha "$orioledb_sha" \
  --arg patch_sha256 "$patch_sha256" --arg force_undo_patch_sha256 "$force_undo_patch_sha256" \
  --argjson packages "$packages" --arg configure "$("$prefix/bin/pg_config" --configure)" '
  {postgres_ref: env.LAB_POSTGRES_REF, postgres_sha: $postgres_sha,
   orioledb_ref: env.LAB_ORIOLEDB_REF, orioledb_sha: $orioledb_sha,
   debian_image: env.LAB_DEBIAN_IMAGE,
   debian_version: env.LAB_DEBIAN_VERSION, apt_snapshot: env.LAB_APT_SNAPSHOT,
   pg_configure: env.LAB_PG_CONFIGURE, cflags: env.LAB_CFLAGS,
   instrumentation: env.LAB_INSTRUMENTATION,
   architecture: "amd64", runtime_packages: $packages, pg_config: $configure}
   + (if $patch_sha256 == "" then {} else {eviction_trace_patch_sha256: $patch_sha256} end)
   + (if $force_undo_patch_sha256 == "" then {} else {force_undo_eviction_patch_sha256: $force_undo_patch_sha256} end)
' >"$prefix/build-info.json"
cp "$prefix/build-info.json" /out/build-info.json

# Deterministic archive metadata; byte-for-byte compiler reproducibility is not claimed.
tar --sort=name --mtime=@0 --owner=0 --group=0 --numeric-owner -C "$prefix" -cf - . | gzip -n >/out/pgsql.tar.gz
(cd /out && sha256sum pgsql.tar.gz build-info.json ldd.txt smoke.log >SHA256SUMS)
