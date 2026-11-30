(ns jepsen.orioledb.nemesis
  (:require [jepsen.checker :as checker]
            [jepsen.client :as client]
            [jepsen.control :as c]
            [jepsen.nemesis :as nem]
            [jepsen.nemesis.combined :as nc]
            [jepsen.orioledb.db :as db]
            [jepsen.generator :as gen]
            [jepsen.generator.context :as ctx]
            [jepsen.history :as h]
            [jepsen.postgres.client :as pg]
            [next.jdbc :as jdbc])
  (:import (java.sql Connection SQLException)))

(defn hold-snapshot! [test]
  (let [^Connection conn (pg/open test (:data-host test))]
    (try
      (.setTransactionIsolation
       conn java.sql.Connection/TRANSACTION_REPEATABLE_READ)
      (.setReadOnly conn true)
      (.setAutoCommit conn false)
      (jdbc/execute-one! conn ["SELECT 1 FROM txn0 LIMIT 1"])
      conn
      (catch Exception e
        (try
          (.close conn)
          (catch SQLException close-error
            (.addSuppressed e close-error)))
        (throw e)))))

(defn release-snapshot! [conn-atom]
  (when-let [^Connection conn @conn-atom]
    (try
      (.rollback conn)
      (catch SQLException e
        ;; A disconnected session no longer holds a snapshot we can roll back.
        (when-not (#{"08003" "08006"} (.getSQLState e))
          (throw e)))
      (finally
        (try
          (.close conn)
          (finally
            (reset! conn-atom nil)))))))

(defn- live-snapshot? [conn]
  (try
    (jdbc/execute-one! conn ["SELECT 1"])
    true
    (catch SQLException _ false)))

(defn- ensure-snapshot! [conn test op]
  (if (and @conn (live-snapshot? @conn))
    (assoc op :type :ok :value :retained)
    (try
      (when-let [^Connection dead @conn]
        (reset! conn nil)
        (.close dead))
      (reset! conn (hold-snapshot! test))
      (assoc op :type :ok :value :acquired)
      (catch SQLException e
        (assoc op :type :fail :value :failed
               :error {:sql-state (.getSQLState e) :message (.getMessage e)})))))

(defrecord SnapshotClient [delegate workload conn]
  client/Client
  (open! [this test node]
    ;; The interpreter doesn't pass the worker ID to open!. Only open a workload
    ;; connection on workers that actually run workload operations (or setup).
    (assoc this :workload (delay (client/open! delegate test node)) :conn (atom nil)))

  (setup! [_ test] (client/setup! @workload test))
  (teardown! [_ test] (client/teardown! @workload test))

  (invoke! [_ test op]
    (if (= :ensure-snapshot (:f op))
      (ensure-snapshot! conn test op)
      (client/invoke! @workload test op)))

  (close! [_ test]
    (try
      (release-snapshot! conn)
      (finally
        (when (realized? workload)
          (when-let [opened (try @workload (catch Exception _ nil))]
            (client/close! opened test)))))))

(defn snapshot-client [delegate]
  (->SnapshotClient delegate nil nil))

(defn snapshot-checker [delegate]
  (reify checker/Checker
    (check [_ test history opts]
      (let [snapshot-op? #(= :ensure-snapshot (:f %))
            counts (->> (h/filter snapshot-op? history)
                        (remove h/invoke?)
                        (map :value)
                        frequencies)
            snapshot-result (assoc (select-keys counts [:acquired :retained :failed])
                                   :valid? (if (pos? (get counts :acquired 0)) true :unknown))]
        ;; Keep the control worker in the stored history but out of workload statistics.
        (let [results (checker/check delegate test
                                     (h/filter (complement snapshot-op?) history) opts)]
          (assoc results
                 :snapshot snapshot-result
                 :valid? (checker/merge-valid [(:valid? results) (:valid? snapshot-result)])))))))

(def ^:private snapshot-check-interval (gen/secs->nanos 2))

(defrecord SnapshotGenerator [worker next-check]
  gen/Generator
  (op [this _ context]
    (if (ctx/thread-free? context worker)
      (let [time (max (:time context) next-check)
            process (gen/thread->process context worker)]
        [(gen/fill-in-op {:f :ensure-snapshot :time time :process process} context)
         (assoc this :next-check (+ time snapshot-check-interval))])
      [:pending this]))

  (update [this _ context event]
    (if (and (= :nemesis (:process event))
             (= :info (:type event))
             (= :start (:f event))
             (map? (:value event))
             (some #{:ready} (vals (:value event))))
      (assoc this :next-check (:time context))
      this)))

(defn snapshot-generator [worker]
  (->SnapshotGenerator worker 0))

(defn wrap-cache-loss-kill [original-nemesis database]
  (reify
    nem/Reflection
    (fs [_] (nem/fs original-nemesis))

    nem/Nemesis
    (setup! [_ test]
      (wrap-cache-loss-kill (nem/setup! original-nemesis test) database))

    (invoke! [_ test op]
      (if (= :kill (:f op))
        (let [nodes (nc/db-nodes test database (:value op))
              result (c/on-nodes test nodes
                                 (fn [test node]
                                   (db/kill-with-cache-loss! database test node)))]
          (assoc op :value result))
        (nem/invoke! original-nemesis test op)))

    (teardown! [_ test]
      (nem/teardown! original-nemesis test))))
