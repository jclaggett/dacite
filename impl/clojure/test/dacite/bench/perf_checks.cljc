(ns dacite.bench.perf-checks
  "The performance baselines (`dacite.bench.perf`, `dacite.bench.perf-run`) at
   trivial sizes, so they keep running: the fixtures are deterministic, every
   fixture is measured on every backend and over the wire, a re-sync moves less
   than a cold read, raw is a floor counted the same on every host, the tables
   are aligned, and a run is saved as EDN. No timing
   is asserted (the numbers are for people: docs/design/perf-baseline.md). On
   the JVM (`dacite.bench.perf-test`) and on nbb (`npm run examples:test`).
   `is` is `dacite.store.check`."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [dacite.bench.perf :as perf]
            [dacite.bench.perf-run :as run]
            [dacite.bench.raw :as raw]
            [dacite.store :as store]
            [dacite.store.check :refer [is testing]]
            [dacite.store.pack :as pack]
            [dacite.value :as v]
            [dacite.wire.binary :as bin]))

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

(defn raw-counts-distinct-leaf-values
  [_]
  (testing "one leaf of each plain type"
    (is (= 8 (raw/leaf-size 5)) "an integer is an i64")
    (is (= 8 (raw/leaf-size -1)) "of any sign")
    (is (= 8 (raw/leaf-size 1099511627776)) "and any magnitude")
    (is (= 8 (raw/leaf-size 0.5)) "a float is an f64")
    (is (= 1 (raw/leaf-size true)) "a bool")
    (is (= 1 (raw/leaf-size nil)) "null: the tag is the value")
    (is (= 3 (raw/leaf-size "abc")) "a string is its UTF-8 bytes")
    (is (= 5 (raw/leaf-size "éaé")) "é is two")
    (is (= 0 (raw/leaf-size "")) "the empty string")
    (is (= 6000 (raw/leaf-size (perf/seeded-bytes 6000 4))) "a blob is its length"))
  (testing "values"
    (is (= 0 (raw/raw-size [])) "no leaves")
    (is (= 9 (raw/raw-size {"a" 1})) "a map key is a leaf")
    (is (= 21 (raw/raw-size {"b" [1 22] "a" "xy" "c" {}})) "no brackets, no separators")
    (is (= 8 (raw/raw-size [7 7 7])) "a repeated value counts once")
    (is (= 2 (raw/raw-size ["a" "a" "b"])) "a repeated string too")
    (is (= 1 (raw/raw-size {"k" "k"})) "a key and a value that are the same string")
    (is (= 9 (raw/raw-size ["7" 7])) "a string and an integer are different values")
    (is (= 6000 (raw/raw-size [(perf/seeded-bytes 6000 4) (perf/seeded-bytes 6000 4)])) "equal blobs once")
    (is (= 12000 (raw/raw-size [(perf/seeded-bytes 6000 4) (perf/seeded-bytes 6000 5)])) "different blobs both"))
  (testing "novel data"
    (is (= 0 (raw/novel-size {"a" 1} {"a" 1})) "nothing changed")
    (is (= 10 (raw/novel-size {"a" 1} {"a" 1 "bb" 22})) "a new key and its value")
    (is (= 8 (raw/novel-size {"a" [1 2 3]} {"a" [1 -1 3]})) "a new integer")
    (is (= 0 (raw/novel-size {"a" [1 2 3]} {"a" [1 3 3]})) "an integer the receiver has is not novel")
    (is (= 8 (raw/novel-size [1 2] [1 2 333 333])) "added, counted once")
    (is (= 0 (raw/novel-size {"a" 1 "b" 2} {"a" 1})) "a removed key counts nothing")
    (is (= 1 (raw/novel-size (perf/seeded-bytes 50 1) (perf/bump-byte (perf/seeded-bytes 50 1) 7)))
        "a blob: the bytes that differ")
    (is (= 9 (raw/novel-size ["bottom"] ["bottom, changed"])) "a string: positional, the bytes added")
    (is (= 1 (raw/novel-size ["abc"] ["abd"])) "and the bytes that differ")
    (is (= 0 (raw/novel-size ["abc"] ["ab"])) "a shorter string adds nothing")
    (is (= 7 (raw/novel-size {"k" 5} {"k" "changed"})) "a string where an integer was is whole")
    (is (= 0 (raw/novel-size ["x" 1] [1 "x"])) "moved values are not novel")
    (doseq [fx (perf/fixtures :smoke)]
      (let [c (raw/novel-size ((:plain fx)) ((:plain-changed fx)))]
        (is (pos? c) (str (:name fx) ": something is novel"))
        (is (< c (raw/raw-size ((:plain-changed fx)))) (str (:name fx) ": less than the whole")))))
  (testing "overhead in basis points, integers only"
    (is (= 10000 (raw/ovh-bp 200 100)) "twice the raw is 100%")
    (is (= 0 (raw/ovh-bp 100 100)) "equal is 0")
    (is (= 3333 (raw/ovh-bp 4 3)) "a third")
    (is (= -6667 (raw/ovh-bp 1 3)) "below raw is negative (a bug in the baseline)")
    (is (= 1 (raw/ovh-bp 40002 40000)) "half a basis point rounds up")
    (is (= -1 (raw/ovh-bp 39998 40000)) "and away from zero below")
    (is (= 0 (raw/ovh-bp 40001 40000)) "a quarter rounds to 0")
    (is (nil? (raw/ovh-bp 5 0)) "no raw, no percentage")
    (is (nil? (raw/ovh-bp nil 5)) "nothing stored (memory has no disk)")
    (is (= 7 (raw/excess 10 3)) "excess is bytes - raw")
    (is (= "100.0%" (run/fmt-bp 10000)) "printed from the integer")
    (is (= "-0.1%" (run/fmt-bp -5)) "half a tenth rounds away from zero")
    (is (= "1,000%" (run/fmt-bp 100000)) "whole above 1000%"))
  (testing "flag"
    (is (= "!" (perf/overhead-flag 10001 nil)) "just over 100% is flagged")
    (is (= "" (perf/overhead-flag 10000 500)) "100% is not over")
    (is (= "" (perf/overhead-flag 1000 nil)) "10% does not meet the target")
    (is (= "ok" (perf/overhead-flag 999 nil 0)) "under 10% on every figure")
    (is (= "!" (perf/overhead-flag 500 25000)) "one figure over is enough")
    (is (= "" (perf/overhead-flag nil)) "no figure, no mark")))

(defn- lit-len [form] (bin/byte-len (bin/encode-lit-bytes form)))

(defn- per-element
  "Bytes a vector literal spends per element of `xs` (distinct values): the
   literal of `xs` twice over less the literal of `xs`, over `(count xs)`."
  [xs xs2]
  (let [st (store/mem-store)
        len (fn [ys] (lit-len (pack/literal-of st (v/hash (apply v/vector st ys)))))]
    (/ (- (len xs2) (len xs)) (count xs))))

(defn leaf-sizes-match-the-encoder
  "`raw/type-bytes` is what the wire-v1 encoder writes after the type tag, for
   one sample of every type, and what a vector spends per integer and float."
  [_]
  (doseq [[t body] [["bool" true] ["i8" -5] ["u8" 200] ["i16" -300] ["u16" 60000]
                    ["i32" -70000] ["u32" 4000000000] ["f32" 1.5] ["i64" -5]
                    ["u64" 5] ["f64" 1.5] ["u256" (vec (range 32))]]]
    (is (= (get raw/type-bytes t) (dec (lit-len {:type t :body body}))) (str t ": payload after the tag")))
  (doseq [t ["null" "negative"]]
    (is (= (get raw/type-bytes t) (lit-len {:type t :body nil})) (str t ": only the tag")))
  (is (= 5 (- (lit-len {:type "string" :body "éaé"}) 5)) "a string: UTF-8 after a tag and a u32 length")
  (is (= 10 (- (lit-len {:type "blob" :body (perf/seeded-bytes 10 1)}) 5)) "a blob: its bytes after the same")
  (is (= 2 (- (lit-len {:type "char" :body "é"}) 2)) "a char: UTF-8 after a tag and a length byte")
  (is (= 8 (per-element (range 100 110) (range 100 120))) "a vector spends 8 bytes per integer")
  (is (= 8 (per-element (map #(+ 0.5 %) (range 10)) (map #(+ 0.5 %) (range 20)))) "and per float"))

(defn raw-is-the-same-on-every-host
  "The raw sizes of the smoke fixtures and the handshake floor are these
   numbers on the JVM and on nbb (this check runs on both)."
  [_]
  (is (= {"small-map" [40 39 7] "deep-nested-map" [80 89 9] "large-vector" [160 160 8]
          "large-blob" [6000 6000 1] "repeated-subvalues" [71 74 3]}
         (into {} (map (fn [fx] [(:name fx) [(raw/raw-size ((:plain fx))) (raw/raw-size ((:plain-changed fx)))
                                            (raw/novel-size ((:plain fx)) ((:plain-changed fx)))]])
                       (perf/fixtures :smoke))))
      "raw, raw changed and novel, per fixture")
  (is (= 290 (perf/h-bytes)) "H: the cold read of [0]"))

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
                      (= (raw/ovh-bp (:bytes %) (:raw-bytes %)) (:ovh-bp %))
                      (= (raw/excess (:bytes %) (:raw-bytes %)) (:excess %))
                      (= (raw/ovh-bp (:disk-bytes %) (:raw-bytes %)) (:disk-ovh-bp %)))
                measured)
        "raw bytes, excess, and overhead as (stored - raw) / raw for the wire bytes and the disk bytes")
    (is (every? #(<= (:raw-bytes %) (:bytes %)) measured) "raw is a floor: overhead is never negative")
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
  (let [fixtures ["small-map" "large-blob"]
        rows (perf/wire-rows :smoke fixtures)]
    (is (= fixtures (map :fixture rows)) "the fixtures asked for")
    (doseq [{:keys [fixture entries cold resync cold-changed] :as row} rows
            :let [less (if (= fixture "small-map") <= <)]]
      (testing fixture
        (is (every? :done? [cold resync cold-changed]) "every transfer finished")
        (is (= entries (:entries cold)) "a cold read stores every entry")
        (is (less (:entries resync) (:entries cold-changed)) "a re-sync stores fewer entries")
        (is (less (:bytes resync) (:bytes cold-changed)) "and carries fewer bytes")
        (is (if (= fixture "small-map") (>= (:saved-bp row) 0) (pos? (:saved-bp row)))
            "the saving is positive")
        (is (= (:raw-bytes row) (:raw-bytes cold)) "a cold read is against the whole raw value")
        (is (= (:raw-bytes-changed row) (:raw-bytes cold-changed)) "so is the changed one")
        (is (= (:raw-bytes-novel row) (:raw-bytes resync)) "a re-sync is against the novel data only")
        (is (< (:raw-bytes resync) (:raw-bytes cold-changed)) "which is less")
        (is (every? #(and (= (raw/ovh-bp (:bytes %) (:raw-bytes %)) (:ovh-bp %))
                          (= (raw/excess (:bytes %) (:raw-bytes %)) (:excess %)))
                    [cold resync cold-changed])
            "excess is bytes - raw, overhead is excess / raw")
        (is (every? #(<= (:raw-bytes %) (:bytes %)) [cold cold-changed]) "a cold read costs at least raw")
        (is (= 0 (:p0-bytes row)) "asking again for a held root costs nothing (p = 0)")
        (is (and (pos? (:h row)) (every? #(<= (:h row) (:bytes %)) [cold resync cold-changed]))
            "every transfer costs at least H")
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
                                       (not (str/starts-with? % "raw ="))
                                       (not (str/starts-with? % "H =")))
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
   "raw-counts-distinct-leaf-values" raw-counts-distinct-leaf-values
   "leaf-sizes-match-the-encoder" leaf-sizes-match-the-encoder
   "raw-is-the-same-on-every-host" raw-is-the-same-on-every-host
   "storage-measures-every-fixture-on-every-backend" storage-measures-every-fixture-on-every-backend
   "wire-resync-moves-less-than-a-cold-read" wire-resync-moves-less-than-a-cold-read
   "tables-are-aligned-and-the-run-is-saved" tables-are-aligned-and-the-run-is-saved})
