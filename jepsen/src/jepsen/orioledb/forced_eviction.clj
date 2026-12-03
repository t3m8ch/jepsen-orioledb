(ns jepsen.orioledb.forced-eviction
  (:require [jepsen.checker :as checker]
            [jepsen.client :as client]
            [jepsen.generator :as gen]
            [jepsen.history :as h]
            [jepsen.postgres.client :as pg]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs])
  (:import (java.sql Connection SQLException)))

(defn kill-slots [{:keys [nemesis-interval time-limit]}]
  (range nemesis-interval time-limit nemesis-interval))

(defn kill-generator [opts]
  (mapcat (fn [slot]
            [(gen/once (fn [_ ctx]
                         {:type :info :f :kill :value :all
                          :time (max (:time ctx) (gen/secs->nanos slot))}))
             {:type :info :f :start :value :all}])
          (kill-slots opts)))

(defn- action-slots [{:keys [nemesis-interval time-limit nemesis] :as opts}]
  (let [near (min 0.05 (/ nemesis-interval 10))
        early (min 3 (/ nemesis-interval 4))]
    (if (= #{:kill} (set nemesis))
      (->> (map + (kill-slots opts) (cycle [(- near) near (- early)]))
           (take-while #(< % time-limit)))
      (range (/ (min nemesis-interval time-limit) 2) time-limit nemesis-interval))))

(defn actions [targets]
  (cond-> []
    (targets :main) (conj :main)
    (targets :undo) (conj :row :page)))

(defrecord EvictionGenerator [action slots cutoff]
  gen/Generator
  (op [this _ ctx]
    (when (and (seq slots) (< (:time ctx) cutoff))
      (let [slots (loop [slots slots]
                    (if (and (next slots) (<= (second slots) (:time ctx)))
                      (recur (next slots))
                      slots))
            op (gen/fill-in-op {:f :force-eviction :value {:target action}
                                :time (max (:time ctx) (first slots))} ctx)]
        (if (= :pending op)
          [:pending this]
          [op (assoc this :slots (next slots))]))))
  (update [this _ _ _] this))

(defn generator [worker action opts]
  (gen/on-threads #{worker}
                  (->EvictionGenerator action (map gen/secs->nanos (action-slots opts))
                                       (gen/secs->nanos (:time-limit opts)))))

(def ^:private main-sql
  (str "SELECT c.relname AS relation, orioledb_evict_pages(c.oid, -1) "
       "FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
       "JOIN pg_am a ON a.oid = c.relam "
       "WHERE n.nspname = 'public' AND c.relkind = 'r' AND a.amname = 'orioledb' "
       "ORDER BY c.relname"))

(defn- evict! [test op]
  (let [target (get-in op [:value :target])
        result-opts {:builder-fn rs/as-unqualified-lower-maps}]
    (try
      (with-open [^Connection conn (pg/open test (:data-host test))]
        (let [result (if (= :main target)
                       (let [relations (mapv :relation (jdbc/execute! conn [main-sql] result-opts))]
                         {:status (if (seq relations) :completed :no-relations)
                          :relations relations})
                       (jdbc/execute-one! conn
                                          ["SELECT * FROM orioledb_force_undo_eviction(?)" (name target)]
                                          result-opts))]
          (assoc op :type :ok :value (assoc result :target target))))
      (catch SQLException e
        ;; A disconnect may mean some eviction already happened. Only the
        ;; request's failure to return a result is known.
        (assoc op :type :fail
               :value {:target target :status :no-result}
               :error {:sql-state (.getSQLState e) :message (.getMessage e)})))))

(defrecord EvictionClient [delegate workload]
  client/Client
  (open! [this test node]
    (assoc this :workload (delay (client/open! delegate test node))))
  (setup! [_ test] (client/setup! @workload test))
  (teardown! [_ test] (client/teardown! @workload test))
  (invoke! [_ test op]
    (if (= :force-eviction (:f op))
      (evict! test op)
      (client/invoke! @workload test op)))
  (close! [_ test]
    (when (realized? workload)
      (when-let [opened (try @workload (catch Exception _ nil))]
        (client/close! opened test)))))

(defn wrap-client [delegate]
  (->EvictionClient delegate nil))

(defn wrap-checker [delegate]
  (reify checker/Checker
    (check [_ test history opts]
      ;; Keep eviction in the stored history, but not in workload statistics.
      (checker/check delegate test (h/filter #(not= :force-eviction (:f %)) history) opts))))
