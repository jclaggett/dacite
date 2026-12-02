(ns dacite.examples.value-explorer-test
  "Value Browser explorer layout on the JVM.

   The bodies are `dacite.examples.value-explorer-checks`; nbb runs the same
   checks (`npm run examples:test`). One deftest each."
  (:require [clojure.test :refer [deftest is]]
            [dacite.store.check :as check]
            [dacite.examples.value-explorer-checks :as checks]))

(defn- run-check
  "Run the check called `name`: no problems, and quick."
  [name]
  (let [{:keys [ms problems]} (check/run-one checks/checks {} name)]
    (is (empty? problems) (pr-str problems))
    (is (<= ms check/max-ms) (str name " took " ms " ms"))))

(deftest labels-are-nameified
  (run-check "labels-are-nameified"))

(deftest paths-step-into-values-and-keys
  (run-check "paths-step-into-values-and-keys"))

(deftest reroot-and-nav-bar
  (run-check "reroot-and-nav-bar"))

(deftest detail-splits-a-compound-key
  (run-check "detail-splits-a-compound-key"))

(deftest cap-and-overflow-row
  (run-check "cap-and-overflow-row"))

(deftest stale-explorer-copy-is-ignored
  (run-check "stale-explorer-copy-is-ignored"))

(deftest every-check-has-a-deftest
  (is (= (set (keys checks/checks))
         (disj (set (map #(-> % meta :name str)
                         (filter #(-> % meta :test) (vals (ns-interns 'dacite.examples.value-explorer-test)))))
               "every-check-has-a-deftest"))
      "examples/value_explorer_checks.cljc and this file list the same tests"))
