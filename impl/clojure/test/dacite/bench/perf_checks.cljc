(ns dacite.bench.perf-checks
  "The performance baselines (`dacite.bench.perf`, `dacite.bench.perf-run`) at
   trivial sizes, so they keep running: the fixtures are deterministic, every
   fixture is measured on every backend and over the wire, a re-sync moves less
   than a cold read, raw is the leaf-only encoding, a floor for the target
   fixtures and counted the same on every host, the tables
   are aligned, and a run is saved as EDN. No timing
   is asserted (the numbers are for people: docs/design/perf-baseline.md). On
   the JVM (`dacite.bench.perf-test`) and on nbb (`npm run examples:test`).
   `is` is `dacite.store.check`."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.data :as data]
            [dacite.bench.perf :as perf]
            [dacite.bench.perf-golden :as golden]
            [dacite.bench.novelty :as nov]
            [dacite.bench.perf-run :as run]
            [dacite.bench.raw :as raw]
            [dacite.rooted.gc :as gc]
            [dacite.store :as store]
            [dacite.store.bytes :as sbytes]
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

(defn- fixture-plain
  "The plain data of the fixture named `nm` at `scale`."
  [scale nm]
  ((:plain (first (filter #(= nm (:name %)) (perf/fixtures scale))))))

(defn raw-is-the-leaf-only-encoding
  [_]
  (testing "one leaf of each plain type: its encoded literal"
    (is (= 9 (raw/leaf-size 5)) "an integer is an i64: tag and 8 bytes")
    (is (= 9 (raw/leaf-size -1)) "of any sign")
    (is (= 9 (raw/leaf-size 1099511627776)) "and any magnitude")
    (is (= 9 (raw/leaf-size 0.5)) "a float is an f64")
    (is (= 2 (raw/leaf-size true)) "a bool")
    (is (= 1 (raw/leaf-size nil)) "null: the tag is the value")
    (is (= 8 (raw/leaf-size "abc")) "a string: tag, u32 length, its UTF-8 bytes")
    (is (= 10 (raw/leaf-size "éaé")) "é is two bytes")
    (is (= 5 (raw/leaf-size "")) "the empty string")
    (is (= 15 (raw/leaf-size (perf/seeded-bytes 10 4))) "a blob: tag, u32 length, its bytes"))
  (testing "a string or blob over a page is the sum of its chunk items"
    (is (= 6012 (raw/leaf-size (perf/seeded-bytes 6000 4))) "a blob: 4,090 and 1,910 bytes, a 6-byte run header each")
    (is (= 8192 (raw/leaf-size (apply str (repeat 8172 "x")))) "a string: two chunks of 4,086 bytes of whole characters")
    (is (= 65638 (raw/raw-size (perf/zero-bytes 65536))) "64 KiB: 16 chunks of 4,090 and one of 96, no dedup")
    (is (= 65638 (raw/raw-size (perf/seeded-bytes 65536 4))) "whatever the bytes"))
  (testing "a vector of strings or of blobs is a run too, cut by the chunker"
    (is (= 21 (raw/raw-size ["a" "b" "c"])) "three 1-char strings: a 6-byte run header and 3 x (4-byte length + 1)")
    (is (= 21 (raw/raw-size (mapv (fn [i] (perf/seeded-bytes 1 i)) (range 3)))) "three 1-byte blobs: the same")
    (is (= 6 (raw/raw-size ["a"])) "one element is one literal")
    (is (= 3506 (raw/raw-size ((:plain (first (filter #(= "string-vector" (:name %)) (perf/fixtures :full)))))))
        "500 distinct 3-char strings: one run, 6 + 500 x 7")
    (is (= 3506 (raw/raw-size ((:plain (first (filter #(= "blob-vector" (:name %)) (perf/fixtures :full)))))))
        "500 distinct 3-byte blobs: the same")
    (is (= 15 (raw/raw-size ["7" 7])) "mixed: a string and an integer are leaves"))
  (testing "a vector is cut into maximal runs of one leaf type, each a run"
    (let [s500 (fixture-plain :full "string-vector")
          blobs (fixture-plain :full "blob-vector")]
      (is (= 3515 (raw/raw-size (conj s500 7))) "500 strings and an integer: the run of strings (3,506) and an i64")
      (is (= 3508 (raw/raw-size (conj s500 true))) "and a bool: 2")
      (is (= 3512 (raw/raw-size (into (subvec s500 0 250) (subvec blobs 0 250))))
          "250 strings then 250 blobs: two runs, 6 + 250 x 7 each")
      (is (= 4000 (raw/raw-size (vec (mapcat (fn [i] [(nth s500 i) (nth blobs i)]) (range 250)))))
          "alternating strings and blobs: no run, 500 literals of 8"))
    (is (= 1006 (raw/raw-size (mapv #(odd? (quot (* % 7) 3)) (range 1000))))
        "1,000 bools: one run, a 6-byte header and a byte a bool (Dacite does not pack bits)")
    (is (= 5012 (raw/raw-size (mapv even? (range 5000)))) "5,000 bools: two chunks of at most 4,090")
    (is (= 6 (raw/raw-size (vec (repeat 300 nil)))) "300 nulls: a run of nulls is only its header (not the repeat form)")
    (is (= 2 (raw/raw-size [false])) "one bool is its literal")
    (is (= 9 (raw/raw-size [true false nil])) "a run of two bools, then a null")
    (is (= 49 (raw/raw-size ["ab" "c" {"k" 1} "de" "f"])) "a map ends a run: 17, 15, 17"))
  (testing "a vector of one number type is a run, cut by the chunker"
    (is (= 30 (raw/raw-size [7 7 7])) "a run of three i64: a 6-byte header and 24, no dedup")
    (is (= 16024 (raw/raw-size (vec (range 2000)))) "2,000 integers: four pages of at most 4,096 bytes")
    (is (= 9 (raw/raw-size [5])) "one element is one literal")
    (is (= 0 (raw/raw-size [])) "no leaves")
    (is (= 18 (raw/raw-size [1 1.5])) "mixed numbers are leaves: two literals")
    #?(:clj (is (= :non-portable-float (try (raw/raw-size [1 1.0]) (catch Exception e (:problem (ex-data e)))))
                "a whole-number float is refused on the JVM: nbb would read it as an integer")
       :cljs (is (= 30 (raw/raw-size [1 1.0 1])) "nbb reads 1.0 as the integer 1, as Dacite does here (the JVM refuses it)")))
  (testing "maps and mixed vectors are the sum of their leaves, keys included"
    (is (= 15 (raw/raw-size {"a" 1})) "a map key is a leaf: 6 and 9")
    (is (= 47 (raw/raw-size {"b" [1 22] "a" "xy" "c" {}})) "three keys, a run of two, a string; collections cost 0")
    (is (= 21 (raw/raw-size ["a" "a" "b"])) "no dedup: a run of three strings"))
  (testing "novel data (the raw of a resync)"
    (is (= 0 (raw/novel-size {"a" 1} {"a" 1})) "nothing changed")
    (is (= 16 (raw/novel-size {"a" 1} {"a" 1 "bb" 22})) "a new key and its value")
    (is (= 9 (raw/novel-size {"a" [1 2 3]} {"a" [1 -1 3]})) "a new integer")
    (is (= 0 (raw/novel-size {"a" [1 2 3]} {"a" [1 3 3]})) "an integer the receiver has is not novel")
    (is (= 18 (raw/novel-size [1 2] [1 2 333 333])) "added: every occurrence, no dedup")
    (is (= 0 (raw/novel-size {"a" 1 "b" 2} {"a" 1})) "a removed key counts nothing")
    (is (= 6 (raw/novel-size (perf/seeded-bytes 50 1) (perf/bump-byte (perf/seeded-bytes 50 1) 7)))
        "a blob: one literal of the bytes that differ (tag, length, 1 byte)")
    (is (= 14 (raw/novel-size ["bottom"] ["bottom, changed"])) "a string: positional, the 9 bytes added")
    (is (= 6 (raw/novel-size ["abc"] ["abd"])) "and the bytes that differ")
    (is (= 0 (raw/novel-size ["abc"] ["ab"])) "a shorter string adds nothing")
    (is (= 12 (raw/novel-size {"k" 5} {"k" "changed"})) "a string where an integer was is whole")
    (is (= 0 (raw/novel-size ["x" 1] [1 "x"])) "moved values are not novel")
    (doseq [fx (perf/fixtures :smoke)]
      (let [c (raw/novel-size ((:plain fx)) ((:plain-changed fx)))]
        (is (pos? c) (str (:name fx) ": something is novel"))
        (is (< c (raw/raw-size ((:plain-changed fx)))) (str (:name fx) ": less than the whole")))))
  (testing "overhead in basis points, integers only"
    (is (= 10000 (raw/ovh-bp 200 100)) "twice the raw is 100%")
    (is (= 0 (raw/ovh-bp 100 100)) "equal is 0")
    (is (= 3333 (raw/ovh-bp 4 3)) "a third")
    (is (= -6667 (raw/ovh-bp 1 3)) "below raw is negative: dedup won (an edge fixture only)")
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
  "The raw of the smoke fixtures and the handshake floor are these numbers on
   the JVM and on nbb (this check runs on both; the storage and wire checks
   compare whole rows with `dacite.bench.perf-golden`)."
  [_]
  (is (= {"small-map" [66 69 12] "deep-nested-map" [216 225 14]
          "large-vector" [166 166 9] "large-blob" [6012 6012 6]
          "zero-blob" [6012 6012 6] "string-vector" [146 150 11] "blob-vector" [146 146 8]
          "repeated-subvalues" [816 833 8]
          "records" [356 356 9] "text-document" [287 287 66] "time-series" [231 231 9] "nested-config" [376 376 26]}
         (into {} (map (fn [fx] (let [a ((:plain fx)) b ((:plain-changed fx))]
                                  [(:name fx) [(raw/raw-size a) (raw/raw-size b) (raw/novel-size a b)]]))
                       (perf/fixtures :smoke))))
      "raw of the value, of the changed value, and of what is novel, per fixture")
  (is (= 290 (perf/h-bytes)) "H: the cold read of [0]"))

(defn- big-vector-case
  "The first `n` elements of the full-scale fixture named `nm`."
  [nm n]
  (vec (take n (fixture-plain :full nm))))

;; JUSTIFICATION for the time (rule: a check over about 1.5 s needs one): a
;; vector of short strings only drops below raw (counted per literal, the
;; earlier rule) from about 290 elements up, and one cold read of 300 elements
;; takes about 1.7 to 2 s on nbb (0.1 s on the JVM). The smoke string-vector
;; fixture has 20 elements, where the handshake hides the difference.
(defn string-vector-is-above-raw
  "A vector of short strings is stored by Dacite as a run of strings, so raw
   counts it as a `lit/chunk-run` run. 300 distinct 3-character strings: raw
   (2,106) is at most the bytes of a cold read (2,387); before this change raw
   was 2,400, over what was sent. The blob-vector fixture is the same run
   encoding with the same sizes (checked without a transfer in
   `raw-is-the-leaf-only-encoding`, and in the bench runs)."
  [_]
  (let [x (big-vector-case "string-vector" 300)
        {:keys [bytes done?]} (perf/cold-read x)]
    (is (= 300 (count x)) "300 elements")
    (is done? "the read finished")
    (is (<= (raw/raw-size x) bytes) "raw is at most the bytes sent")))

;; JUSTIFICATION for the time (rule: a check over about 1.5 s needs one): one
;; cold read of each smoke target fixture but the realistic ones (six of them,
;; the two edge fixtures excluded; the realistic fixtures are read cold in
;; `records-sync-every-edit` and the like), which takes about 1.5 to 1.7 s on
;; nbb.
(defn raw-is-below-bytes-except-on-edge-fixtures
  "Raw is a floor for every fixture that is a target: a cold read sends at
   least its leaves. The edge fixtures repeat their data on purpose and
   Dacite dedups it, so there raw (no dedup) may be above what is sent
   (\"dedup won\"): no floor is asserted on them (the next check pins the zero
   blob going below). One cold read per target fixture (smoke) but the
   realistic ones (checked with their streams)."
  [_]
  (doseq [fx (remove #(or (perf/edge? (:name %)) (perf/realistic? (:name %))) (perf/fixtures :smoke))
          :let [x ((:plain fx))
                {:keys [bytes done?]} (perf/cold-read x)]]
    (testing (:name fx)
      (is done? "the read finished")
      (is (<= (raw/raw-size x) bytes) "raw is at most the bytes sent"))))

(defn- stored-bytes
  "The wire-v1 bytes of every entry reachable from plain data `x`, built in a
   memory store (what storage counts; no transfer)."
  [x]
  (let [st (store/mem-store)
        root (v/hash (perf/->value st x))]
    (reduce + 0 (map (fn [hex] (sbytes/wire-bytes (store/await (store/s-get st (store/hex->hash hex)))))
                     (gc/mark-reachable st root)))))

;; JUSTIFICATION for the time (rule: a check over about 1.5 s needs one): the
;; earlier raw went over what is stored only from about 500 strings (or 1,000
;; bools) up, and building three such vectors takes about 2 s on nbb (0.1 s on
;; the JVM).
(defn mixed-and-bool-vectors-stay-above-raw
  "Vectors that are not one run (review r3 of #94): strings then an integer,
   strings then blobs, and bools. Dacite stores them as runs of one leaf type
   each, and raw counts them so, so what is stored is never below raw (before,
   raw counted each leaf as a literal and went 4.8 to 35.7% over the bytes
   sent). Stored bytes, no transfer."
  [_]
  (let [s500 (fixture-plain :full "string-vector")
        blobs (fixture-plain :full "blob-vector")]
    (doseq [[nm x] [["500 strings and an integer" (conj s500 7)]
                    ["250 strings then 250 blobs" (into (subvec s500 0 250) (subvec blobs 0 250))]
                    ["1,000 bools" (mapv #(odd? (quot (* % 7) 3)) (range 1000))]]]
      (testing nm
        (is (<= (raw/raw-size x) (stored-bytes x)) "raw is at most what is stored")))))

(defn realistic-fixtures-are-portable
  "The realistic fixtures (records, a text document, a time series, a nested
   config) are the same plain data and the same values on every host: their
   raw sizes and slot counts at full scale and their smoke hashes are pinned
   (this check runs on the JVM and nbb). A whole-number float would throw on
   the JVM (`raw/leaf-type`), so computing raw also checks there is none. Their
   text is lowercase ASCII with no `~`, which fresh novel strings use."
  [_]
  (is (= ["records" "text-document" "time-series" "nested-config"]
         (filterv perf/realistic? (map :name (perf/fixtures :smoke))))
      "four realistic fixtures, in this order")
  (is (= {"records" [18561 600] "text-document" [15997 263] "time-series" [16153 2005] "nested-config" [10131 305]}
         (into {} (map (fn [fx] (let [x ((:plain fx))] [(:name fx) [(raw/raw-size x) (count (nov/slots x))]])))
               (filter #(perf/realistic? (:name %)) (perf/fixtures :full))))
      "raw bytes and eligible leaves at full scale")
  (is (= {"records" "3808edf5658e35268090afd75cf93c4e0e1bb93f2dc135086f34617a36b7bc73"
          "text-document" "a862baff32e85c0c320232851d2b413a82740179ed6cb87e46cd42dc23b3e465"
          "time-series" "017cb068277177a0d51d260a0d12aaf12966bfb34dd9c8ed7a92d1cc1ed6a8f4"
          "nested-config" "15bd338c00e11d39466f7885c8285b0911d04d100217483041cf2dc2c9dc7ca4"}
         (into {} (map (fn [fx] [(:name fx) (hex (perf/build fx (store/mem-store)))]))
               (filter #(perf/realistic? (:name %)) (perf/fixtures :smoke))))
      "the same smoke values on every host")
  (doseq [fx (filter #(perf/realistic? (:name %)) (perf/fixtures :full))
          :let [x ((:plain fx))]]
    (testing (:name fx)
      (is (every? #(re-matches #"[a-z0-9 ./:_-]*" %) (filter string? (raw/leaves x)))
          "lowercase ASCII text, no ~ or capitals")
      (is (<= (:stream-ops (:full perf/sizes)) (count (nov/slots x))) "enough slots for a stream"))))

(defn novelty-is-exactly-known
  "`nov/derive-novel` and `nov/op-stream` replace eligible leaves in place with
   fresh ones, so the novel data is exactly known (`nov/check-novelty`: the
   multisets, no novel leaf in V, raw unchanged, raw-novel = raw/novel-size),
   seeded and the same on every host."
  [_]
  (testing "k and slots"
    (is (= [0 1 1 2 20 3] [(nov/k-of 10 0) (nov/k-of 10 1) (nov/k-of 1000 500) (nov/k-of 3000 500)
                           (nov/k-of 2000 10000) (nov/k-of 3 1000000)])
        "k = max(1, round half up of L x p), at most L; 0 at p = 0")
    (is (= [["a" "x"] ["b" 0] ["b" 2] ["b" 5]] (nov/slots {"b" [1 "ab" "abcdef" true nil 2.5] "a" {"x" 3}}))
        "integers, floats and strings of 6+ bytes, keys sorted; not keys, short strings, bools or nulls"))
  (testing "fresh leaves"
    (is (= "~AAGWZLT" (nov/fresh-leaf "abcdefgh" 3 5)) "a string of the same length, ~ and capitals")
    (is (= 1099514773509 (nov/fresh-leaf 7 3 5)) "an integer from 2^40")
    (is (= (raw/leaf-size 0.25) (raw/leaf-size (nov/fresh-leaf 0.25 3 5))) "a float with a fraction, an f64"))
  (doseq [fx (filter #(perf/realistic? (:name %)) (perf/fixtures :smoke))
          :let [x ((:plain fx))]]
    (testing (:name fx)
      (doseq [opts [{:seed 1 :k 1} {:seed 2 :p-ppm 250000} {:seed 3 :p-ppm 500000 :locality :clustered}
                    {:seed 4 :p-ppm 1000000}]
              :let [d (nov/derive-novel x opts)]]
        (is (pos? (:k d)) (str opts ": something replaced"))
        (is (= [] (nov/check-novelty x (:plain' d) d)) (str opts ": novelty is exactly known")))
      (let [d (nov/derive-novel x {:seed 2 :p-ppm 250000})]
        (is (= d (nov/derive-novel x {:seed 2 :p-ppm 250000})) "the same seed, the same edits")
        (is (= (count (nov/slots x)) (count (nov/slots (:plain' d)))) "the shape is unchanged"))
      (let [d (nov/derive-novel x {:seed 3 :p-ppm 500000 :locality :clustered})
            ss (nov/slots x)
            i (first (keep-indexed (fn [j sl] (when (= sl (first (:slots d))) j)) ss))]
        (is (= (:slots d) (subvec ss i (+ i (:k d)))) "clustered: adjacent slots"))
      (let [ops ((:stream fx))]
        (is (= (:stream-ops (:smoke perf/sizes)) (count ops)) "one version per operation")
        (is (apply distinct? (map :slot ops)) "each operation a slot of its own")
        (is (every? true? (map (fn [a b] (= [] (nov/check-novelty (:plain a) (:plain b)
                                                                   {:novel [(get-in (:plain b) (:slot b))] :k 1
                                                                    :raw-novel (:raw-novel b)})))
                               (cons {:plain x} ops) ops))
            "every operation: one fresh leaf, exactly known")))))

(defn- syncs-every-edit
  "The realistic fixture `nm` over the wire (smoke): a cold read costs at
   least raw, the re-sync is one scattered edit, and the stream syncs after
   every operation, each a transfer of at least H, against the raw of that
   operation's fresh leaf. The row is pinned in perf_golden.cljc
   (`wire-realistic`), the same on the JVM and nbb. One check per fixture:
   each is nine small transfers (cold, re-sync, p = 0, cold changed, and the
   stream's cold read and two operations)."
  [nm]
  (let [rows (perf/wire-rows :smoke [nm])
        {:keys [cold resync stream h raw-bytes-novel]} (first rows)]
    (is (= [nm] (mapv :fixture rows)) "the fixture asked for")
    (is (every? :done? [cold resync stream]) "every transfer finished")
    (is (<= (:raw-bytes cold) (:bytes cold)) "a cold read costs at least raw")
    (is (= raw-bytes-novel (:raw-bytes resync)) "the re-sync is against the one edit")
    (is (= (:stream-ops (:smoke perf/sizes)) (:ops stream)) "a sync per operation")
    (is (<= (* (:ops stream) h) (:bytes stream)) "each at least H")
    (is (= (:raw-bytes stream)
           (reduce + 0 (map :raw-novel ((:stream (first (filter #(= nm (:name %)) (perf/fixtures :smoke))))))))
        "against the raw of every operation's fresh leaf")
    (is (= (raw/ovh-bp (:bytes stream) (:raw-bytes stream)) (:ovh-bp stream)) "overhead of the sums")
    (let [want (filterv #(= nm (:fixture %)) golden/wire-realistic)
          got (perf/comparable rows)]
      (is (= want got) (str "the row pinned in perf_golden.cljc (the same on the JVM and nbb): "
                            (pr-str (take 2 (data/diff want got))))))))

;; JUSTIFICATION for the time (rule: a check over about 1.5 s needs one): each
;; of these four is nine small transfers (`syncs-every-edit`), about 0.2 s each
;; on nbb whatever the size, so 1.4 to 2 s (0.1 s on the JVM); one check per
;; fixture keeps each under the 3 s cap.
(defn records-sync-every-edit [_] (syncs-every-edit "records"))
(defn text-document-syncs-every-edit [_] (syncs-every-edit "text-document"))
(defn time-series-syncs-every-edit [_] (syncs-every-edit "time-series"))
(defn nested-config-syncs-every-edit [_] (syncs-every-edit "nested-config"))

(defn worst-rows-are-the-headline
  "The headline of a run is the worst measure of each fixture that is not an
   edge fixture: the highest overhead among storage's memory row, its edit
   and its stream (not the disk backends), or among the wire's cold read,
   re-sync, cold read of the change and stream."
  [_]
  (let [storage [{:fixture "a" :backend "mem" :raw-bytes 10 :bytes 20 :excess 10 :ovh-bp 10000
                  :edit {:raw-bytes 1 :bytes 50 :excess 49 :ovh-bp 490000}
                  :stream {:raw-bytes 4 :bytes 100 :excess 96 :ovh-bp 240000 :ops 4}}
                 {:fixture "a" :backend "file" :raw-bytes 10 :bytes 20 :ovh-bp 10000 :disk-ovh-bp 9990000}
                 {:fixture "zero-blob" :backend "mem" :raw-bytes 10 :bytes 900 :ovh-bp 890000}
                 {:fixture "b" :backend "mem" :raw-bytes 10 :bytes 30 :excess 20 :ovh-bp 20000
                  :stream {:raw-bytes 2 :bytes 100 :excess 98 :ovh-bp 490000 :ops 2}}]
        wire [{:fixture "b" :cold {:raw-bytes 5 :bytes 6 :excess 1 :ovh-bp 2000}
               :resync {:raw-bytes 1 :bytes 4 :excess 3 :ovh-bp 30000}
               :cold-changed {:raw-bytes 5 :bytes 6 :excess 1 :ovh-bp 2000}
               :stream {:raw-bytes 4 :bytes 20 :excess 16 :ovh-bp 40000 :ops 4}}]]
    (is (= [{:fixture "a" :phase "edit" :raw-bytes 1 :bytes 50 :excess 49 :ovh-bp 490000}
            {:fixture "b" :phase "stream" :raw-bytes 2 :bytes 100 :excess 98 :ovh-bp 490000 :ops 2}]
           (perf/worst-rows :storage storage))
        "storage: the memory row and its edit and stream; disk and edge fixtures left out")
    (is (= [{:fixture "b" :phase "stream" :raw-bytes 4 :bytes 20 :excess 16 :ovh-bp 40000 :ops 4}]
           (perf/worst-rows :wire wire))
        "wire: the worst of the four phases")
    (is (str/includes? (run/worst-table (perf/worst-rows :storage storage)) "stream x2") "printed with its count")))

(defn dedup-wins-on-the-edge-fixtures
  "The 64 KiB zero blob is 16 identical pages that Dacite stores and sends once:
   its overhead is negative against the leaf-only raw (65,638 bytes), and is
   labeled \"dedup won\" in the tables."
  [_]
  (let [x (perf/zero-bytes 65536)
        {:keys [bytes done?]} (perf/cold-read x)]
    (is done? "the read finished")
    (is (neg? (raw/ovh-bp bytes (raw/raw-size x))) "fewer bytes than the leaves: dedup won")
    (is (= "edge: dedup won" (run/flag "zero-blob" -7000)) "the table says so")
    (is (= "edge" (run/flag "repeated-subvalues" 500)) "an edge fixture is never a target")
    (is (= "!" (run/flag "small-map" 20000)) "a target is flagged by its overhead")))

;; JUSTIFICATION for the time (rule: a check over about 1.5 s needs one): every
;; smoke fixture (twelve) on every backend, with the edit and the stream in
;; memory, takes about 1.9 s on nbb.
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
    (is (every? #(<= (:raw-bytes %) (:bytes %)) (remove #(perf/edge? (:fixture %)) measured))
        "raw is a floor for every fixture that is a target (the edge fixtures may be negative: dedup won)")
    (let [got (perf/comparable rows)]
      (is (= golden/storage got) (str "the rows pinned in perf_golden.cljc (the same on the JVM and nbb): "
                                       (pr-str (take 2 (data/diff golden/storage got))))))
    (is (every? #(some? (:disk-bytes %)) (remove #(= "mem" (:backend %)) measured))
        "a disk backend has a size on disk")
    (let [mem (filter #(= "mem" (:backend %)) measured)]
      (is (every? (fn [{:keys [edit]}] (and (pos? (:bytes edit)) (pos? (:raw-bytes edit))
                                            (= (raw/ovh-bp (:bytes edit) (:raw-bytes edit)) (:ovh-bp edit))))
                  mem)
          "in memory, what the change adds is measured against what is novel in it")
      (is (= (filter perf/realistic? names) (map :fixture (filter :stream mem)))
          "and a realistic fixture's stream too")
      (is (not-any? #(or (:edit %) (:stream %)) (remove #(= "mem" (:backend %)) measured))
          "once: the stored bytes are the same on every backend"))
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
        (is (<= (:resp-bytes cold) (:bytes cold)) "the responder's share is part of the whole")))
    (let [got (perf/comparable rows)]
      (is (= golden/wire got) (str "the rows pinned in perf_golden.cljc (the same on the JVM and nbb): "
                                    (pr-str (take 2 (data/diff golden/wire got))))))))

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
      (is (= 4 (count (filter #(str/starts-with? % "fixture") (mapcat identity tables))))
          "four headers: each baseline and its worst rows")
      (doseq [t tables
              :let [body (filter #(and (not (str/blank? %)) (not (str/starts-with? % "skipped"))
                                       (not (str/starts-with? % "saved")) (not (str/starts-with? % "("))
                                       (not (str/starts-with? % "raw ="))
                                       (not (str/starts-with? % "H ="))
                                       (not (str/starts-with? % "edit:"))
                                       (not (str/starts-with? % "resync:"))
                                       (not (str/starts-with? % "The worst")))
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
   "raw-is-the-leaf-only-encoding" raw-is-the-leaf-only-encoding
   "leaf-sizes-match-the-encoder" leaf-sizes-match-the-encoder
   "raw-is-the-same-on-every-host" raw-is-the-same-on-every-host
   "raw-is-below-bytes-except-on-edge-fixtures" raw-is-below-bytes-except-on-edge-fixtures
   "string-vector-is-above-raw" string-vector-is-above-raw
   "mixed-and-bool-vectors-stay-above-raw" mixed-and-bool-vectors-stay-above-raw
   "realistic-fixtures-are-portable" realistic-fixtures-are-portable
   "novelty-is-exactly-known" novelty-is-exactly-known
   "records-sync-every-edit" records-sync-every-edit
   "text-document-syncs-every-edit" text-document-syncs-every-edit
   "time-series-syncs-every-edit" time-series-syncs-every-edit
   "nested-config-syncs-every-edit" nested-config-syncs-every-edit
   "worst-rows-are-the-headline" worst-rows-are-the-headline
   "dedup-wins-on-the-edge-fixtures" dedup-wins-on-the-edge-fixtures
   "storage-measures-every-fixture-on-every-backend" storage-measures-every-fixture-on-every-backend
   "wire-resync-moves-less-than-a-cold-read" wire-resync-moves-less-than-a-cold-read
   "tables-are-aligned-and-the-run-is-saved" tables-are-aligned-and-the-run-is-saved})
