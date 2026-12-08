(ns jepsen.orioledb.forced-eviction-test
  (:require [clojure.test :refer [deftest is]]
            [jepsen.client :as client]
            [jepsen.generator :as gen]
            [jepsen.generator.context :as ctx]
            [jepsen.orioledb.forced-eviction :as eviction]
            [jepsen.postgres.client :as pg]
            [next.jdbc :as jdbc])
  (:import (java.sql SQLException)))

(deftest default-eviction-interval-is-independent-of-the-nemesis
  (let [opts {:nemesis-interval 5 :time-limit 95}
        context (gen/context {:concurrency 2})]
    (loop [g (eviction/generator 1 :row opts)
           expected [30 60 90]]
      (if-let [t (first expected)]
        (let [[op g] (gen/op g {} context)]
          (is (= [1 :force-eviction {:target :row} (gen/secs->nanos t)]
                 ((juxt :process :f :value :time) op)))
          (recur g (next expected)))
        (is (nil? (gen/op g {} context)))))
    (let [g (eviction/generator 1 :main opts)]
      (is (= :pending (first (gen/op g {} (ctx/busy-thread context 0 1)))))
      (is (nil? (gen/op g {} (assoc context :time (gen/secs->nanos 95))))))))

(deftest explicit-eviction-interval-overrides-the-default
  (let [context (gen/context {:concurrency 2})]
    (doseq [[interval expected] [[10 [10 20 30 40 50]]
                                 [20 [20 40]]
                                 [60 []]
                                 [90 []]]]
      (let [opts {:nemesis-interval 60 :eviction-interval interval :time-limit 60}]
        (loop [g (eviction/generator 1 :row opts)
               slots (seq expected)]
          (let [[op next-g] (gen/op g {} context)]
            (if slots
              (do (is (= (gen/secs->nanos (first slots)) (:time op)))
                  (recur next-g (next slots)))
              (is (nil? op)))))))))

(deftest eviction-skips-missed-slots
  (let [context (gen/context {:concurrency 2})
        g (eviction/generator 1 :row {:time-limit 95})
        [future _] (gen/op g {} context)
        now (inc (:time future))
        [due g] (gen/op g {} (assoc context :time now))
        later (gen/secs->nanos 91)
        [last-op g] (gen/op g {} (assoc context :time later))]
    (is (= (gen/secs->nanos 30) (:time future)))
    (is (= now (:time due)))
    (is (= later (:time last-op)))
    (is (nil? (gen/op g {} (assoc context :time later))))))

(deftest default-eviction-schedules-no-slots-when-time-limit-is-at-most-30-seconds
  (let [context (gen/context {:concurrency 2})]
    (doseq [time-limit [10 30]]
      (is (nil? (gen/op (eviction/generator 1 :row {:time-limit time-limit}) {} context))))))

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
