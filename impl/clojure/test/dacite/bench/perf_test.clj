(ns dacite.bench.perf-test
  "The storage and wire baselines at trivial sizes (the JVM side).

   The bodies are `dacite.bench.perf-checks`; nbb runs the same checks (`npm
   run examples:test`). One deftest each."
  (:require [clojure.test :refer [deftest is]]
            [dacite.store.check :as check]
            [dacite.bench.perf-checks :as checks]))

(defn- run-check
  "Run the check called `name`: no problems, and quick."
  [name]
  (let [{:keys [ms problems]} (check/run-one checks/checks {} name)]
    (is (empty? problems) (pr-str problems))
    (is (<= ms check/max-ms) (str name " took " ms " ms"))))

(deftest fixtures-are-deterministic
  (run-check "fixtures-are-deterministic"))

(deftest raw-is-the-leaf-only-encoding
  (run-check "raw-is-the-leaf-only-encoding"))

(deftest leaf-sizes-match-the-encoder
  (run-check "leaf-sizes-match-the-encoder"))

(deftest raw-is-the-same-on-every-host
  (run-check "raw-is-the-same-on-every-host"))

(deftest raw-is-below-bytes-except-on-edge-fixtures
  (run-check "raw-is-below-bytes-except-on-edge-fixtures"))

(deftest string-vector-is-above-raw
  (run-check "string-vector-is-above-raw"))

(deftest mixed-and-bool-vectors-stay-above-raw
  (run-check "mixed-and-bool-vectors-stay-above-raw"))

(deftest realistic-fixtures-are-portable
  (run-check "realistic-fixtures-are-portable"))

(deftest novelty-is-exactly-known
  (run-check "novelty-is-exactly-known"))

(deftest records-sync-every-edit
  (run-check "records-sync-every-edit"))

(deftest text-document-syncs-every-edit
  (run-check "text-document-syncs-every-edit"))

(deftest time-series-syncs-every-edit
  (run-check "time-series-syncs-every-edit"))

(deftest nested-config-syncs-every-edit
  (run-check "nested-config-syncs-every-edit"))

(deftest worst-rows-are-the-headline
  (run-check "worst-rows-are-the-headline"))

(deftest dedup-wins-on-the-edge-fixtures
  (run-check "dedup-wins-on-the-edge-fixtures"))

(deftest storage-measures-every-fixture-on-every-backend
  (run-check "storage-measures-every-fixture-on-every-backend"))

(deftest wire-resync-moves-less-than-a-cold-read
  (run-check "wire-resync-moves-less-than-a-cold-read"))

(deftest tables-are-aligned-and-the-run-is-saved
  (run-check "tables-are-aligned-and-the-run-is-saved"))

(deftest every-check-has-a-deftest
  (is (= (set (keys checks/checks))
         (disj (set (map #(-> % meta :name str)
                         (filter #(-> % meta :test) (vals (ns-interns 'dacite.bench.perf-test)))))
               "every-check-has-a-deftest"))
      "bench/perf_checks.cljc and this file list the same tests"))
