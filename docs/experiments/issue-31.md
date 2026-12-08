# LazyFS recovery with and without forced eviction

Both runs used n1, OrioleDB `append` at read committed, four workload workers,
and a target rate of 20 requests/s. The fault phase was 30 seconds, followed
by the usual 10 seconds of workload recovery. Both runs held a snapshot and
used the stock kill nemesis with randomized spacing (`--nemesis-interval 5`),
LazyFS, and `--lose-unfsynced-writes`. The only CLI difference was
`--force-eviction main,undo` in the second run.

Both runs used the same archive (SHA-256
`e0f52eedccc34b30c44c5fbae6e17d7eadc58a96721075520aa4cfecd6235b3d`).
Build once with `mise run build -- --force-undo-eviction` and use that archive
for both runs. For the baseline, invoke `lein run test` with the lab environment
from `scripts/test.py` rather than letting `mise run test:run` select a default
build. Neither run enabled eviction tracing.

| Forced eviction | Local run store | Plot |
| --- | --- | --- |
| Off | [11:08:35](../../jepsen/store/orioledb-append-read-committed/2026-12-08T11%3A08%3A35.892210872%2B04%3A00/) | [rate.png](../../jepsen/store/orioledb-append-read-committed/2026-12-08T11%3A08%3A35.892210872%2B04%3A00/rate.png) |
| `main,undo` | [11:09:33](../../jepsen/store/orioledb-append-read-committed/2026-12-08T11%3A09%3A33.539594621%2B04%3A00/) | [rate.png](../../jepsen/store/orioledb-append-read-committed/2026-12-08T11%3A09%3A33.539594621%2B04%3A00/rate.png) |

The stores are local to the lab worktree and are not tracked by Git.

## Throughput and snapshot recovery

The table counts only `:ok :txn` completions in `[kill − 2 s, kill)` and
`[kill, kill + 2 s)`, divided by two. The PNGs still use Jepsen's 10-second
completion buckets and show all completion types. The black lines mark Jepsen
`kill` invocations, not signal dispatch. `Ready` is the nemesis `start`
completion reporting `:ready`. Count a snapshot as reacquired only when
`:ensure-snapshot` returned `:acquired` after `Ready` and before the next kill.

| Forced eviction | Kill (s) | Ready (s) | Successful txn/s before → after | Snapshot after restart |
| --- | ---: | ---: | ---: | --- |
| Off | 2.076 | 3.759 | 21.5 → 8.0 | Reacquired at 3.771 s |
| Off | 7.832 | 16.269 | 14.5 → 0.0 | Attempt failed; next kill followed 0.872 s later |
| Off | 17.141 | 31.312 | 0.0 → 0.0 | Not observed; `Ready` was after the snapshot worker's 30 s cutoff |
| `main,undo` | 2.077 | 3.735 | 20.0 → 7.0 | Reacquired at 3.743 s |
| `main,undo` | 16.177 | 22.041 | 23.5 → 0.0 | No acquisition; next kill followed less than 1 ms later |
| `main,undo` | 22.041 | 23.610 | 0.0 → 0.0 | Attempts failed through the snapshot worker's cutoff |

The first kill reduced successful throughput in both runs by about 13 txn/s
in the two-second windows. Both recovered the snapshot after the first restart;
neither recorded a reacquisition after the second or third. The full runs
logged 114 successful transactions with eviction off and 293 with it on.
The second kill came more than eight seconds later in the enabled run, leaving
more time for traffic after the first restart. This pair does not isolate a
throughput effect of forced eviction. Both workload verdicts were valid, and
all three cache clears were confirmed in each run.

The enabled run recorded six SQL attempts per target. Four per target returned
`:no-result`. For the remaining attempts, `main` returned `:completed` twice,
`row` returned `transferred` twice, and `page` returned `no_eligible_range`
twice. These are SQL observations. They do not establish eviction windows,
overlap with SIGKILL, or persistence. An initial pair was excluded because a
scheduler bug caused the enabled run to record zero eviction invocations.
