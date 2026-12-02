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
            xa (perf/build fx a)]
        (is (= (hex xa) (hex (perf/build fx b))) "the same value every time")
        (is (not= (hex xa) (hex (perf/build-changed fx a))) "the change is a different value")))))

(defn- texts-equal?
  "Raw size is the UTF-8 length of the compact EDN text."
  [x]
  (= (perf/raw-size x) (perf/utf8-len (perf/compact-edn x))))

(defn overhead-is-measured-against-the-raw-payload
  [_]
  (testing "raw size"
    (is (= 7 (perf/raw-size {"a" 1})) "{\"a\" 1}")
    (is (= 2 (perf/raw-size [])) "[]")
    (is (= 28 (perf/raw-size {"b" [1 22] "a" "xy" "c" {}})) "no commas, three entries")
    (is (= "{\"a\" \"xy\" \"b\" [1 22] \"c\" {}}" (perf/compact-edn {"b" [1 22] "a" "xy" "c" {}}))
        "entries in key order, one space")
    (is (= 6 (perf/raw-size "é\"")) "UTF-8 bytes of the quoted, escaped string: é is two")
    (is (= 6000 (perf/raw-size (perf/seeded-bytes 6000 4))) "a blob is its length")
    (is (= 4 (perf/raw-size [-1])) "a negative integer keeps its sign")
    (doseq [fx (perf/fixtures :smoke)
            :when (not= "large-blob" (:name fx))]
      (is (texts-equal? ((:plain fx))) (str (:name fx) ": size is the text length"))
      (is (texts-equal? ((:plain-changed fx))) (str (:name fx) " changed: size is the text length"))))
  (testing "changed data"
    (is (= 0 (perf/changed-size {"a" 1} {"a" 1})) "nothing changed")
    (is (= 7 (perf/changed-size {"a" 1} {"a" 1 "bb" 22})) "a new entry: key, space, value")
    (is (= 2 (perf/changed-size {"a" [1 2 3]} {"a" [1 -1 3]})) "one element, found by path")
    (is (= 3 (perf/changed-size [1 2] [1 2 333])) "an added element")
    (is (= 0 (perf/changed-size {"a" 1 "b" 2} {"a" 1})) "a removed key counts nothing")
    (is (= 1 (perf/changed-size (perf/seeded-bytes 50 1) (perf/bump-byte (perf/seeded-bytes 50 1) 7)))
        "a blob: the bytes that differ")
    (is (= 3 (perf/changed-size 5 100)) "a replaced scalar is the new one")
    (doseq [fx (perf/fixtures :smoke)]
      (let [c (perf/changed-size ((:plain fx)) ((:plain-changed fx)))]
        (is (pos? c) (str (:name fx) ": something changed"))
        (is (< c (perf/raw-size ((:plain fx)))) (str (:name fx) ": less than the whole")))))
  (testing "percent and flag"
    (is (= 100.0 (perf/overhead-pct 200 100)) "twice the raw is 100%")
    (is (= -50.0 (perf/overhead-pct 50 100)) "smaller than raw is negative")
    (is (nil? (perf/overhead-pct 5 0)) "no raw, no percentage")
    (is (nil? (perf/overhead-pct nil 5)) "nothing stored (memory has no disk)")
    (is (= "!" (perf/overhead-flag 100.1 nil)) "just over 100% is flagged")
    (is (= "" (perf/overhead-flag 100.0 5.0)) "100% is not over")
    (is (= "" (perf/overhead-flag 10.0 nil)) "10% does not meet the target")
    (is (= "ok" (perf/overhead-flag 9.9 nil 0.0)) "under 10% on every figure")
    (is (= "!" (perf/overhead-flag 5.0 250.0)) "one figure over is enough")
    (is (= "" (perf/overhead-flag nil)) "no figure, no mark")))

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
    (is (every? #(and (pos? (:raw-bytes %))
                      (= (perf/overhead-pct (:bytes %) (:raw-bytes %)) (:overhead-pct %))
                      (= (perf/overhead-pct (:disk-bytes %) (:raw-bytes %)) (:disk-overhead-pct %)))
                measured)
        "raw bytes, and overhead as (stored - raw) / raw for the wire bytes and the disk bytes")
    (is (every? #(some? (:disk-bytes %)) (remove #(= "mem" (:backend %)) measured))
        "a disk backend has a size on disk")
    (doseq [fx names]
      (testing fx
        (let [by (fn [be] (first (filter #(and (= fx (:fixture %)) (= be (:backend %))) measured)))]
          (is (= (select-keys (by "mem") [:entries :bytes]) (select-keys (by "file") [:entries :bytes]))
              "the same entries and bytes on every backend"))))))

(defn wire-resync-moves-less-than-a-cold-read
  "A re-sync never costs more than a cold read of the changed value, and costs
   less when the value is more than a small literal: the smoke `small-map` is
   one literal either way (the responder sends the shorter of the literal and
   the node items it still needs), so there the two are equal."
  [_]
  (let [fixtures #?(:clj ["small-map" "large-blob"]
                    ;; nbb interprets the hash: a 6 KB blob is sent and rebuilt as
                    ;; a literal four times here, about 4 s. The blob case is the
                    ;; JVM's; `literal-checks` has the node fallback on both.
                    :cljs ["small-map"])
        rows (perf/wire-rows :smoke fixtures)]
    (is (= fixtures (map :fixture rows)) "the fixtures asked for")
    (doseq [{:keys [fixture entries cold resync cold-changed] :as row} rows
            :let [less (if (= fixture "small-map") <= <)]]
      (testing fixture
        (is (every? :done? [cold resync cold-changed]) "every transfer finished")
        (is (= entries (:entries cold)) "a cold read stores every entry")
        (is (less (:entries resync) (:entries cold-changed)) "a re-sync stores fewer entries")
        (is (less (:bytes resync) (:bytes cold-changed)) "and carries fewer bytes")
        (is (if (= fixture "small-map") (>= (:saved-pct row) 0) (pos? (:saved-pct row)))
            "the saving is positive")
        (is (= (:raw-bytes row) (:raw-bytes cold)) "a cold read is against the whole raw value")
        (is (= (:raw-bytes-changed row) (:raw-bytes cold-changed)) "so is the changed one")
        (is (= (:raw-bytes-change row) (:raw-bytes resync)) "a re-sync is against the changed data only")
        (is (< (:raw-bytes resync) (:raw-bytes cold-changed)) "which is less")
        (is (every? #(= (perf/overhead-pct (:bytes %) (:raw-bytes %)) (:overhead-pct %))
                    [cold resync cold-changed])
            "overhead is (bytes - raw) / raw")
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
                                       (not (str/starts-with? % "saved")) (not (str/starts-with? % "("))
                                       (not (str/starts-with? % "ovh%")))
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
   "overhead-is-measured-against-the-raw-payload" overhead-is-measured-against-the-raw-payload
   "storage-measures-every-fixture-on-every-backend" storage-measures-every-fixture-on-every-backend
   "wire-resync-moves-less-than-a-cold-read" wire-resync-moves-less-than-a-cold-read
   "tables-are-aligned-and-the-run-is-saved" tables-are-aligned-and-the-run-is-saved})
