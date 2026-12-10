(ns dacite.peer.literal-limits-checks
  "Page and literal size limits on the JVM and on nbb: payload sizing of
   strings and blobs, small blobs in a vector (Fixes #8), the literal cap
   and its cache, the hello frame limits, the smallest frame, the size
   model, the node bound (store.bound), the first get of a long string,
   the literal cache counts, the bound walk, inner-node fallbacks and the
   encode times of a long run of u8s and of a 64 KB blob.
   Spec:
   docs/spec/peer-v1.md 3.2. The JVM runs them from
   `dacite.peer.literal-limits-test`, one deftest each under its old name;
   nbb runs them from `dacite.peer.items-cljs-test` (`npm run items:test`).

   `is` and `testing` are `dacite.store.check`. The checks take no host
   pieces (`env` is unused)."
  (:require [dacite.host :as host]
            [dacite.peer.examples :as ex]
            [dacite.peer.frame :as frame]
            [dacite.peer.items :as items]
            [dacite.peer.msg :as msg]
            [dacite.rooted.gc :as gc]
            [dacite.reveal :as reveal]
            [dacite.store :as store]
            [dacite.store.bound :as bound]
            [dacite.store.check :refer [is testing]]
            [dacite.store.pack :as pack]
            [dacite.value :as v]
            [dacite.value.finger-tree :as ft]
            [dacite.value.lit :as lit]
            #?(:clj [clojure.test.check :as tc])
            #?(:clj [clojure.test.check.generators :as gen]
               :cljs [dacite.value.seeded-gen :as gen])
            #?(:clj [clojure.test.check.properties :as prop])
            [dacite.value.types :as types]
            [dacite.wire.binary :as bin]))

(defn- zero-bytes
  "`n` zero bytes on this host."
  [n]
  #?(:clj (byte-array n) :cljs (js/Uint8Array. n)))

(defn- host-bytes
  "Host bytes for the ints `xs` (the low 8 bits of each)."
  [xs]
  #?(:clj (byte-array (map unchecked-byte xs))
     :cljs (js/Uint8Array.from (clj->js (map #(bit-and 0xff %) xs)))))

(defn- host-bytes?
  "True for this host's bytes."
  [x]
  #?(:clj (bytes? x) :cljs (instance? js/Uint8Array x)))

(defn bytes-of
  "`n` bytes: 0, 7, 14, ... (the low 8 bits)."
  [n]
  (host-bytes (map #(* 7 %) (range n))))

(defn text
  "`n` letters a..z from `seed`: java.util.Random on the JVM, as before;
   `dacite.value.seeded-gen` on nbb."
  [n seed]
  #?(:clj (let [r (java.util.Random. seed)]
            (apply str (repeatedly n #(char (+ 97 (.nextInt r 26))))))
     :cljs (let [g (gen/choose 0 25) r (volatile! seed)]
             (apply str (repeatedly n #(.fromCharCode js/String (+ 97 (g r))))))))

(defn literal-round-trips?
  "The literal of `h` rebuilds `h` in a fresh store."
  [st h]
  (let [form (pack/literal-of st h)
        st2 (store/mem-store)
        got (pack/materialize-literal! st2 (:type form) (:body form))]
    (= (vec h) (vec got))))

(defn- reason-of [f]
  (try (f) :no-throw
       (catch #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo) e (:reason (ex-data e)))))

(defn string-and-blob-payload-counts-their-length-plus-framing
  [env]
  (let [five lit/string-wire-overhead
        hdr lit/run-header-bytes]
    (is (= 5 five))
    (is (= 6 hdr))
    (is (= (+ five 3) (lit/item-payload-bytes {:type "string" :body "abc"})))
    (is (= (+ five 4) (lit/item-payload-bytes {:type "blob" :body (bytes-of 4)})))
    (testing "a run counts every value (it counted 0), and its header"
      (is (= (+ hdr five 1 five 2 five 3)
             (lit/item-payload-bytes
              {:type "run" :body {:of "string" :values ["a" "bb" "ccc"]}})))
      (is (= (+ hdr five 2 five 5)
             (lit/item-payload-bytes
              {:type "run" :body {:of "blob" :values [(bytes-of 2) (bytes-of 5)]}}))))
    (testing "a repeat counts n copies (it counted 0), and its header"
      (is (= (+ hdr (* 10 (+ five 4)))
             (lit/item-payload-bytes
              {:type "repeat" :body {:of "string" :n 10 :value "abcd"}})))
      (is (= (+ hdr (* 3 (+ five 6)))
             (lit/item-payload-bytes
              {:type "repeat" :body {:of "blob" :n 3 :value (bytes-of 6)}}))))
    (testing "an element is never free, so a page of nulls ends"
      (is (pos? (lit/item-payload-bytes {:type "null" :body nil})))
      (is (pos? (lit/item-payload-bytes {:type "negative" :body nil})))
      (is (= (+ hdr 100) (lit/item-payload-bytes
                          {:type "repeat" :body {:of "null" :n 100 :value nil}}))))))

(defn runs-of-strings-and-blobs-chunk-within-the-budget
  [env]
  (let [vs (vec (repeat 300 "0123456789"))     ; 15 bytes each
        chunks (lit/chunk-run "string" vs 1000)]
    (is (< 1 (count chunks)))
    (is (= vs (vec (mapcat #(let [b (:body %)]
                              (if (= "run" (:type %)) (:values b) [(:body %)]))
                           chunks))))
    (is (every? #(<= (lit/item-payload-bytes %) 1000) chunks)
        "no chunk is over the budget (a single value over it is alone)"))
  (let [big (apply str (repeat 5000 \x))
        chunks (lit/chunk-run "string" [big "a"] 1000)]
    (is (= 2 (count chunks)) "a value over the budget has a chunk to itself")))

(defn a-small-blob-in-a-vector-has-a-literal-that-round-trips
  ;; Fixes #8. Split from `a-blob-in-a-vector-has-a-literal-that-round-trips`,
  ;; which keeps its long run of blobs on the JVM. The last case puts raw
  ;; host bytes (a `byte[]`, a `Uint8Array`) in `v/vector` as a blob.
  [env]
  (let [st (store/mem-store)
        b1 (v/blob st (host-bytes [1 2 3]))
        b2 (v/blob st (bytes-of 9))]
    (doseq [[label vec-of] {"[blob nil]" (v/vector st b1 (v/null st))
                            "[nil blob]" (v/vector st (v/null st) b1)
                            "[blob blob]" (v/vector st b1 b2)
                            "[blob 1]" (v/vector st b1 (v/i64 st 1))
                            "[1 blob]" (v/vector st (v/i64 st 1) b2)
                            "[blob \"s\" blob]" (v/vector st b1 (v/string st "s") b1)}]
      (testing label
        (is (literal-round-trips? st (v/hash vec-of)))))
    (testing "the peer message codec encodes it (the original report)"
      (let [st (store/mem-store)
            h (v/hash (v/vector st (zero-bytes 1) nil))]
        (is (some? (items/literal-bytes st h frame/max-payload)))))))

(defn max-literal-caps-the-item-and-defaults-to-one-payload
  [env]
  (is (= frame/max-payload pack/default-max-literal))
  (let [st (store/mem-store)
        h (v/hash (v/string st (apply str (repeat 3000 \x))))
        entry (store/await (store/s-get st h))]
    (testing "room: a literal"
      (is (= :literal (:encoding (pack/encode-item st h entry {:max-literal 4000})))))
    (testing "no room: the node entry"
      (is (= :node (:encoding (pack/encode-item st h entry {:max-literal 2000})))))))

(defn hello-limits-max-frame-accepts-the-webrtc-clamp
  [env]
  ;; 8192 (`min-max-frame`) still holds a node item in one frame. The codec
  ;; also accepts 4096 (`webrtc-max-frame`): that is what the WebRTC transport
  ;; advertises, under the node-item minimum, until node-datachannel is fixed.
  (let [hello (fn [n] {:type :hello :stream 0
                       :value (assoc-in (:value (first ex/examples))
                                        ["limits" "max-frame"] n)})]
    (is (= :invalid-message (reason-of #(msg/encode-message (hello (dec frame/webrtc-max-frame)))))
        "one under the webrtc clamp")
    (is (host-bytes? (msg/encode-message (hello frame/webrtc-max-frame)))
        "4096 is legal so a webrtc hello can be sent")
    (is (host-bytes? (msg/encode-message (hello frame/min-max-frame))))
    (is (host-bytes? (msg/encode-message (hello frame/max-frame))))
    (is (= :invalid-message (reason-of #(msg/encode-message (hello (inc frame/max-frame))))))))

(defn the-smallest-frame-holds-the-largest-node-item
  [env]
  (is (= 8192 frame/min-max-frame))
  (is (frame/min-max-frame-fits-node?))
  (is (<= frame/max-node-item-bytes (frame/max-literal-item frame/min-max-frame))))

(defn the-size-model-is-never-below-the-wire-size
  [env]
  (let [wire #(bin/byte-len (bin/encode-lit-bytes %))
        h32 (vec (repeat 32 0))
        exact [{:type "u8" :body 7} {:type "bool" :body true} {:type "i64" :body 5}
               {:type "f64" :body 1.5} {:type "ref" :body h32}
               {:type "char" :body \a} {:type "char" :body \u03bb}
               {:type "run" :body {:of "char" :values "ab\u03bb"}}
               {:type "run" :body {:of "u8" :values (zero-bytes 5)}}
               {:type "run" :body {:of "i64" :values [1 2 3]}}
               {:type "run" :body {:of "bool" :values [true false]}}
               {:type "string" :body "abc"} {:type "blob" :body (zero-bytes 3)}]
        over [{:type "repeat" :body {:of "i64" :n 2 :value 4}}   ; counts n copies
              {:type "null" :body nil} {:type "negative" :body nil}
              {:type "run" :body {:of "null" :values [nil nil]}}
              {:type "repeat" :body {:of "null" :n 2 :value nil}}
              {:type "repeat" :body {:of "bool" :n 5 :value true}}
              {:type "run" :body {:of "string" :values ["a" "bc"]}}]]
    (doseq [it exact]
      (is (= (wire it) (lit/item-payload-bytes it))
          (str "exact for " (:type it) " " (pr-str (:body it)))))
    (doseq [it over]
      (is (<= (wire it) (lit/item-payload-bytes it))
          (str "never under for " (:type it))))
    (testing "the worst case is a short run: its header is counted"
      (is (<= (wire {:type "run" :body {:of "u8" :values (zero-bytes 2)}})
              (lit/item-payload-bytes {:type "run" :body {:of "u8" :values (zero-bytes 2)}}))))))

(defn the-node-item-bound-has-room-over-the-page-budget
  [env]
  (is (<= (+ lit/page-budget 400) frame/max-node-item-bytes)
      "a full page plus its measure and the page's own fields (the worst seen is about 4.2 KB)"))

(defn the-bound-counts-no-compression-and-never-less-than-a-run-costs
  [env]
  (let [st (store/mem-store)
        b (fn [x] (- (bound/literal-item-bound st (v/hash x) nil) bound/item-header-bytes))
        wire (fn [x] (let [f (pack/literal-of st (v/hash x))]
                       (bin/byte-len (bin/encode-lit-bytes {:type (:type f) :body (:body f)}))))]
    (testing "a blob or a string is its bytes plus five"
      (is (= 105 (b (v/blob st (bytes-of 100)))))
      (is (= 105 (b (v/string st (apply str (repeat 100 \a)))))))
    (testing "equal values are counted one by one: no repeat"
      (let [x (apply v/vector st (repeat 1000 (v/i64 st 7)))]
        (is (= (+ 5 6 (* 8 1000)) (b x)))
        (is (< (wire x) 100) "the repeat is far under it")))
    (testing "two u8 as a run (8 bytes) cost more than two singles (4): the bound counts the run"
      (let [x (v/vector st (v/u8 st 1) (v/u8 st 2))]
        (is (<= (wire x) (b x)))))
    (testing "a type change starts a new group and pays its header again"
      (let [x (v/vector st (v/u8 st 1) (v/bool st true) (v/u8 st 2))]
        (is (= (+ 5 (* 3 (+ 6 1))) (b x)))
        (is (<= (wire x) (b x)))))
    (testing "a value with no literal has no bound"
      (is (nil? (bound/literal-item-bound st (vec (repeat 32 0)) nil))))))

(defn the-bound-summaries-combine-as-a-monoid
  [env]
  (let [c bound/combine
        u8 (fn [n] {:f "u8" :l "u8" :v n :b (+ 6 n)})
        ch {:f "char" :l "char" :v 3 :b 13}]
    (is (= (u8 4) (c nil (u8 4))))
    (is (= (u8 4) (c (u8 4) nil)))
    (testing "equal types merge: the header once"
      (is (= {:f "u8" :l "u8" :v 5 :b 11} (c (u8 2) (u8 3)))))
    (testing "different types do not"
      (is (= {:f "u8" :l "char" :v 5 :b 21} (c (u8 2) ch))))
    (testing "associative"
      (let [xs [(u8 1) ch (u8 2) (u8 3) ch]]
        (doseq [i (range 1 4) j (range (inc i) 5)]
          (let [[a b d] [(subvec xs 0 i) (subvec xs i j) (subvec xs j)]
                red #(reduce c nil %)]
            (is (= (red xs) (c (c (red a) (red b)) (red d)) (c (red a) (c (red b) (red d)))))))))))

(defn utf8-len-adds-over-runs-cut-at-code-points
  [env]
  ;; The bound sums the bytes of runs. That is the bytes of the joined text
  ;; only when no run cuts a surrogate pair, which the splitters never do.
  (let [s "ab\u00e9\uD83D\uDE00x\uD83D\uDE01"]
    (doseq [k (range (inc (host/cp-count s)))]
      (is (= (lit/utf8-len s)
             (+ (lit/utf8-len (host/cp-subs s 0 k)) (lit/utf8-len (host/cp-subs s k (host/cp-count s)))))
          (str "cut at code point " k)))))

(defn the-literal-cache-is-per-hash-per-cap
  [env]
  (let [st (store/mem-store)
        h (v/hash (v/string st (apply str (repeat 3000 \x))))
        entry (store/await (store/s-get st h))
        cache (atom {})]
    (is (= :literal (:encoding (pack/encode-item st h entry {:max-literal 4000 :cache cache}))))
    (is (= :node (:encoding (pack/encode-item st h entry {:max-literal 2000 :cache cache})))
        "the answer for another cap is not the cached one")
    (is (= :literal (:encoding (pack/encode-item st h entry {:max-literal 4000 :cache cache})))
        "and the first is still cached")))

(defn the-default-chunk-budget-is-at-least-a-leaf-page
  [env]
  ;; Below a page, a full page is never a literal (it is over the gate), so
  ;; the first GET of a long string carries its header and spine and not its
  ;; first characters. Two constants, kept apart: one is a soft chunk target,
  ;; the other a hard cap on a page.
  (is (>= pack/default-budget lit/page-budget))
  (is (= 4096 pack/default-budget)))

(defn the-first-get-of-a-long-string-carries-its-first-characters
  [env]
  (let [st (store/mem-store)
        s (v/string st (text 20000 9))
        chunk (pack/pack-under st (v/hash s))
        st2 (store/mem-store)]
    (pack/apply-chunk! st2 chunk)
    (is (<= (count (:items chunk)) 6))
    (is (= (subs (text 20000 9) 0 64)
           (apply str (take 64 (v/realize s))))
        "(the sender's own copy; the receiver below)")
    (let [root (:root (types/entry-data (store/await (store/s-get st2 (v/hash s)))))]
      (is (= 64 (count (filter #(store/await (store/s-has? st2 %))
                               (take 64 (ft/ft-seq st2 root)))))
          "the first 64 characters are in the first chunk"))))

;; ---------------------------------------------------------------------------
;; Properties: test.check on the JVM, a fixed seed on nbb
;; ---------------------------------------------------------------------------

(defn- property
  "Run the property `f` on `n` draws from `gens`: test.check on the JVM
   (`for-all*`, shrinking), a fixed seed on nbb (`dacite.value.seeded-gen`,
   no shrinking). Returns the result map, :pass? :seed and, on a failure,
   :shrunk; the caller asserts :pass?, as the tests did before. nbb runs
   the JVM's counts: each property here takes under 0.4 s there."
  [n gens f]
  #?(:clj (tc/quick-check n (prop/for-all* gens f))
     :cljs (gen/quick-check n (apply gen/tuple gens) #(apply f %) 21)))

(defn append-item-matches-its-definition
  ;; The fast append rewrites only the last group; it must give what
  ;; expand + conj + rle-lits gives, for any run of elements.
  [env]
  (let [slow @#'lit/append-slow
        gen-el (gen/one-of
                [(gen/fmap (fn [c] {:type "char" :body c}) (gen/elements [\a \b \u03bb]))
                 (gen/fmap (fn [n] {:type "u8" :body n}) (gen/elements [0 1 255]))
                 (gen/fmap (fn [n] {:type "i64" :body n}) (gen/elements [1 2]))
                 (gen/fmap (fn [x] {:type "string" :body x}) (gen/elements ["x" "yy"]))
                 (gen/return {:type "null" :body nil})
                 (gen/fmap (fn [h] {:type "ref" :body h}) (gen/elements [[1 2 3 4] [5 6 7 8]]))])
        norm (fn [body]
               (mapv (fn [it]
                       (if (and (map? it) (= "run" (:type it)) (lit/u8-bytes? (:values (:body it))))
                         (update-in it [:body :values] vec)
                         it))
                     body))
        r (property 200
                    [(gen/vector gen-el 0 40)]
                    (fn [els]
                      (let [fast (reduce lit/append-item [] els)
                            ref (reduce slow [] els)]
                        (= (norm fast) (norm ref)))))]
    (is (:pass? r) (pr-str (:shrunk r)))))

(defn utf8-len-is-the-length-of-the-utf8-bytes
  [env]
  (let [host-len #(count (host/utf8-bytes %))
        hi "\uD83D" lo "\uDE00"]
    (doseq [s ["" "a" "abc" "\u00e9" "\u03bb\u03bb" "\u20ac" "x\u20acy" (str hi lo) (str "a" hi lo "b")]]
      (is (= (host-len s) (lit/utf8-len s)) (pr-str s)))
    (testing "a lone surrogate has no UTF-8 form: it throws, as the encoder does (#16)"
      (doseq [s [hi lo (str hi "a") (str "a" lo) (str lo hi) (str hi hi lo) (str "z" hi) (str lo lo)]]
        (is (= :lone-surrogate (:reason (ex-data (try (lit/utf8-len s)
                                                      (catch #?(:clj Exception :cljs :default) e e)))))
            (pr-str s))))
    (testing "a character (it is called with one)"
      (is (= 2 (lit/utf8-len \u03bb)))
      (is (= 1 (lit/utf8-len \a))))
    (let [gen-cp (gen/one-of [(gen/choose 0 0x7f) (gen/choose 0x80 0x7ff) (gen/choose 0x800 0xd7ff)
                              (gen/choose 0xe000 0xffff) (gen/choose 0x10000 0x10ffff)])
          cp-str #?(:clj #(String. (Character/toChars (int %)))
                    :cljs #(.fromCodePoint js/String %))
          r (property 500
                      [(gen/vector gen-cp 0 40)]
                      (fn [cps]
                        (let [s (apply str (map cp-str cps))]
                          (= (host-len s) (lit/utf8-len s)))))]
      (is (:pass? r) (pr-str (:shrunk r))))))

(defn payload-after-append-is-the-payload-of-the-appended-body
  [env]
  (let [gen-el (gen/one-of
                [(gen/fmap (fn [c] {:type "char" :body c}) (gen/elements [\a \b \u03bb]))
                 (gen/fmap (fn [n] {:type "u8" :body n}) (gen/elements [0 1 255]))
                 (gen/fmap (fn [n] {:type "i64" :body n}) (gen/elements [1 2]))
                 (gen/fmap (fn [x] {:type "string" :body x}) (gen/elements ["x" "yy"]))
                 (gen/return {:type "null" :body nil})
                 (gen/fmap (fn [h] {:type "ref" :body h}) (gen/elements [[1 2 3 4] [5 6 7 8]]))])
        r (property 300
                    [(gen/vector gen-el 0 60)]
                    (fn [els]
                      (loop [body [] pb 0 els els]
                        (if-let [el (first els)]
                          (let [b' (lit/append-item body el)
                                pb' (lit/payload-after-append body pb b')]
                            (and (= pb' (lit/payload-bytes b'))
                                 (recur b' pb' (rest els))))
                          true))))]
    (is (:pass? r) (pr-str (:shrunk r)))))

;; ---------------------------------------------------------------------------
;; The shape builder, the literal cache, the bound walk, encode times
;; ---------------------------------------------------------------------------

(defn- now-ms
  "A clock in ms on this host."
  []
  #?(:clj (/ (System/nanoTime) 1e6) :cljs (.now js/Date)))

(def nbb-cases
  "Smaller sizes on nbb, where each element of a vector or map takes about
   2.5 ms to build and a map literal about 13 ms to rebuild (#63). The JVM
   keeps the sizes it had.

   :inner-map  the large map shape of
               `an-inner-node-literal-that-does-not-round-trip-falls-back-to-its-node-item`
               (JVM [150 40]: on nbb its 350 inner nodes take about 6 s to
               rebuild; at [30 40] it is still a HAMT of several levels)
   :leaf-strings  the vector of short strings in
               `the-leaf-page-budget-is-4-kib-and-bounds-every-page` (JVM 3000,
               about 6.8 s on nbb; 500 still makes several full pages)
   :blob-run   the long run in `a-blob-in-a-vector-has-a-literal-that-round-trips`
               (JVM 700, about 6 s on nbb; 100 still spans three pages)
   :nth-ints   [count indices probe] for the i64 vector in
               `nth-reads-inside-the-page-without-interning-its-elements`
               (JVM [3000 [0 1 511 512 513 1500 2999] 2000]; 900 still
               crosses the page edge at 512)
   :nth-strings  [count indices] for its vector of strings (JVM [800 [0 17 400 799]])
   :appends    the `v/conj` count in `a-page-is-not-recounted-for-every-element`
               (JVM 3000, about 7 s on nbb; 600 recounted every element would
               still be 6 times the limit of 100)
   :one-byte-run  elements per case in
               `alternating-one-byte-kinds-stay-in-a-minimum-frame` (JVM 3000,
               about 1.8 s a case on nbb). At 1000 with the default cap every
               case is one literal since the literal gate is one frame payload;
               the check passes a 1,500 B literal cap on nbb so the stream is
               node items and literals (`min-frame-node-opts`). At 800 or fewer
               the whole value is one literal in every case, which nbb takes
               longer to build"
  {:inner-map [30 40]
   :leaf-strings 500
   :blob-run 100
   :nth-ints [900 [0 1 511 512 513 899] 700]
   :nth-strings [150 [0 17 149]]
   :appends 600
   :one-byte-run 1000})

(def one-byte-kinds
  "Kinds that are one byte (or two) of body: the ones whose page size was
   under-counted (M1.1a review S1)."
  [:u8 :char :bool :null :greek :neg])

(defn one-byte-el
  "Element `i` of the one-byte kind `kind`."
  [st kind i]
  (case kind
    :u8 (v/u8 st (mod i 256))
    :char (v/char st (char (+ 97 (mod i 26))))
    :greek (v/char st (char (+ 0x3b1 (mod i 20))))
    :bool (v/bool st (even? (quot i 2)))
    :null (v/null st)
    :neg (v/i64 st (- (inc i)))))

(defn- four-char
  "\"s000\" .. \"s999\": a 4-character string for `i`."
  [i]
  (let [s (str i)] (str "s" (subs "000" (count s)) s)))

(defn vec-of-singletons
  "A vector of `n` one-element vectors of a 4-character string (`[[s000] [s001] ...]`),
   interned in `st`. Each inner vector is a group of one value: the bound
   charges it a 6-byte run header, the literal 1 byte."
  [st n]
  (apply v/vector st (map #(v/vector st (v/string st (four-char %))) (range n))))

(defn- vec-of-singletons-hash [st n] (v/hash (vec-of-singletons st n)))

(defn build
  "Build the shape [kind x] in `st` and return its hash. The checks here
   name their shapes; the JVM properties draw them."
  [st [kind x]]
  (case kind
    :string (v/hash (v/string st x))
    :blob (v/hash (v/blob st (bytes-of x)))
    :strings (v/hash (apply v/vector st (map #(v/string st (apply str (repeat % \s))) x)))
    :ints (v/hash (apply v/vector st (map #(v/i64 st %) (range x))))
    :blobs (v/hash (apply v/vector st (map #(v/blob st (bytes-of %)) x)))
    :map (let [[n sz] x]
           (v/hash (apply v/map st (mapcat (fn [i] [(str "k" i) (v/string st (apply str (repeat sz \v)))])
                                           (range n)))))
    :mixed (v/hash (apply v/vector st
                          (map (fn [i] (case (mod i 4)
                                         0 (v/null st)
                                         1 (v/blob st (bytes-of (mod i 50)))
                                         2 (v/string st (str "e" i))
                                         3 (v/i64 st i)))
                               (range x))))
    :one-byte (let [[kinds len n] x]
                (v/hash (apply v/vector st
                               (map (fn [i] (one-byte-el st (nth kinds (mod (quot i len) (count kinds))) i))
                                    (range n)))))
    :nested (v/hash (apply v/vector st
                           (map (fn [i] (apply v/vector st (map #(v/i64 st %) (range (mod i 9)))))
                                (range x))))
    :astral (v/hash (v/string st (apply str (map #(if (even? %) "\uD83D\uDE00" "x") (range x)))))
    ;; a vector of `x` one-element vectors of a string (a lone value per group:
    ;; the bound's worst case) and of `x` equal i64 or equal pairs (repeats)
    :singletons (vec-of-singletons-hash st x)
    :sevens (v/hash (apply v/vector st (repeat x (v/i64 st 7))))
    :pairs (v/hash (apply v/vector st (repeat x (v/vector st (v/vector st (v/string st "b") (v/string st "b"))))))))

(defn reachable-hashes
  "Every node under `h` (a node once), breadth first."
  [st h]
  (loop [q [h] seen #{} out []]
    (if (empty? q)
      out
      (let [x (peek q) q (pop q) k (gc/hash-key x)]
        (if (contains? seen k)
          (recur q seen out)
          (let [e (store/await (store/s-get st x))]
            (recur (into q (or (types/child-hashes e) [])) (conj seen k) (conj out x))))))))

(defn a-literal-is-built-once-per-hash-per-cache
  [env]
  (let [st (store/mem-store)
        shared (v/string st "the quick brown fox")
        h (v/hash (apply v/map st (mapcat (fn [i] [(str "k" i) shared]) (range 30))))
        calls (atom 0)
        real pack/literal-of]
    (with-redefs [pack/literal-of (fn [& args] (swap! calls inc) (apply real args))]
      (let [shared-h (v/hash shared)
            entry (store/await (store/s-get st shared-h))
            cache (atom {})]
        (dotimes [_ 10]
          (pack/encode-item st shared-h entry {:max-literal 16378 :cache cache}))
        (is (= 1 @calls) "ten asks, one build")
        (reset! calls 0)
        (dotimes [_ 3]
          (pack/encode-item st shared-h entry {:max-literal 16378}))
        (is (= 3 @calls) "no cache, no saving")))
    (testing "encode-value of a value holding it 30 times builds it once"
      (let [shared-key (vec (v/hash shared))
            for-shared (atom 0)]
        (with-redefs [pack/literal-of (fn [s' h' & more]
                                        (when (= shared-key (vec h')) (swap! for-shared inc))
                                        (apply real s' h' more))]
          (items/encode-value st h)
          (is (= 1 @for-shared) "the shared string is built once"))))))

(defn pack-u8-values-is-linear
  ;; It indexed a lazy seq with `nth` (O(n) each): 100 000 bytes took 110 s.
  [env]
  (let [lits (map (fn [i] {:type "u8" :body (mod i 256)}) (range 100000))
        t0 (now-ms)
        packed (@#'lit/pack-u8-values lits)
        ms (- (now-ms) t0)]
    (is (= 100000 (alength ^bytes packed)))
    (is (= [0 1 255 0] (mapv #(bit-and 0xff %) [(aget ^bytes packed 0) (aget ^bytes packed 1)
                                                 (aget ^bytes packed 255) (aget ^bytes packed 256)])))
    (is (< ms 1000) (str "took " ms " ms"))))

(defn a-64-kb-blob-encodes-in-seconds-not-minutes
  ;; 35 s before the fix, about 1 s after: the test rule (a few seconds) holds
  ;; on a loaded machine only because the work is linear now.
  [env]
  (let [st (store/mem-store)
        h (v/hash (v/blob st (bytes-of 64000)))
        t0 (now-ms)
        {:keys [items oversized]} (items/encode-value st h)
        ms (- (now-ms) t0)
        rx (items/finish! (items/accept-items! nil (bin/decode-item-stream
                                                    (frame/concat-bytes items))))]
    (is (< ms 4000) (str "encode took " ms " ms"))
    (is (empty? oversized))
    (is (some? (store/await (store/s-get (:store rx) h))) "the receiver verified and holds it")))

(defn an-inner-node-literal-that-does-not-round-trip-falls-back-to-its-node-item
  ;; The bound lets a literal through on size. An inner HAMT or finger-tree
  ;; node may still have a literal that does not rebuild its own hash (it is
  ;; not the value its entries make). Then the sender sends the node item, as
  ;; before, and the stream still verifies. This is true of finger-tree nodes.
  ;; Every HAMT node is canonical for its keys (issue #12), so a HAMT node's
  ;; literal always rebuilds its hash: the map shapes have no such node.
  [env]
  (let [cap (frame/max-literal-item)
        inner-type? #(re-find #"^(hamt|ft)/" (str (first %)))
        round-trips? (fn [st x] (try (literal-round-trips? st x) (catch #?(:clj Throwable :cljs :default) _ false)))
        fallbacks (fn [shape]
                    (let [st (store/mem-store)
                          h (build st shape)
                          cache (atom {})]
                      {:st st :root h
                       :nodes (vec (for [x (reachable-hashes st h)
                                         :let [e (store/await (store/s-get st x))]
                                         :when (and (inner-type? e)
                                                    (not= (vec x) (vec h))
                                                    (some-> (bound/literal-item-bound st x cache)
                                                            (<= cap))
                                                    (not (round-trips? st x)))]
                                     x))}))]
    (doseq [shape [[:map [13 0]] [:nested 2] [:map #?(:clj [150 40] :cljs (:inner-map nbb-cases))]]
            :let [{:keys [st root nodes]} (fallbacks shape)]]
      (testing (pr-str shape)
        (if (= :map (first shape))
          (is (empty? nodes) "a HAMT node's literal always rebuilds its hash")
          (is (seq nodes) "the shape has an inner node whose literal does not round-trip"))
        (doseq [x nodes
                :let [item (pack/encode-item st x (store/await (store/s-get st x))
                                             {:max-literal cap :cache (atom {})})]]
          (is (= :node (:encoding item)) "the node item, not the literal"))
        (let [{:keys [items]} (items/encode-value st root)
              rx (items/finish! (items/accept-items! nil (bin/decode-item-stream
                                                          (frame/concat-bytes items))))]
          (is (some? (store/await (store/s-get (:store rx) root))) "and the receiver verifies the value"))))))

(defn a-node-whose-stored-size-is-over-the-cap-is-not-walked-for-a-bound
  ;; The stored size is compared with the build gate, not the cap: the bound is
  ;; loose and the stored size counts no repeats, so a value with a stored size
  ;; over the cap can have a literal under it (600 repeated i64: 4,800 and 56
  ;; bytes). So such a vector is walked and built under a 4,000 cap. A string or
  ;; a blob has an exact bound, so the cap is its gate: a 4,500 B string is not
  ;; walked either. (A node over a frame payload is skipped without a walk:
  ;; `a-string-over-the-cap-is-not-built-to-learn-it`.)
  [env]
  (let [st (store/mem-store)
        big (v/hash (v/string st (apply str (repeat 4500 \a))))
        sevens (v/hash (apply v/vector st (repeat 600 (v/i64 st 7))))
        small (v/hash (v/string st (apply str (repeat 600 \a))))
        entry #(store/await (store/s-get st %))
        walked (atom 0)
        real pack/literal-bound
        encode #(pack/encode-item st % (entry %) {:max-literal 4000 :cache (atom {})})]
    (with-redefs [pack/literal-bound (fn [& args] (swap! walked inc) (apply real args))]
      (is (= :node (:encoding (encode big))))
      (is (zero? @walked) "a string: its stored size is exact and over the cap: no walk")
      (is (= :literal (:encoding (encode sevens))))
      (is (= 1 @walked) "stored size 4,800 is over the cap but within a frame: walked, and the 56 B literal is built")
      (reset! walked 0)
      (is (= :literal (:encoding (encode small))))
      (is (= 1 @walked) "under the cap the bound is walked")
      (testing "no cap: the size cue and the budget decide, no bound"
        (reset! walked 0)
        (pack/encode-item st small (entry small) {:budget 4096})
        (is (zero? @walked))))))

(defn a-string-over-the-cap-is-not-built-to-learn-it
  [env]
  (let [st (store/mem-store)
        big (v/string st (text 30000 3))
        small (v/string st "a")
        vec-of (v/vector st big small)
        big-key (vec (v/hash big))
        built (atom [])
        real pack/literal-of]
    (with-redefs [pack/literal-of (fn [s' h' & more]
                                    (swap! built conj (vec h'))
                                    (apply real s' h' more))]
      (let [r (items/encode-value st (v/hash vec-of))]
        (is (seq (:items r)))
        (is (not (some #{big-key} @built))
            "neither the string, nor (through the vector) a form of it")))))

(defn the-leaf-page-budget-is-4-kib-and-bounds-every-page
  [env]
  (is (= 4096 lit/page-budget))
  (testing "a string of 20 000 characters: every node item near the budget"
    (let [st (store/mem-store)
          h (v/hash (v/string st (apply str (repeat 20000 \a))))
          order (reveal/page-order st h)
          sizes (map #(bin/byte-len (reveal/encode-page st {:hash %})) order)]
      (is (< 3 (count order)))
      (is (<= (apply max sizes) frame/max-node-item-bytes))
      (is (< 4096 (apply max sizes)) "and a full page is about 4 KiB, not 1")))
  (testing "a vector of 3000 short strings"
    (let [st (store/mem-store)
          h (v/hash (apply v/vector st (map #(v/string st (str "s" %))
                                            (range #?(:clj 3000 :cljs (:leaf-strings nbb-cases))))))
          sizes (map #(bin/byte-len (reveal/encode-page st {:hash %})) (reveal/page-order st h))]
      (is (<= (apply max sizes) frame/max-node-item-bytes)))))

;; JUSTIFICATION for the time (rule: a check over about 1.5 s needs one): about
;; 1.7 s on nbb even at 100 blobs (`nbb-cases`): building the vector and
;; verifying the stream, at the nbb cost of #63. Its nbb ceiling is in `slow-ms`.
(defn a-blob-in-a-vector-has-a-literal-that-round-trips
  ;; The small blobs are `a-small-blob-in-a-vector-has-a-literal-that-round-trips`.
  ;; This is the long run: 700 blobs on the JVM, fewer on nbb (`nbb-cases`).
  [env]
  (testing "a long run of blobs reveals and verifies"
    (let [st (store/mem-store)
          h (v/hash (apply v/vector st (map #(v/blob st (bytes-of (+ 1 (mod % 40)))) (range #?(:clj 700 :cljs (:blob-run nbb-cases))))))
          {:keys [items]} (items/encode-value st h)
          rx (items/finish! (items/accept-items! nil (bin/decode-item-stream
                                                      (frame/concat-bytes items))))]
      (is (some? (store/await (store/s-get (:store rx) h)))))))

(defn nth-reads-inside-the-page-without-interning-its-elements
  [env]
  (let [[n-ints int-at int-probe] #?(:clj [3000 [0 1 511 512 513 1500 2999] 2000]
                                     :cljs (:nth-ints nbb-cases))
        [n-strs strs-at] #?(:clj [800 [0 17 400 799]] :cljs (:nth-strings nbb-cases))
        st (store/mem-store)
        text (apply str (map #(char (+ 97 (mod % 26))) (range 9000)))
        s (v/string st text)
        vec-of (apply v/vector st (map #(v/i64 st %) (range n-ints)))
        blob (v/blob st (bytes-of 9000))
        strs (apply v/vector st (map #(v/string st (str "item " %)) (range n-strs)))]
    (testing "same elements as the sequence, at the page edges and between"
      (doseq [i [0 1 4095 4096 4097 8999]]
        (is (= (nth text i) (v/realize (v/nth s i))) (str "string " i)))
      (doseq [i int-at]
        (is (= (host/->i64 i) (v/realize (v/nth vec-of i))) (str "vector " i)))
      (doseq [i [0 4095 4096 8999]]
        (is (= (bit-and 0xff (aget ^bytes (bytes-of 9000) i))
               (bit-and 0xff (v/realize (v/nth blob i))))
            (str "blob " i)))
      (doseq [i strs-at]
        (is (= (str "item " i) (apply str (v/realize (v/nth strs i)))) (str "strings " i))))
    (testing "no element of the page is interned to answer"
      (let [interned (atom 0)
            real lit/intern-lit-item!]
        (with-redefs [lit/intern-lit-item! (fn [& args] (swap! interned inc) (apply real args))]
          (v/realize (v/nth s 5000))
          (v/realize (v/nth vec-of int-probe))
          (is (<= @interned 2) "one element a call, not the page"))))))

(defn a-page-is-not-recounted-for-every-element
  [env]
  (let [real lit/payload-bytes
        calls (atom 0)
        st (store/mem-store)]
    (with-redefs [lit/payload-bytes (fn [b] (swap! calls inc) (real b))]
      (let [n #?(:clj 3000 :cljs (:appends nbb-cases))
            h (v/hash (reduce (fn [c i] (v/conj c (v/char st (char (+ 97 (mod i 26))))))
                              (v/vector st) (range n)))]
        (is (some? h))
        (is (< @calls 100) (str @calls " recounts for " n " appends"))))))

(defn- min-frame-node-opts
  "The options of `alternating-one-byte-kinds-stay-in-a-minimum-frame`: the
   minimum frame, and on nbb a 1,500 B literal cap. With the default cap (4,096)
   and the literal gate at one frame payload (the nested-literal fix) all six
   nbb cases (1,000 elements, literals of 2.0 to 3.8 KB) are one literal, so the
   node items the check was written for are not sent. A 1,500 B cap makes each
   case 3 node items and 2 literals. The JVM (3,000 elements) is node items and
   literals with the default cap."
  []
  (cond-> {:max-frame-bytes frame/min-max-frame}
    #?(:cljs true :clj false) (assoc :max-literal-bytes 1500)))

;; JUSTIFICATION for the time (rule: a check over about 1.5 s needs one): about
;; 4.5 s on nbb: six cases, each a 1000-element vector (about 0.5 s to build,
;; #63) and a min-frame stream. Fewer elements make the stream one literal,
;; which is slower and no longer the JVM's shape (`nbb-cases`). With the
;; default cap (4,096) and the literal gate at one frame payload (the
;; nested-literal fix) all six nbb cases were one literal, built once: 11 to
;; 13 s on this box and 15.5 s on the review's box, so the ceiling went to 16 s
;; and the node items the check was written for were not sent. nbb now passes a
;; 1,500 B literal cap (see `min-frame-node-opts`): the stream is node items
;; and literals again, 6.6 to 9.7 s here. The review's box was about 1.4x this
;; one (15.5 s against 11 to 13 s), so about 13.5 s there for 9.7 s here. The
;; ceiling is 14 s: above that estimate, under the 16 s it had.
(defn alternating-one-byte-kinds-stay-in-a-minimum-frame
  ;; The review's cases: 6 000 elements of two kinds, one at a time. A node
  ;; item was 8 261 bytes for u8/char, over the minimum frame's cap of 8 149.
  ;; The JVM builds 3000 of each; nbb fewer (`nbb-cases`).
  [env]
  (doseq [[label kinds len] [["u8/char" [:u8 :char] 1] ["char/bool" [:char :bool] 1]
                             ["u8/greek" [:u8 :greek] 1] ["bool/greek" [:bool :greek] 1]
                             ["char/null" [:char :null] 1] ["u8/bool x2" [:u8 :bool] 2]]]
    (let [st (store/mem-store)
          h (build st [:one-byte [kinds len #?(:clj 3000 :cljs (:one-byte-run nbb-cases))]])
          sizes (map #(bin/byte-len (reveal/encode-page st {:hash %})) (reveal/page-order st h))]
      (is (<= (apply max sizes) frame/max-node-item-bytes) label)
      (let [{:keys [encs oversized]} (items/encode-value st h (min-frame-node-opts))]
        (is (empty? oversized) label)
        (is (some #{:node} encs) (str label ": the stream has node items"))))))

;; ---------------------------------------------------------------------------
;; A value whose literal fits the cap is sent as a literal, at any depth
;; ---------------------------------------------------------------------------

(defn real-literal-item-bytes
  "Wire bytes of the single literal item for `h` with no cap, or nil when it has none."
  [st h]
  (let [it (pack/encode-item st h (store/await (store/s-get st h)) {:max-literal 1000000})]
    (when (= :literal (:encoding it))
      (bin/byte-len (bin/encode-item {:enc :literal :hash h
                                      :literal {:type (:type it) :body (:body it)}})))))

(defn- sent
  "What `items/encode-value` sends for `h` cold (nothing held) under the literal
   cap `cap` (wire bytes of one item): {:items n :bytes total :encs [..]
   :verified? the receiver verifies and holds h}."
  [st h cap]
  (let [{:keys [items encs]} (items/encode-value st h {:max-literal-bytes cap})
        rx (items/finish! (items/accept-items! nil (bin/decode-item-stream
                                                    (frame/concat-bytes items))))]
    {:items (count items) :bytes (reduce + (map bin/byte-len items)) :encs encs
     :verified? (some? (store/await (store/s-get (:store rx) h)))}))

(defn boundary-pins
  "`[[s000] [s001] ...]` x n for each row [n lit-bytes split] at the cap `cap`:
   the real literal item is `lit-bytes`; when it fits the cap the value is sent
   as that one literal item (even where the bound, 18 B per inner vector against
   a real 13, is over the cap), else as `split` = [items bytes]."
  [cap rows]
  (let [st (store/mem-store)]
    (doseq [[n lit-bytes split] rows
            :let [h (v/hash (vec-of-singletons st n))
                  {:keys [items bytes encs verified?]} (sent st h cap)
                  bnd (bound/literal-item-bound st h (atom {}))]]
      (testing (str n " x [str4] at cap " cap)
        (is (= lit-bytes (real-literal-item-bytes st h)) "the real literal item")
        (is verified? "the receiver verifies and holds the root")
        (if (<= lit-bytes cap)
          (do (is (= [:literal] encs) "one literal item")
              (is (= [1 lit-bytes] [items bytes])))
          (do (is (some #{:node} encs) "over the cap: nodes")
              (is (= split [items bytes]) "and the literals of the pages under them")))
        (is (= [(+ 48 (* 18 n)) (+ 48 (* 13 n))] [bnd lit-bytes])
            "the bound is 18 B per inner vector, the literal 13")))))

(defn a-cold-value-whose-literal-fits-the-cap-is-one-literal-item
  ;; At a 300 B cap, so that nbb builds only 15 to 20 inner vectors (the 4,096 B
  ;; pins, N = 224 .. 312, are JVM deftests of the same `boundary-pins`).
  ;; N = 15 .. 19: the literal fits (243 B at 15, 295 at 19) and the bound
  ;; (318 and 390) does not: the old gate sent nodes. N = 20: 308 B, split.
  [env]
  (boundary-pins 300 [[15 243] [19 295] [20 308 [25 2444]]]))

(defn repeats
  "A repeated value is one literal whatever its bound, at the cap `cap`:
   [[b b]] x `pairs` and `sevens` repeated i64. The bound counts every repeat
   (15,048 for the 500 pairs: 30 B each), the literal does not (68 B); the
   stored size of `sevens` i64 is 8 B each and is compared with the build gate,
   not the cap. A bound over one frame payload is still not built."
  [cap pairs sevens]
  (let [st (store/mem-store)
        pair (v/vector st (v/vector st (v/string st "b") (v/string st "b")))
        pairs-h (v/hash (apply v/vector st (repeat pairs pair)))
        sevens-h (v/hash (apply v/vector st (repeat sevens (v/i64 st 7))))]
    (doseq [[label h lit-bytes] [[(str "[[b b]] x " pairs) pairs-h 68] [(str sevens " x 7") sevens-h 56]]]
      (testing label
        (is (= lit-bytes (real-literal-item-bytes st h)))
        (is (< cap (bound/literal-item-bound st h (atom {}))) "the bound is over the cap")
        (is (= [:literal] (:encs (sent st h cap))))
        (is (= lit-bytes (:bytes (sent st h cap))))))))

(defn a-repeated-value-is-one-literal-whatever-its-bound
  ;; Cap 300: 20 pairs (bound 648) and 50 repeated i64 (bound 448, stored size
  ;; 400). The 4,096 B cap with 500 and 1,000 is the JVM deftest.
  [env]
  (repeats 300 20 50))

(defn a-repeated-value-over-a-frame-bound-is-not-built
  ;; JVM only (`jvm-checks`): 3000 elements. A bound over one frame payload (16,378) is still not built, so a literal
  ;; that would fit is sent as nodes: a known limit, not a promise (3000
  ;; repeated i64: a 56 B literal, a bound of 24,048).
  [env]
  (let [st (store/mem-store)
        h (v/hash (apply v/vector st (repeat 3000 (v/i64 st 7))))]
    (is (< pack/default-max-literal (bound/literal-item-bound st h (atom {}))))
    (is (= 56 (real-literal-item-bytes st h)))
    (is (< 1 (count (:encs (sent st h items/default-max-literal-bytes)))))))

(defn- no-node-item-under
  "True when none of the node items sent is for a node of `x`'s subtree: `x`
   arrived inside literal item(s)."
  [st sent-hashes sent-encs x]
  (let [under (into #{} (map gc/hash-key) (reachable-hashes st (v/hash x)))]
    (not-any? (fn [[h e]] (and (= :node e) (contains? under (gc/hash-key h))))
              (map vector sent-hashes sent-encs))))

(defn nested-subtree
  "A small subtree `x` (`n` x [str4], literal item `lit` B, bound over `cap`)
   at depth 1, 2 and 3 in a map with a string of `filler` chars: the root is
   over the cap (`cap`), so the maps and vectors above `x` are nodes. `x`
   must come as literal(s) at every depth, with no node item of its own, and
   the whole is about the filler plus `x`'s literal, not what the old gate sent."
  [cap n filler max-bytes]
  (let [st (store/mem-store)
        x (vec-of-singletons st n)
        big (v/string st (apply str (repeat filler \a)))
        d1 (v/map st "big" big "x" x)
        d2 (v/map st "big" big "v" (v/vector st (v/map st "k" x)))
        d3 (v/map st "big" big "v" (v/vector st (v/map st "w" (v/vector st x))))]
    (doseq [[label root] [["depth 1: {x}" d1] ["depth 2: {v [{k x}]}" d2] ["depth 3: {v [{w [x]}]}" d3]]
            :let [h (v/hash root)
                  {:keys [hashes encs covers items]} (items/encode-value st h {:max-literal-bytes cap})]]
      (testing label
        (is (some #(contains? % (gc/hash-key (v/hash x)))
                  (map (fn [e c] (when (= :literal e) c)) encs covers))
            "a literal item covers x")
        (is (no-node-item-under st hashes encs x) "no node item of x was sent")
        (is (< (reduce + (map bin/byte-len items)) max-bytes) "no more than the pages and x's literal")))))

(defn a-small-subtree-deep-in-a-larger-value-is-sent-as-a-literal
  ;; Cap 300, x = 19 x [str4] (literal 295 B, bound 390), a 350-char filler:
  ;; under 2,500 B in all (the old gate: see the 4,096 B version).
  ;; The 4,096 B version (300 x [str4], literal 3,948 B, bound 5,448, filler
  ;; 4,200) is the JVM deftest.
  [env]
  (nested-subtree 300 19 350 2500))

(defn a-string-or-blob-bound-is-exact-and-one-over-the-cap-is-not-built
  ;; `build-literal` builds a literal whose bound is up to one frame payload (the
  ;; bound is loose for runs and repeats), but a string and a blob have neither:
  ;; their bound is the literal's exact size (5 B of framing, the bytes, the
  ;; 37 B item header), so one over the cap is not built to find that out, even
  ;; with a bound that fits a frame. At a 300 B cap (nbb): 258 chars is an item of
  ;; 300, 259 is 301; 200 two-byte chars is 442.
  [env]
  (let [st (store/mem-store)
        built (atom 0)
        real pack/literal-of
        text-of (fn [n ch] (apply str (repeat n ch)))
        values [["string 100" (v/string st (text-of 100 \a))]
                ["string 258 (item 300: the cap)" (v/string st (text-of 258 \a))]
                ["string 259 (item 301)" (v/string st (text-of 259 \a))]
                ["string 400 B (200 two-byte chars)" (v/string st (text-of 200 \u00e9))]
                ["blob 259 (item 301)" (v/blob st (bytes-of 259))]]]
    (with-redefs [pack/literal-of (fn [& args] (swap! built inc) (apply real args))]
      (doseq [[label x] values
              :let [h (v/hash x)
                    entry (store/await (store/s-get st h))
                    b (bound/literal-item-bound st h (atom {}))
                    lit (real-literal-item-bytes st h)
                    _ (reset! built 0)
                    item (pack/encode-item st h entry {:max-literal 300 :cache (atom {})})]]
        (testing label
          (is (= b lit) "the bound is the exact literal item size")
          (if (<= lit 300)
            (do (is (= :literal (:encoding item)))
                (is (= 1 @built)))
            (do (is (= :node (:encoding item)))
                (is (zero? @built) "over the cap by its bound: not built"))))))))

(def slow-ms
  "nbb ceilings above `check/max-ms`, each with a JUSTIFICATION on its check.
   The JVM runs every check under `check/max-ms`."
  #?(:clj {}
     :cljs {"a-blob-in-a-vector-has-a-literal-that-round-trips" 3500
            "alternating-one-byte-kinds-stay-in-a-minimum-frame" 14000}))

(def checks
  {"string-and-blob-payload-counts-their-length-plus-framing" string-and-blob-payload-counts-their-length-plus-framing
   "runs-of-strings-and-blobs-chunk-within-the-budget" runs-of-strings-and-blobs-chunk-within-the-budget
   "a-small-blob-in-a-vector-has-a-literal-that-round-trips" a-small-blob-in-a-vector-has-a-literal-that-round-trips
   "max-literal-caps-the-item-and-defaults-to-one-payload" max-literal-caps-the-item-and-defaults-to-one-payload
   "hello-limits-max-frame-accepts-the-webrtc-clamp" hello-limits-max-frame-accepts-the-webrtc-clamp
   "the-smallest-frame-holds-the-largest-node-item" the-smallest-frame-holds-the-largest-node-item
   "the-size-model-is-never-below-the-wire-size" the-size-model-is-never-below-the-wire-size
   "the-node-item-bound-has-room-over-the-page-budget" the-node-item-bound-has-room-over-the-page-budget
   "the-bound-counts-no-compression-and-never-less-than-a-run-costs" the-bound-counts-no-compression-and-never-less-than-a-run-costs
   "the-bound-summaries-combine-as-a-monoid" the-bound-summaries-combine-as-a-monoid
   "utf8-len-adds-over-runs-cut-at-code-points" utf8-len-adds-over-runs-cut-at-code-points
   "the-literal-cache-is-per-hash-per-cap" the-literal-cache-is-per-hash-per-cap
   "the-default-chunk-budget-is-at-least-a-leaf-page" the-default-chunk-budget-is-at-least-a-leaf-page
   "the-first-get-of-a-long-string-carries-its-first-characters" the-first-get-of-a-long-string-carries-its-first-characters
   "append-item-matches-its-definition" append-item-matches-its-definition
   "utf8-len-is-the-length-of-the-utf8-bytes" utf8-len-is-the-length-of-the-utf8-bytes
   "payload-after-append-is-the-payload-of-the-appended-body" payload-after-append-is-the-payload-of-the-appended-body
   "a-literal-is-built-once-per-hash-per-cache" a-literal-is-built-once-per-hash-per-cache
   "pack-u8-values-is-linear" pack-u8-values-is-linear
   "a-64-kb-blob-encodes-in-seconds-not-minutes" a-64-kb-blob-encodes-in-seconds-not-minutes
   "an-inner-node-literal-that-does-not-round-trip-falls-back-to-its-node-item" an-inner-node-literal-that-does-not-round-trip-falls-back-to-its-node-item
   "a-node-whose-stored-size-is-over-the-cap-is-not-walked-for-a-bound" a-node-whose-stored-size-is-over-the-cap-is-not-walked-for-a-bound
   "a-string-over-the-cap-is-not-built-to-learn-it" a-string-over-the-cap-is-not-built-to-learn-it
   "a-string-or-blob-bound-is-exact-and-one-over-the-cap-is-not-built" a-string-or-blob-bound-is-exact-and-one-over-the-cap-is-not-built
   "the-leaf-page-budget-is-4-kib-and-bounds-every-page" the-leaf-page-budget-is-4-kib-and-bounds-every-page
   "a-blob-in-a-vector-has-a-literal-that-round-trips" a-blob-in-a-vector-has-a-literal-that-round-trips
   "nth-reads-inside-the-page-without-interning-its-elements" nth-reads-inside-the-page-without-interning-its-elements
   "a-page-is-not-recounted-for-every-element" a-page-is-not-recounted-for-every-element
   "alternating-one-byte-kinds-stay-in-a-minimum-frame" alternating-one-byte-kinds-stay-in-a-minimum-frame
   "a-cold-value-whose-literal-fits-the-cap-is-one-literal-item" a-cold-value-whose-literal-fits-the-cap-is-one-literal-item
   "a-repeated-value-is-one-literal-whatever-its-bound" a-repeated-value-is-one-literal-whatever-its-bound
   "a-small-subtree-deep-in-a-larger-value-is-sent-as-a-literal" a-small-subtree-deep-in-a-larger-value-is-sent-as-a-literal})

#?(:clj
   (def jvm-checks
     "The same checks at the real 4,096 B literal cap. They build up to 500 inner
      values, which nbb does in several seconds (#63): JVM only, run from
      `dacite.peer.literal-limits-test`. The sizes are the bug's window: the
      literal fits up to N = 311 (4,091 B) of `[[s000] ...]` and the old gate
      stopped at N = 224 (bound 4,080)."
     ;; JUSTIFICATION for the time of the first (about 1.3 s on the JVM, over 1.5 s
     ;; on a slow CI box): five vectors of 224 to 312 inner vectors, each built,
     ;; encoded and verified by a receiver; the size of the window is the point
     ;; of the pins (the literal fits to N = 311, the old gate stopped at 224).
     {"the-4096-cap-boundary-pins-at-224-225-300-311-and-312"
      (fn [_] (boundary-pins items/default-max-literal-bytes
                             [[224 2960] [225 2973] [300 3948] [311 4091]
                              ;; over the cap (4,104): split into nodes and the literal of
                              ;; each inner vector, as before the fix (the property is for
                              ;; a value under the cap, not for the pages of a larger one)
                              [312 4104 [321 27562]]]))
      "a-repeated-value-over-a-frame-bound-is-not-built"
      a-repeated-value-over-a-frame-bound-is-not-built
      "a-repeated-value-is-one-literal-at-the-4096-cap"
      (fn [_] (repeats items/default-max-literal-bytes 500 1000))
      "a-small-subtree-deep-in-a-value-is-a-literal-at-the-4096-cap"
      ;; 300 x [str4] (literal 3,948 B, bound 5,448) under a 4,200-char string:
      ;; about 9,800 B in all (about 4,850 of them the string's pages), where the old
      ;; gate sent about 27,000 B for x alone
      (fn [_] (nested-subtree items/default-max-literal-bytes 300 4200 10000))}))
