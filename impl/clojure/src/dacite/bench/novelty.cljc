(ns dacite.bench.novelty
  "Seeded novelty for the benchmarks (benchmark spec, section 4; design,
   section 2): from plain data V, a V' whose new leaf data is exactly known.

   * `slots`: the leaves that may be replaced, in a fixed order. Only wide
     leaves are eligible: integers, floats, and strings of 6 or more UTF-8
     bytes (narrow types have too few values to be fresh). Map keys are never
     replaced, so the shape stays the same.
   * `fresh-leaf`: a value of the same type and encoded size as the one it
     replaces, from a range no fixture uses (integers from 2^40, floats from
     2^40 + 0.5, strings of `~` and capital letters; fixture strings use
     neither), so it occurs nowhere in V and, for a string, differs from the
     old one in every byte.
   * `derive-novel`: replace k leaves in place, `k = max(1, round(L * p /
     10^6))` for a fraction `p-ppm` (parts per million) of the `L` slots, or a
     given `:k`. `:scattered` picks them by a seeded partial Fisher-Yates
     shuffle, `:clustered` takes k adjacent slots from a seeded start.
   * `op-stream`: a stream of single-leaf replacements at distinct scattered
     slots, one version per operation (Experiment B's `replace-scattered`).
   * `check-novelty`: the multiset checks of the design (section 2).

   Pure and portable: Park-Miller numbers, integer math, keys in sorted order,
   so the JVM and nbb derive the same values."
  (:require [dacite.bench.raw :as raw]
            [dacite.host :as host]))

(defn rng
  "A seeded generator: a function of no arguments returning the next number in
   1..2^31-2 (Park-Miller; every product is exact in a double on nbb)."
  [seed]
  (let [s (atom (inc (mod seed 2147483646)))]
    (fn [] (swap! s (fn [x] (mod (* x 16807) 2147483647))))))

(defn- utf8-len [s] (count (host/utf8-bytes s)))

(defn eligible?
  "Whether plain leaf `x` may be replaced by a fresh one: an integer, a float,
   or a string of at least 6 UTF-8 bytes."
  [x]
  (and (not (coll? x))
       (let [t (raw/leaf-type x)]
         (or (= "i64" t) (= "f64" t)
             (and (= "string" t) (>= (utf8-len x) 6))))))

(defn- key-rank [k] (cond (keyword? k) 0 (string? k) 1 :else 2))

(defn- compare-keys
  "Map keys of any type in a fixed order: keywords, then strings, then other
   keys; within a type the natural order, or `pr-str` order when the natural
   order would throw (mixed types)."
  [a b]
  (let [ra (key-rank a) rb (key-rank b)]
    (if (not= ra rb)
      (compare ra rb)
      (try (compare a b)
           (catch #?(:clj Exception :cljs :default) _ (compare (pr-str a) (pr-str b)))))))

(defn slots
  "Paths (as for `get-in`) of the eligible leaves of plain data `x`, in a fixed
   order: depth first, map keys sorted, vector indexes ascending. A map key is
   never a slot. Map keys are ordered by type, then by their natural order, so
   a map with mixed key types (strings and integers) does not throw."
  [x]
  (letfn [(walk [path y]
            (cond (map? y) (mapcat (fn [k] (walk (conj path k) (get y k))) (sort compare-keys (keys y)))
                  (vector? y) (mapcat (fn [i] (walk (conj path i) (nth y i))) (range (count y)))
                  (eligible? y) [path]
                  :else []))]
    (vec (walk [] x))))

(def ^:private fresh-base
  "2^40: no fixture number is this large."
  1099511627776)

(def ^:private letters "ABCDEFGHIJKLMNOPQRSTUVWXYZ")

(defn- fresh-string
  "`n` bytes: `~` then the base-26 capital-letter digits of `u`, padded with
   `A` (the low digits when `u` has more)."
  [n u]
  (let [digits (loop [u u ds ()]
                 (let [ds (conj ds (nth letters (mod u 26)))]
                   (if (< u 26) ds (recur (quot u 26) ds))))
        w (dec n)
        ds (if (> (count digits) w) (drop (- (count digits) w) digits) digits)]
    (apply str "~" (concat (repeat (- w (count ds)) \A) ds))))

(defn fresh-leaf
  "The `n`-th fresh leaf of `seed` (0 <= n < 2^20) in place of leaf `x`: the
   same type and encoded size, a value no fixture holds."
  [x seed n]
  (let [u (+ (* (mod seed 4096) 1048576) n)]
    (case (raw/leaf-type x)
      "i64" (+ fresh-base u)
      "f64" (+ fresh-base u 0.5)
      "string" (fresh-string (utf8-len x) u))))

(defn novel-cost
  "Raw bytes of fresh leaf `y` in place of `x` (`raw/novel-size`): a number
   its literal, a string one literal of its bytes (every byte differs)."
  [x y]
  (if (string? x) (+ 5 (utf8-len y)) (raw/leaf-size y)))

(defn k-of
  "Leaves to replace for `p-ppm` parts per million of `n` slots: 0 at 0, else
   `max(1, round-half-up(n * p-ppm / 10^6))`, at most `n`."
  [n p-ppm]
  (if (pos? p-ppm)
    (min n (max 1 (quot (+ (* n p-ppm) 500000) 1000000)))
    0))

(defn- pick
  "`k` of the slot indexes `0..n-1`, in the order drawn: `:scattered`, a
   seeded partial Fisher-Yates shuffle; `:clustered`, `k` adjacent from a
   seeded start."
  [n k locality seed]
  (let [r (rng seed)]
    (case locality
      :clustered (let [start (mod (r) (inc (- n k)))] (vec (range start (+ start k))))
      :scattered (loop [i 0 a (vec (range n))]
                   (if (= i k)
                     (subvec a 0 k)
                     (let [j (+ i (mod (r) (- n i)))]
                       (recur (inc i) (assoc a i (nth a j) j (nth a i)))))))))

(defn- replace-at
  "`x` with the leaf at `path` replaced by `y`."
  [x path y]
  (if (empty? path) y (assoc-in x path y)))

(defn- replace-slots
  "Plain data `x` with the leaves at `paths` replaced by fresh leaves `n0`,
   `n0 + 1`, ... of `seed`: `{:plain' :novel :raw-novel}`."
  [x paths seed n0]
  (reduce (fn [{:keys [plain'] :as acc} [i path]]
            (let [old (if (empty? path) plain' (get-in plain' path))
                  y (fresh-leaf old seed (+ n0 i))]
              (-> acc
                  (assoc :plain' (replace-at plain' path y))
                  (update :novel conj y)
                  (update :raw-novel + (novel-cost old y)))))
          {:plain' x :novel [] :raw-novel 0}
          (map-indexed vector paths)))

(defn derive-novel
  "V' from plain data `plain`: `{:plain' :novel :slots :k :leaves :raw-novel}`
   for options `{:seed :p-ppm :locality}` (`:k` instead of `:p-ppm` gives the
   count). `:novel` are the fresh leaves, `:slots` their paths (in slot
   order), `:leaves` the number of slots, `:raw-novel` the raw bytes of what
   is novel (the same as `raw/novel-size`). Replacement is in place: the
   shape and the raw size are unchanged."
  [plain {:keys [seed p-ppm locality k] :or {locality :scattered}}]
  (let [ss (slots plain)
        n (count ss)
        k (min n (or k (k-of n p-ppm)))
        paths (mapv ss (sort (pick n k locality seed)))]
    (assoc (replace-slots plain paths seed 0) :slots paths :k k :leaves n)))

(defn op-stream
  "A stream of `n-ops` single-leaf replacements of plain data `plain` (at most
   one per slot): each operation replaces one more scattered slot (drawn by
   `seed`) with a fresh leaf. A vector of `{:plain :slot :raw-novel}`, one per
   operation: the version after it, the path replaced, and the raw bytes
   novel against the version before."
  [plain {:keys [seed n-ops]}]
  (let [ss (slots plain)
        n (count ss)
        idx (pick n (min n n-ops) :scattered seed)]
    (loop [x plain i 0 out []]
      (if (= i (count idx))
        out
        (let [path (nth ss (nth idx i))
              {:keys [plain' raw-novel]} (replace-slots x [path] seed i)]
          (recur plain' (inc i) (conj out {:plain plain' :slot path :raw-novel raw-novel})))))))

(defn- multiset [x] (frequencies (map raw/leaf-key (raw/leaves x))))

(defn- ms-minus
  "Multiset `a` less `b`."
  [a b]
  (into {} (keep (fn [[x n]] (let [d (- n (get b x 0))] (when (pos? d) [x d])))) a))

(defn check-novelty
  "The problems (a vector of strings; empty when none) of a derivation
   `result` from `plain` to `plain'` (design, section 2):
   * `ms(V') - ms(V) = ms(novel)` exactly (leaf multisets, map keys included);
   * `ms(V) - ms(V')` has k leaves;
   * no novel leaf occurs in V;
   * the raw size is unchanged, and `:raw-novel` is `raw/novel-size`."
  [plain plain' {:keys [novel k raw-novel]}]
  (let [ms (multiset plain) ms' (multiset plain')]
    (cond-> []
      (not= (ms-minus ms' ms) (multiset novel)) (conj "ms(V') - ms(V) is not the novel leaves")
      (not= k (reduce + 0 (vals (ms-minus ms ms')))) (conj "ms(V) - ms(V') is not k leaves")
      (some #(contains? ms (raw/leaf-key %)) novel) (conj "a novel leaf occurs in V")
      (not= (raw/raw-size plain) (raw/raw-size plain')) (conj "the raw size changed")
      (not= raw-novel (raw/novel-size plain plain')) (conj "raw-novel is not raw/novel-size"))))
