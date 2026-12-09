(ns jepsen.orioledb.cli-test
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [clojure.string :as str]
            [clojure.tools.cli :as tools-cli]
            [jepsen.cli :as jc]
            [jepsen.db :as db]
            [jepsen.generator :as gen]
            [jepsen.generator.context :as ctx]
            [jepsen.orioledb.cli :as cli]
            [jepsen.orioledb.db :as orioledb-db]
            [jepsen.postgres.client :as pg])
  (:import (java.nio.file Files)))

(def environment
  {"LAB_ARTIFACT" "/unused/cache"
   "LAB_SSH_HOST" "192.168.121.10"
   "LAB_SSH_USER" "vagrant"
   "LAB_SSH_KEY" "/actual/vagrant/key"
   "LAB_SSH_PORT" "22"
   "LAB_DATA_HOST" "192.168.77.11"})

(deftest construct-test-with-one-node-and-supported-faults
  (doseq [engine [nil :postgres :orioledb]
          faults [[] [:kill] [:pause] [:kill :pause]]]
    (with-redefs [cli/required-env environment
                  cli/artifact-checksum (constantly "checksum")]
      (let [test (cli/orioledb-test
                  {:nodes ["ignored-node" "another-ignored-node"]
                   :engine engine
                   :workload :append
                   :isolation :read-committed
                   :expected-consistency-model :read-committed
                   :nemesis faults
                   :nemesis-interval 5
                   :rate 10
                   :page-stats-interval 0.5
                   :time-limit 30
                   :concurrency 4
                   :key-count 10
                   :key-dist :exponential
                   :key-types [:primary]
                   :encodings [:text]
                   :upsert-types [:on-conflict]
                   :max-txn-length 4
                   :max-writes-per-key 256
                   :mop-delay 0
                   :savepoints true
                   :wfr-keys? true})]
        (is (= (or engine :orioledb) (:engine test)))
        (is (= 0.5 (:page-stats-interval test)))
        (is (= (str (name (or engine :orioledb)) "-append-read-committed")
               (:name test)))
        (is (= ["192.168.121.10"] (:nodes test)))
        (is (= "192.168.77.11" (:data-host test)))
        (is (= "/actual/vagrant/key" (get-in test [:ssh :private-key-path])))
        (is (satisfies? db/LogFiles (:db test)))
        (is (satisfies? db/Kill (:db test)))
        (is (satisfies? db/Pause (:db test)))
        (is (:generator test))))))

(deftest jdbc-uses-data-network-while-jepsen-uses-management-network
  (with-redefs [pg/open (fn [test node] [(:postgres-user test) node])]
    (is (= ["postgres" "192.168.77.11"]
           (cli/open {:postgres-user "postgres" :data-host "192.168.77.11"}
                     "192.168.121.10")))))

(deftest engine-cli-option
  (is (= :orioledb (get-in (tools-cli/parse-opts [] cli/cli-opts) [:options :engine])))
  (doseq [engine ["postgres" "orioledb"]]
    (let [{:keys [options errors]} (tools-cli/parse-opts ["--engine" engine] cli/cli-opts)]
      (is (empty? errors))
      (is (= (keyword engine) (:engine options)))))
  (doseq [args [["--engine" "heap"] ["--engine" "unknown"] ["--engine"]]]
    (is (seq (:errors (tools-cli/parse-opts args cli/cli-opts))))))

(deftest lazyfs-cli-option
  (is (not (get-in (tools-cli/parse-opts [] cli/cli-opts) [:options :lazyfs])))
  (let [{:keys [options errors]} (tools-cli/parse-opts ["--lazyfs"] cli/cli-opts)]
    (is (empty? errors))
    (is (true? (:lazyfs options)))))

(deftest buffer-cli-options-reach-cluster-config
  (let [{:keys [options errors]}
        (tools-cli/parse-opts ["--main-buffers" "8MB" "--undo-buffers" "32MB"] cli/cli-opts)
        config (orioledb-db/cluster-config options)]
    (is (empty? errors))
    (is (= "8MB" (:main-buffers options)))
    (is (= "32MB" (:undo-buffers options)))
    (is (str/includes? config "orioledb.main_buffers = '8MB'\n"))
    (is (str/includes? config "orioledb.undo_buffers = '32MB'\n"))))

(deftest postgres-port-cli-option-reaches-cluster-config
  (is (= 5432 (get-in (tools-cli/parse-opts [] cli/cli-opts) [:options :postgres-port])))
  (let [{:keys [options errors]} (tools-cli/parse-opts ["--postgres-port" "5433"] cli/cli-opts)
        config (orioledb-db/cluster-config options)]
    (is (empty? errors))
    (is (= 5433 (:postgres-port options)))
    (is (str/includes? config "port = 5433\n"))
    (is (not (str/includes? config "port = 5432"))))
  (doseq [args [["--postgres-port" "0"] ["--postgres-port" "-1"]
                ["--postgres-port" "65536"] ["--postgres-port" "abc"]
                ["--postgres-port"]]]
    (is (seq (:errors (tools-cli/parse-opts args cli/cli-opts))) (pr-str args))))

(deftest buffer-cli-size-validation
  (doseq [flag ["--main-buffers" "--undo-buffers"]]
    (doseq [size ["1kB" "8MB" "1GB" "1TB"]]
      (is (empty? (:errors (tools-cli/parse-opts [flag size] cli/cli-opts)))))
    (doseq [size ["0MB" "-1MB" "8" "8MiB" "1.5MB" "8MB\nfsync=off" "8MB'"]]
      (is (seq (:errors (tools-cli/parse-opts [flag size] cli/cli-opts)))))
    (is (seq (:errors (tools-cli/parse-opts [flag] cli/cli-opts))))))

(deftest page-stats-interval-validation
  (is (nil? (get-in (tools-cli/parse-opts [] cli/cli-opts) [:options :page-stats-interval])))
  (doseq [value ["1" "0.25" "1e2"]]
    (let [{:keys [options errors]} (tools-cli/parse-opts ["--page-stats-interval" value] cli/cli-opts)]
      (is (empty? errors))
      (is (= (Double/parseDouble value) (:page-stats-interval options)))))
  (doseq [value ["0" "-1" "NaN" "Infinity" "-Infinity" "abc" "1e999"]]
    (is (seq (:errors (tools-cli/parse-opts ["--page-stats-interval" value] cli/cli-opts))))))

(def trace-opts
  {:trace-evictions true :workload :append :isolation :read-committed
   :nemesis [] :nemesis-interval 5 :rate 10 :time-limit 1
   :concurrency 1 :key-count 10 :key-dist :uniform
   :max-txn-length 4 :max-writes-per-key 256})

(deftest hold-snapshot-is-a-standalone-flag
  (is (not (get-in (tools-cli/parse-opts [] cli/cli-opts) [:options :hold-snapshot])))
  (doseq [[args faults] [[[] []] [["--nemesis" "kill,pause"] [:kill :pause]]]]
    (let [{:keys [options errors]} (tools-cli/parse-opts (into ["--hold-snapshot"] args)
                                                         cli/cli-opts)]
      (is (empty? errors))
      (is (true? (:hold-snapshot options)))
      (is (= (set faults) (set (:nemesis options))))))
  (doseq [old-value ["hold-snapshot" "kill,hold-snapshot"]]
    (is (seq (:errors (tools-cli/parse-opts ["--nemesis" old-value] cli/cli-opts))))))

(deftest hold-snapshot-requires-a-txn0-workload
  (let [parse #(cli/opt-fn (tools-cli/parse-opts % cli/cli-opts))]
    (doseq [workload ["append" "rw"]]
      (is (empty? (:errors (parse ["--hold-snapshot" "--workload" workload])))
          workload))
    (doseq [workload ["internal" "internal-sim" "default-value"]]
      (let [errors (:errors (parse ["--hold-snapshot" "--workload" workload]))]
        (is (some #{"--hold-snapshot requires --workload append or rw"} errors)
            workload)))))

(deftest snapshot-worker-does-not-block-faults-or-consume-workload-concurrency
  (with-redefs [cli/required-env environment
                cli/artifact-checksum (constantly "checksum")]
    (let [test (cli/orioledb-test (assoc trace-opts :nemesis [:kill] :hold-snapshot true
                                         :time-limit 30 :concurrency 1))
          ctx (gen/context test)
          ;; Both JDBC workers are busy; the nemesis can still issue a kill.
          ctx (-> ctx (ctx/busy-thread 0 1) (ctx/busy-thread 0 0))
          [sleep g] (gen/op (:generator test) test ctx)
          ctx (ctx/free-thread ctx 2000000000 :nemesis)
          [kill _] (gen/op g test ctx)]
      (is (= 2 (:concurrency test)))
      (is (= :sleep (:type sleep)))
      (is (= :nemesis (:process kill)))
      (is (= :kill (:f kill))))))

(deftest tracing-defaults-sampling-and-preserves-explicit-interval
  (with-redefs [cli/required-env environment
                cli/artifact-checksum (constantly "checksum")]
    (is (:trace-evictions (:options (tools-cli/parse-opts ["--trace-evictions"] cli/cli-opts))))
    (doseq [interval [nil 0.25]]
      (let [test (cli/orioledb-test (cond-> trace-opts interval (assoc :page-stats-interval interval)))]
        (is (= (or interval 1.0) (:page-stats-interval test)))
        (is (:trace-evictions test))))
    (let [test (cli/orioledb-test (assoc trace-opts :engine :postgres))]
      (is (not (:trace-evictions test)))
      (is (nil? (:page-stats-interval test))))))

(deftest trace-artifact-must-match-before-test-setup
  (let [dir (.toFile (Files/createTempDirectory "trace-artifact" (make-array java.nio.file.attribute.FileAttribute 0)))
        facts (io/file dir "build-info.json")
        run-count (atom 0)
        sha (cli/trace-patches-sha256)]
    (try
      (with-redefs [cli/required-env #(if (= "LAB_ARTIFACT" %) (str dir) (environment %))
                    jc/single-test-cmd (fn [_] {"test" {:run (fn [_] (swap! run-count inc))}
                                                "analyze" {:run (constantly :analyzed)}})]
        (let [commands (cli/commands)
              run (get-in commands ["test" :run])]
          (doseq [metadata [{} {:eviction_trace_patch_sha256 (apply str (repeat 64 "0"))}]]
            (spit facts (json/generate-string metadata))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"requires an artifact"
                                  (run {:options trace-opts}))))
          (is (= :analyzed ((get-in commands ["analyze" :run]) {:options trace-opts})))
          (is (zero? @run-count))
          (run {:options (assoc trace-opts :engine :postgres)})
          (is (= 1 @run-count))
          (is (re-matches #"[0-9a-f]{64}" sha))
          (spit facts (json/generate-string {:eviction_trace_patch_sha256 sha}))
          (with-redefs [cli/read-archive-build-info (constantly {})]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"requires an artifact"
                                  (run {:options trace-opts}))))
          (with-redefs [cli/read-archive-build-info (constantly {:eviction_trace_patch_sha256 sha})]
            (run {:options trace-opts})
            (is (= 2 @run-count)))))
      (finally (doseq [file (reverse (file-seq dir))] (io/delete-file file))))))

(deftest lose-unfsynced-writes-requires-lazyfs-and-kill
  (doseq [[args valid?] [[[] true]
                         [["--lose-unfsynced-writes"] false]
                         [["--lose-unfsynced-writes" "--lazyfs"] false]
                         [["--lose-unfsynced-writes" "--nemesis" "kill"] false]
                         [["--lose-unfsynced-writes" "--lazyfs" "--nemesis" "kill,pause"] true]]]
    (let [parsed (cli/opt-fn (tools-cli/parse-opts args cli/cli-opts))]
      (is (= valid? (empty? (:errors parsed))) (pr-str args)))))

(deftest force-eviction-selects-targets-without-cache-loss
  (is (nil? (get-in (tools-cli/parse-opts [] cli/cli-opts) [:options :force-eviction])))
  (doseq [[value targets] [["main" #{:main}] ["undo" #{:undo}]
                           ["main,undo" #{:main :undo}]]]
    (let [{:keys [options errors]}
          (cli/opt-fn (tools-cli/parse-opts ["--force-eviction" value "--nemesis" "kill"]
                                            cli/cli-opts))]
      (is (empty? errors))
      (is (= targets (:force-eviction options)))
      (is (not (:lose-unfsynced-writes options)))))
  (doseq [args [["--force-eviction" ""] ["--force-eviction" "main,"]
                ["--force-eviction" "main,system"]
                ["--force-eviction" "main" "--engine" "postgres"]]]
    (is (seq (:errors (cli/opt-fn (tools-cli/parse-opts args cli/cli-opts)))))))

(deftest eviction-interval-requires-forced-eviction-and-positive-whole-seconds
  (let [parse #(cli/opt-fn (tools-cli/parse-opts % cli/cli-opts))
        args ["--nemesis" "kill" "--nemesis-interval" "60" "--force-eviction" "main,undo"]]
    (is (nil? (get-in (parse args) [:options :eviction-interval])))
    (let [{:keys [options errors]} (parse (conj args "--eviction-interval" "10"))]
      (is (empty? errors))
      (is (= [60 10] ((juxt :nemesis-interval :eviction-interval) options))))
    (doseq [interval ["0" "-1" "1.5" "NaN"]]
      (is (seq (:errors (parse (conj args "--eviction-interval" interval))))))
    (is (some #{"--eviction-interval requires --force-eviction"}
              (:errors (parse ["--eviction-interval" "10"]))))))

(deftest stock-kill-schedule-is-independent-of-busy-eviction-workers
  (with-redefs [cli/required-env environment
                cli/artifact-checksum (constantly "checksum")]
    (doseq [targets [nil #{:main :undo}]]
      (let [test (cli/orioledb-test (assoc trace-opts :nemesis [:kill]
                                           :force-eviction targets
                                           :nemesis-interval 30 :time-limit 95))
            context (reduce #(ctx/busy-thread %1 0 %2) (gen/context test)
                            (range (:concurrency test)))
            [kill g] (gen/op (:generator test) test context)
            [start _] (gen/op g test context)]
        (is (= (if targets 4 1) (:concurrency test)))
        (is (= [:nemesis :kill 0] ((juxt :process :f :time) kill)))
        (is (= [:nemesis :start] ((juxt :process :f) start)))))))

(deftest undo-only-requires-the-undo-artifact
  (let [dir (.toFile (Files/createTempDirectory "undo-artifact" (make-array java.nio.file.attribute.FileAttribute 0)))
        facts (io/file dir "build-info.json")
        undo-opts {:force-eviction #{:undo}}
        sha (cli/force-undo-patch-sha256)
        metadata {:force_undo_eviction_patch_sha256 sha}]
    (try
      (with-redefs [cli/required-env (constantly (str dir))]
        (is (nil? (cli/verify-run-artifact! {:force-eviction #{:main}})))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"--force-undo-eviction"
                              (cli/verify-run-artifact! undo-opts)))
        (spit facts (json/generate-string metadata))
        (with-redefs [cli/read-archive-build-info (constantly {})]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"--force-undo-eviction"
                                (cli/verify-run-artifact! undo-opts))))
        (with-redefs [cli/read-archive-build-info (constantly metadata)]
          (is (nil? (cli/verify-run-artifact! undo-opts)))))
      (finally (doseq [file (reverse (file-seq dir))] (io/delete-file file))))))
