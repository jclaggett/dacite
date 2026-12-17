(ns dacite.store.slot-test
  "Reserved root slot tests on the JVM.

   The bodies are `dacite.store.slot-checks`. nbb runs the same checks
   (`npm run store-units:test`). One deftest each."
  (:require [clojure.test :refer [deftest is]]
            [dacite.store-test :as store-test]
            [dacite.store.check :as check]
            [dacite.store.slot-checks :as checks]))

(defn- run-check
  "Run the check called `name`: no problems, and quick."
  [name]
  (let [{:keys [ms problems]} (check/run-one checks/checks store-test/env name)]
    (is (empty? problems) (pr-str problems))
    (is (<= ms check/max-ms) (str name " took " ms " ms"))))

(deftest mem-slot-cas (run-check "mem-slot-cas"))
(deftest mem-slot-hidden-from-store-ops (run-check "mem-slot-hidden-from-store-ops"))
(deftest mem-slot-survives-sweep (run-check "mem-slot-survives-sweep"))
(deftest mem-slot-survives-gc (run-check "mem-slot-survives-gc"))
(deftest slot-watches-fire-on-change (run-check "slot-watches-fire-on-change"))
(deftest lru-slot-never-evicted (run-check "lru-slot-never-evicted"))
(deftest file-slot-cas-and-reopen (run-check "file-slot-cas-and-reopen"))
(deftest lmdb-slot-cas-and-reopen (run-check "lmdb-slot-cas-and-reopen"))
(deftest chunked-slot-survives-retain-inner (run-check "chunked-slot-survives-retain-inner"))
(deftest peer-never-serves-the-slot (run-check "peer-never-serves-the-slot"))
(deftest receiver-refuses-the-zero-key-item (run-check "receiver-refuses-the-zero-key-item"))
(deftest cas-slot-alone-does-not-keep-watch-tables (run-check "cas-slot-alone-does-not-keep-watch-tables"))
(deftest add-then-remove-watch-restores-watch-tables (run-check "add-then-remove-watch-restores-watch-tables"))
(deftest rooted-and-lens-share-the-slot (run-check "rooted-and-lens-share-the-slot"))

(deftest every-check-has-a-deftest
  (is (= (set (keys checks/checks))
         (disj (set (map #(-> % meta :name str)
                         (filter #(-> % meta :test) (vals (ns-interns 'dacite.store.slot-test)))))
               "every-check-has-a-deftest"))
      "slot_checks.cljc and this file list the same tests"))
