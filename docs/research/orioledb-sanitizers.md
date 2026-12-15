# Sanitizers and Valgrind in OrioleDB v1.10.3

Upstream CI has two diagnostic modes. `sanitize` builds the OrioleDB shared
library with AddressSanitizer (ASan) and UndefinedBehaviorSanitizer (UBSan).
`valgrind_1` and `valgrind_2` split the test suite across two jobs with the same
Valgrind Memcheck settings. Both modes disable leak checks.
(`ci/build.sh:11–24,53–65`, `ci/check.sh:27–63`, `Makefile:421–430`.)

Upstream paths refer to [OrioleDB v1.10.3](https://github.com/orioledb/orioledb/tree/12a651419902e3dd8ce6f56c405209adfff9161e)
in `../orioledb-1-10-3`. Paths marked **PG** refer to
[PostgreSQL patches17_23](https://github.com/orioledb/postgres/tree/48a9a8ff96b01ad2db32b2782e2a4f0cff78097c).
These match the lab pins in [mise.toml](../../mise.toml#L17-L22).

## CI matrix

The regular `check` workflow includes all three jobs. The full matrix uses
amd64 and arm64 on Ubuntu 24.04, GCC or Clang 18, and PostgreSQL 16
(`patches16_50`), 17 (`patches17_23`) or 18 (`patches18_4`). The event and
manual filters can narrow the matrix. GCC and the Valgrind package have no
explicit version pin. The check step budgets 40 minutes for `sanitize` and
150 minutes per Valgrind job per repetition, capped at 350 minutes.
(`.github/workflows/check.yml:3–15,67–70,103–133,149–200,214–260`,
`.pgtags:1–3`, `ci/prerequisites.sh:31–50`, `ci/build.sh:5–9`.)

Both modes configure PostgreSQL with `--enable-debug --enable-cassert
--enable-tap-tests --with-icu` and build OrioleDB with `USE_PGXS=1 IS_DEV=1`.
(`ci/build.sh:15–40,51–65`.)

## ASan and UBSan

[ASan](https://clang.llvm.org/docs/AddressSanitizer.html) catches invalid
memory accesses such as out-of-bounds reads and use after free.
[UBSan](https://clang.llvm.org/docs/UndefinedBehaviorSanitizer.html) checks
selected kinds of undefined behavior such as invalid shifts.

The sanitizer flags apply only to the extension. PostgreSQL itself is built
first without them. The extension explicitly checks alignment, disables the
`nonnull-attribute` check and disables sanitizer recovery. CI passes these
variables to the initial extension build and omits them from the separate
`make install` invocation (`ci/build.sh:32–40,53–65`).

```sh
CFLAGS_SL="$(pg_config --cflags_sl) -Werror -fno-omit-frame-pointer -fsanitize=alignment -fsanitize=address -fsanitize=undefined -fno-sanitize-recover=all -fno-sanitize=nonnull-attribute -fstack-protector"
LDFLAGS_SL="-lubsan -fsanitize=address -fsanitize=undefined -lasan"
```

CI runs `installcheck` with the following environment, shown with line breaks
normalized. It sets `FAKE_STACK=1` for Clang and `0` for GCC because of the
runtime cost. `$PWD` is the extension source directory. Any `asan.log.*` or
`ubsan.log.*` file causes the output check to fail.
(`ci/check.sh:27,38–63`, `ci/check_output.sh:158–170`.)

```sh
UBSAN_OPTIONS="log_path=$PWD/ubsan.log"
ASAN_OPTIONS="verify_asan_link_order=0:detect_stack_use_after_return=$FAKE_STACK:\
detect_leaks=0:abort_on_error=1:disable_coredump=0:strict_string_checks=1:\
check_initialization_order=1:strict_init_order=1:detect_odr_violation=0:\
log_path=$PWD/asan.log:max_uar_stack_size_log=25:"
```

OrioleDB unpoisons some stack slots shared with uninstrumented PostgreSQL
after error unwinding. Clang also skips address instrumentation for
`o_btree_iterator_fetch`. The separate Antithesis image uses
`-fsanitize-coverage=trace-pc-guard` for coverage callbacks.
(`src/indexam/handler.c:549–559`, `src/btree/iterator.c:1378–1385`,
`test/antithesis/orioledb/Dockerfile:190–195,215–231`.)

## Valgrind Memcheck

CI enables `#define USE_VALGRIND` in PostgreSQL's `src/include/pg_config_manual.h`
before building the server. This activates memory context and buffer checks.
Without it the client requests compile to no-ops and PostgreSQL warns of
false positives. OrioleDB uses these requests, for example, to check page
contents before compression. CI also adds `-Werror -coverage
-fprofile-update=atomic -flto` to the extension's `pg_config --cflags_sl`.
(`ci/build.sh:11–13,58–59`, **PG** `src/include/pg_config_manual.h:250–290`,
**PG** `src/include/utils/memdebug.h:20–32`, `src/utils/compress.c:41–63`.)

At test time `make VALGRIND=1` wraps the test commands and follows their
children except `initdb`. The environment variable `USE_VALGRIND=1` also lets
tests adjust timeouts or skip cases. The wrapper uses OrioleDB's own
`valgrind.supp` and writes one log per PID. Here `$PWD` represents Make's
`$(CURDIR)` and `"$@"` stands for the test command and its arguments
(`Makefile:338–356,421–430`, `valgrind.supp:13–24,320–329`,
`test/t/merge_test.py:24–29`, `test/t/evict_seq_scan_race_test.py:14–25`).

```sh
USE_VALGRIND=1 PGCTLTIMEOUT=3000 PG_TEST_TIMEOUT_DEFAULT=500 \
  valgrind --vgdb=yes --leak-check=no --num-callers=20 \
  --suppressions="$PWD/valgrind.supp" --time-stamp=yes \
  --log-file="$PWD/pid-%p.log" --trace-children=yes \
  --trace-children-skip='*/initdb' "$@"
```

`valgrind_1` runs regression, isolation and testgres part 1. `valgrind_2`
runs testgres part 2. Only the full `installcheck` used by `sanitize` also
includes part 3 (`ci/check.sh:27–63`, `Makefile:364–369,460–466`).

CI scans `pid-*.log` for a matching `Command: [^ ]*/postgres` and either
`Process terminating` or a nonzero `ERROR SUMMARY`. It fails on those logs
except when both `__spawni_child` and `ERROR SUMMARY: 0 errors` appear.
CI uses Valgrind's backtraces and skips core analysis for these jobs.
(`ci/check_output.sh:80–111`.)

## What Memcheck adds

PostgreSQL can put a small allocation back on an internal free list while
keeping the underlying block allocated. ASan can miss stale accesses within
that block. With `USE_VALGRIND`, `pfree` tells Memcheck that the allocation
has been freed (**PG** `src/backend/utils/mmgr/aset.c:1062–1164`,
`src/backend/utils/mmgr/mcxt.c:1552–1565`).

[Memcheck](https://valgrind.org/docs/manual/mc-manual.html#mc-manual.uninitvals)
also detects branches on uninitialized data. Upstream leaves origin
tracking off (`Makefile:421–427`).

## Jepsen integration

See the [run instructions](../../README.md#check-memory-access-and-undefined-behavior).
The [build](../../build/build-orioledb.sh) uses the GCC profile with
`-Wall -Werror`, including `-Wmaybe-uninitialized`, and omits upstream's
`-coverage -fprofile-update=atomic` flags in Valgrind mode because the lab
does not collect code coverage. The
[server wrapper](../../build/instrumented-postgres.sh) supplies the same
runtime options for the build smoke test and every VM start.

**Read the actual Memcheck diagnostics even when the summary is missing.**
Jepsen 0.3.15 normally calls `db/kill!` before downloading logs
(`jepsen/core.clj:104–124` in the [pinned dependency](../../jepsen/project.clj#L3-L5)).
The adapter uses [cgroup.kill](../../jepsen/resources/kill-postgres-cgroup.sh#L30-L44)
even for this final stop. A run with `--nemesis none` can therefore end with
truncated logs. The [checker](../../jepsen/src/jepsen/orioledb/checker.clj)
scans the combined log for the first report.

## Local checks

- GCC 12.2 on Debian 12 reported that `lockNo` might be used uninitialized
  in `src/tableam/descr.c:386` with UBSan enabled. GCC 14.2 on Debian 13
  compiled the same preprocessed file with the same sanitizer flags and
  no warning exemption. The [upstream job](https://github.com/orioledb/orioledb/actions/runs/42602618141/job/129110601426)
  used GCC 13.3 on Ubuntu 24.04.

- Built the unmodified extension with the flags above using GCC 13.2.1,
  GNU Make 4.4 and PGXS from the lab's cached PostgreSQL 17 artifact.
  A separate `make USE_PGXS=1 IS_DEV=1 install` into a temporary
  `DESTDIR` preserved the shared library byte for byte. `readelf -d`
  showed `libasan.so.8` and `libubsan.so.1` in the installed library.
- Ran a small C program that branches on an uninitialized heap value under
  Valgrind 3.24.0 with the upstream options and suppressions. Sending
  `SIGKILL` after the report left the diagnostic and stack frame in the log
  without `ERROR SUMMARY` or `Process terminating`.
