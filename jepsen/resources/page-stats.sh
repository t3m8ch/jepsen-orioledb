#!/usr/bin/env bash
# A dedicated process group owns the collector and all timeout/psql/sleep children.
set -u
export LC_ALL=C PGCONNECT_TIMEOUT=2 PGOPTIONS='-c statement_timeout=2000'
interval=$1
initial_elapsed=$2
client=$3
port=$4
log=$5
pools_query="SELECT coalesce(json_agg(s), '[]'::json) FROM orioledb_page_stats() s"
toast_subquery="SELECT coalesce(json_agg(json_build_object(
    'relation', relation, 'relation_bytes', relation_bytes, 'table_bytes', table_bytes)
    ORDER BY relation), '[]'::json)
  FROM (
    SELECT c.relname AS relation,
           pg_relation_size(c.oid) AS relation_bytes,
           pg_table_size(c.oid) AS table_bytes
    FROM pg_class c
    JOIN pg_namespace n ON n.oid = c.relnamespace
    JOIN pg_am a ON a.oid = c.relam
    WHERE n.nspname = 'public' AND c.relkind = 'r' AND a.amname = 'orioledb'
  ) t
  WHERE relation_bytes IS NOT NULL AND table_bytes IS NOT NULL"
toast_query="SELECT json_build_object('pools', ($pools_query), 'toast', ($toast_subquery))"
undo_query=
if [[ ${6:-} == undo ]]; then
  undo_subquery="SELECT coalesce(json_agg(json_build_object(
      'undo_type', undo_type, 'capacity_bytes', capacity_bytes,
      'last_used_location', last_used_location::text, 'written_location', written_location::text)), '[]'::json)
    FROM orioledb_undo_buffer_stats()"
  undo_query="SELECT json_build_object('pools', ($pools_query), 'toast', ($toast_subquery), 'undo', ($undo_subquery))"
fi
sample() {
  timeout --foreground --kill-after=1 3 "$client" -X -q -A -t --no-password \
    --host=127.0.0.1 --port="$port" --username=postgres --dbname=postgres \
    --set=ON_ERROR_STOP=1 --command="$1" 2>/dev/null
}
unreachable_rc() {
  [[ $1 -eq 2 || $1 -eq 124 || $1 -eq 137 ]]
}
emit_object() {
  local data=${1//$'\n'/ }
  [[ $data == \{*\} ]] || return 1
  # Unwrap the SQL JSON object to keep the existing top-level pools field.
  printf '{"timestamp":"%s","elapsed":%s,"available":true,%s}\n' "$timestamp" "$elapsed" "${data:1:-1}" >> "$log"
}
read -r initial_uptime _ < /proc/uptime
trap 'exit 0' TERM INT
while true; do
  read -r uptime _ < /proc/uptime
  elapsed=$(awk -v now="$uptime" -v start="$initial_uptime" -v initial="$initial_elapsed" 'BEGIN {printf "%.6f", initial + now - start}')
  timestamp=$(date -u +%Y-%m-%dT%H:%M:%S.%NZ)
  emitted=0
  rc=0
  if [[ -n $undo_query ]]; then
    if data=$(sample "$undo_query"); then
      emit_object "$data" && emitted=1
    else
      rc=$?
    fi
  fi
  if [[ $emitted -eq 0 ]] && ! unreachable_rc "$rc"; then
    if data=$(sample "$toast_query"); then
      emit_object "$data" && emitted=1
    else
      rc=$?
    fi
  fi
  if [[ $emitted -eq 0 ]] && ! unreachable_rc "$rc"; then
    if pools=$(sample "$pools_query"); then
      pools=${pools//$'\n'/ }
      if [[ $pools == \[*\] ]]; then
        # A missing or failing undo/toast query must not discard usable B-tree data.
        printf '{"timestamp":"%s","elapsed":%s,"available":true,"pools":%s}\n' "$timestamp" "$elapsed" "$pools" >> "$log"
        emitted=1
      fi
    fi
  fi
  if [[ $emitted -eq 0 ]]; then
    printf '{"timestamp":"%s","elapsed":%s,"available":false,"error":"query-failed","pools":[]}\n' "$timestamp" "$elapsed" >> "$log"
  fi
  sleep "$interval" &
  wait $! || exit 0
done
