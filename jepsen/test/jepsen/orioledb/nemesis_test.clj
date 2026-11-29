(ns jepsen.orioledb.nemesis-test
  (:require [clojure.test :refer [deftest is testing]]
            [jepsen.nemesis :as nem]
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
         "rollback" (do (swap! calls conj :rollback)
                        (when rollback-error (throw rollback-error)))
         "close" (do (swap! calls conj :close)
                     (when close-error (throw close-error))))))))

(deftest snapshot-teardown-tolerates-a-disconnected-session
  (doseq [sqlstate [nil "08003" "08006"]]
    (testing (str "rollback SQLSTATE: " sqlstate)
      (let [calls (atom [])
            error (when sqlstate (SQLException. "Connection lost" sqlstate))
            conn (atom (snapshot-connection calls error nil))
            nemesis (orioledb-nemesis/->HoldSnapshotNemesis conn)]
        (is (nil? (nem/teardown! nemesis {})))
        (is (nil? @conn))
        (is (nil? (nem/teardown! nemesis {})))
        (is (= [:rollback :close] @calls))))))

(deftest snapshot-final-operation-tolerates-a-disconnected-session
  (let [calls (atom [])
        conn (atom (snapshot-connection calls (SQLException. "Connection lost" "08006") nil))
        nemesis (orioledb-nemesis/->HoldSnapshotNemesis conn)]
    (is (= {:f :release-snapshot :value :released}
           (nem/invoke! nemesis {} {:f :release-snapshot})))
    (is (nil? @conn))
    (is (= [:rollback :close] @calls))))

(deftest snapshot-teardown-propagates-unexpected-errors
  (doseq [[rollback-error close-error]
          [[(SQLException. "Unexpected rollback failure" "XX000") nil]
           [nil (SQLException. "Unexpected close failure" "XX000")]]]
    (let [calls (atom [])
          conn (atom (snapshot-connection calls rollback-error close-error))
          nemesis (orioledb-nemesis/->HoldSnapshotNemesis conn)]
      (is (thrown-with-msg? SQLException #"Unexpected .* failure"
                            (nem/teardown! nemesis {})))
      (is (nil? @conn))
      (is (= [:rollback :close] @calls)))))
