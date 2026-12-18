(ns dacite.store.jvm
  "Host-backed content stores for the JVM: LMDB persistence plus the
   LMDB meta database used for durable roots.

   On-disk layout (content DB):
     key   = 32-byte big-endian content hash
     value = wire-v1 node payload (encode-node-bytes) **or** a pack
             Layer-1 item (encode-item) when the chunked overlay flushes.
             Decode: pack item if the embedded hash equals the key.

   Root meta DB:
     key   = UTF-8 string (default \"root\")
     value = 32-byte big-endian root hash (same word layout as content keys)

   Store format tag (`store/store-format`): meta DB key \"format\", value the
   integer in decimal as UTF-8 (\"1\"). Written when the store is created (the
   content DB is empty and there is no tag), checked on every open. A store with
   nodes and no tag, or another tag, is `:store-format-mismatch`; the env is
   closed before the error is thrown.

   Filesystem store lives in dacite.store.file (no native deps; works on
   babashka; still EDN on disk). This namespace re-exports file-store for
   backcompat.

   Intentionally out of the pure portable core so SCI/nbb never loads
   java.nio / LMDB."
  (:require [dacite.store :as store]
            [dacite.store.slot-value :as slot]
            [dacite.store.bytes :as bytes]
            [dacite.store.file :as file]
            [dacite.rooted :as rooted]
            [dacite.wire.binary :as bin]
            [dacite.wire :as wire]
            [clojure.java.io :as io])
  (:import [java.nio ByteBuffer]
           [org.lmdbjava Env EnvFlags Dbi DbiFlags PutFlags]))

(def file-store
  "Re-export of dacite.store.file/file-store for backcompat."
  file/file-store)

;; =============================================================================
;; LMDB store
;; =============================================================================

(defn- hash->bytes
  "32-byte big-endian encoding of a hash vector (copy of buffer array)."
  ^bytes [h]
  (let [buf (doto (ByteBuffer/allocate 32)
              (.putLong (long (nth h 0)))
              (.putLong (long (nth h 1)))
              (.putLong (long (nth h 2)))
              (.putLong (long (nth h 3))))]
    (.array buf)))

(defn- bytes->hash
  "Decode 32-byte big-endian hash vector."
  [^bytes bs]
  (when-not (= 32 (alength bs))
    (throw (ex-info "hash must be 32 bytes" {:n (alength bs)})))
  (let [buf (ByteBuffer/wrap bs)]
    [(.getLong buf) (.getLong buf) (.getLong buf) (.getLong buf)]))

(defn- hash->lmdb-key
  "Convert a 4-long hash to a 32-byte direct ByteBuffer for LMDB key."
  ^ByteBuffer [h]
  (let [buf (ByteBuffer/allocateDirect 32)
        ^bytes bs (hash->bytes h)]
    (.put buf bs)
    (.flip buf)))

(defn- lmdb-key->hash
  "Convert a 32-byte LMDB key ByteBuffer back to a 4-long hash."
  [^ByteBuffer buf]
  (let [bs (byte-array (.remaining buf))]
    (.get buf bs)
    (bytes->hash bs)))

(defn- bytes->direct-bb
  "Copy heap bytes into a direct ByteBuffer for LMDB put."
  ^ByteBuffer [^bytes bs]
  (let [buf (ByteBuffer/allocateDirect (alength bs))]
    (.put buf bs)
    (.flip buf)))

(defn- bb->bytes
  "Copy remaining bytes from a ByteBuffer to a heap byte array."
  ^bytes [^ByteBuffer buf]
  (let [bs (byte-array (.remaining buf))]
    (.get buf bs)
    bs))

(defn- entry->lmdb-val
  "Serialize a store entry or pack Layer-1 item as LMDB value bytes."
  ^ByteBuffer [value]
  (bytes->direct-bb (bin/encode-store-value value)))

(defn- lmdb-val->entry
  "Deserialize LMDB value bytes: pack item if the embedded hash is `h`."
  [h ^ByteBuffer buf]
  (bin/decode-store-value h (bb->bytes buf)))

(defn- string-meta-key
  ^ByteBuffer [^String key]
  (let [^bytes bs (.getBytes key "UTF-8")
        buf (ByteBuffer/allocateDirect (alength bs))]
    (.put buf bs)
    (.flip buf)))

(defn write-batch
  "Write `pairs` in one LMDB write transaction. `pairs` is a map or a
   sequence of [hash value]. Not an IStore operation. A settled promise of `st`."
  [st pairs]
  (let [^Env env (:env st)
        ^Dbi db (:db st)]
    (with-open [txn (.txnWrite env)]
      (doseq [[h v] pairs]
        (let [^ByteBuffer kb (hash->lmdb-key h)
              ^ByteBuffer vb (entry->lmdb-val v)]
          (.put db txn kb vb (make-array PutFlags 0))))
      (.commit txn))
    (store/completed st)))

;; =============================================================================
;; Reserved root slot (the key "root")
;; =============================================================================
;; Stored in the content DB under the 4-byte text key "root", as UTF-8 EDN
;; {:slot v}. Content keys are 32 bytes, so the two never meet: ordinary
;; reads look up 32-byte keys only, and sweeps and stats skip other keys.

(defn- slot-key-buf []
  (string-meta-key store/slot-key))

(defn- slot-decode [^ByteBuffer buf]
  (when buf
    (:slot (wire/read-edn (String. (bb->bytes buf) "UTF-8")))))

(defn- slot-encode [v]
  (bytes->direct-bb (.getBytes ^String (wire/write-edn {:slot v}) "UTF-8")))

(defrecord LmdbStore [^Env env ^Dbi db]
  java.io.Closeable
  (close [_] (.close env))
  store/IStore
  (s-get [_ h]
    (store/completed
     (with-open [txn (.txnRead env)]
       (when-let [buf (.get db txn (hash->lmdb-key h))]
         (lmdb-val->entry h buf)))))

  (s-put [this h value]
    (let [^ByteBuffer k (hash->lmdb-key h)
          ^ByteBuffer v (entry->lmdb-val value)]
      (with-open [txn (.txnWrite env)]
        (.put db txn k v (make-array PutFlags 0))
        (.commit txn)))
    (store/completed this))

  (s-has? [_ h]
    (store/completed
     (with-open [txn (.txnRead env)]
       (some? (.get db txn (hash->lmdb-key h))))))

  (s-delete [this h]
    (with-open [txn (.txnWrite env)]
      (.delete db txn (hash->lmdb-key h))
      (.commit txn))
    (store/completed this))

  (s-reset [this]
    ;; The reserved slot stays.
    (let [slot (with-open [txn (.txnRead env)]
                 (when-let [buf (.get db txn (slot-key-buf))]
                   (bb->bytes buf)))]
      (with-open [txn (.txnWrite env)]
        (.drop db txn)
        (when slot
          (.put db txn (slot-key-buf)
                (bytes->direct-bb slot) (make-array PutFlags 0)))
        (.commit txn)))
    (store/completed this))

  store/ISweep
  (sweep-unmarked [_ live]
    ;; Cursor keys only. Values stay in LMDB. The hashes are not returned.
    (let [drop (with-open [txn (.txnRead env)]
                 (with-open [cursor (.openCursor db txn)]
                   (loop [acc []]
                     (if (.next cursor)
                       (let [^ByteBuffer k (.key cursor)]
                         (if (not= 32 (.remaining k))
                           ;; Not a content key: the slot key "root" (4 bytes).
                           (recur acc)
                           (let [h (lmdb-key->hash k)]
                             (recur (if (contains? live (store/hash->hex h))
                                      acc
                                      (conj acc h))))))
                       acc))))]
      (when (seq drop)
        (with-open [txn (.txnWrite env)]
          (doseq [h drop]
            (.delete db txn (hash->lmdb-key h)))
          (.commit txn)))
      (store/completed {:removed (count drop)})))

  store/ILocalStats
  (local-stats [_]
    (store/completed
     (with-open [txn (.txnRead env)]
       (with-open [cursor (.openCursor db txn)]
         (loop [entries 0 edn 0 wire 0]
           (if (.next cursor)
             (let [^ByteBuffer k (.key cursor)]
               (if (not= 32 (.remaining k))
                 ;; Not a content key: the slot key "root".
                 (recur entries edn wire)
                 (let [h (lmdb-key->hash k)
                       v (lmdb-val->entry h (.val cursor))]
                   (recur (inc entries)
                          (+ edn (bytes/edn-bytes v))
                          (+ wire (bytes/wire-bytes v))))))
             {:entries entries :edn-bytes edn :wire-bytes wire})))))))


(extend-type LmdbStore
  store/ISlot
  (-slot-id [this] (:env this))
  (-slot-get [this]
    (let [^Env env (:env this)
          ^Dbi db (:db this)]
      (with-open [txn (.txnRead env)]
        (slot-decode (.get db txn (slot-key-buf))))))
  (-slot-cas! [this expected new]
    (let [^Env env (:env this)
          ^Dbi db (:db this)]
      ;; One write transaction: LMDB allows one writer at a time, across
      ;; threads and processes.
      (with-open [txn (.txnWrite env)]
        (let [old (slot-decode (.get db txn (slot-key-buf)))]
          (if (slot/slot-value= expected old)
            (do (if (nil? new)
                  (.delete db txn (slot-key-buf))
                  (.put db txn (slot-key-buf) (slot-encode new) (make-array PutFlags 0)))
                (.commit txn)
                [true old new])
            [false old old]))))))

(defn- check-lmdb-format!
  "Tag a new (empty, untagged) store; check an existing one."
  [^Env env ^Dbi db ^Dbi meta-db where]
  (let [tag (with-open [txn (.txnRead env)]
              (when-let [buf (.get meta-db txn (string-meta-key "format"))]
                (let [s (String. ^bytes (bb->bytes buf) "UTF-8")]
                  (try (Long/parseLong s) (catch NumberFormatException _ s)))))]
    (if (some? tag)
      (store/check-store-format! where tag)
      (if (pos? (with-open [txn (.txnRead env)] (.-entries (.stat db txn))))
        (throw (store/store-format-mismatch where nil))
        (with-open [txn (.txnWrite env)]
          (.put meta-db txn (string-meta-key "format")
                (bytes->direct-bb (.getBytes (str store/store-format) "UTF-8"))
                (make-array PutFlags 0))
          (.commit txn))))))

(defn lmdb-store
  "Create an LMDB-backed content-addressed store with an optional meta db
   for storing root hashes and other metadata.

   Content values are wire-v1 node payloads (see ns docstring).

   path is the directory for the LMDB environment. Created if it
   doesn't exist. Default max size is 1GB.

   Options:
     :max-size  - max database size in bytes (default 1GB)
     :db-name   - database name (default \"dacite\")
     :meta-name - meta database name (default \"meta\")"
  ([path] (lmdb-store path {}))
  ([path {:keys [max-size db-name meta-name]
          :or {max-size (* 1024 1024 1024)
               db-name "dacite"
               meta-name "meta"}}]
   (let [dir (io/file path)]
     (when-not (.exists dir)
       (.mkdirs dir))
     (let [env (-> (Env/create)
                   (.setMapSize max-size)
                   (.setMaxDbs 2)
                   (.open dir (into-array EnvFlags [])))
           db (.openDbi env db-name (into-array DbiFlags [DbiFlags/MDB_CREATE]))
           meta-db (.openDbi env meta-name (into-array DbiFlags [DbiFlags/MDB_CREATE]))]
       (try (check-lmdb-format! env db meta-db (.getPath dir))
            (catch Throwable t (.close env) (throw t)))
       (assoc (->LmdbStore env db) :meta-db meta-db)))))

(defn lmdb-get-meta
  "Get a root hash (4-word vector) from the meta db by string key, or nil."
  [store ^String key]
  (let [^Env env (:env store)
        ^Dbi meta-db (:meta-db store)
        ^ByteBuffer k (string-meta-key key)]
    (with-open [txn (.txnRead env)]
      (when-let [buf (.get meta-db txn k)]
        (let [^bytes bs (bb->bytes buf)]
          (bytes->hash bs))))))

(defn lmdb-put-meta!
  "Put a root hash (4-word vector) into the meta db under string key.
   value must be a hash vector (not a store entry)."
  [store ^String key h]
  (let [^Env env (:env store)
        ^Dbi meta-db (:meta-db store)
        ^ByteBuffer k (string-meta-key key)
        ^ByteBuffer v (hash->lmdb-key h)]
    (with-open [txn (.txnWrite env)]
      (.put meta-db txn k v (make-array PutFlags 0))
      (.commit txn)))
  store)

(defn lmdb-close
  "Close an LMDB store environment. Must be called when done."
  [store]
  (.close ^java.io.Closeable store))

(defn lmdb-db-stat
  "Page stats for the content DBI (not the env, not the meta db).

   :used-bytes is page-size × (branch + leaf + overflow). That is the
   occupied tree, not data.mdb length — deletes free pages in-place but
   do not shrink the map file."
  [store]
  (let [^Env env (:env store)
        ^Dbi db (:db store)
        map-size (.-mapSize (.info env))]
    (with-open [txn (.txnRead env)]
      (let [st (.stat db txn)
            ps (long (.-pageSize st))
            branch (long (.-branchPages st))
            leaf (long (.-leafPages st))
            overflow (long (.-overflowPages st))]
        {:page-size ps
         :branch-pages branch
         :leaf-pages leaf
         :overflow-pages overflow
         :entries (long (.-entries st))
         :used-bytes (* ps (+ branch leaf overflow))
         :map-size map-size}))))

;; =============================================================================
;; LMDB root cell (IRootCell) — kept here so dacite.rooted stays free of LMDB
;; =============================================================================

(defrecord LmdbRootCell [lmdb k]
  rooted/IRootCell
  (rc-get [_] (lmdb-get-meta lmdb k))
  (rc-put! [this h]
    (lmdb-put-meta! lmdb k h)
    this))

(defn lmdb-root-cell
  "Durable root cell backed by an LMDB store's meta database.
   Values are 32-byte raw hashes (not wire node payloads)."
  ([lmdb] (lmdb-root-cell lmdb "root"))
  ([lmdb k] (->LmdbRootCell lmdb k)))
