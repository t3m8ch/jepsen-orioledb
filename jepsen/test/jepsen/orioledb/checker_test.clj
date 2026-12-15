(ns jepsen.orioledb.checker-test
  (:require [clojure.test :refer [deftest is]]
            [jepsen.checker :as checker]
            [jepsen.orioledb.checker :as orioledb-checker]
            [jepsen.store :as store]))

(deftest instrumentation-checks-even-incomplete-reports
  (let [log (java.io.File/createTempFile "instrumentation" ".log")
        check #(checker/check (orioledb-checker/instrumentation-checker)
                              {:instrumentation % :nodes ["n1"]} [] {})]
    (try
      (with-redefs [store/path (constantly log)]
        (is (true? (:valid? (check :sanitize))))
        (is (= :unknown (:valid? (check :valgrind))))
        (doseq [message ["Invalid read of size 4" "Conditional jump or move depends on uninitialised value(s)"
                         "ERROR SUMMARY: 1 errors" "   at 0x123: func (file.c:1)"]]
          (spit log (str "==00:00:00:00.010 123== " message))
          (is (false? (:valid? (check :valgrind))) message))
        (spit log "==123== ERROR SUMMARY: 0 errors from 0 contexts\n==124== Command: /bin/postgres")
        (is (true? (:valid? (check :valgrind))))
        (doseq [tool ["asan" "ubsan"]]
          (spit log (str "==> " tool ".log.42 <==\n"))
          (is (false? (:valid? (check :sanitize)))))
        (.delete log)
        (is (= :unknown (:valid? (check :sanitize))))
        (is (true? (:valid? (check :none)))))
      (finally (.delete log)))))

(deftest loss-checker-requires-confirmation-for-each-kill
  (let [check #(checker/check (orioledb-checker/lose-unfsynced-writes-checker)
                              {:lose-unfsynced-writes true} % {})
        dispatch {:type :info :process :nemesis :f :kill :value :all}
        confirmed (assoc dispatch :value {"n1" :cache-cleared})
        failed (assoc dispatch :error "timeout")]
    (is (= {:valid? true :confirmed 1 :unconfirmed 0} (check [dispatch confirmed])))
    (is (= {:valid? false :confirmed 1 :unconfirmed 1}
           (check [dispatch confirmed dispatch failed])))
    (is (false? (:valid? (check [dispatch]))))
    (is (false? (:valid? (check []))))))
