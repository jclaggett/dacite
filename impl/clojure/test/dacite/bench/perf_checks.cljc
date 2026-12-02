(ns dacite.bench.perf-checks
  "The performance baselines (`dacite.bench.perf`, `dacite.bench.perf-run`) at
   trivial sizes, so they keep running: the fixtures are deterministic, every
   fixture is measured on every backend and over the wire, a re-sync moves less
   than a cold read, the tables are aligned, and a run is saved as EDN. No timing
   is asserted (the numbers are for people: docs/design/perf-baseline.md). On
   the JVM (`dacite.bench.perf-test`) and on nbb (`npm run examples:test`).
   `is` is `dacite.store.check`."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [dacite.bench.perf :as perf]
            [dacite.bench.perf-run :as run]
            [dacite.store :as store]
            [dacite.store.check :refer [is testing]]
            [dacite.value :as v]))

(defn- hex [x] (store/hash->hex (v/hash x)))

(defn fixtures-are-deterministic
  [_]
  (testing "the generator"
    (is (= (vec (repeatedly 5 (perf/rng 1))) (vec (repeatedly 5 (perf/rng 1)))) "same seed, same numbers")
    (is (not= (vec (repeatedly 5 (perf/rng 1))) (vec (repeatedly 5 (perf/rng 2)))) "another seed, other numbers")
    (is (= (vec (perf/seeded-bytes 40 4)) (vec (perf/seeded-bytes 40 4))) "same bytes"))
  (doseq [fx (perf/fixtures :smoke)]
    (testing (:name fx)
      (let [a (store/mem-store) b (store/mem-store)
            xa ((:build fx) a)]
        (is (= (hex xa) (hex ((:build fx) b))) "the same value every time")
        (is (not= (hex xa) (hex ((:change fx) a xa))) "the change is a different value")))))

(defn storage-measures-every-fixture-on-every-backend
  [_]
  (let [rows (perf/storage-rows :smoke)
        measured (remove :skipped rows)
        names (map :name (perf/fixtures :smoke))]
    (is (= (* (count names) (count (perf/backends))) (count rows)) "a row per fixture and backend")
    (is (every? (fn [be] (= (set names) (set (map :fixture (filter #(= be (:backend %)) measured)))))
                ["mem" "file"])
        "memory and file are measured for every fixture")
    (is (every? #(and (:read-ok? %) (pos? (:entries %)) (pos? (:bytes %))) measured)
        "everything written is read back")
    (is (every? #(some? (:disk-bytes %)) (remove #(= "mem" (:backend %)) measured))
        "a disk backend has a size on disk")
    (doseq [fx names]
      (testing fx
        (let [by (fn [be] (first (filter #(and (= fx (:fixture %)) (= be (:backend %))) measured)))]
          (is (= (select-keys (by "mem") [:entries :bytes]) (select-keys (by "file") [:entries :bytes]))
              "the same entries and bytes on every backend"))))))

(defn wire-resync-moves-less-than-a-cold-read
  [_]
  (let [rows (perf/wire-rows :smoke ["small-map" "large-blob"])]
    (is (= ["small-map" "large-blob"] (map :fixture rows)) "the fixtures asked for")
    (doseq [{:keys [fixture entries cold resync cold-changed] :as row} rows]
      (testing fixture
        (is (every? :done? [cold resync cold-changed]) "every transfer finished")
        (is (= entries (:entries cold)) "a cold read stores every entry")
        (is (< (:entries resync) (:entries cold-changed)) "a re-sync stores fewer entries")
        (is (< (:bytes resync) (:bytes cold-changed)) "and carries fewer bytes")
        (is (pos? (:saved-pct row)) "the saving is positive")
        (is (<= (:resp-bytes cold) (:bytes cold)) "the responder's share is part of the whole")))))

(defn tables-are-aligned-and-the-run-is-saved
  [_]
  (let [dir (perf/tmp-dir "dacite-perf-check-")
        out (atom nil)
        text (with-out-str
               (reset! out (run/run-bench! {:what :all :scale :smoke :only ["small-map"] :out dir :save? true})))
        results @out
        saved (try (into {} (map (fn [[k r]] [k (perf/read-text (:saved r))])) results)
                   (finally (perf/rm-rf dir)))
        tables (map str/split-lines (str/split text #"\n== "))]
    (is (str/includes? text "storage baseline") "the storage table is printed")
    (is (str/includes? text "wire baseline") "the wire table is printed")
    (testing "alignment"
      (is (= 2 (count (filter #(str/starts-with? % "fixture") (mapcat identity tables)))) "two headers")
      (doseq [t tables
              :let [body (filter #(and (not (str/blank? %)) (not (str/starts-with? % "skipped"))
                                       (not (str/starts-with? % "saved")) (not (str/starts-with? % "(")))
                                 (rest t))]
              :when (seq body)]
        (is (= 1 (count (set (map count body)))) "every row is as wide as the header")))
    (testing "saved"
      (doseq [kind [:storage :wire]]
        (let [r (edn/read-string (get saved kind))]
          (is (= kind (:kind r)) "the file says what it holds")
          (is (= (:rows (get results kind)) (:rows r)) "and every number")
          (is (every? #(contains? r %) [:timestamp :git-sha :host :scale :sizes]) "with when, which commit, and where")
          (is (str/ends-with? (:saved (get results kind)) ".edn") "a .edn file"))))
    (testing "arguments"
      (is (= {:what :wire :scale :smoke :only ["a" "b"] :out "x" :save? false}
             (run/parse-args ["--" "wire" "--scale" "smoke" "--only" "a,b" "--out" "x" "--no-save"]))))))

(def checks
  {"fixtures-are-deterministic" fixtures-are-deterministic
   "storage-measures-every-fixture-on-every-backend" storage-measures-every-fixture-on-every-backend
   "wire-resync-moves-less-than-a-cold-read" wire-resync-moves-less-than-a-cold-read
   "tables-are-aligned-and-the-run-is-saved" tables-are-aligned-and-the-run-is-saved})
