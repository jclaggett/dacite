(ns dacite.store.slot-test
  "Reserved root slot tests on the JVM.

   The bodies are `dacite.store.slot-checks`. nbb runs the same checks
   (`npm run store-units:test`). One deftest each."
  (:require [clojure.test :refer [deftest is]]
            [dacite.store-test :as store-test]
            [dacite.store.check :as check]
            [dacite.store :as store]
            [dacite.store.slot :as slot]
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
(deftest cas-slot-alone-does-not-keep-watch-tables (run-check "cas-slot-alone-does-not-keep-watch-tables"))
(deftest add-then-remove-watch-restores-watch-tables (run-check "add-then-remove-watch-restores-watch-tables"))
(deftest file-slot-lives-in-root-edn (run-check "file-slot-lives-in-root-edn"))
(deftest rooted-and-lens-share-the-slot (run-check "rooted-and-lens-share-the-slot"))
(deftest mem-slot-bytes-cas-by-value (run-check "mem-slot-bytes-cas-by-value"))
(deftest file-slot-bytes-cas-by-value (run-check "file-slot-bytes-cas-by-value"))
(deftest lmdb-slot-bytes-cas-by-value (run-check "lmdb-slot-bytes-cas-by-value"))
(deftest slot-value-sets-match-one-to-one (run-check "slot-value-sets-match-one-to-one"))

(deftest every-check-has-a-deftest
  (is (= (set (keys checks/checks))
         (disj (set (map #(-> % meta :name str)
                         (filter #(-> % meta :test) (vals (ns-interns 'dacite.store.slot-test)))))
               "every-check-has-a-deftest"
                                "watch-add-racing-last-remove-is-not-lost"))
      "slot_checks.cljc and this file list the same tests"))

(deftest watch-add-racing-last-remove-is-not-lost
  ;; JVM only: real threads. Each round removes the last watch of a store
  ;; while another thread adds a watch to the same store. The added watch
  ;; must be registered afterwards, whichever wins the race.
  (let [rounds 3000
        lost (atom 0)]
    (dotimes [_ rounds]
      (let [st (store/mem-store)
            seen (atom 0)
            start (java.util.concurrent.CountDownLatch. 1)]
        (slot/add-slot-watch st :old (fn [& _]))
        (let [remover (future (.await start) (slot/remove-slot-watch st :old))
              adder (future (.await start)
                            (slot/add-slot-watch st :new (fn [& _] (swap! seen inc))))]
          (.countDown start)
          @remover
          @adder)
        (slot/cas-slot! st nil :v)
        (when (zero? @seen) (swap! lost inc))
        (slot/remove-slot-watch st :new)))
    (is (zero? @lost) (str lost " of " rounds " added watches were lost"))))
