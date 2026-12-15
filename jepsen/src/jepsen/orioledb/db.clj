(ns jepsen.orioledb.db
  "Install the cached build and manage a disposable cluster on n1."
  (:require [cheshire.core :as json]
            [clj-commons.slingshot :refer [try+]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.tools.logging :refer [info]]
            [jepsen.control :as c]
            [jepsen.control.util :as cu]
            [jepsen.db :as db]
            [jepsen.lazyfs :as lazyfs]
            [jepsen.orioledb.page-stats :as page-stats]
            [jepsen.postgres.client :as pg-client]
            [jepsen.util :as util]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs])
  (:import (java.sql SQLException)))

(def prefix "/opt/jepsen/pgsql")
(def ^:private postgres-unit "jepsen-postgresql.service")
(def ^:private postgres-slice "system.slice")
(def ^:private cgroup-slice (str "/sys/fs/cgroup/" postgres-slice))
(def data-dir "/var/lib/jepsen/pgdata")
(def log-dir "/var/log/jepsen")
(def log-file (str log-dir "/postgresql.log"))
(def build-info-file (str log-dir "/build-info.json"))
(def diagnostics-dir (str log-dir "/instrumentation"))
(def diagnostics-log (str diagnostics-dir ".log"))
(def pg-lazyfs
  (lazyfs/lazyfs {:dir data-dir
                  :user "postgres"
                  :log-file (str log-dir "/lazyfs.log")}))
(def archive "/var/lib/jepsen/pgsql.tar.gz")
(defn binary [name] (str prefix "/bin/" name))

(defn sql! [test statement]
  (with-open [conn (pg-client/open test (:data-host test))]
    (jdbc/execute-one! conn [statement]
                       {:builder-fn rs/as-unqualified-lower-maps})))

(defn check-cgroup! []
  (when-not (= "cgroup2fs" (c/exec :stat :-f :-c "%T" "/sys/fs/cgroup"))
    (throw (ex-info "The guest must use cgroup v2 for PostgreSQL faults" {})))
  (when-not (c/su (cu/exists? (str cgroup-slice "/cgroup.kill")))
    (throw (ex-info "The guest must support cgroup.kill for PostgreSQL faults"
                    {:slice cgroup-slice}))))

(defn- unit-state []
  (c/su (c/exec :systemctl :show "--property=ActiveState" :--value postgres-unit)))

(defn- freeze! [action]
  (when (= "active" (unit-state))
    (c/su (c/exec :systemctl action postgres-unit))))

(defn- stop-unit! []
  (try+ (c/su (c/exec :systemctl :stop postgres-unit))
        (catch [:exit 5] _ nil))) ; Transient unit already collected or never started.

(defn kill-postgres! [mode]
  (let [evidence (c/su
                  (c/exec :timeout "10s" :bash :-c
                          (slurp (io/resource "kill-postgres-cgroup.sh"))
                          "bash" (name mode) (str cgroup-slice "/" postgres-unit)))]
    (when-not (str/blank? evidence)
      (info evidence)
      ;; No processes remain; wait for systemd to finish deactivating the unit.
      (stop-unit!))))

(defn await-sql! [test]
  (util/timeout (if (= :valgrind (:instrumentation test)) 300000 60000)
                (throw (ex-info "PostgreSQL SELECT 1 readiness deadline exceeded" {}))
                (loop []
                  (when-not (try (sql! test "SELECT 1") true
                                 (catch SQLException _ false))
                    (Thread/sleep 1000)
                    (recur)))))

(defn start! [test]
  (if (= "active" (unit-state))
    (c/su (c/exec :systemctl :thaw postgres-unit))
    (do
      ;; Synchronize with systemd's stop processing after an external cgroup.kill.
      (stop-unit!)
      (c/su (c/exec :systemd-run (str "--unit=" postgres-unit) :--collect
                    (str "--slice=" postgres-slice) "--uid=postgres" "--gid=postgres"
                    "--property=Type=exec" "--property=Restart=no"
                    "--property=KillSignal=SIGQUIT" "--property=KillMode=mixed"
                    "--property=TimeoutStopSec=60s"
                    (str "--property=StandardOutput=append:" log-file)
                    "--property=StandardError=inherit"
                    (binary (case (:instrumentation test)
                              :sanitize "postgres-sanitize"
                              :valgrind "postgres-valgrind"
                              "postgres")) :-D data-dir))
      (info "Started transient PostgreSQL service" postgres-unit)))
  (await-sql! test)
  (info "PostgreSQL ready: SELECT 1 succeeded")
  :ready)

(defn check-runtime! [facts]
  (let [release (c/exec :bash :-c ". /etc/os-release; printf '%s' \"$VERSION_ID\"")
        arch (c/exec :dpkg :--print-architecture)]
    (when-not (and (= release (:debian_version facts)) (= arch (:architecture facts)))
      (throw (ex-info "Build/VM Debian or architecture mismatch" {:release release :arch arch})))
    (doseq [[package expected] (:runtime_packages facts)]
      (let [actual (c/exec :dpkg-query :-W "-f=${Version}" (name package))]
        (when-not (= expected actual)
          (throw (ex-info "Build/VM runtime package mismatch"
                          {:package package :expected expected :actual actual})))))))

(defn install! [test]
  (let [artifact (:artifact test)
        facts (json/parse-string (slurp (io/file artifact "build-info.json")) true)]
    (when-not (= (name (:instrumentation test :none))
                 (:instrumentation facts "none"))
      (throw (ex-info "Build instrumentation does not match the test" {})))
    (check-runtime! facts)
    ;; Upload into an unprivileged staging directory, then verify as root.
    (let [remote (str (c/exec :mktemp :-d "/tmp/jepsen-artifact.XXXXXXXX") "/pgsql.tar.gz")]
      (try
        (c/upload (io/file artifact "pgsql.tar.gz") remote)
        (let [actual (first (str/split (c/exec :sha256sum remote) #"\s+"))]
          (when-not (= actual (:artifact-sha256 test))
            (throw (ex-info "Uploaded artifact checksum mismatch" {}))))
        (c/su
         (c/exec :mkdir :-p prefix log-dir)
         (c/exec :mv remote archive)
         (c/exec :tar :-xzf archive :-C prefix)
         (c/exec :cp (str prefix "/build-info.json") build-info-file)
         (c/exec :chown :-R "postgres:postgres" "/var/lib/jepsen" log-dir))
        (finally
          (c/exec :rm :-f remote)
          (c/exec :rmdir (.getParent (io/file remote))))))))

(defn engine-settings [test]
  (case (or (:engine test) :orioledb)
    :postgres {:preload "" :access-method "heap"}
    :orioledb {:preload "orioledb" :access-method "orioledb"}))

(defn cluster-config [test]
  (let [{:keys [preload access-method]} (engine-settings test)]
    (str (slurp (io/resource "orioledb.conf"))
         "\nshared_preload_libraries = '" preload "'\n"
         "default_table_access_method = '" access-method "'\n"
         "unix_socket_directories = '/var/lib/jepsen'\n"
         (when (= "orioledb" access-method)
           (str (when (:trace-evictions test)
                  "log_min_messages = debug1
log_timezone = 'UTC'
log_line_prefix = '%m [%p] '
")
                (when-let [size (:main-buffers test)]
                  (str "orioledb.main_buffers = '" size "'\n"))
                (when-let [size (:undo-buffers test)]
                  (str "orioledb.undo_buffers = '" size "'\n")))))))

(defn check-cluster! [test]
  (let [expected (:access-method (engine-settings test))]
    (start! test)
    (when (= "orioledb" expected)
      (sql! test "CREATE EXTENSION orioledb"))
    ;; Upstream workloads omit USING; verify the default for their sessions.
    (sql! test "CREATE TABLE public.jepsen_engine_probe (id int PRIMARY KEY)")
    (try
      (let [actual (:amname
                    (sql! test (str "SELECT am.amname FROM pg_class c JOIN pg_am am ON am.oid=c.relam "
                                    "WHERE c.oid='public.jepsen_engine_probe'::regclass")))]
        (when-not (= expected actual)
          (throw (ex-info "Unexpected default table access method"
                          {:expected expected :actual actual})))
        (info "Verified default table access method:" actual))
      (finally
        (sql! test "DROP TABLE public.jepsen_engine_probe")))))

(defn mount-lazyfs! []
  (c/sudo (:user pg-lazyfs)
          (when-not (cu/exists? lazyfs/bin)
            (throw (ex-info "LazyFS is not installed on n1; run the lazyfs provisioner first"
                            {:binary lazyfs/bin}))))
  (lazyfs/mount! pg-lazyfs))

(defn unmount-pgdata! []
  (when-let [fs-type (try+ (c/su (c/exec :findmnt :-n :-o :FSTYPE :-M data-dir))
                           (catch [:exit 1] _ nil))]
    (when-not (= "fuse.lazyfs" fs-type)
      (throw (ex-info "Refusing to remove PGDATA on an unexpected mount"
                      {:path data-dir :fs-type fs-type})))
    ;; Unmount normally and propagate failures before deleting the backing store.
    (c/sudo (:user pg-lazyfs) (c/exec :fusermount3 :-u data-dir))))

(defn lose-unfsynced-writes! []
  (let [log (:log-file pg-lazyfs)
        offset (inc (parse-long (c/exec :stat :-c "%s" log)))]
    (lazyfs/lose-unfsynced-writes! pg-lazyfs)
    ;; The FIFO write only submits the request. Ignore acknowledgments from
    ;; earlier requests by reading only bytes appended after submission began.
    (c/exec :timeout "10s" :bash :-euc
            (str "until tail -c \"+$1\" -- \"$2\" | grep -Fq -- 'cache is cleared.'; "
                 "do sleep 0.1; done")
            "bash" offset log)
    (info "LazyFS acknowledged cache drop")
    :cache-cleared))

(defn setup-cluster! [test]
  (when (#{:sanitize :valgrind} (:instrumentation test))
    (c/sudo "postgres"
            (c/exec :rm :-rf diagnostics-dir diagnostics-log)
            (c/exec :mkdir diagnostics-dir)))
  (c/su
   (c/exec :install :-d :-o "postgres" :-g "postgres" :-m "0755" data-dir)
   (c/exec :truncate :-s 0 log-file)
   (c/exec :chown "postgres:postgres" log-file))
  (when (:lazyfs test)
    (mount-lazyfs!))
  (c/sudo "postgres"
          (c/exec (binary "initdb") :-D data-dir :--locale=C :--encoding=UTF8)
          (cu/write-file! (cluster-config test)
                          (str data-dir "/postgresql.conf"))
          (cu/write-file! (slurp (io/resource "orioledb-pg_hba.conf"))
                          (str data-dir "/pg_hba.conf"))
          (when (:lose-unfsynced-writes test)
            ;; These writes follow initdb's own sync. Keep the lab config
            ;; durable before the first cache-loss fault.
            (c/exec :sync (str data-dir "/postgresql.conf")
                    (str data-dir "/pg_hba.conf"))))
  (check-cluster! test))

(defprotocol CacheLoss
  (kill-with-cache-loss! [database test node]
    "Kills PostgreSQL and waits for LazyFS to confirm the cache drop."))

(defn database []
  (let [lifecycle-lock (Object.)
        unconfirmed-nodes (atom #{})]
    (reify
      db/DB
      (setup! [_ test node]
        (locking lifecycle-lock
          (check-cgroup!)
          (page-stats/stop!)
          (install! test)
          (page-stats/prepare!)
          (setup-cluster! test)
          (swap! unconfirmed-nodes disj node)))
      (teardown! [_ _test _node]
        (locking lifecycle-lock
          (page-stats/stop!)
          (stop-unit!)
          ;; Also clean up a mount left by an interrupted run without --lazyfs.
          (unmount-pgdata!)
          ;; Jepsen collects LogFiles before this teardown. Keep logs for diagnostics.
          (c/su (c/exec :rm :-rf data-dir (:lazyfs-dir pg-lazyfs) prefix archive))))

      db/Kill
      (start! [_ test node]
        (locking lifecycle-lock
          (when (contains? @unconfirmed-nodes node)
            (throw (ex-info "Cannot restart PostgreSQL after unconfirmed exit or LazyFS cache loss"
                            {:node node})))
          (start! test)))
      (kill! [_ _test node]
        (locking lifecycle-lock
          (try
            (kill-postgres! :optional)
            (catch Exception e
              (swap! unconfirmed-nodes conj node)
              (throw e)))))

      CacheLoss
      (kill-with-cache-loss! [_ _test node]
        (locking lifecycle-lock
          ;; A timed-out request may still complete. Never mistake its ACK for a new one.
          (when (contains? @unconfirmed-nodes node)
            (throw (ex-info "Previous LazyFS cache loss or cgroup exit was not confirmed" {:node node})))
          (swap! unconfirmed-nodes conj node)
          (kill-postgres! :required)
          (let [result (lose-unfsynced-writes!)]
            (swap! unconfirmed-nodes disj node)
            result)))

      db/Pause
      (pause! [_ _test _node] (locking lifecycle-lock (freeze! :freeze)))
      (resume! [_ _test _node] (locking lifecycle-lock (freeze! :thaw)))

      db/LogFiles
      (log-files [_ test _node]
        (page-stats/stop!)
        ;; Keep PID headers and download all reports in one SSH transfer.
        (when (#{:sanitize :valgrind} (:instrumentation test))
          (c/sudo "postgres"
                  (c/exec :bash :-ec "find \"$1\" -maxdepth 1 -type f -exec tail -v -n +1 {} + > \"$2\""
                          "bash" diagnostics-dir diagnostics-log)
                  (c/exec :chmod "0644" diagnostics-log)))
        ;; PGDATA is 0700; stage copies readable by the SSH user for Jepsen download.
        (c/su
         (doseq [filename ["postgresql.conf" "pg_hba.conf"]]
           (when (cu/exists? (str data-dir "/" filename))
             (c/exec :cp (str data-dir "/" filename) (str log-dir "/" filename))
             (c/exec :chmod "0644" (str log-dir "/" filename)))))
        (cond-> {log-file "postgresql.log"
                 build-info-file "build-info.json"
                 (str log-dir "/postgresql.conf") "postgresql.conf"
                 (str log-dir "/pg_hba.conf") "pg_hba.conf"}
          (#{:sanitize :valgrind} (:instrumentation test))
          (assoc diagnostics-log "instrumentation.log")
          (page-stats/enabled? test) (assoc page-stats/log-file "page-stats.jsonl")
          (and (:lazyfs test) (cu/exists? (:log-file pg-lazyfs)))
          (assoc (:log-file pg-lazyfs) "lazyfs.log"))))))
