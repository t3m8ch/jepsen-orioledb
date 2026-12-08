(ns jepsen.orioledb.forced-eviction-test
  (:require [clojure.test :refer [deftest is]]
            [jepsen.client :as client]
            [jepsen.generator :as gen]
            [jepsen.generator.context :as ctx]
            [jepsen.orioledb.forced-eviction :as eviction]
            [jepsen.postgres.client :as pg]
            [next.jdbc :as jdbc])
  (:import (java.sql SQLException)))

(deftest eviction-runs-on-its-own-interval
  (let [opts {:nemesis-interval 30 :time-limit 95}
        context (gen/context {:concurrency 2})]
    (loop [g (eviction/generator 1 :row opts)
           expected [15 45 75]]
      (if-let [t (first expected)]
        (let [[op g] (gen/op g {} context)]
          (is (= [1 :force-eviction {:target :row} (gen/secs->nanos t)]
                 ((juxt :process :f :value :time) op)))
          (recur g (next expected)))
        (is (nil? (gen/op g {} context)))))
    (let [g (eviction/generator 1 :main opts)]
      (is (= :pending (first (gen/op g {} (ctx/busy-thread context 0 1)))))
      (is (nil? (gen/op g {} (assoc context :time (gen/secs->nanos 95))))))))

(deftest eviction-skips-missed-slots
  (let [context (gen/context {:concurrency 2})
        g (eviction/generator 1 :row {:nemesis-interval 30 :time-limit 95})
        [future _] (gen/op g {} context)
        now (inc (:time future))
        [due g] (gen/op g {} (assoc context :time now))
        later (gen/secs->nanos 76)
        [last-op g] (gen/op g {} (assoc context :time later))]
    (is (= (gen/secs->nanos 15) (:time future)))
    (is (= now (:time due)))
    (is (= later (:time last-op)))
    (is (nil? (gen/op g {} (assoc context :time later))))))

(deftest short-run-still-schedules-eviction
  (let [context (gen/context {:concurrency 2})
        g (eviction/generator 1 :row {:nemesis-interval 30 :time-limit 10})
        [op g] (gen/op g {} context)]
    (is (= (gen/secs->nanos 5) (:time op)))
    (is (nil? (gen/op g {} context)))))

(defn- scheduled-faults []
  (gen/nemesis [{:type :info :f :kill :value :all :time (gen/secs->nanos 2)}
                {:type :info :f :start :value :all :time (gen/secs->nanos 3)}
                {:type :info :f :kill :value :all :time (gen/secs->nanos 5)}]))

(deftest eviction-precedes-the-unmodified-stock-operations
  (let [context (gen/context {:concurrency 2})
        g (eviction/before-kills (scheduled-faults) {0 :row 1 :page} 10)
        [a _] (gen/op g {} context)
        [a-again next-g] (gen/op g {} context)
        [b next-g] (gen/op next-g {} (assoc context :time (:time a)))
        [kill next-g] (gen/op next-g {} (assoc context :time (:time b)))
        [start next-g] (gen/op next-g {} context)
        [c _] (gen/op next-g {} context)
        [stock-kill stock-g] (gen/op (scheduled-faults) {} context)
        [stock-start _] (gen/op stock-g {} context)]
    (is (= a a-again))
    (is (= [:force-eviction :force-eviction :force-eviction] (mapv :f [a b c])))
    (is (= #{:row :page} (set (map #(get-in % [:value :target]) [a b]))))
    (is (= (:time a) (:time b)))
    (is (<= (gen/secs->nanos 0.05) (- (:time kill) (:time a)) (gen/secs->nanos 1)))
    (is (< (:time start) (:time c) (gen/secs->nanos 5)))
    (is (= [stock-kill stock-start] [kill start]))))

(deftest immediate-kills-and-busy-workers-do-not-delay-the-nemesis
  (let [context (gen/context {:concurrency 1})
        g (eviction/before-kills (scheduled-faults) {0 :row} 10)
        busy (ctx/busy-thread context 0 0)]
    (doseq [context [busy (assoc context :time (gen/secs->nanos 2))]]
      (is (= [:kill (gen/secs->nanos 2)]
             ((juxt :f :time) (first (gen/op g {} context))))))))

(deftest selected-actions-report-results-and-disconnections
  (let [closed (atom 0)
        conn (reify java.sql.Connection (close [_] (swap! closed inc)))
        worker (client/open! (eviction/wrap-client nil) {} "mgmt")
        main {:f :force-eviction :value {:target :main}}
        undo {:f :force-eviction :value {:target :row}}
        test {:data-host "data"}]
    (with-redefs [pg/open (fn [_ host] (is (= "data" host)) conn)
                  jdbc/execute! (fn [_ [sql] _]
                                  (is (re-find #"orioledb_evict_pages\(c.oid, -1\)" sql))
                                  [{:relation "txn0"} {:relation "txn1"}])
                  jdbc/execute-one! (fn [_ query _]
                                      (is (= ["SELECT * FROM orioledb_force_undo_eviction(?)" "row"] query))
                                      {:status "transferred" :freed_bytes 24 :transferred_bytes 16})]
      (is (= {:target :main :status :completed :relations ["txn0" "txn1"]}
             (:value (client/invoke! worker test main))))
      (is (= {:target :row :status "transferred" :freed_bytes 24 :transferred_bytes 16}
             (:value (client/invoke! worker test undo))))
      (with-redefs [jdbc/execute-one! (fn [& _] (throw (SQLException. "connection lost" "08006")))]
        (is (= {:f :force-eviction :type :fail :value {:target :row :status :no-result}
                :error {:sql-state "08006" :message "connection lost"}}
               (client/invoke! worker test undo)))))
    (is (= 3 @closed))
    (client/close! worker test)))
