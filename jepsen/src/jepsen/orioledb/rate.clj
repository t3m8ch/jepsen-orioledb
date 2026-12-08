(ns jepsen.orioledb.rate
  (:require [jepsen.checker :as checker]
            [jepsen.checker.perf :as perf]
            [jepsen.history :as h]
            [jepsen.store :as store]
            [jepsen.util :as util]))

(defn- kill-invocations [history]
  ;; The nemesis worker journals both halves of an operation as :info.
  ;; It runs one operation at a time, so the first entry in each pair is the call.
  (->> history
       (filter #(= :nemesis (:process %)))
       (take-nth 2)
       (filter #(= :kill (:f %)))))

(defn- workload-series [history]
  ;; Match Jepsen 0.3.15's rate-graph!: completions per 10-second bucket,
  ;; plotted at the midpoint, with no bucket whose midpoint exceeds the history.
  (let [dt 10
        t-max (util/nanos->secs (reduce (fn [t op] (max t (:time op))) 0 history))
        times (perf/buckets dt t-max)
        counts (reduce (fn [counts {:keys [f type time]}]
                         (let [bucket (perf/bucket-time dt (util/nanos->secs time))]
                           (update-in counts [f type bucket] (fnil inc 0))))
                       {} (h/remove h/invoke? (h/client-ops history)))
        fs (util/polysort (keys counts))
        points (perf/fs->points fs)]
    (for [f fs, type perf/types
          :let [data (get-in counts [f type])]
          :when data]
      {:title (str (util/name+ f) " " (name type))
       :with 'linespoints
       :linetype (perf/type->color type)
       :pointtype (points f)
       :data (map (fn [t] [t (if-let [n (get data t)] (double (/ n dt)) 0)]) times)})))

(defn plot! [test history {:keys [subdirectory nemeses] :as opts}]
  (let [kills (seq (kill-invocations history))
        series (workload-series history)]
    (if-not (and kills (some (comp seq :data) series))
      (perf/rate-graph! test history opts)
      (let [path (.getCanonicalPath (store/path! test subdirectory "rate.png"))
            plot (perf/with-range {:preamble (perf/rate-preamble test path)
                                   :series series})
            times (map (comp double util/nanos->secs :time) kills)
            [xmin xmax] (:xrange plot)
            ;; Include calls outside the bucket midpoints without adding buckets.
            plot (assoc plot :xrange (perf/broaden-range [(min xmin (apply min times))
                                                          (max xmax (apply max times))]))
            markers [{:name "kill invocation" :color "#444444" :ops kills}]
            nemeses (->> (or nemeses (:nemeses (:plot test)))
                         (map #(cond-> % (contains? (:start %) :kill) (assoc :hidden? true))))]
        (-> (perf/with-nemeses plot history nemeses)
            (update :preamble concat (perf/nemesis-lines plot markers))
            (update :series concat (perf/nemesis-series plot markers))
            perf/plot!)))))

(defn perf-checker [nemeses]
  (let [opts {:nemeses nemeses}]
    (checker/compose
     {:latency-graph (checker/latency-graph opts)
      :rate-graph (reify checker/Checker
                    (check [_ test history check-opts]
                      (plot! test history (merge opts check-opts))
                      {:valid? true}))})))
