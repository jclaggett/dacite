(ns dacite.value.path-checks
  "Field access and path updates (stay on the value, no dac->clj), on the
   JVM and on nbb.

   These were the bodies of `dacite.value.path-test`. The JVM runs them from
   that namespace, one deftest each under its old name. nbb runs them from
   `dacite.value-cljs-test` (`npm run value:test`). A `thrown?
   clojure.lang.ExceptionInfo` there is `throws-info?` here.

   `pr-str-renders-long-strings` also checked that `v/pr-str` of a vector
   renders its elements. That line stays in the JVM deftest: the collection
   render is `dacite.value.render` (.clj), and nbb prints the type name.

   `is` is `dacite.store.check`."
  (:require [dacite.host :as host]
            [dacite.store :as store]
            [dacite.store.check :refer [is throws-info?]]
            [dacite.value :as v]
            [dacite.value.collections :as coll]
            [dacite.value.types :as types]))

(defn- host-bytes
  "Host bytes for the ints `xs`."
  [xs]
  #?(:clj (byte-array xs) :cljs (js/Uint8Array.from (clj->js xs))))

(defn- ubytes
  "Host bytes as a vector of unsigned ints."
  [bs]
  #?(:clj (mapv #(bit-and % 0xFF) bs) :cljs (vec (js/Array.from bs))))

(defn native-field-access
  [_]
  (let [st (store/mem-store)
        s (v/string st "dark")
        n (v/i64 st 30)
        b (v/bool st true)]
    (is (= "dark" (v/native s)))
    (is (= 30 (v/native-int n)))
    (is (= true (v/native b)))
    (is (nil? (v/native nil)))
    (is (= "already" (v/native "already")))
    (is (throws-info? #(v/native (v/vector st 1 2))))
    (is (throws-info? #(v/native (v/map st "k" "v"))))))

(defn string-char-limit
  [_]
  (let [st (store/mem-store)
        long-s (v/string st (apply str (repeat 100 \x)))]
    (is (= (apply str (repeat 100 \x)) (v/native long-s)))
    (is (throws-info? #(v/native long-s 10)))
    (is (throws-info? #(v/native long-s 10)))
    (binding [v/*string-char-limit* 10]
      (is (throws-info? #(v/native long-s)))
      (is (throws-info? #(v/native long-s))))
    (is (= "dark" (v/native (v/string st "dark") 10)))))

(defn pr-str-renders-long-strings
  [_]
  (let [st (store/mem-store)
        short-s (v/string st "dark")
        long-s (v/string st (apply str (repeat 100 \x)))]
    (is (= "\"dark\"" (v/pr-str short-s)))
    (is (re-find #"^\"x{10}…\" \(100 chars\)$" (v/pr-str long-s 10)))
    (is (re-find #"^\"x{64}…\" \(100 chars\)$" (v/pr-str long-s)))
    (binding [v/*string-char-limit* 8]
      (is (re-find #"^\"x{8}…\" \(100 chars\)$" (v/pr-str long-s))))
    (is (= "nil" (v/pr-str nil)))))

(defn get-in-assoc-in
  [_]
  (let [st (store/mem-store)
        cfg (v/map st
                   "theme" "dark"
                   "timeout" 30
                   "features" (v/vector st "a" "b"))]
    (is (= "dark" (v/native (v/get-in cfg ["theme"]))))
    (is (= 30 (v/native-int (v/get-in cfg ["timeout"]))))
    (is (= "a" (v/native (v/get-in cfg ["features" 0]))))
    (is (= :missing (v/get-in cfg ["nope"] :missing)))
    (is (identical? cfg (v/get-in cfg [])))
    (let [cfg' (v/assoc-in cfg ["timeout"] 90)]
      (is (= 90 (v/native-int (v/get-in cfg' ["timeout"]))))
      (is (= 30 (v/native-int (v/get-in cfg ["timeout"])))
          "assoc-in is immutable"))
    (let [cfg' (v/assoc-in cfg ["nested" "x"] "y")]
      (is (= "y" (v/native (v/get-in cfg' ["nested" "x"])))))
    (is (throws-info? #(v/assoc-in cfg [] 1)))))

(defn update-and-update-in
  [_]
  (let [st (store/mem-store)
        cfg (v/map st
                   "timeout" 30
                   "features" (v/vector st "a"))]
    (is (= 31 (v/native-int (v/get (v/update cfg "timeout" (fn [n] (+ (v/native-int n) 1)))
                               "timeout"))))
    (let [cfg' (v/update cfg "features" v/conj "b")]
      (is (= (host/word 2) (v/count (v/get cfg' "features"))))
      (is (= "b" (v/native (v/nth (v/get cfg' "features") 1)))))
    (let [cfg' (v/update-in cfg ["features" 0] (fn [_] "z"))]
      (is (= "z" (v/native (v/get-in cfg' ["features" 0])))))))

(defn slice-shares-leaves-and-bounds
  [_]
  (let [st (store/mem-store)
        vec (v/vector st 0 1 2 3 4 5 6 7 8 9)
        mid (v/slice vec 3 7)]
    (is (= "vector" (v/type mid)))
    (is (= (host/word 4) (v/count mid)))
    (is (= 3 (v/native-int (v/nth mid 0))))
    (is (= 6 (v/native-int (v/nth mid 3))))
    (is (= (v/hash vec) (v/hash (v/slice vec 0))))
    (is (host/word-zero? (v/count (v/slice vec 4 4))))
    (let [built (v/vector st 3 4 5 6)]
      (is (= (v/hash built) (v/hash mid))
          "slice of the same elements has the same value hash"))
    (is (throws-info? #(v/slice vec 3 11)))
    (is (throws-info? #(v/slice vec -1 3)))
    (is (throws-info? #(v/slice (v/map st "k" 1) 0 1)))))

(defn slice-string-preserves-type-and-hash
  [_]
  (let [st (store/mem-store)
        s (v/string st "hello world")
        mid (v/slice s 6 11)]
    (is (= "string" (v/type mid)))
    (is (= "world" (v/native mid)))
    (is (= (v/hash (v/string st "world")) (v/hash mid)))
    (is (= (v/hash s) (v/hash (v/slice s 0))))
    (is (host/word-zero? (v/count (v/slice s 3 3))))
    (is (= "" (v/native (v/slice s 3 3))))))

(defn slice-blob-preserves-type-and-hash
  [_]
  (let [st (store/mem-store)
        b (v/blob st (host-bytes [1 2 3 4 5]))
        mid (v/slice b 1 4)]
    (is (= "blob" (v/type mid)))
    (is (= [2 3 4] (ubytes (v/as-bytes mid))))
    (is (= (v/hash (v/blob st (host-bytes [2 3 4]))) (v/hash mid)))
    (is (= (v/hash b) (v/hash (v/slice b 0))))))

(defn as-bytes-blob
  [_]
  (let [st (store/mem-store)
        b (v/blob st (host-bytes [1 2 3 4]))]
    (is (= [1 2 3 4] (ubytes (v/as-bytes b))))
    (is (throws-info? #(v/as-bytes b 2)))
    (is (throws-info? #(v/as-bytes (v/string st "nope"))))
    (store/await (store/s-delete st (v/hash b)))
    (try
      (v/as-bytes b)
      (is false "expected missing throw")
      (catch #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo) e
        (is (true? (:dacite/missing (ex-data e))))))))

(defn- pattern-bytes
  "Host bytes of length `n`, with every byte value 0..255."
  [n]
  (host-bytes (mapv #(mod (* 7 %) 256) (range n))))

(defn- root-type
  "Type name of the finger-tree root of blob `b`."
  [b]
  (let [st (v/dacite-store b)
        root (:root (types/entry-data (store/require-node st (v/hash b))))]
    (types/entry-type (store/require-node st root))))

(defn as-bytes-multi-page-blob
  "`v/as-bytes` of empty, one-page and many-page blobs (64 KiB) returns
   the bytes, through the page-buffer copy
   (`coll/blob-host-bytes`), not the boxed leaf walk."
  [_]
  (let [st (store/mem-store)]
    (doseq [[label n] [["empty" 0] ["single-page" 1000] ["multi-page" 65536]]]
      (let [src (pattern-bytes n)
            b (v/blob st src)
            out (v/as-bytes b nil)]
        (is (some? (coll/blob-host-bytes st (v/hash b))) (str label ": fast path"))
        (is (= #?(:clj (class (byte-array 0)) :cljs js/Uint8Array)
               #?(:clj (class out) :cljs (cljs.core/type out)))
            (str label ": host byte buffer"))
        (is (= (ubytes src) (ubytes out)) (str label ": bytes"))))
    (let [b (v/blob st (pattern-bytes 65536))]
      (is (= "ft/deep" (root-type b)) "64 KiB spans many pages")
      (is (= "ft/digit" (root-type (v/blob st (pattern-bytes 1000))))
          "1000 bytes is one page"))
    ;; Zero-filled (or padded) data stores repeated pages as
    ;; {:type "repeat" :body {:of "ref" ...}}, which must stay on the fast path.
    (doseq [[label src] [["zero-filled" (host-bytes (repeat 65536 0))]
                         ["0xFF-filled" (host-bytes (repeat 65536 255))]]]
      (let [b (v/blob st src)
            out (v/as-bytes b nil)]
        (is (= "ft/deep" (root-type b)) (str label ": 64 KiB spans many pages"))
        (is (some? (coll/blob-host-bytes st (v/hash b))) (str label ": fast path"))
        (is (= #?(:clj (class (byte-array 0)) :cljs js/Uint8Array)
               #?(:clj (class out) :cljs (cljs.core/type out)))
            (str label ": host byte buffer"))
        (is (= (ubytes src) (ubytes out)) (str label ": bytes"))))))

(defn as-bytes-sliced-blob
  "`v/as-bytes` of a blob made by `v/slice` returns the sliced bytes
   through the page-buffer copy (`coll/blob-host-bytes`).

   A separate check from `as-bytes-multi-page-blob`: `v/slice` is slow on
   nbb (about 0.7 s for 600 bytes), and together the two would pass the
   per-check time cap. 600 bytes is the smallest source tried whose slice
   is an ft/deep tree (a single page would not exercise page refs)."
  [_]
  (let [st (store/mem-store)
        src (pattern-bytes 600)
        s (v/slice (v/blob st src) 3 597)
        out (v/as-bytes s nil)]
    (is (= "blob" (v/type s)))
    (is (= "ft/deep" (root-type s)) "the slice spans pages")
    (is (some? (coll/blob-host-bytes st (v/hash s))) "slice: fast path")
    (is (= #?(:clj (class (byte-array 0)) :cljs js/Uint8Array)
           #?(:clj (class out) :cljs (cljs.core/type out)))
        "slice: host byte buffer")
    (is (= (ubytes (host-bytes (map #(mod (* 7 %) 256) (range 3 597)))) (ubytes out))
        "slice: bytes")))

(def checks
  {"native-field-access" native-field-access
   "string-char-limit" string-char-limit
   "pr-str-renders-long-strings" pr-str-renders-long-strings
   "get-in-assoc-in" get-in-assoc-in
   "update-and-update-in" update-and-update-in
   "slice-shares-leaves-and-bounds" slice-shares-leaves-and-bounds
   "slice-string-preserves-type-and-hash" slice-string-preserves-type-and-hash
   "slice-blob-preserves-type-and-hash" slice-blob-preserves-type-and-hash
   "as-bytes-blob" as-bytes-blob
   "as-bytes-multi-page-blob" as-bytes-multi-page-blob
   "as-bytes-sliced-blob" as-bytes-sliced-blob})
