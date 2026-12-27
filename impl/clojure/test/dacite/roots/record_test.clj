(ns dacite.roots.record-test
  "Signed root record tests on the JVM.

   The bodies are `dacite.roots.record-checks`. nbb runs the same checks
   (`npm run store-units:test`). One deftest each."
  (:require [clojure.test :refer [deftest is]]
            [dacite.store-test :as store-test]
            [dacite.store.check :as check]
            [dacite.roots.record-checks :as checks]))

(defn- run-check
  "Run the check called `name`: no problems, and quick."
  [name]
  (let [{:keys [ms problems]} (check/run-one checks/checks store-test/env name)]
    (is (empty? problems) (pr-str problems))
    (is (<= ms check/max-ms) (str name " took " ms " ms"))))

(deftest ed25519-sign-and-verify (run-check "ed25519-sign-and-verify"))
(deftest record-shape-and-signature (run-check "record-shape-and-signature"))
(deftest valid-record-accepted-on-nil-slot (run-check "valid-record-accepted-on-nil-slot"))
(deftest bad-signature-rejected (run-check "bad-signature-rejected"))
(deftest tampered-fields-rejected (run-check "tampered-fields-rejected"))
(deftest seq-equal-or-lower-rejected (run-check "seq-equal-or-lower-rejected"))
(deftest big-seq-compares-as-u64 (run-check "big-seq-compares-as-u64"))
(deftest stored-non-record-counts-as-unset (run-check "stored-non-record-counts-as-unset"))
(deftest file-record-persists (run-check "file-record-persists"))
(deftest lmdb-record-persists (run-check "lmdb-record-persists"))

(deftest file-slot-root-survives-root-commit (run-check "file-slot-root-survives-root-commit"))
(deftest lmdb-slot-root-survives-root-commit (run-check "lmdb-slot-root-survives-root-commit"))

(deftest every-check-has-a-deftest
  (is (= (set (keys checks/checks))
         (disj (set (map #(-> % meta :name str)
                         (filter #(-> % meta :test) (vals (ns-interns 'dacite.roots.record-test)))))
"every-check-has-a-deftest"))
      "record_checks.cljc and this file list the same tests"))
