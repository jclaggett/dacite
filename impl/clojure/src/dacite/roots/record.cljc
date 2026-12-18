(ns dacite.roots.record
  "Signed root records (docs/design/roots.md, \"Signed root record\").

   The reserved slot holds a small signed record, a map with string keys:

     {\"root\" <64 lowercase hex | nil>, \"seq\" <u64>,
      \"key\" <32-byte Ed25519 public key>, \"sig\" <64-byte signature>}

   `root` is the root hash as 64 lowercase hex chars, as a hash appears in
   a peer message (a u256). nil means no root. `key` and `sig` are host
   bytes.

   The signature covers the canonical bytes of the record without its
   signature: a fixed domain tag, the root (a nil marker, or 32 bytes),
   `seq` as 8 big-endian bytes, and the public key.

   `cas-record!` writes a record to the slot only when it is well formed,
   its signature verifies, and its `seq` is strictly greater than the
   stored `seq` (any `seq` when the slot is unset). Authorization (which
   keys may write) is the authorizer hook, a later slice."
  (:require [dacite.crypto.ed25519 :as ed]
            [dacite.store :as store]
            [dacite.store.chunk :as chunk]
            [dacite.store.slot :as slot]
            [dacite.wire.binary :as bin]))

(def ^:private domain
  "Domain tag, so a record signature cannot be reused as another kind of
   signature."
  "dacite-roots-record-v1\u0000")

(defn- domain-bytes []
  #?(:clj (.getBytes ^String domain "UTF-8")
     :cljs (.from js/Buffer domain "utf8")))

(defn- byte-count [x] (bin/byte-len x))

(defn- byte-array? [x]
  #?(:clj (clojure.core/bytes? x)
     :cljs (or (js/Buffer.isBuffer x) (instance? js/Uint8Array x))))

(defn- ->big [n]
  #?(:clj (cond (instance? java.math.BigInteger n) n
                (string? n) (java.math.BigInteger. ^String n)
                :else (biginteger n))
     :cljs (js/BigInt (str n))))

(def ^:private max-u64 "18446744073709551615")

(defn- integer-value? [n]
  #?(:clj (integer? n)
     :cljs (or (integer? n) (= js/BigInt (type n)))))

(defn- u64? [n]
  (and (integer-value? n)
       (not (neg? n))
       (<= (->big n) (->big max-u64))))

(defn- hex-root? [s]
  (and (string? s) (boolean (re-matches #"[0-9a-f]{64}" s))))

(defn- seq-bytes [n]
  (bin/as-wire-bytes
   (mapv (fn [i]
           (let [shift (* 8 (- 7 i))]
             #?(:clj (int (bit-and 0xff (.longValue (.shiftRight ^java.math.BigInteger (->big n) (int shift)))))
                :cljs (js/Number (js/BigInt.asUintN 8 (bit-shift-right (->big n) (js/BigInt shift)))))))
         (range 8))))

(defn- byte-seq-of [p]
  (let [p (bin/as-wire-bytes p)]
    (mapv (fn [i] #?(:clj (bit-and 0xff (aget ^bytes p (int i))) :cljs (aget p i)))
          (range (byte-count p)))))

(defn- concat-bytes [parts]
  (bin/as-wire-bytes (mapcat (fn [p] (byte-seq-of p)) parts)))

(defn signing-bytes
  "The canonical bytes a record signature covers. `root` is hex or nil."
  [root seq key]
  (concat-bytes [(domain-bytes)
                 (if (nil? root)
                   [0]
                   (concat-bytes [[1] (bin/hex->bytes root)]))
                 (seq-bytes seq)
                 key]))

(defn record-problem
  "nil if `r` is a well-formed record, else a keyword naming the problem."
  [r]
  (cond
    (not (map? r)) :not-a-map
    (not= #{"root" "seq" "key" "sig"} (set (keys r))) :bad-fields
    (not (or (nil? (get r "root")) (hex-root? (get r "root")))) :bad-root
    (not (u64? (get r "seq"))) :bad-seq
    (not (and (byte-array? (get r "key")) (= 32 (byte-count (get r "key"))))) :bad-key
    (not (and (byte-array? (get r "sig")) (= 64 (byte-count (get r "sig"))))) :bad-sig
    :else nil))

(defn signed-record?
  "True if `r` is a well-formed record (the signature is not checked)."
  [r]
  (nil? (record-problem r)))

(defn sign-record
  "A signed record for `root` (a hash vector, its 64-hex string, or nil),
   `seq` and the key pair `kp` ({:public :seed})."
  [kp root seq]
  (let [root (cond (nil? root) nil
                   (string? root) root
                   :else (store/hash->hex root))
        key (:public kp)]
    {"root" root
     "seq" seq
     "key" key
     "sig" (ed/sign (:seed kp) (signing-bytes root seq key))}))

(defn verify-record
  "True if `r` is well formed and its signature verifies with its key."
  [r]
  (boolean
   (and (signed-record? r)
        (ed/verify (get r "key")
                   (signing-bytes (get r "root") (get r "seq") (get r "key"))
                   (get r "sig")))))

(defn- seq-greater?
  "True if u64 `a` is greater than u64 `b`."
  [a b]
  #?(:clj (pos? (compare (->big a) (->big b)))
     :cljs (> (->big a) (->big b))))

(defn- persist-root!
  "On a chunked (disk) store, write the pack items reachable from the
   record's root to inner, additively, before the slot names it. Disk
   stores keep new nodes in a mem overlay until a root commit writes them,
   and the slot is not a root commit. A nil root writes nothing."
  [st r]
  (let [c (if (chunk/chunked-store? st) st (:content st))
        hex (get r "root")]
    (when (and hex c (chunk/chunked-store? c)
               (satisfies? store/ISlot (chunk/inner c)))
      (chunk/put-reachable! c (store/hex->hash hex)))))

(defn cas-record!
  "Write signed record `r` to the reserved slot of `st`.

   Returns {:ok true :record r} when written, else {:ok false :reason k}:
   - `:bad-record`     r is not a well-formed record
   - `:bad-signature`  the signature does not verify with the record's key
   - `:stale-seq`      the slot holds a record whose seq is >= r's seq
   - `:slot-conflict`  another writer kept changing the slot

   On a chunked store, the items reachable from the record's root are
   written to disk before the slot, so the published root survives a
   reopen.

   An unset slot accepts any valid record. A stored value that is not a
   well-formed record counts as unset for the seq rule, and is replaced."
  [st r]
  (cond
    (not (signed-record? r)) {:ok false :reason :bad-record}
    (not (verify-record r)) {:ok false :reason :bad-signature}
    :else
    (loop [tries 0]
      (let [old (slot/get-slot st)
            old-seq (when (signed-record? old) (get old "seq"))]
        (if (and old-seq (not (seq-greater? (get r "seq") old-seq)))
          {:ok false :reason :stale-seq}
          (do
            (persist-root! st r)
            (if (slot/cas-slot! st old r)
              {:ok true :record r}
            (if (< tries 100)
              (recur (inc tries))
              {:ok false :reason :slot-conflict}))))))))

(defn get-record
  "The signed record in the slot of `st`, or nil if unset."
  [st]
  (slot/get-slot st))
