(ns dacite.bench.raw
  "Raw payload for the benchmarks: the floor that overhead is measured against
   (benchmark spec, sections 2 to 4, revisions a and b; docs/design/perf-baseline.md).

   Raw is the plain data's distinct leaf values, each in the payload bytes
   Dacite's compact encoding gives it, and nothing else: no type tag, no length,
   no hash, no framing, no brackets. A leaf is a scalar, a string or a blob; map
   keys are leaves. A value that occurs more than once counts once (by type and
   value), because Dacite stores and sends it once (runs, repeats, shared
   subvalues), so only the distinct sum is a floor.

   Novel raw for a resync (`novel-size`): wide scalars (integers, floats) are
   novel when their value is nowhere in the old data; blobs and strings are
   positional, the bytes that differ from the blob or string at the same path,
   plus any added. Overhead is integer basis points (`ovh-bp`, 100 = 1%), so the
   JVM and nbb give identical numbers. Pure and portable."
  (:require [dacite.host :as host]))

(def type-bytes
  "Payload bytes of a fixed-size scalar of each Dacite type: what the encoder
   writes after the type tag (`dacite.wire.binary/encode-lit-bytes`), which is
   also what a run of them spends per element. `null` and `negative` have no
   payload; the tag is the value, so they count 1. `char`, `string` and `blob`
   are variable: their UTF-8 or byte length (`leaf-size`)."
  {"null" 1 "negative" 1 "bool" 1
   "i8" 1 "u8" 1 "i16" 2 "u16" 2 "i32" 4 "u32" 4 "f32" 4
   "i64" 8 "u64" 8 "f64" 8 "u256" 32})

(defn- blob? [x]
  #?(:clj (bytes? x) :cljs (instance? js/Uint8Array x)))

(defn- blob-len [bs]
  #?(:clj (alength ^bytes bs) :cljs (.-length bs)))

(defn leaf-type
  "The Dacite type a plain leaf becomes: an integer is `i64`, any other number
   `f64`, then `bool`, `null`, `string`, `blob`. (On nbb a whole-number double
   is an integer; both are 8 bytes.)"
  [x]
  (cond (nil? x) "null"
        (boolean? x) "bool"
        (integer? x) "i64"
        (number? x) "f64"
        (string? x) "string"
        (blob? x) "blob"
        :else (throw (ex-info "not a plain leaf" {:leaf x}))))

(defn leaf-size
  "Raw bytes of one plain leaf: `type-bytes` for a scalar, the UTF-8 length of a
   string, the length of a blob."
  [x]
  (let [t (leaf-type x)]
    (case t
      "string" (count (host/utf8-bytes x))
      "blob" (blob-len x)
      (get type-bytes t))))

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

(defn- distinct-leaves
  "`{leaf-key size}` of the distinct leaves of `x`."
  [x]
  (into {} (map (fn [l] [(leaf-key l) (leaf-size l)])) (leaves x)))

(defn raw-size
  "Raw bytes of plain data `x`: the sum of `leaf-size` over its distinct leaves."
  [x]
  (reduce + 0 (vals (distinct-leaves x))))

(defn- byte-diff
  "Bytes of `b` that differ from `a` at the same index, plus any beyond `a`
   (both seqs of byte values)."
  [a b]
  (+ (max 0 (- (count b) (count a)))
     (count (remove true? (map = a b)))))

(defn- novel-map
  "`{key bytes}` of what is novel in `b` against `a` (at `path`), `held` being
   the leaf keys of the whole old value."
  [held a b path]
  (let [fresh (fn [x] (into {} (remove (fn [[k _]] (contains? held k))) (distinct-leaves x)))]
    (cond
      (and (blob? a) (blob? b))
      (let [n (byte-diff (vec a) (vec b))] (if (pos? n) {[:at path] n} {}))
      (and (string? a) (string? b))
      (let [n (byte-diff (host/utf8-bytes a) (host/utf8-bytes b))] (if (pos? n) {[:at path] n} {}))
      (= a b) {}
      (and (map? a) (map? b))
      (reduce (fn [m [k z]]
                (merge m (if (contains? a k)
                           (novel-map held (get a k) z (conj path k))
                           (merge (fresh k) (fresh z)))))
              {} b)
      (and (vector? a) (vector? b))
      (reduce (fn [m [i z]]
                (merge m (if (< i (count a))
                           (novel-map held (nth a i) z (conj path i))
                           (fresh z))))
              {} (map-indexed vector b))
      :else (fresh b))))

(defn novel-size
  "Raw bytes of what is novel in plain data `b` for a receiver that holds `a`:
   each distinct scalar value of `b` that `a` does not have anywhere, by value;
   for a blob or string at a path where `a` has one too, the bytes that differ
   plus any added (positional); a new string or blob counts whole unless `a`
   has that value. Removed data counts nothing; equal data is 0."
  [a b]
  (reduce + 0 (vals (novel-map (set (keys (distinct-leaves a))) a b []))))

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
