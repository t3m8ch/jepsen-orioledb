#!/usr/bin/env bash
set -euo pipefail

# Shared by the build smoke test (pg_ctl -p) and the VM's systemd unit.
bin=${0%/*}
logs=${LAB_DIAGNOSTICS_DIR:-/var/log/jepsen/instrumentation}
case "${0##*/}" in
  postgres-sanitize)
    export UBSAN_OPTIONS="log_path=$logs/ubsan.log"
    export ASAN_OPTIONS="verify_asan_link_order=0:detect_stack_use_after_return=0:detect_leaks=0:abort_on_error=1:disable_coredump=0:strict_string_checks=1:check_initialization_order=1:strict_init_order=1:detect_odr_violation=0:log_path=$logs/asan.log:max_uar_stack_size_log=25"
    exec "$bin/postgres" "$@"
    ;;
  postgres-valgrind)
    # The upstream coverage build embeds /work paths unavailable on the guest.
    export GCOV_PREFIX="$logs/gcov"
    exec valgrind --vgdb=yes --leak-check=no --num-callers=20 \
      --suppressions="$bin/../valgrind.supp" --time-stamp=yes \
      --log-file="$logs/pid-%p.log" --trace-children=yes \
      --trace-children-skip='*/initdb' "$bin/postgres" "$@"
    ;;
  *) exit 2 ;;
esac
