(ns dacite.peer.literal-test
  "The responder's literals and the client's roots-only acks, on the JVM.

   The bodies are `dacite.peer.literal-checks`; nbb runs the same checks
   (`npm run peer:test`). One deftest each."
  (:require [clojure.test :refer [deftest is]]
            [dacite.store.check :as check]
            [dacite.peer.literal-checks :as checks]))

(defn- run-check
  "Run the check called `name`: no problems, and quick."
  [name]
  (let [{:keys [ms problems]} (check/run-one checks/checks {} name)]
    (is (empty? problems) (pr-str problems))
    (is (<= ms check/max-ms) (str name " took " ms " ms"))))

(deftest cold-fetch-sends-a-literal
  (run-check "cold-fetch-sends-a-literal"))

(deftest a-literal-with-the-wrong-hash-is-rejected
  (run-check "a-literal-with-the-wrong-hash-is-rejected"))

(deftest a-resync-keeps-node-items-where-the-peer-holds-children
  (run-check "a-resync-keeps-node-items-where-the-peer-holds-children"))

(deftest acks-name-only-the-requested-roots
  (run-check "acks-name-only-the-requested-roots"))

(deftest a-literal-records-every-node-it-realizes
  (run-check "a-literal-records-every-node-it-realizes"))

(deftest the-root-is-sent-even-when-the-peer-holds-all-of-it
  (run-check "the-root-is-sent-even-when-the-peer-holds-all-of-it"))

(deftest a-value-over-the-cap-is-node-items-with-small-literals
  (run-check "a-value-over-the-cap-is-node-items-with-small-literals"))

(deftest a-value-under-the-cap-is-a-literal
  (run-check "a-value-under-the-cap-is-a-literal"))

(deftest a-large-value-is-node-items-by-default
  (run-check "a-large-value-is-node-items-by-default"))

(deftest the-responder-cap-option-flips-the-behavior
  (run-check "the-responder-cap-option-flips-the-behavior"))

(deftest a-literal-is-credited-only-with-what-the-receiver-stores
  (run-check "a-literal-is-credited-only-with-what-the-receiver-stores"))

(deftest done-needs-the-roots-tree
  (run-check "done-needs-the-roots-tree"))

(deftest every-check-has-a-deftest
  (is (= (set (keys checks/checks))
         (disj (set (map #(-> % meta :name str)
                         (filter #(-> % meta :test) (vals (ns-interns 'dacite.peer.literal-test)))))
               "every-check-has-a-deftest"))
      "peer/literal_checks.cljc and this file list the same tests"))
