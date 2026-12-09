(ns dacite.bench.raw
  "Raw payload for the benchmarks: Dacite's own encoding of just the leaves, the
   floor that overhead is measured against (benchmark spec, revision e;
   docs/design/perf-baseline.md).

   Raw is leaf-only and has no dedup. It is what a stream of the value's
   leaves costs in Dacite's encoding, with no inner nodes, hashes or
   references, and no item or frame headers of the tree or the protocol. The
   6-byte run header of each leaf chunk (and, in a run of strings or blobs,
   the 4-byte length of each element) is part of the leaves' encoding and is
   included. Nothing is shared or run-length packed. So
   `bytes - raw` is the cost of the tree and the protocol, in real code.

   Leaves are scalars, strings and blobs; map keys are leaves.

   * A scalar leaf is its `dacite.wire.binary/encode-lit-bytes` size: the type
     tag and the payload (`i64` 9, `f64` 9, `bool` 2, `null` 1, a string 5 + its
     UTF-8 bytes, a blob 5 + its bytes).
   * A string or blob that does not fit one page is cut by Dacite's own chunker
     (`lit/chunk-run` at `lit/page-budget`, what `ft-from-run` builds): the sum
     of the encoded sizes of its chunk items (4,090 bytes of a blob, at most
     4,086 bytes of whole characters of a string, plus a 6-byte run header each).
     One that fits is a single lit, as above.
   * A vector is cut into maximal runs of one leaf type (`run-types`; a map
     or vector element ends a run). A run of two or more is the sum of the
     encoded sizes of its `lit/chunk-run` items at `lit/page-budget`, which is
     how Dacite stores it (`rle-lits`): a 6-byte run header per chunk, then 8
     bytes an integer or float, 1 byte a bool (not bit-packed), nothing for a
     null, and 4 bytes of length plus the bytes of each string or blob. A run
     of one is that leaf's literal. So 500 strings and one integer are a run
     of strings and an i64, and 250 strings then 250 blobs are two runs.
   * Maps are the sum of their keys and values, each as above; the
     collections themselves cost 0.

   Novel data (resync): the same encoding of what is new to a receiver of the
   old value (`novel-size`). Overhead is integer basis points (`ovh-bp`, 100 =
   1%). Integer math only, the same on the JVM and nbb."
  (:require [dacite.host :as host]
            [dacite.value.lit :as lit]
            [dacite.wire.binary :as bin]))

(def type-bytes
  "Payload bytes of a fixed-size scalar of each Dacite type: what the encoder
   writes after the type tag (`dacite.wire.binary/encode-lit-bytes`), which is
   also what a run of them spends per element. `null` and `negative` have no
   payload; the tag is the value, so they count 1. `char`, `string` and `blob`
   are variable: their UTF-8 or byte length. A leaf's raw (`leaf-size`) adds
   the tag, and for a string or blob the length."
  {"null" 1 "negative" 1 "bool" 1
   "i8" 1 "u8" 1 "i16" 2 "u16" 2 "i32" 4 "u32" 4 "f32" 4
   "i64" 8 "u64" 8 "f64" 8 "u256" 32})

(defn- blob? [x]
  #?(:clj (bytes? x) :cljs (instance? js/Uint8Array x)))

(defn- whole-double?
  "A float with no fraction: `1.0`. nbb cannot tell it from the integer `1`."
  [#?(:clj x :cljs _x)]
  #?(:clj (and (double? x) (not (Double/isInfinite x)) (not (Double/isNaN x)) (== x (Math/rint x)))
     :cljs false))

(defn leaf-type
  "The Dacite type a plain leaf becomes, as Dacite builds it on this host: an
   integer is `i64`, any other number `f64`, then `bool`, `null`, `string`,
   `blob`. A whole-number float (`1.0`) is refused on the JVM: Dacite builds it
   as an `f64` there and as an `i64` on nbb (where it is the number `1`), so
   the value and its raw would differ between hosts. Benchmark data uses
   integers, or floats with a fraction. (Bench only: nothing in Dacite itself
   calls this.)"
  [x]
  (cond (nil? x) "null"
        (boolean? x) "bool"
        (whole-double? x)
        (throw (ex-info "a whole-number float is not portable plain data (nbb reads it as an integer)"
                        {:leaf x :problem :non-portable-float}))
        (integer? x) "i64"
        (number? x) "f64"
        (string? x) "string"
        (blob? x) "blob"
        :else (throw (ex-info "not a plain leaf" {:leaf x}))))

(defn- lit-size
  "Bytes of the encoded literal `{:type :body}`."
  [form]
  (bin/byte-len (bin/encode-lit-bytes form)))

(defn- run-size
  "Sum of the encoded sizes of `lit/chunk-run` items: the leaf pages
   `ft-from-run` builds."
  [items]
  (reduce + 0 (map lit-size items)))

(defn leaf-size
  "Raw bytes of one plain leaf: its encoded literal. A string or blob too long
   for one page is the sum of its chunk items."
  [x]
  (let [t (leaf-type x)]
    (case t
      "null" (lit-size {:type t :body nil})
      "string" (let [items (lit/chunk-run "char" x lit/page-budget)]
                 (if (> (count items) 1) (run-size items) (lit-size {:type t :body x})))
      "blob" (let [items (lit/chunk-run "u8" x lit/page-budget)]
               (if (> (count items) 1) (run-size items) (lit-size {:type t :body x})))
      (lit-size {:type t :body x}))))

(defn- leaf-key
  "What makes two leaves the same value: the type and the value (a blob by its
   bytes)."
  [x]
  (let [t (leaf-type x)]
    [t (if (= "blob" t) (vec x) x)]))

(defn leaves
  "The leaves of plain data `x` (maps, vectors, scalars, strings, blobs), map
   keys included, in no particular order and with repeats."
  [x]
  (cond (map? x) (mapcat (fn [[k z]] (concat (leaves k) (leaves z))) x)
        (vector? x) (mapcat leaves x)
        :else [x]))

(def run-types
  "The leaf types a maximal run of in a vector is counted as one homogeneous
   run (`lit/chunk-run` items): every plain leaf type. `rle-lits` groups
   contiguous same-type lits the same way when Dacite stores a vector."
  #{"i64" "f64" "bool" "null" "string" "blob"})

(defn- segments
  "Vector `v` cut into maximal runs of one leaf type, in order: each segment is
   `[type elements]`, and a collection element is a segment of its own (type
   nil)."
  [v]
  (loop [xs (seq v) out []]
    (if-not xs
      out
      (let [x (first xs)] ; false and nil are elements too
        (if (coll? x)
          (recur (next xs) (conj out [nil [x]]))
          (let [t (leaf-type x)
                [same rst] (split-with #(and (not (coll? %)) (= t (leaf-type %))) xs)]
            (recur (seq rst) (conj out [t (vec same)]))))))))

(defn- segment-size
  "Raw bytes of one segment: a collection is its own raw, one leaf its literal
   (a long string or blob cut into chunks), two or more leaves of one type a
   run cut by the chunker. A run of bools is one byte a bool (Dacite does not
   pack bits), a run of nulls only its run headers. Not the `repeat` form:
   equal values in a run each count (no run-length packing)."
  [raw-size [t xs]]
  (cond (nil? t) (raw-size (first xs))
        (= 1 (count xs)) (leaf-size (first xs))
        :else (run-size (lit/chunk-run t xs lit/page-budget))))

(defn raw-size
  "Raw bytes of plain data `x`: the leaf-only encoding (above)."
  [x]
  (cond (map? x) (reduce + 0 (map (fn [[k z]] (+ (raw-size k) (raw-size z))) x))
        (vector? x) (reduce + 0 (map #(segment-size raw-size %) (segments x)))
        :else (leaf-size x)))

(defn- byte-diff
  "Bytes of `b` that differ from `a` at the same index, plus any beyond `a`
   (both seqs of byte values)."
  [a b]
  (+ (max 0 (- (count b) (count a)))
     (count (remove true? (map = a b)))))

(defn- positional-size
  "Raw bytes of `n` novel bytes of a string or blob: one literal of them (tag,
   u32 length, bytes); 0 for none."
  [n]
  (if (pos? n) (+ 5 n) 0))

(defn- novel
  "Raw bytes of what is novel in `b` against `a`; `held` is the set of leaf
   keys of the whole old value."
  [held a b]
  (let [fresh (fn [x] (reduce + 0 (map leaf-size (remove #(contains? held (leaf-key %)) (leaves x)))))]
    (cond
      (and (blob? a) (blob? b)) (positional-size (byte-diff (vec a) (vec b)))
      (and (string? a) (string? b)) (positional-size (byte-diff (host/utf8-bytes a) (host/utf8-bytes b)))
      (= a b) 0
      (and (map? a) (map? b))
      (reduce + 0 (map (fn [[k z]] (if (contains? a k) (novel held (get a k) z) (+ (fresh k) (fresh z)))) b))
      (and (vector? a) (vector? b))
      (reduce + 0 (map-indexed (fn [i z] (if (< i (count a)) (novel held (nth a i) z) (fresh z))) b))
      :else (fresh b))))

(defn novel-size
  "Raw bytes of what is novel in plain data `b` for a receiver that holds `a`,
   in the same leaf-only encoding, with no dedup (every novel occurrence counts):
   * a scalar is novel when its value occurs nowhere in `a` (by value: a moved
     or repeated value is not novel) and costs its literal;
   * a string or blob at a path where `a` has one too is positional: one
     literal of the bytes that differ plus any added (one flipped byte of a
     64 KiB blob is 6 bytes);
   * a new string or blob costs its whole leaf size, unless `a` has that value.
   Removed data counts nothing; equal data is 0."
  [a b]
  (novel (set (map leaf-key (leaves a))) a b))

(defn excess
  "`bytes - raw`: the absolute overhead; nil when either is nil."
  [bytes raw]
  (when (and bytes raw) (- bytes raw)))

(defn ovh-bp
  "`(bytes - raw) / raw` in basis points (100 = 1%), rounded half away from
   zero with integer arithmetic only; nil when either is nil or raw is 0."
  [bytes raw]
  (when (and bytes raw (pos? raw))
    (let [e (- bytes raw)
          q (quot (+ (* 20000 (if (neg? e) (- e) e)) raw) (* 2 raw))]
      (if (neg? e) (- q) q))))
