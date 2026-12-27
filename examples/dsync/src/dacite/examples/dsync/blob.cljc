(ns dacite.examples.dsync.blob
  "Fast read of a Dacite blob's bytes, for dsync export.

   A blob is a finger tree of u8 pages. `v/as-bytes` copies a blob quickly
   only when its tree is a single page. For a larger blob (a deep tree),
   `dacite.value.collections/blob-host-bytes` returns nil, and `v/as-bytes`
   falls back to realizing the blob one boxed byte at a time. On nbb that
   takes about 14 s for 64 KiB.

   `blob-bytes` walks the tree itself and copies each u8 run's byte buffer
   in one step. It returns nil for a shape it does not know, and the caller
   then uses `v/as-bytes`."
  (:require [dacite.store :as store]
            [dacite.value :as v]
            [dacite.value.types :as types]))

(defn- new-buf [n]
  #?(:clj (byte-array (int n))
     :cljs (js/Uint8Array. n)))

(defn- buf-len [b] #?(:clj (alength ^bytes b) :cljs (.-length b)))

(defn- copy-into!
  "Copy `len` bytes of `src` starting at `start` into `dest` at `at`."
  [dest at src start len]
  #?(:clj (System/arraycopy ^bytes src (int start) ^bytes dest (int at) (int len))
     :cljs (.set dest (.subarray (if (instance? js/Uint8Array src) src (js/Uint8Array.from src))
                                 start (+ start len))
                 at)))

(defn- set-byte! [dest at x]
  #?(:clj (aset-byte ^bytes dest (int at) (unchecked-byte (bit-and 0xff (int x))))
     :cljs (aset dest at (bit-and 0xff x))))

(declare node-pieces)

(defn- item-pieces
  "Pieces of one literal item, or nil if unknown. A piece is
   [source start length] for a buffer, or [:byte x]."
  [store item]
  (let [t (str (:type item))
        b (:body item)]
    (case t
      "u8" [[:byte b]]
      "run" (if (= "u8" (str (:of b)))
              [[(:values b) 0 (buf-len (:values b))]]
              (when (= "ref" (str (:of b)))
                (reduce (fn [acc h]
                          (when-let [ps (node-pieces store h)]
                            (into acc ps)))
                        []
                        (:values b))))
      "repeat" (cond (= "u8" (str (:of b)))
                     (repeat (long (:n b)) [:byte (:value b)])
                     (= "ref" (str (:of b)))
                     (when-let [ps (node-pieces store (:value b))]
                       (vec (mapcat identity (repeat (long (:n b)) ps)))))
      "ref" (node-pieces store b)
      nil)))

(defn- node-pieces
  "Pieces of the finger-tree node (or bare u8) at hash `h`, in order."
  [store h]
  (let [node (store/require-node store h)
        t (str (types/entry-type node))
        data (types/entry-data node)]
    (case t
      "ft/empty" []
      "u8" [[:byte data]]
      "blob" (node-pieces store (:root data))
      ("ft/digit" "ft/node")
      (if-let [body (:body data)]
        (reduce (fn [acc item]
                  (when-let [ps (item-pieces store item)]
                    (into acc ps)))
                []
                body)
        (reduce (fn [acc c]
                  (when-let [ps (node-pieces store c)]
                    (into acc ps)))
                []
                (:children data)))
      "ft/deep"
      (let [a (node-pieces store (:left data))
            b (node-pieces store (:spine data))
            c (node-pieces store (:right data))]
        (when (and a b c) (into (into (vec a) b) c)))
      ;; leaf elision: a bare value under the tree
      nil)))

(defn- piece-len [p] (if (= :byte (first p)) 1 (nth p 2)))

(defn blob-bytes
  "Host bytes of Dacite blob `b`, or nil if its shape is not handled."
  [b]
  (let [store (v/dacite-store b)
        data (types/entry-data (store/require-node store (v/hash b)))
        n (v/native-count b)
        pieces (if (zero? n) [] (node-pieces store (:root data)))]
    (when (and pieces (= n (reduce + 0 (map piece-len pieces))))
      (let [dest (new-buf n)]
        (reduce (fn [at p]
                  (if (= :byte (first p))
                    (set-byte! dest at (second p))
                    (let [[src start len] p]
                      (copy-into! dest at src start len)))
                  (+ at (piece-len p)))
                0
                pieces)
        dest))))

(defn blob->bytes
  "Host bytes of Dacite blob `b`. Uses `blob-bytes`, else `v/as-bytes`."
  [b]
  (or (blob-bytes b) (v/as-bytes b nil)))
