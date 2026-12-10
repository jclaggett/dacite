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

(deftest raw-is-below-bytes-for-the-other-target-fixtures
  (run-check "raw-is-below-bytes-for-the-other-target-fixtures"))

(deftest string-vector-is-above-raw
  (run-check "string-vector-is-above-raw"))

(deftest mixed-and-bool-vectors-stay-above-raw
  (run-check "mixed-and-bool-vectors-stay-above-raw"))

(deftest realistic-fixtures-are-portable
  (run-check "realistic-fixtures-are-portable"))

(deftest novelty-is-exactly-known
  (run-check "novelty-is-exactly-known"))

(deftest records-cold-read-over-the-wire
  (run-check "records-cold-read-over-the-wire"))

(deftest records-resync-over-the-wire
  (run-check "records-resync-over-the-wire"))

(deftest records-cold-read-of-the-change
  (run-check "records-cold-read-of-the-change"))

(deftest records-stream-operation-1
  (run-check "records-stream-operation-1"))

(deftest records-stream-operation-2
  (run-check "records-stream-operation-2"))

(deftest text-document-cold-read-over-the-wire
  (run-check "text-document-cold-read-over-the-wire"))

(deftest text-document-resync-over-the-wire
  (run-check "text-document-resync-over-the-wire"))

(deftest text-document-cold-read-of-the-change
  (run-check "text-document-cold-read-of-the-change"))

(deftest text-document-stream-operation-1
  (run-check "text-document-stream-operation-1"))

(deftest text-document-stream-operation-2
  (run-check "text-document-stream-operation-2"))

(deftest time-series-cold-read-over-the-wire
  (run-check "time-series-cold-read-over-the-wire"))

(deftest time-series-resync-over-the-wire
  (run-check "time-series-resync-over-the-wire"))

(deftest time-series-cold-read-of-the-change
  (run-check "time-series-cold-read-of-the-change"))

(deftest time-series-stream-operation-1
  (run-check "time-series-stream-operation-1"))

(deftest time-series-stream-operation-2
  (run-check "time-series-stream-operation-2"))

(deftest nested-config-cold-read-over-the-wire
  (run-check "nested-config-cold-read-over-the-wire"))

(deftest nested-config-resync-over-the-wire
  (run-check "nested-config-resync-over-the-wire"))

(deftest nested-config-cold-read-of-the-change
  (run-check "nested-config-cold-read-of-the-change"))

(deftest nested-config-stream-operation-1
  (run-check "nested-config-stream-operation-1"))

(deftest nested-config-stream-operation-2
  (run-check "nested-config-stream-operation-2"))

(deftest headline-is-cold-overhead-and-bytes-per-edit
  (run-check "headline-is-cold-overhead-and-bytes-per-edit"))

(deftest records-smoke-wire-headline-cold-and-resync
  (run-check "records-smoke-wire-headline-cold-and-resync"))

(deftest records-smoke-wire-headline-stream
  (run-check "records-smoke-wire-headline-stream"))

(deftest text-document-smoke-wire-headline-cold-and-resync
  (run-check "text-document-smoke-wire-headline-cold-and-resync"))

(deftest text-document-smoke-wire-headline-stream
  (run-check "text-document-smoke-wire-headline-stream"))

(deftest time-series-smoke-wire-headline-cold-and-resync
  (run-check "time-series-smoke-wire-headline-cold-and-resync"))

(deftest time-series-smoke-wire-headline-stream
  (run-check "time-series-smoke-wire-headline-stream"))

(deftest nested-config-smoke-wire-headline-cold-and-resync
  (run-check "nested-config-smoke-wire-headline-cold-and-resync"))

(deftest nested-config-smoke-wire-headline-stream-operation-1
  (run-check "nested-config-smoke-wire-headline-stream-operation-1"))

(deftest nested-config-smoke-wire-headline-stream-operation-2
  (run-check "nested-config-smoke-wire-headline-stream-operation-2"))

(deftest payload-must-be-a-positive-integer
  (run-check "payload-must-be-a-positive-integer"))

(deftest dedup-wins-on-the-edge-fixtures
  (run-check "dedup-wins-on-the-edge-fixtures"))

(deftest storage-measures-every-fixture-on-every-backend
  (run-check "storage-measures-every-fixture-on-every-backend"))

(deftest storage-on-the-file-store
  (run-check "storage-on-the-file-store"))

(deftest storage-edit-and-stream-in-memory
  (run-check "storage-edit-and-stream-in-memory"))

(deftest wire-resync-of-the-small-map
  (run-check "wire-resync-of-the-small-map"))

(deftest wire-resync-of-the-large-blob
  (run-check "wire-resync-of-the-large-blob"))

(deftest tables-are-aligned-and-the-run-is-saved
  (run-check "tables-are-aligned-and-the-run-is-saved"))

(deftest every-check-has-a-deftest
  (is (= (set (keys checks/checks))
         (disj (set (map #(-> % meta :name str)
                         (filter #(-> % meta :test) (vals (ns-interns 'dacite.bench.perf-test)))))
               "every-check-has-a-deftest"))
      "bench/perf_checks.cljc and this file list the same tests"))
