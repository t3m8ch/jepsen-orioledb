(ns jepsen.orioledb.cli
  (:gen-class)
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [jepsen.checker :as checker]
            [jepsen.cli :as cli]
            [jepsen.generator :as gen]
            [jepsen.nemesis.combined :as nc]
            [jepsen.os :as os]
            [jepsen.postgres.client :as pg-client]
            [jepsen.postgres.cli :as pg-cli]
            [jepsen.sql :as sql]
            [jepsen.tests :as tests]
            [jepsen.orioledb.checker :as orioledb-checker]
            [jepsen.orioledb.forced-eviction :as eviction]
            [jepsen.orioledb.nemesis :as orioledb-nemesis]
            [jepsen.orioledb.page-stats :as page-stats]
            [jepsen.orioledb.rate :as rate]
            [jepsen.orioledb.snapshot :as snapshot]
            [jepsen.orioledb.db :as db])
  (:import (java.security MessageDigest)
           (java.util HexFormat)))

(defn required-env [key]
  (or (not-empty (System/getenv key))
      (throw (ex-info (str "Missing " key "; run through mise run test:run") {:key key}))))

(defn artifact-checksum [artifact]
  (or (some (fn [line]
              (let [[checksum filename] (str/split line #"  " 2)]
                (when (= filename "pgsql.tar.gz") checksum)))
            (str/split-lines (slurp (io/file artifact "SHA256SUMS"))))
      (throw (ex-info "Artifact archive is missing from SHA256SUMS" {}))))

(defn- patches-sha256 [filenames]
  (let [digest (MessageDigest/getInstance "SHA-256")]
    (doseq [filename filenames]
      (with-open [patch (io/input-stream (io/resource filename))]
        (.update digest (.readAllBytes patch))))
    (.formatHex (HexFormat/of) (.digest digest))))

(defn trace-patches-sha256 []
  (patches-sha256 ["orioledb-eviction-trace.patch" "orioledb-undo-buffer-stats.patch"]))

(defn force-undo-patch-sha256 []
  (patches-sha256 ["orioledb-force-undo-eviction.patch"]))

(defn read-archive-build-info [artifact]
  (let [{:keys [exit out err]}
        (shell/sh "bsdtar"
                  "-xOf"
                  (str (io/file artifact "pgsql.tar.gz")) "./build-info.json")]
    (when-not (zero? exit)
      (throw (ex-info "Cannot read build-info.json inside artifact" {:artifact artifact :error err})))
    (json/parse-string out true)))

(defn- verify-build! [artifact metadata-key expected feature build-flag]
  (let [facts (io/file artifact "build-info.json")
        actual (when (.isFile facts)
                 (metadata-key (json/parse-string (slurp facts) true)))
        embedded (when (= expected actual)
                   (metadata-key (read-archive-build-info artifact)))]
    (when-not (= expected actual embedded)
      (throw (ex-info (str feature " requires an artifact built with " build-flag)
                      {:expected expected :actual actual :embedded embedded :artifact artifact})))))

(defn verify-run-artifact! [{:keys [trace-evictions force-eviction engine instrumentation]}]
  (when (#{:sanitize :valgrind} instrumentation)
    (verify-build! (required-env "LAB_ARTIFACT") :instrumentation (name instrumentation)
                   "Instrumentation" (str "--instrumentation " (name instrumentation))))
  (when-not (= :postgres engine)
    (when trace-evictions
      (verify-build! (required-env "LAB_ARTIFACT") :eviction_trace_patch_sha256
                     (trace-patches-sha256) "OrioleDB eviction tracing" "--trace-evictions"))
    (when (some #{:undo} force-eviction)
      (verify-build! (required-env "LAB_ARTIFACT") :force_undo_eviction_patch_sha256
                     (force-undo-patch-sha256) "Forced undo eviction" "--force-undo-eviction"))))

(defn open [test _node]
  (pg-client/open test (:data-host test)))

(def workloads-builders (sql/workloads {:open open :error-fn pg-client/error-fn}))

(defn- fault-package [opts database]
  (when-let [faults (not-empty (set (:nemesis opts)))]
    (cond->
     (nc/db-package {:db database
                     :faults faults
                     :pause {:targets [:all]}
                     :kill {:targets [:all]}
                     :interval (:nemesis-interval opts)})
      (:lose-unfsynced-writes opts)
      (update :nemesis orioledb-nemesis/wrap-cache-loss-kill database))))

(defn- fault-generator [{:keys [time-limit hold-snapshot]} fault-pkg]
  (when fault-pkg
    (let [faults (:generator fault-pkg)
          ;; Give the first snapshot attempt a head start without waiting for JDBC.
          faults (if hold-snapshot
                   (gen/phases (gen/sleep 2) faults)
                   faults)]
      (gen/nemesis
       (gen/phases (gen/time-limit time-limit faults)
                   (:final-generator fault-pkg))))))

(defn- test-checker [workload fault-pkg]
  (checker/compose
   {:instrumentation (orioledb-checker/instrumentation-checker)
    :page-stats (page-stats/plot-checker)
    :lose-unfsynced-writes (orioledb-checker/lose-unfsynced-writes-checker)
    :stats (checker/stats)
    :exceptions (checker/unhandled-exceptions)
    :perf (rate/perf-checker (:perf fault-pkg))
    :workload (:checker workload)}))

(defn- with-control-workers
  [{:keys [concurrency generator] :as traffic} fault-gen
   {:keys [time-limit hold-snapshot force-eviction] :as opts}]
  ;; Jepsen has one nemesis worker. Keep SQL on separate client workers so
  ;; neither a blocked eviction nor a snapshot check consumes workload capacity
  ;; or delays kill/start. Give each action its own worker so a failed call
  ;; cannot hide the outcomes of the other selected actions.
  (let [workload-count (or concurrency 1)
        snapshot-worker (when hold-snapshot workload-count)
        first-eviction-worker (+ workload-count (if hold-snapshot 1 0))
        actions (when (seq force-eviction) (eviction/actions force-eviction))
        snapshot-gen (when hold-snapshot
                       (gen/time-limit time-limit (snapshot/snapshot-generator snapshot-worker)))
        eviction-gens (map-indexed #(eviction/generator (+ first-eviction-worker %1) %2 opts)
                                   actions)]
    (cond-> (assoc traffic
                   :concurrency (+ first-eviction-worker (count actions))
                   :generator (apply gen/any
                                     (gen/on-threads #(and (integer? %) (< % workload-count)) generator)
                                     fault-gen snapshot-gen eviction-gens))
      hold-snapshot (update :client snapshot/snapshot-client)
      hold-snapshot (update :checker snapshot/snapshot-checker)
      (seq actions) (update :client eviction/wrap-client)
      (seq actions) (update :checker eviction/wrap-checker))))

(defn- test-execution [{:keys [concurrency hold-snapshot force-eviction nemesis rate time-limit] :as opts}
                       workload fault-pkg]
  (let [fault-gen (fault-generator opts fault-pkg)
        fault-pkg (or fault-pkg (nc/compose-packages []))
        traffic {:concurrency concurrency
                 :client (:client workload)
                 :checker (test-checker workload fault-pkg)
                 :generator (gen/stagger (/ rate) (:generator workload))}
        traffic (if (or hold-snapshot (seq force-eviction))
                  (with-control-workers traffic fault-gen opts)
                  (update traffic :generator #(gen/any (gen/clients %) fault-gen)))
        recovery-time (cond (empty? nemesis) 0
                            (= :valgrind (:instrumentation opts)) 60
                            :else 10)]
    (-> traffic
        (assoc :nemesis (cond-> (:nemesis fault-pkg)
                          (page-stats/enabled? opts) page-stats/wrap-nemesis))
        ;; Keep the same workload generator across the fault and recovery windows.
        (update :generator #(gen/time-limit (+ time-limit recovery-time) %)))))

(defn orioledb-test [opts]
  (let [engine (or (:engine opts) :orioledb)
        opts (cond-> (assoc opts :engine engine)
               (= :postgres engine) (dissoc :trace-evictions)
               (and (= :orioledb engine)
                    (:trace-evictions opts)
                    (nil? (:page-stats-interval opts)))
               (assoc :page-stats-interval 1.0))
        artifact (required-env "LAB_ARTIFACT")
        host (required-env "LAB_SSH_HOST")
        database (db/database)
        make-workload (workloads-builders (:workload opts))
        workload (make-workload opts)
        fault-pkg (fault-package opts database)]
    (merge tests/noop-test opts
           {:name (str (name engine) "-" (name (:workload opts)) "-" (name (:isolation opts)))
            :nodes [host]
            :ssh {:username (required-env "LAB_SSH_USER")
                  :private-key-path (required-env "LAB_SSH_KEY")
                  :port (parse-long (required-env "LAB_SSH_PORT"))
                  :strict-host-key-checking false}
            :artifact artifact
            :artifact-sha256 (artifact-checksum artifact)
            :data-host (required-env "LAB_DATA_HOST")
            :os os/noop
            :db database}
           (test-execution opts workload fault-pkg))))

(def cli-opts
  (cli/merge-opt-specs
   sql/cli-opts
   [[nil "--engine ENGINE" "Storage engine: postgres or orioledb"
     :default :orioledb :parse-fn keyword
     :validate [#{:postgres :orioledb} "Supported engines: postgres and orioledb"]]
    [nil "--instrumentation MODE" "Run with ASan + UBSan or Valgrind Memcheck"
     :default :none :parse-fn keyword
     :validate [#{:none :sanitize :valgrind} "Choose none, sanitize or valgrind"]]
    ["-i" "--isolation LEVEL" "Transaction isolation level"
     :default :read-committed :parse-fn keyword
     :validate [#{:read-committed :repeatable-read}
                "Supported isolation levels: read-committed and repeatable-read"]]
    ["-w" "--workload NAME" "SQL workload"
     :default :append
     :parse-fn keyword
     :validate [workloads-builders (cli/one-of workloads-builders)]]
    [nil "--nemesis FAULTS" "Comma-separated faults: kill, pause; or none"
     :default []
     :parse-fn pg-cli/parse-nemesis-spec
     :validate [#(every? #{:kill :pause} %)
                "Supported faults: kill, pause"]]
    [nil "--hold-snapshot" "Hold a read-only snapshot and reacquire it after connection loss"]
    [nil "--postgres-user USER" "Database user" :default "postgres"]
    [nil "--postgres-port PORT" "Database port" :default 5432 :parse-fn parse-long]
    [nil "--postgres-sslmode MODE" "JDBC SSL mode" :default "disable"]
    [nil "--lazyfs" "Run PostgreSQL on LazyFS"]
    [nil "--lose-unfsynced-writes" "Drop the LazyFS cache after killing PostgreSQL; requires --lazyfs and --nemesis kill"]
    [nil "--force-eviction TARGETS" "Comma-separated OrioleDB eviction targets: main, undo; independent of LazyFS"
     :parse-fn #(into #{} (map keyword) (str/split % #"," -1))
     :validate [#{#{:main} #{:undo} #{:main :undo}} "Choose main, undo, or main,undo"]]
    [nil "--eviction-interval SECONDS" "Seconds between forced eviction attempts (default: 30); requires --force-eviction"
     :parse-fn parse-long
     :validate [#(and (some? %) (pos? %)) "Must be a positive integer"]]
    [nil "--trace-evictions" "Trace OrioleDB evictions and non-evicting writeback (DEBUG1); defaults to 1s occupancy sampling; ignored with --engine postgres"]
    [nil "--page-stats-interval SECONDS" "Collect and plot OrioleDB pool occupancy (disabled if omitted; ignored with --engine postgres)"
     :parse-fn #(Double/parseDouble %)
     :validate [#(and (Double/isFinite %) (pos? %)) "Must be a finite positive duration"]]
    [nil "--main-buffers SIZE" "OrioleDB main buffer size, e.g. 8MB (server default if omitted; ignored with --engine postgres)"
     :validate [#(boolean (re-matches #"[1-9][0-9]*(?:kB|MB|GB|TB)" %))
                "Must be a positive integer followed by kB, MB, GB, or TB"]]
    [nil "--undo-buffers SIZE" "OrioleDB undo buffer size, e.g. 32MB (server default if omitted; ignored with --engine postgres)"
     :validate [#(boolean (re-matches #"[1-9][0-9]*(?:kB|MB|GB|TB)" %))
                "Must be a positive integer followed by kB, MB, GB, or TB"]]
    ["-r" "--rate HZ" "Approximate requests per second"
     :default 10
     :parse-fn parse-double
     :validate [pos? "Must be positive"]]]))

(defn opt-fn [parsed]
  (let [{:keys [lose-unfsynced-writes lazyfs nemesis force-eviction eviction-interval engine
                instrumentation isolation expected-consistency-model]} (:options parsed)
        parsed (cond-> parsed
                 (and (= :repeatable-read isolation) (nil? expected-consistency-model))
                 (assoc-in [:options :expected-consistency-model] :snapshot-isolation))]
    (cond-> (sql/opt-fn parsed)
      (and (= :sanitize instrumentation) (= :postgres engine))
      (update :errors (fnil conj []) "--instrumentation sanitize requires --engine orioledb")

      (and (seq force-eviction) (= :postgres engine))
      (update :errors (fnil conj []) "--force-eviction requires --engine orioledb")

      (and eviction-interval (not (seq force-eviction)))
      (update :errors (fnil conj []) "--eviction-interval requires --force-eviction")

      (and lose-unfsynced-writes (not (and lazyfs (some #{:kill} nemesis))))
      (update :errors (fnil conj []) "--lose-unfsynced-writes requires --lazyfs and --nemesis kill"))))

(defn commands []
  (let [commands (cli/single-test-cmd {:test-fn orioledb-test
                                       :opt-spec cli-opts
                                       :opt-fn opt-fn})]
    ;; Offline analyze reconstructs the test without installing an artifact.
    (update-in commands ["test" :run]
               (fn [run]
                 (fn [{:keys [options] :as parsed}]
                   (verify-run-artifact! options)
                   (run parsed))))))

(defn -main [& args]
  (cli/run! (merge (commands) (cli/serve-cmd)) args))
