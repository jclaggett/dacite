(ns dacite.store.slot-value
  "Value equality for the reserved root slot's compare-and-set.

   The slot holds any EDN value, which may hold host bytes (`byte[]` on
   the JVM, `Buffer` or `Uint8Array` on nbb). `=` compares host bytes by
   identity, and file and LMDB stores decode fresh bytes on every read, so
   a value read back would never equal the stored one. `slot-value=` is
   `=` with host bytes compared by content, also inside maps, vectors,
   sets and lists.")

(defn- bytes-like? [x]
  #?(:clj (bytes? x)
     ;; Buffer is a Uint8Array, and browser builds have no js/Buffer.
     :cljs (instance? js/Uint8Array x)))

(defn- byte-at [x i]
  #?(:clj (bit-and 0xff (aget ^bytes x (int i)))
     :cljs (aget x i)))

(defn- bytes-content= [a b]
  (let [n #?(:clj (alength ^bytes a) :cljs (.-length a))]
    (and (= n #?(:clj (alength ^bytes b) :cljs (.-length b)))
         (loop [i 0]
           (cond (= i n) true
                 (= (byte-at a i) (byte-at b i)) (recur (inc i))
                 :else false)))))

(defn slot-value=
  "True if slot values `a` and `b` are equal by value. Like `=`, except
   that host bytes are equal when their contents are equal."
  [a b]
  (cond
    (and (bytes-like? a) (bytes-like? b)) (bytes-content= a b)
    (or (bytes-like? a) (bytes-like? b)) false
    (and (map? a) (map? b))
    (and (= (count a) (count b))
         (every? (fn [k] (and (contains? b k) (slot-value= (get a k) (get b k))))
                 (keys a)))
    (and (set? a) (set? b))
    ;; One-to-one: each element of b matches at most one element of a.
    ;; slot-value= is an equivalence, so greedy removal is exact.
    (and (= (count a) (count b))
         (loop [xs (seq a) ys (vec b)]
           (if-let [[x & more] xs]
             (let [i (first (keep-indexed #(when (slot-value= x %2) %1) ys))]
               (and (some? i)
                    (recur more (into (subvec ys 0 i) (subvec ys (inc i))))))
             true)))
    (and (sequential? a) (sequential? b))
    (and (= (count a) (count b))
         (every? true? (map slot-value= a b)))
    :else (= a b)))
