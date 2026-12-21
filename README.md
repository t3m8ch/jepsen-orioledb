# OrioleDB + Jepsen: Local Testbed

Five Debian 13 VMs running under libvirt/KVM, PostgreSQL 17 + OrioleDB built in
rootless Podman, and Jepsen running on the controlling Linux host. Jepsen currently uses
**only n1**. There is no replication, failover, or topology selection.
PostgreSQL runs directly in the VM, without a container.

## Host Requirements

The initial version targets Linux x86_64. You need:

- KVM with access to `/dev/kvm`, libvirt with a `qemu:///system` connection, QEMU,
  libvirt network support (usually dnsmasq), and `virsh`;
- rootless Podman with configured subuid/subgid;
- Git with `git subtree`, an OpenSSH client, Bash, Python 3, `bsdtar`, `curl`, `unzip`, and `gnuplot`;
- a C compiler, `make`, `pkg-config`, and libvirt headers for building the
  `vagrant-libvirt` plugin (the `libvirt-dev` / `libvirt-devel` package);
- mise 2026.11.0 or newer. The JDK, jq, Leiningen, Ruby, and Vagrant versions
  are pinned in `mise.toml`. Vagrant is installed as a Ruby gem through mise;
- approximately 8 GiB of RAM for the five VMs plus memory for the controlling JVM,
  and free disk space for the VMs and builds. The build uses up to four make jobs.

System services and KVM/libvirt permissions are configured using the distribution's tools.
Project tasks do not change system service settings or install system packages.
`vagrant-libvirt` manages the storage pool. If the `default` pool does not exist, the provider
creates it in `/var/lib/libvirt/images/vagrant`; this path is set in the `Vagrantfile`.
`vm:destroy` deletes the VMs but retains the pool and base box disk for the next run.
`vm:halt` shuts down all five VMs to free RAM while keeping their disks and data.
Start them again with `vm:up`.
The `192.168.77.0/24` network must be available on the host. Each VM has a separate libvirt
management interface and an isolated test network; synced folders are disabled.

## Shared Local Lab

All Debian 13 checkouts and Git worktrees for the same user share **one set of five VMs**.
Mise tasks use `${XDG_STATE_HOME:-$HOME/.local/state}/jepsen-orioledb/` for:

- `debian-13/vagrant/`: Vagrant machine identities and SSH keys;
- `debian-13/baseline.json`: identities of the VMs in the saved baseline;
- `lab.lock`: an exclusive lock held for the full command, including the entire Jepsen test.

These are local runtime files, never committed to Git. VM disks remain in the system
libvirt storage pool. Build exports and test results stay in the invoking checkout.
Use the same `XDG_STATE_HOME` in all agent sessions; changing it selects separate state.

When switching from Debian 12, halt the old VMs from a Debian 12 checkout
first. Both labs use the same test IPs. Run `mise run vm:up -- n1` from this
checkout to provision a new Debian 13 node. The old domains, disks, SSH keys
and baseline stay separate. Create a new baseline after provisioning all
five Debian 13 VMs if you use `vm:reset`.

VM operations (including status, except `vm:ssh`), builds, cache verification/pruning,
and tests wait for this shared lock. `lab:run` holds it continuously from the build
through VM startup and the smoke test. This prevents other lab tasks from stopping
or provisioning the VMs or starting a competing test, and protects the shared Podman
build tag. SSH sessions remain available for debugging during a test.

Update every worktree to this task implementation before running agents concurrently:
older tasks still use checkout-local locks. Use the mise tasks for lab operations;
raw `vagrant` commands and direct script invocation bypass the shared wrapper.
Do not delete the shared state or lock file while commands are running.

## First Run

From the repository root:

```sh
mise trust
mise install
mise run vm:plugins
mise doctor project
mise run lab:run
```

Host checks are declared in `[doctor.checks.*]` in `mise.toml`.
`mise run doctor` remains an alias for `mise doctor project`.

`lab:run` sequentially starts and provisions **all five VMs**, obtains/builds the
binary artifact, and runs a short `append` test on n1 without faults.
The default isolation level is `read-committed`, with the expected consistency model of the same name:
OrioleDB does not yet support `serializable`.
Results remain in `jepsen/store/`. The VMs are kept after the test, and the database is cleaned up.
A consistency model violation causes Jepsen to exit with a nonzero status.

The steps can also be run separately:

```sh
mise run build
mise run vm:up
mise run vm:provision
mise run vm:status
mise run test:smoke
mise run test:run -- --time-limit 120 --concurrency 16 --rate 50 --nemesis kill,pause
mise run vm:halt
mise run vm:destroy
```

### Start selected VMs

Pass one or more names from `n1` through `n5` after `--`:

```sh
mise run vm:up -- n1      # Start only n1
mise run vm:up -- n1 n3   # Start only n1 and n3
mise run vm:up            # Start all five VMs
```

When you pass names, the other VMs keep their current state. Use
`mise run vm:status` to see the state of all five VMs.

### Change the RAM of a VM

Each VM defaults to 1536 MiB. Set `LAB_N1_MEMORY_MIB` through
`LAB_N5_MEMORY_MIB` to override individual VMs. Each value must be a positive
whole number in MiB, with no unit suffix.

For an existing VM, shut it down first if it's running. Then start only that
VM with the override:

```sh
mise run vm:halt -- n1  # Skip if n1 is already shut off.
LAB_N1_MEMORY_MIB=3072 mise run vm:up -- n1 --no-provision
```

This keeps n1's disk and leaves the other VMs alone. `vm:up` does not restart a
running VM or change its RAM. For a new VM, omit `--no-provision` so it gets
provisioned on first boot.

Check the libvirt allocation and what the guest sees:

```sh
LC_ALL=C virsh -c qemu:///system dominfo jepsen-orioledb-d13-n1 | grep 'Max memory'
mise exec -- python3 scripts/lab.py --no-lock vagrant ssh n1 -c 'grep ^MemTotal: /proc/meminfo'
```

For 3072 MiB, libvirt should report 3145728 KiB. The guest's `MemTotal` is
usually lower because some memory is reserved. Pass the override on each boot
that should use it, or export it in your shell. To return to 1536 MiB, unset
it and shut down and start the VM again.

### Open a VM shell

Select any VM from `n1` through `n5`:

```sh
mise run vm:ssh -- n3
```

The task uses Vagrant's connection settings and generated SSH key. Missing or invalid
names show usage; unavailable VMs report their state and suggest `mise run vm:up`.
It uses the shared runtime state without taking the lab lock, so you can open a shell
while tests run. Other lab tasks can proceed while the shell is open; `vm:halt`,
`vm:reset`, or `vm:destroy` can interrupt the session. Commands you run in the shell
can affect a running test.

### Open the local database

Inside a provisioned VM shell, run:

```sh
lab-psql
```

This opens the lab build's psql client on `127.0.0.1:5432`, using database
`postgres` and user `postgres`, for either PostgreSQL or OrioleDB. Extra psql
arguments are supported, for example `lab-psql -c 'SELECT version();'`.
The local test database must already be running on that VM. Jepsen currently
starts it only on n1 during a test and removes it (including the client) at
teardown; provisioning alone does not start a database. The command reports
missing clients and unavailable databases with guidance.

The host test holds the lab lock, so open a separate SSH session using Vagrant's
connection settings before starting it; `vm:ssh` waits for the test to finish.
For VMs provisioned before this command was added, run `mise run vm:provision`.

### Restore VMs without recreating them

After `vm:up` / `vm:provision`, and **before running Jepsen**, save a clean baseline:

```sh
mise run vm:snapshot
# Run tests, then discard all changes inside the five VMs:
mise run vm:reset
```

Both commands hold the shared lab lock throughout. `vm:snapshot` shuts down all
five VMs, creates internal qcow2 snapshots named `jepsen-baseline` through libvirt,
and starts the VMs again without provisioning. The baseline saves the disks and
libvirt domain settings (including the configured RAM), but not the contents of
RAM. The disks include Vagrant's already-installed SSH key.

`vm:reset` checks all five snapshots and VM identities before changing anything,
forcibly powers off the VMs (including unresponsive guests), restores the snapshots,
and starts all five without provisioning. **All guest changes since the baseline
are lost**, including test data and guest logs. Host build caches and `jepsen/store/`
are retained. Reset can be repeated; it never creates a missing baseline implicitly.

Libvirt restores the saved RAM setting with the domain, then Vagrant applies the
current per-VM configuration when it boots. Pass the override to the reset itself
so the VM boots with it; without an override it boots with 1536 MiB, even if the
baseline was captured with a different allocation:

```sh
LAB_N1_MEMORY_MIB=3072 mise run vm:reset
```

If you already reset without the override, shut down and start just that VM as
shown in [Change the RAM of a VM](#change-the-ram-of-a-vm). No new baseline is needed.

After changing provisioning, prepare clean VMs and explicitly refresh the baseline:

```sh
mise run vm:provision
mise run vm:snapshot -- --replace
```

Provisioning does not remove old test files: after a test, reset to the old baseline
before provisioning, or recreate the VMs if no clean baseline exists. Snapshots
capture the current disk contents; saving one does not itself clean the guests.

Baseline identities are recorded in `baseline.json` alongside the shared Vagrant
state. A destroyed/recreated VM invalidates that record. An interrupted capture
leaves no usable complete baseline; retry with `--replace`. Capture and restore
are sequential across VMs, not a transaction across all five. On failure, some
VMs may remain stopped or already restored; correct the error and retry. Commands
use the configured `qemu:///system` connection; no extra snapshot plugin is needed.

Select the storage engine with `--engine postgres` or `--engine orioledb`:

```sh
mise run test:run -- --engine postgres --workload append --time-limit 30 --nemesis none
mise run test:run -- --engine orioledb --workload append --time-limit 30 --nemesis none
```

The default is `orioledb`, including `test:smoke`. Both modes use the same cached
PostgreSQL build (with OrioleDB patches); `postgres` runs without preloading or
creating the OrioleDB extension and uses standard `heap` tables. All workloads,
isolation options, and faults work with either engine. The selected engine is
saved as `:engine` in the test metadata and prefixes the test name in `jepsen/store/`.

### Check memory access and undefined behavior

`--instrumentation` defaults to `none`. Select one mode per run.

```sh
mise run test:run -- --instrumentation sanitize --time-limit 30 --concurrency 4 --rate 10
mise run test:run -- --instrumentation valgrind --time-limit 30 --concurrency 2 --rate 5
```

- `sanitize` builds the OrioleDB extension with ASan and UBSan. It requires
  `--engine orioledb`, the default engine.
- `valgrind` enables PostgreSQL's memory context annotations and runs the
  server under Memcheck with OrioleDB's suppressions. Both engines work.
  Allow for higher RAM usage and lower throughput. SQL readiness gets 300
  seconds and the final recovery window with faults gets 60 seconds.
  JDBC timeouts, concurrency and request rate stay unchanged.

Both modes use the [upstream settings](docs/research/orioledb-sanitizers.md)
with leak detection off. VM provisioning installs the required packages.

The build smoke test and every VM restart use the selected mode.
Check `build-info.json` for the mode and package versions. Jepsen collects
the per-process reports in the node's `instrumentation.log`. An empty log
is normal with sanitizers. The `:instrumentation` checker reports the first
finding even if the workload passes. It scans Memcheck messages because
`SIGKILL` can prevent the final error summary from being written.

### Run on LazyFS

On an already provisioned `n1`, run the optional LazyFS provisioner once (or
again after restoring a VM baseline that did not include LazyFS):

```sh
mise exec -- python3 scripts/lab.py vagrant provision n1 --provision-with lazyfs
```

Then run an append smoke test with `PGDATA` on LazyFS, including `pg_wal`:

```sh
mise run test:run -- --engine postgres --workload append --time-limit 30 --nemesis none --lazyfs
```

`--lazyfs` also works with `--engine orioledb`. It only changes where PostgreSQL
stores data; by itself, it does not inject cache loss or change the existing nemeses.
Jepsen collects `lazyfs.log` and unmounts `PGDATA` during teardown.

To discard unsynced writes after each PostgreSQL `SIGKILL`, add
`--lose-unfsynced-writes` to a run that also enables `--lazyfs` and the `kill`
nemesis:

```sh
mise run test:run -- --engine postgres --workload append --time-limit 30 \
  --lazyfs --nemesis kill --lose-unfsynced-writes
```

LazyFS runs outside the PostgreSQL cgroup. Jepsen requests a cache drop only
once that cgroup is empty, then waits for LazyFS to acknowledge the request
before allowing PostgreSQL to restart. If either step cannot be confirmed, Jepsen
blocks the restart. The fault checker requires at least one confirmed cache drop
and rejects any unconfirmed attempt. This confirms fault injection, not
transaction durability.

Set OrioleDB buffer sizes before server startup with `--main-buffers` and
`--undo-buffers`. Each accepts a positive integer followed by `kB`, `MB`, `GB`, or
`TB`. Omitted options leave the server defaults in place. Both options are ignored
when using `--engine postgres`; they do not change PostgreSQL `shared_buffers`.

```sh
mise run test:run -- --main-buffers 8MB --undo-buffers 32MB --key-count 1000 --time-limit 600
```

The selected build enforces its own minimum buffer sizes, which can depend on
the configured number of server processes. PostgreSQL rejects sizes below those
limits at startup. Small buffers and a large key count alone do not establish
that page eviction occurred; verify eviction when interpreting the run.

Arguments after `--` are passed to Jepsen. Upstream SQL workloads are available,
for example `--workload append`, `rw`, `internal`, `internal-sim`, and `default-value`.
The isolation level and expected model are set using the standard `--isolation` and
`--expected-consistency-model` options. With `--isolation repeatable-read`, the
expected model defaults to `snapshot-isolation` unless set explicitly. Available faults are `kill` and `pause`.
Use a comma-separated list to combine them, or `none` to run without faults. After injecting faults, the generator clears them and resumes the workload
to verify recovery. The guest needs systemd and cgroup v2 with `cgroup.kill`.
Jepsen runs PostgreSQL in a transient service without automatic restart and waits
for `SELECT 1` before reporting it ready. `kill` sends SIGKILL to the test
PostgreSQL cgroup, including its backends. It does not simulate VM power loss or
clear the LazyFS cache unless `--lose-unfsynced-writes` is set.

With the `append` workload, `--hold-snapshot` holds a read-only,
repeatable-read transaction on `txn0`. Combine it with `--nemesis kill` to
exercise snapshot recovery after a restart. A separate worker checks it at startup,
after PostgreSQL reports ready, and every two seconds. A check keeps a live
snapshot in place and retries acquisition if the session was lost. Look for
`:ensure-snapshot` with `:acquired`, `:retained`, or `:failed` in the history;
the run reports snapshot coverage as unknown if it never acquired one.

The `--node` / `--nodes` options do not switch nodes: only n1 from Vagrant is used.
SSH access is taken from `vagrant ssh-config n1`, including the Vagrant-generated
key. JDBC connects to `192.168.77.11`.

```sh
mise exec -- lein -h  # Show the tool version and help
cd jepsen
mise exec -- lein run test --help
```

To view the results, run `lein run serve` from `jepsen/`.

## Project Layout

- `mise.toml`: tool versions, pinned build inputs, and tasks.
- `infra/Vagrantfile`: five VMs, each with 2 vCPUs and 1536 MiB of RAM by default;
  the Debian box version and SHA256, networks, and provisioner invocation.
- `infra/provision.sh`: one script for all VMs, safe to run repeatedly. It installs runtime packages,
  process-management tools, users, and sudo. It also installs GCC,
  `wget`, and `ntpdate`, which are required by the standard upstream nemesis setup. It does not install PostgreSQL.
- `build/Containerfile`: the Debian build stage and a final stage containing only artifacts.
- `build/build-postgres.sh`: compile and install PostgreSQL and contrib inside the container.
- `build/build-orioledb.sh`: build OrioleDB, run the smoke test, and package the installation inside the container.
- `scripts/build.sh` and `scripts/plugins.sh`: build invocation and plugin installation.
- `scripts/test.py`: runs Jepsen and parses the Vagrant SSH configuration using
  the Python standard library. Mise tasks invoke it through `scripts/lab.py`, which owns shared state and locking.
- `jepsen/project.clj`: a single Leiningen project. `:source-paths` directly includes
  both subtrees. Nested `project.clj` files are not read automatically. When updating
  upstream, compare its external dependencies with our `project.clj`.
- `jepsen/src/jepsen/orioledb/`: the CLI and DB adapter.
- `jepsen/resources/`: PostgreSQL configuration files.

Generated files are not committed: `.cache/`, `infra/.vagrant/`, `jepsen/target/`,
and `jepsen/store/`, plus the shared runtime state described above.

## Reproducibility and Build

`mise.toml` pins the OrioleDB and patched PostgreSQL revisions, the Debian OCI image
by digest, the APT snapshot, package sets, and compilation parameters. The Debian release,
architecture, and snapshot are identical for the builder and VMs. The Vagrant box version
is pinned in the `Vagrantfile`. Floating branches are not used in normal builds.

Set `LAB_ORIOLEDB_REF` to a tag name or a full commit SHA. Copy the value of the
`17` entry from that revision's `.pgtags` into `LAB_POSTGRES_REF` exactly as written.
For example, OrioleDB 1.10.3 uses the following pair.

```toml
LAB_ORIOLEDB_REF = "v1.10.3"
LAB_POSTGRES_REF = "patches17_23"
```

The builder checks that the PostgreSQL ref matches `.pgtags`. When given a tag,
it keeps that tag locally so PostgreSQL's `configure` can identify the patchset.
When given a full SHA, it fetches only the commit, even if that commit also has
a release tag. OrioleDB checks the patchset again during compilation.

The builder runs as an unprivileged user. The PostgreSQL stage compiles and
installs PostgreSQL and contrib into `/opt/jepsen/pgsql`. The OrioleDB stage
reuses that installation and builds the extension with its `pg_config`. The smoke test creates a cluster with locale C,
loads the extension, creates an OrioleDB table, and verifies the data after a restart. The source-build
container runs without network access (`RUN --network=none`). Sources and packages are downloaded
by the preceding Containerfile steps. Download retries handle transient Debian Snapshot errors.

The final `FROM scratch` stage contains only `pgsql.tar.gz`, `build-info.json`,
`SHA256SUMS`, `ldd.txt`, and `smoke.log`. `podman build --output type=local,dest=...`
exports these files to the host. After successful checksum verification, the result
replaces `.cache/artifacts/current/`. The full build log is stored in `.cache/build.log`.
`build-info.json` is also included in the installation archive. It records the requested
`postgres_ref` and `orioledb_ref`, the checked-out commit IDs in `postgres_sha` and
`orioledb_sha`, build parameters, and exact runtime package versions. Traced builds also record
`eviction_trace_patch_sha256`, the SHA-256 of the eviction-trace and undo-buffer-stats
patch bytes concatenated in application order. Opt-in forced undo builds also record
`force_undo_eviction_patch_sha256` for their additional patch.

This provides reproducibility of inputs and experimental conditions. Bit-for-bit identity
of compilation results and the Jepsen concurrent schedule is not guaranteed.

## Binary Cache

Podman manages the cache. Compilation runs in `RUN`, so a repeated
`mise run build` uses the existing layers. Changing source refs, build args,
the Containerfile, or a container build script causes the affected steps to run again.
Podman can reuse the cached checkout if an upstream tag moves without changing its name.
Use `mise run cache:inspect` to check the exact commits in the export. The current result is tagged
`localhost/jepsen-orioledb:build`.

Before each test, the project builds and exports using the current parameters:
Podman uses the cache, and Jepsen receives binaries matching the configuration.
Exported file checksums are verified before installation in the VM.

```sh
mise run cache:list
mise run cache:inspect
mise run cache:verify
mise run cache:prune
```

`list` shows the testbed images, `inspect` shows details of the latest export, and
`verify` checks its checksums. `prune` invokes standard Podman cleanup
filtered by the testbed label and asks for confirmation. Untagged images are removed;
this may remove cache layers and trigger a full recompilation. Images from other
projects are not affected.

A particular build can be preserved with an additional tag, for example:

```sh
podman tag localhost/jepsen-orioledb:build localhost/jepsen-orioledb:experiment-1
```

After the next build, the `experiment-1` tag will continue to point to the saved
artifacts. Delete a specific saved build using the standard
`podman image rm localhost/jepsen-orioledb:experiment-1` command.

Mise tasks use `scripts/lab.py` to acquire the shared lab lock described above:
builds, tests, VM operations, and cache changes run sequentially. The wrapper holds
the lock until the command exits. `vm:ssh` passes `--no-lock` to reuse the shared
Vagrant state while allowing concurrent operations. Run operations through `mise run`.
Independent concurrent testbeds require a separate
host because the VM names and subnet are fixed here.

The old `.cache/sources/` and `.cache/artifacts/<old-hash>/` directories from the previous
implementation are no longer used and are not deleted automatically. A failed
build retains `.cache/build.log` and does not replace the previous successful export.

## Database Lifecycle and Results

Provisioning prepares Debian. The Jepsen DB adapter:

1. Checks the Debian release, architecture, and exact runtime versions against the build.
2. Uploads the archive and verifies its SHA256 on the node.
3. Installs the binaries and creates a fresh PGDATA using `initdb --locale=C`.
4. Configures the selected engine: OrioleDB preloading, extension, and default access method,
   or no preloading/extension and the `heap` default for PostgreSQL. Creating a table
   without `USING` verifies and logs the actual access method in both modes.
5. Implements `Kill` and `Pause` for the nemesis.
6. Provides logs, configuration files, and `build-info.json` through `jepsen.db/LogFiles`.
7. Deletes PGDATA and the installation after the standard diagnostic collection.

Jepsen stores the history, parameters, and results in its `store`. The test map
includes the artifact checksum; information about the installed build is copied from the node
through `LogFiles`. There is no custom run manifest.

PostgreSQL trust authentication is used on the trusted, isolated test network;
SSH uses the Vagrant key and sudo. Do not connect these VMs to a public network.

## Subtrees and Upstream

The following repositories were imported in full with `--squash`:

- `https://github.com/jepsen-io/sql`, prefix `vendor/jepsen-sql`, source commit
  `8bc137c722be0c5c4d2a2258d73dd875aa339fe8`;
- `https://github.com/jepsen-io/postgres`, prefix `vendor/jepsen-postgres`, commit
  `60480a0f09313ade150408befc3f58ae1e4ccbad`.

Local changes within the subtrees are committed normally and used directly by the next run,
without `lein install` or JAR publication.
With a clean working tree, update upstream explicitly:

```sh
mise run upstream:sql
mise run upstream:postgres
mise run check
```

Git stores the imported revisions in `git-subtree-*` trailers on the squash commits.
Regular builds and tests do not update the subtrees or modify the test sources.

## Checks Without VMs

```sh
mise run check
```

This checks shell syntax, Jepsen test construction, node/network selection,
and all Clojure namespaces. `cache:verify` checks binary cache integrity.
Full verification requires `mise run lab:run` on a host with KVM/libvirt.

### Clojure complexity reports

On Linux x86-64, run `mise run clj:complexity` to measure cognitive and
cyclomatic complexity. Mise installs the pinned `jolt-metrics` release on the
first run. Each run writes two Markdown reports (`src.md` and `test.md`) to a
new directory under `.cache/complexity/`. The reports cover `jepsen/src` and `jepsen/test`
separately and exclude `vendor/` and Git history. This task is not a CI check.

### Page-pool occupancy

Opt in to periodic OrioleDB snapshots and automatic PNG plots:

```sh
mise run test:run -- --engine orioledb --workload append --time-limit 60 --page-stats-interval 1
```

`--page-stats-interval SECONDS` accepts finite positive durations (including
fractions), is saved in test metadata, and is disabled when omitted. It is ignored
with `--engine postgres`. Sampling runs on the database VM independently of
workload operations and correctness checking. Each query has a two-second server
statement timeout and a three-second client deadline (with a one-second forced
termination fallback); a fresh connection is used for each query. The interval is
the delay between completed attempts, so slow or unavailable queries reduce the
sampling frequency.

The node log `page-stats.jsonl` contains UTC timestamps, elapsed seconds, availability,
and every pool and column returned by `orioledb_page_stats()`. Elapsed time uses VM
uptime calibrated to Jepsen's elapsed origin when the collector starts (subject to
the short SSH startup delay); it does not depend on matching host/VM wall clocks.
The collector and its children stop before final log export, and each run starts
with a fresh log. Exported logs live under the node directory in the run store.

The run automatically renders `page-stats-main.png`, `page-stats-free-tree.png`,
and `page-stats-catalog.png` at the store root, with `busy_pages`, `dirty_pages`,
and `all_pages` against elapsed seconds. Failed queries and absent pools are gaps,
never zero occupancy. Empty logs or pools with no measurements produce no plot;
plotting errors are reported under `:page-stats` without changing the workload's
validity verdict. These are occupancy snapshots, not cumulative write or eviction
counters; falling occupancy alone does not establish eviction activity.

Each successful sample in `page-stats.jsonl` also includes a `toast` array for
public OrioleDB tables (`relation`, `relation_bytes` from `pg_relation_size`,
and `table_bytes` from `pg_table_size`). In OrioleDB, `pg_table_size` sums the
primary B-tree and internal `Index toast` leaf pages while excluding secondary
indexes, so `table_bytes − relation_bytes` measures `Index toast` leaf size in
bytes (standard `pg_toast.*` relations remain empty). When at least one table
reports a valid measurement, the run renders `toast-stats.png` at the store root
in KiB against elapsed seconds, plotting `total` plus up to 8 individual tables
(the top 8 by peak `Index toast` size when more tables exist). Unavailable
samples, missing tables, and transient negative differences from independent
size reads leave gaps rather than fabricated zeros.

Use `--trace-evictions` to build OrioleDB with the tracked eviction-trace and
undo-buffer-stats patches and enable DEBUG1 logging from startup. The runner selects the build before launching
Jepsen. This reuses the PostgreSQL build and patches only the pinned OrioleDB
source; no fork is needed. For a build without a test run, use
`mise run build -- --trace-evictions`. Jepsen rejects missing or mismatched patch
metadata before setting up the VM. Tracing defaults to `--page-stats-interval 1`,
respects an explicit interval, and is ignored with `--engine postgres`.

Each B-tree occupancy plot has two separate strips below its page-count axis. Both
show outcomes from the shared-pool clock sweep:

- **Evictions** shows `OWalkPageEvicted` for that pool.
- **Writeback without eviction** shows `OWalkPageWritten` for that pool. It is
  not a count of all page writes or evidence of durable storage.

With tracing enabled, `page-stats.jsonl` also has an `undo` array on each
successful sample. It records the per-type capacity in bytes and the exact
`last_used_location` and `written_location` as decimal strings. Undo, TOAST, and
B-tree data use the same sample timestamp and interval. If the combined query
fails with a SQL error, the collector falls back to B-tree pools plus TOAST, and
then to B-tree pools alone. Plain OrioleDB samples B-tree pools and TOAST sizes.
The patched SQL function is installed when Jepsen creates the
extension in its fresh test cluster; installing new binaries alone into a
pre-existing extension does not add it.

`undo-evictions.png` shows one panel each for row, page, and system undo. Ring
occupancy is `100 × (last_used_location − written_location) / capacity_bytes`,
with integer subtraction before conversion to a percentage. The scale is
0–100%. Missing measurements leave gaps; triangles at the relevant boundary
flag measurements outside the scale, and the panel title reports their range.
The raw positions are still in `page-stats.jsonl`. A negative difference can
result from reading the two positions independently. The percentage describes
the undo ring, not file-buffer occupancy or disk I/O.

Below each panel, stacked bars count undo-ring evictions by reason in each
elapsed second. The trace does not cover every advance of `written_location`,
so occupancy can fall without an eviction bar. Runs without undo occupancy
samples still render one count panel per undo type.

The raw node `postgresql.log` is unchanged. The run-level `evictions.jsonl`
contains one record per parsed `orioledb_trace` line, with UTC timestamp, node,
PID, elapsed seconds, and the event-specific fields. Elapsed time uses each
node's first occupancy sample as its reference and assumes the VM wall clock
does not jump. If a node has no time reference, its records retain their UTC
timestamp and have `elapsed: null`.

Plots count events in elapsed-time buckets `[second, second + 1)`. Each B-tree
pool has separate eviction and writeback counts; each undo bar sums its reason
segments. The figures show bars and a zero baseline only for whole seconds covered by
every node's log and sample window. Incomplete seconds are left blank. The JSONL keeps every parsed event, including duplicates and
events outside that window.

### Schedule forced eviction during a Jepsen run

```bash
mise run test:run -- --time-limit 95 --nemesis kill --nemesis-interval 60 \
  --force-eviction main,undo --eviction-interval 10
```

Omit `--force-eviction` to keep the existing run behavior. Use `main` for
relation-level eviction of public OrioleDB workload tables, `undo` for one
native eviction attempt on each of the row and page rings, or `main,undo` for
both. The runner selects the lab build with `--force-undo-eviction` when
`undo` is selected. None of these actions requests a checkpoint or requires
LazyFS or `--lose-unfsynced-writes`.

Forced eviction leaves the stock Jepsen nemesis schedule unchanged. In a
kill-only run, Jepsen alternates `kill` and `start` with randomized spacing;
`--nemesis-interval` is the mean spacing between operations, not a fixed
kill-to-kill period. Use `--eviction-interval SECONDS` with `--force-eviction`
to set an independent cadence in positive whole seconds. The default is 30
seconds, with attempts scheduled at 30, 60, 90 seconds, and so on, strictly
before `--time-limit`. Setting it to `10` schedules attempts at 10, 20, 30 seconds,
and so on. If the interval is at least the time limit, no slots are scheduled.

Each selected action runs on its own SQL worker without waiting for a kill or
restart. A busy worker cannot delay the nemesis or other actions.

Look for `:force-eviction` in `history.edn`. Each invocation names its target.
Completions report the relations visited or the undo status and byte counts.
A `:no-result` completion includes the SQL state and error; it does not tell
you whether the interrupted SQL did any eviction before losing its connection.
These control operations stay in the history but are excluded from workload
statistics and consistency checking.

### Force undo eviction from SQL

Build with `mise run build -- --force-undo-eviction` and create the OrioleDB
extension in a fresh lab cluster using that build. This flag includes the trace
patches. Neither the default build nor a trace-only build exposes this action,
and workloads do not call it unless forced undo eviction is selected. The
function owner can run it; `PUBLIC` has no execute privilege.

```sql
SELECT * FROM orioledb_force_undo_eviction('row');
SELECT * FROM orioledb_force_undo_eviction('page');
```

Each call makes one opportunistic attempt to run the normal undo eviction path
for the selected ring, without waiting for ring pressure. The wrapper seeds a
small aligned target; the normal path grows it toward 5% of the ring (at most
16 MiB for that growth), subject to the reservation limit. The wrapper rounds
that limit down to preserve alignment. The normal discard path can advance
farther without copying if the undo is no longer needed.

`freed_bytes` counts the advance of the ring's drain frontier, including undo
that is no longer needed. `transferred_bytes` counts only retained undo copied
to `o_buffers`. Neither count measures bytes on durable storage. The action
does not request a checkpoint or fsync.

| Status | Meaning |
| --- | --- |
| `transferred` | Freed ring space and copied retained undo. |
| `discarded` | Freed ring space without copying retained undo. |
| `contended` | The undo write lock was busy; both counts are zero. |
| `no_eligible_range` | No range could be freed at the current frontier; both counts are zero. |

The opt-in build runs a two-session smoke test: one session holds a snapshot
and a sequential scan while the other generates and evicts row and page undo.
It checks that the old snapshot still reads pre-change data and that draining
again with no new undo reports `no_eligible_range`.
