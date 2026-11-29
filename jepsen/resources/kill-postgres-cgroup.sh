#!/bin/bash
set -eu
mode=$1
path=$2

# The caller serializes starts and kills, and the unit has Restart=no.
# Keep the identified directory as our cwd so a reused path cannot redirect
# the write or the events read to a different cgroup.
if ! cd -- "$path" 2>/dev/null; then
    if [[ $mode == optional && ! -e $path ]]; then
        exit 0
    fi
    printf '%s: cannot identify PostgreSQL cgroup\n' "$path" >&2
    exit 1
fi

check_group() {
    if [[ . -ef $path ]]; then
        return
    fi
    if [[ ! -e $path ]]; then
        # The kernel can only remove a cgroup once it has no live processes.
        printf '%s: group empty (identified cgroup removed)\n' "$path"
        exit 0
    fi
    printf '%s: cgroup was replaced\n' "$path" >&2
    exit 1
}

if [[ ! -f cgroup.kill || ! -f cgroup.events ]] || ! printf '1\n' > cgroup.kill; then
    if [[ $mode == optional && ! -e $path ]]; then
        exit 0
    fi
    printf '%s: could not write cgroup.kill or cgroup.events is unavailable\n' "$path" >&2
    exit 1
fi
printf '%s: wrote cgroup.kill\n' "$path"

printf '%s: waiting for cgroup.events populated 0\n' "$path" >&2
while :; do
    check_group
    if events=$(cat cgroup.events); then
        if grep -Fxq 'populated 0' <<<"$events"; then
            printf '%s: group empty (populated 0)\n' "$path"
            exit 0
        fi
        if ! grep -Fxq 'populated 1' <<<"$events"; then
            printf '%s: invalid cgroup.events: %s\n' "$path" "$events" >&2
            exit 1
        fi
    else
        check_group
        exit 1
    fi
    sleep 0.1
done
