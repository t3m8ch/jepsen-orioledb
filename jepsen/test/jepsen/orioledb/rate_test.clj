(ns jepsen.orioledb.rate-test
  (:require [clojure.test :refer [deftest is]]
            [jepsen.checker.perf :as perf]
            [jepsen.history :as h]
            [jepsen.orioledb.rate :as rate]
            [jepsen.store :as store]))

(deftest kill-markers-leave-workload-series-unchanged
  (let [op (fn [seconds process type f]
             {:time (* seconds 1000000000) :process process :type type :f f})
        history (h/history [(op 1 0 :invoke :txn)
                            (op 2 :nemesis :info :kill)
                            (op 3 :nemesis :info :kill)
                            (op 4 0 :ok :txn)
                            (op 6 :nemesis :info :start)
                            (op 7 :nemesis :info :start)
                            (op 8 0 :invoke :txn)
                            (op 11 0 :fail :txn)
                            (op 17 :nemesis :info :kill)])
        plots (atom [])
        test {:name "rate-test"}
        opts {:nemeses [{:name "kill" :start #{:kill} :stop #{:start}}]}]
    (with-redefs [perf/plot! #(swap! plots conj %)
                  store/path! (fn [& _] (java.io.File. "rate.png"))]
      (perf/rate-graph! test history opts)
      (rate/plot! test history opts))
    (let [[stock annotated] @plots
          arrows (filter #(= [:set :arrow] (take 2 %)) (:preamble annotated))]
      (is (= (filter #(re-find #"^txn " (:title %)) (:series stock))
             (filter #(re-find #"^txn " (:title %)) (:series annotated))))
      (is (= [2.0 17.0] (map #(first (:xs (nth % 3))) arrows)))
      (is (some #(= "kill invocation" (:title %)) (:series annotated)))
      (is (<= (first (:xrange annotated)) 2.0 17.0 (second (:xrange annotated)))))))
