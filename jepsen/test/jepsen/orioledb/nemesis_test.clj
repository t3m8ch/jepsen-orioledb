(ns jepsen.orioledb.nemesis-test
  (:require [clojure.test :refer [deftest is]]
            [jepsen.checker :as checker]
            [jepsen.client :as client]
            [jepsen.generator :as gen]
            [jepsen.generator.context :as ctx]
            [jepsen.history :as h]
            [jepsen.postgres.client :as pg]
            [next.jdbc :as jdbc]
            [jepsen.orioledb.nemesis :as orioledb-nemesis])
  (:import (java.lang.reflect InvocationHandler Proxy)
           (java.sql Connection SQLException)))

(defn- snapshot-connection [calls rollback-error close-error]
  (Proxy/newProxyInstance
   (.getClassLoader Connection)
   (into-array Class [Connection])
   (reify InvocationHandler
     (invoke [_ _ method _]
       (case (.getName method)
         ("setAutoCommit" "setReadOnly" "setTransactionIsolation") nil
         "rollback" (do (swap! calls conj :rollback)
                        (when rollback-error (throw rollback-error)))
         "close" (do (swap! calls conj :close)
                     (when close-error (throw close-error))))))))

(deftest snapshot-reacquires-without-replacing-live-transactions
  (let [calls (atom [])
        live (atom nil)
        opens (atom 0)
        test {:data-host "db"}
        worker (client/open! (orioledb-nemesis/snapshot-client client/noop) test "db")
        ensure! #(client/invoke! worker test {:type :invoke :f :ensure-snapshot})]
    (with-redefs [pg/open (fn [_ host]
                            (is (= "db" host))
                            (case (swap! opens inc)
                              2 (throw (SQLException. "Unavailable" "08001"))
                              (let [conn (snapshot-connection calls nil nil)]
                                (reset! live conn)
                                conn)))
                  jdbc/execute-one! (fn [conn _]
                                      (when-not (identical? conn @live)
                                        (throw (SQLException. "Connection lost" "08006"))))]
      (is (= :acquired (:value (ensure!))))
      (is (= :retained (:value (ensure!))))
      (is (= 1 @opens))
      (reset! live nil)
      (is (= {:type :fail :f :ensure-snapshot :value :failed
              :error {:sql-state "08001" :message "Unavailable"}}
             (ensure!)))
      (is (= [:close] @calls))
      (is (= :acquired (:value (ensure!))))
      (reset! live nil)
      (is (= :acquired (:value (ensure!))))
      (is (= :retained (:value (ensure!))))
      (client/close! worker test)
      (is (= [:close :close :rollback :close] @calls)))))

(deftest snapshot-timeline-checks-at-start-periodically-and-on-ready
  (let [test {:concurrency 2}
        context (gen/context test)
        g (orioledb-nemesis/snapshot-generator 1)
        [startup g] (gen/op g test context)
        [periodic _] (gen/op g test context)
        event {:process :nemesis :type :info :f :start :value {"db" :ready}}
        at-restart (assoc context :time 1000000000)
        [after-ready _] (gen/op (gen/update g test at-restart event) test at-restart)
        [after-failed _] (gen/op (gen/update g test at-restart (assoc event :value nil))
                                 test at-restart)]
    (is (= 1 (:process startup)))
    (is (= 0 (:time startup)))
    (is (= 2000000000 (:time periodic)))
    (is (= 1000000000 (:time after-ready)))
    (is (= 2000000000 (:time after-failed)))
    (is (= :pending (first (gen/op g test (ctx/busy-thread at-restart 1000000000 1)))))))

(deftest closing-snapshot-worker-tolerates-disconnect-and-clears-state
  (doseq [sql-state ["08003" "08006"]]
    (let [calls (atom [])
          conn (snapshot-connection calls (SQLException. "Connection lost" sql-state) nil)
          worker (client/open! (orioledb-nemesis/snapshot-client client/noop) {} "db")]
      (with-redefs [pg/open (constantly conn) jdbc/execute-one! (constantly nil)]
        (client/invoke! worker {} {:f :ensure-snapshot})
        (client/close! worker {})
        (client/close! worker {})
        (is (= [:rollback :close] @calls))))))

(deftest snapshot-acquisition-closes-a-connection-when-the-first-query-fails
  (let [calls (atom [])
        conn (snapshot-connection calls nil nil)
        worker (client/open! (orioledb-nemesis/snapshot-client client/noop) {} "db")]
    (with-redefs [pg/open (constantly conn)
                  jdbc/execute-one! (fn [_ _] (throw (SQLException. "Not ready" "57P03")))]
      (is (= :failed (:value (client/invoke! worker {} {:f :ensure-snapshot}))))
      (client/close! worker {})
      (is (= [:close] @calls)))))

(deftest snapshot-coverage-is-reported-separately-from-workload-validity
  (let [delegate (reify checker/Checker
                   (check [_ _ history _]
                     (is (= [:append] (mapv :f history)))
                     {:valid? true :workload {:valid? true}}))
        checker (orioledb-nemesis/snapshot-checker delegate)]
    (doseq [[outcomes valid?] [[[:failed] :unknown]
                               [[:failed :acquired :retained] true]]]
      (let [history (h/history (into [{:type :invoke :process 0 :f :append}]
                                     (map (fn [value] {:type (if (= :failed value) :fail :ok)
                                                       :process 1 :f :ensure-snapshot :value value}))
                                     outcomes))
            result (checker/check checker {} history {})]
        (is (= valid? (:valid? result)))
        (is (= (assoc (frequencies outcomes) :valid? valid?) (:snapshot result)))
        (is (= {:valid? true} (:workload result)))))))
