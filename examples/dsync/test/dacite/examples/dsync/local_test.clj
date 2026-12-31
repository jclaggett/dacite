(ns dacite.examples.dsync.local-test
  "dsync slice 1 tests on the JVM.

   The bodies are `dacite.examples.dsync.checks`. nbb runs the same checks
   (`npm run dsync:test`). One deftest each."
  (:require [clojure.test :refer [deftest is]]
            [dacite.store.check :as check]
            [dacite.examples.dsync.checks :as checks]))

(defn- run-check
  "Run the check called `name`: no problems, and quick."
  [name]
  (let [{:keys [ms problems]} (check/run-one checks/checks checks/env name)]
    (is (empty? problems) (pr-str problems))
    (is (<= ms check/max-ms) (str name " took " ms " ms"))))

(deftest dsync-file-round-trip (run-check "dsync-file-round-trip"))
(deftest dsync-lmdb-round-trip (run-check "dsync-lmdb-round-trip"))
(deftest dsync-file-second-sync-touches-only-changes (run-check "dsync-file-second-sync-touches-only-changes"))
(deftest dsync-lmdb-second-sync-touches-only-changes (run-check "dsync-lmdb-second-sync-touches-only-changes"))
(deftest dsync-file-file-dir-swaps-and-stale-seq (run-check "dsync-file-file-dir-swaps-and-stale-seq"))
(deftest dsync-lmdb-file-dir-swaps-and-stale-seq (run-check "dsync-lmdb-file-dir-swaps-and-stale-seq"))

(deftest dsync-export-rejects-unsafe-names (run-check "dsync-export-rejects-unsafe-names"))

(deftest dsync-file-published-tree-survives-root-write (run-check "dsync-file-published-tree-survives-root-write"))
(deftest dsync-lmdb-published-tree-survives-root-write (run-check "dsync-lmdb-published-tree-survives-root-write"))

(deftest dsync-zero-filled-file-round-trip (run-check "dsync-zero-filled-file-round-trip"))

(deftest dsync-cli-copy (run-check "dsync-cli-copy"))
(deftest dsync-cli-copy-repairs-dst-drift (run-check "dsync-cli-copy-repairs-dst-drift"))
(deftest dsync-cli-copy-keeps-replaced-file (run-check "dsync-cli-copy-keeps-replaced-file"))
(deftest dsync-cli-copy-refuses-overlapping-paths (run-check "dsync-cli-copy-refuses-overlapping-paths"))

(deftest dsync-cli-copy-refuses-unrecorded-dst (run-check "dsync-cli-copy-refuses-unrecorded-dst"))
(deftest dsync-cli-copy-recreated-path-keeps-conflict (run-check "dsync-cli-copy-recreated-path-keeps-conflict"))
(deftest dsync-cli-copy-removes-dangling-symlinks (run-check "dsync-cli-copy-removes-dangling-symlinks"))
(deftest every-check-has-a-deftest
  (is (= (set (keys checks/checks))
         (disj (set (map #(-> % meta :name str)
                         (filter #(-> % meta :test) (vals (ns-interns 'dacite.examples.dsync.local-test)))))
               "every-check-has-a-deftest"))
      "checks.cljc and this file list the same tests"))
