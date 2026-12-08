(ns jepsen.orioledb.forced-eviction
  (:require [jepsen.checker :as checker]
            [jepsen.client :as client]
            [jepsen.generator :as gen]
            [jepsen.generator.context :as context]
            [jepsen.history :as h]
            [jepsen.postgres.client :as pg]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs])
  (:import (java.sql Connection SQLException)
           (java.util Random)))

; examples: interval = 30, time-limit = 95 => 15, 45, 75
;           interval = 30, time-limit = 10 => 5
(defn- action-slots [{:keys [nemesis-interval time-limit]}]
  (range (/ (min nemesis-interval time-limit)
            2)
         time-limit
         nemesis-interval))

(defn actions [targets]
  (cond-> []
    (targets :main) (conj :main)
    (targets :undo) (conj :row :page)))

(defrecord EvictionGenerator [action slots cutoff]
  gen/Generator
  (op [this _ ctx]
    (let [now (:time ctx)]
      (when (< now cutoff)
        ;; Jepsen asks again after waiting for a future op. Keep the latest
        ;; due slot on that second poll, but never replay a backlog of slots.
        (when-let [slots (seq (drop (count (take-while #(<= % now) (rest slots))) slots))]
          (let [op (gen/fill-in-op {:f :force-eviction
                                    :value {:target action}
                                    :time (max now (first slots))} ctx)]
            (if (= :pending op)
              [:pending this]
              [op (assoc this :slots (next slots))]))))))
  (update [this _ _ _] this))

(defn generator [worker action opts]
  (gen/on-threads #{worker}
                  (->EvictionGenerator action
                                       (map gen/secs->nanos (action-slots opts))
                                       (gen/secs->nanos (:time-limit opts)))))

(defn- lead-nanos [seed kill-time]
  ;; Speculative polls can be discarded. Derive the same lead on each poll
  ;; without using the nemesis RNG or mutating generator state.
  (+ (gen/secs->nanos 0.05)
     (.nextInt (Random. (bit-xor seed kill-time)) 950000001)))

(defrecord BeforeKills [faults workers seed cutoff emitted]
  gen/Generator
  (op [this test ctx]
    (when-let [[fault faults'] (gen/op faults test ctx)]
      (if (= :pending fault)
        [fault (assoc this :faults faults')]
        (let [kill-time (:time fault)
              now (:time ctx)
              worker (when (and (= :kill (:f fault)) (< now kill-time cutoff))
                       (some (fn [[worker _]]
                               (when (and (not (emitted worker))
                                          (context/thread-free? ctx worker))
                                 worker))
                             workers))]
          (if worker
            (let [op (gen/fill-in-op {:f :force-eviction
                                      :process (gen/thread->process ctx worker)
                                      :value {:target (workers worker)}
                                      :time (max now (- kill-time (lead-nanos seed kill-time)))} ctx)]
              ;; Only consume the stock generator's next state when its own op wins.
              [op (assoc this :emitted (conj emitted worker))])
            [fault (assoc this :faults faults' :emitted #{})])))))
  (update [this test ctx event]
    (assoc this :faults (gen/update faults test ctx event))))

(defn before-kills [faults workers time-limit]
  (->BeforeKills faults workers (.nextLong (Random.)) (gen/secs->nanos time-limit) #{}))

(def ^:private main-sql
  (str "SELECT c.relname AS relation, orioledb_evict_pages(c.oid, -1) "
       "FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
       "JOIN pg_am a ON a.oid = c.relam "
       "WHERE n.nspname = 'public' AND c.relkind = 'r' AND a.amname = 'orioledb' "
       "ORDER BY c.relname"))

(def ^:private result-opts {:builder-fn rs/as-unqualified-lower-maps})

(defn- evict-main! [conn]
  (let [relations (mapv :relation (jdbc/execute! conn [main-sql] result-opts))]
    {:status (if (seq relations) :completed :no-relations)
     :relations relations}))

(defn- evict-undo! [conn target]
  (jdbc/execute-one! conn
                     ["SELECT * FROM orioledb_force_undo_eviction(?)" (name target)]
                     result-opts))

(defn- evict! [test op]
  (let [target (get-in op [:value :target])]
    (try
      (with-open [^Connection conn (pg/open test (:data-host test))]
        (let [result (case target
                       :main (evict-main! conn)
                       (:row :page) (evict-undo! conn target))]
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
