(ns jepsen.orioledb.checker
  (:require [clojure.java.io :as io]
            [jepsen.checker :as checker]
            [jepsen.store :as store]))

;; Jepsen kills the server before collecting logs. Memcheck can lose its
;; summary, so also match the diagnostics and the first frame of a report.
(def ^:private memcheck-error
  #"==\s+(?:Invalid |Mismatched |Conditional jump|Use of uninitialised|Syscall param|Uninitialised byte|Unaddressable byte|Source and destination overlap|Process terminating|ERROR SUMMARY: [1-9]|at 0x)")

(defn- missing-log? [instrumentation ^java.io.File log]
  (or (not (.isFile log))
      (and (= :valgrind instrumentation)
           (zero? (.length log)))))

(defn- first-error [instrumentation log]
  (with-open [reader (io/reader log)]
    (let [lines (line-seq reader)]
      (first (case instrumentation
               :sanitize lines
               :valgrind (filter #(re-find memcheck-error %) lines))))))

(defn- check-instrumentation [instrumentation log]
  (if (missing-log? instrumentation log)
    {:valid? :unknown :error :missing-instrumentation-log}
    (if-let [error (first-error instrumentation log)]
      {:valid? false :error error}
      {:valid? true})))

(defn instrumentation-checker []
  (reify checker/Checker
    (check [_ {:keys [instrumentation nodes] :as test} _ _]
      (if (#{:sanitize :valgrind} instrumentation)
        (check-instrumentation instrumentation
                               (store/path test (first nodes) "instrumentation.log"))
        {:valid? true :disabled true}))))

(defn lose-unfsynced-writes-checker []
  (reify checker/Checker
    (check [_ test history _]
      (if-not (:lose-unfsynced-writes test)
        {:valid? true :disabled true}
        (let [kills (filter #(and (= :nemesis (:process %))
                                  (= :info (:type %))
                                  (= :kill (:f %)))
                            history)
              ;; Jepsen journals both dispatch and completion as :info.
              attempts (partition-all 2 kills)
              confirmed? (fn [[_ {:keys [error exception value]}]]
                           (and (not error) (not exception) (map? value) (seq value)
                                (every? #{:cache-cleared} (vals value))))
              [confirmed unconfirmed] ((juxt filter remove) confirmed? attempts)]
          {:valid? (and (boolean (seq confirmed)) (empty? unconfirmed))
           :confirmed (count confirmed)
           :unconfirmed (count unconfirmed)})))))
