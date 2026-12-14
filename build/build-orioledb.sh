#!/usr/bin/env bash
set -euo pipefail

: "${LAB_POSTGRES_REF:?}" "${LAB_ORIOLEDB_REF:?}"
: "${LAB_PG_CONFIGURE:?}" "${LAB_CFLAGS:?}" "${LAB_RUNTIME_PACKAGES:?}"
[[ $(dpkg --print-architecture) == amd64 ]]

prefix=/opt/jepsen/pgsql
pgdata=/work/smoke-data
jobs=${LAB_BUILD_JOBS:-4}

cleanup() {
  if [[ -s $pgdata/postmaster.pid ]]; then
    "$prefix/bin/pg_ctl" -D "$pgdata" -m immediate -w stop || true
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
make -j "$jobs" USE_PGXS=1 IS_DEV=1 PG_CONFIG="$prefix/bin/pg_config"
make USE_PGXS=1 IS_DEV=1 PG_CONFIG="$prefix/bin/pg_config" install

# Fail for any missing shared library, including the extension's dependencies.
ldd "$prefix/bin/postgres" "$prefix/lib/orioledb.so" >/out/ldd.txt
if grep -q 'not found' /out/ldd.txt; then
  cat /out/ldd.txt >&2
  exit 1
fi

# Smoke test

"$prefix/bin/initdb" -D "$pgdata" --locale=C --encoding=UTF8
cat >>"$pgdata/postgresql.conf" <<'CONF'
shared_preload_libraries = 'orioledb'
listen_addresses = ''
unix_socket_directories = '/work'
CONF

"$prefix/bin/pg_ctl" -D "$pgdata" -l /out/smoke.log -w start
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
"$prefix/bin/pg_ctl" -D "$pgdata" -l /out/smoke.log -w start
[[ $("$prefix/bin/psql" -h /work -d postgres -Atc 'SELECT value FROM smoke WHERE id = 1') == ok ]]
"$prefix/bin/pg_ctl" -D "$pgdata" -m fast -w stop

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
   architecture: "amd64", runtime_packages: $packages, pg_config: $configure}
   + (if $patch_sha256 == "" then {} else {eviction_trace_patch_sha256: $patch_sha256} end)
   + (if $force_undo_patch_sha256 == "" then {} else {force_undo_eviction_patch_sha256: $force_undo_patch_sha256} end)
' >"$prefix/build-info.json"
cp "$prefix/build-info.json" /out/build-info.json

# Deterministic archive metadata; byte-for-byte compiler reproducibility is not claimed.
tar --sort=name --mtime=@0 --owner=0 --group=0 --numeric-owner -C "$prefix" -cf - . | gzip -n >/out/pgsql.tar.gz
(cd /out && sha256sum pgsql.tar.gz build-info.json ldd.txt smoke.log >SHA256SUMS)
