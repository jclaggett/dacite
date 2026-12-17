(ns dacite.store.file
  "Filesystem content store for the JVM and babashka (java.io only).

   Same on-disk layout as dacite.store.nbb/FileStore:
     {base}/{hex[0:2]}/{hex[2:4]}/{hex}.edn

   The store format tag (`store/store-format`) is the file `{base}/FORMAT`:
   the integer in decimal. It is written when a store is created (an empty or
   new directory) and checked on every open. A directory with `.edn` nodes and
   no tag, or another tag, is `:store-format-mismatch`.

   Pair with dacite.rooted/file-root-cell at the same base path.
   LMDB lives in dacite.store.jvm — keep this ns free of native deps so
   babashka can load it."
  (:require [dacite.store :as store]
            [dacite.store.bytes :as bytes]
            [dacite.wire :as wire]
            [clojure.java.io :as io]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.io File]
           [java.nio.channels FileChannel]
           [java.nio.file StandardOpenOption]))

;; nbb writes 64-bit words as #dacite/u64 "…"; accept them so a store
;; directory can be opened from either host. An entry holds long words
;; (unsigned → signed long bits), not `dacite.wire/read-edn`'s unsigned
;; values; a negative one is an i64, a signed BigInt on nbb (#64).
(def ^:private edn-opts
  {:readers {'dacite/u64 (fn [s] (let [s (str s)]
                                   (if (str/starts-with? s "-")
                                     (Long/parseLong s)
                                     (Long/parseUnsignedLong s))))
             'dacite/bytes wire/bytes-from-edn}})

(defn- tag-byte-arrays
  "Replace byte arrays with `#dacite/bytes` so `pr-str` round-trips.
   Page bodies keep the arrays in memory; only the EDN file sees the vector."
  [x]
  (cond
    (bytes? x) (tagged-literal 'dacite/bytes (wire/bytes->vec x))
    (map? x) (reduce-kv (fn [m k v]
                          (assoc m (tag-byte-arrays k) (tag-byte-arrays v)))
                        {}
                        x)
    (vector? x) (mapv tag-byte-arrays x)
    (set? x) (into #{} (map tag-byte-arrays) x)
    (seq? x) (doall (map tag-byte-arrays x))
    :else x))

(defn- read-edn [s]
  (edn/read-string edn-opts s))

(defn- hash->path
  "Convert hash to file path with directory sharding."
  [^File base-dir h]
  (let [hex (store/hash->hex h)
        dir1 (subs hex 0 2)
        dir2 (subs hex 2 4)
        filename (str hex ".edn")]
    (io/file base-dir dir1 dir2 filename)))

(defn- ensure-parent-dirs [^File f]
  (let [parent (.getParentFile f)]
    (when-not (.exists parent)
      (.mkdirs parent))))

(def ^:private format-file-name "FORMAT")

(defn- check-format!
  "Tag a new (empty) store directory; check an existing one."
  [^File dir]
  (let [tag-file (io/file dir format-file-name)]
    (if (.exists tag-file)
      (let [s (str/trim (slurp tag-file))
            found (try (Long/parseLong s) (catch NumberFormatException _ s))]
        (store/check-store-format! (.getPath dir) found))
      (if (some #(and (.isFile ^File %) (.endsWith (.getName ^File %) ".edn"))
                (file-seq dir))
        (throw (store/store-format-mismatch (.getPath dir) nil))
        (spit tag-file (str store/store-format "\n"))))))

(defn- slot-file? [^File f]
  (= (.getName f) (str store/slot-zero-hex ".edn")))

(defrecord FileStore [base-dir]
  store/IStore
  (s-get [_ h]
    (store/completed
     (when-not (store/slot-zero-key? h)
       (let [f (hash->path base-dir h)]
         (when (.exists f)
           (read-edn (slurp f)))))))

  (s-put [this h value]
    (store/reject-slot-put! h)
    (let [f (hash->path base-dir h)]
      (ensure-parent-dirs f)
      (spit f (pr-str (tag-byte-arrays value)))
      (store/completed this)))

  (s-has? [_ h]
    (store/completed (and (not (store/slot-zero-key? h))
                          (.exists (hash->path base-dir h)))))

  (s-delete [this h]
    (when-not (store/slot-zero-key? h)
      (let [f (hash->path base-dir h)]
        (when (.exists f)
          (.delete f))))
    (store/completed this))

  (s-reset [this]
    ;; The reserved slot stays.
    (doseq [^File f (file-seq base-dir)
            :when (and (.isFile f) (.endsWith (.getName f) ".edn")
                       (not (slot-file? f)))]
      (.delete f))
    (store/completed this))

  store/ISweep
  (sweep-unmarked [_ live]
    ;; Filenames are the hashes. Node files that are kept are not read.
    (let [removed (volatile! 0)]
      (doseq [^File f (file-seq base-dir)
              :when (and (.isFile f) (.endsWith (.getName f) ".edn"))
              :let [hex (subs (.getName f) 0 64)]
              :when (and (not (contains? live hex))
                         (not= hex store/slot-zero-hex))]
        (.delete f)
        (vswap! removed inc))
      (store/completed {:removed @removed})))

  store/ILocalStats
  (local-stats [this]
    (let [files (filterv (fn [^File f]
                           (and (.isFile f) (.endsWith (.getName f) ".edn")))
                         (file-seq base-dir))]
      (store/completed
       (reduce (fn [acc ^File f]
                 (let [hex (subs (.getName f) 0 64)
                       v (store/await (store/s-get this (store/hex->hash hex)))]
                   (-> acc
                       (update :entries inc)
                       (update :edn-bytes + (bytes/edn-bytes v))
                       (update :wire-bytes + (bytes/wire-bytes v)))))
               {:entries 0 :edn-bytes 0 :wire-bytes 0}
               files)))))

;; =============================================================================
;; Reserved root slot (the zero key)
;; =============================================================================


(def ^:private slot-locks
  ;; canonical directory -> lock object, shared by stores of that directory
  (atom {}))

(defn- slot-lock [^File base-dir]
  (let [k (.getCanonicalPath base-dir)]
    (or (get @slot-locks k)
        (get (swap! slot-locks (fn [m] (if (contains? m k) m (assoc m k (Object.))))) k))))

(defmacro ^:private with-slot-lock
  "Run body holding this process's lock for the directory and an exclusive
   OS file lock (`SLOT.lock`), so a slot compare-and-set is atomic across
   threads and processes."
  [base-dir & body]
  `(let [^File base# ~base-dir]
     (locking (slot-lock base#)
       (with-open [ch# (FileChannel/open (.toPath (io/file base# "SLOT.lock"))
                                        (into-array StandardOpenOption
                                                    [StandardOpenOption/CREATE
                                                     StandardOpenOption/WRITE]))]
         (with-open [_lock# (.lock ch#)]
           ~@body)))))

(defn- read-slot [^File base-dir]
  (let [f (hash->path base-dir (store/hex->hash store/slot-zero-hex))]
    (when (.exists f)
      (:slot (read-edn (slurp f))))))

(defn- write-slot! [^File base-dir v]
  (let [f (hash->path base-dir (store/hex->hash store/slot-zero-hex))
        tmp (File. (str (.getPath f) ".tmp"))]
    (if (nil? v)
      (when (.exists f) (.delete f))
      (do (ensure-parent-dirs f)
          (spit tmp (pr-str (tag-byte-arrays {:slot v})))
          (java.nio.file.Files/move (.toPath tmp) (.toPath f)
                                   (into-array java.nio.file.CopyOption
                                               [java.nio.file.StandardCopyOption/REPLACE_EXISTING
                                                java.nio.file.StandardCopyOption/ATOMIC_MOVE]))))))

(extend-type FileStore
  store/ISlot
  (-slot-id [this] [:file (.getCanonicalPath ^File (:base-dir this))])
  (-slot-get [this]
    (with-slot-lock (:base-dir this)
      (read-slot (:base-dir this))))
  (-slot-cas! [this expected new]
    (with-slot-lock (:base-dir this)
      (let [old (read-slot (:base-dir this))]
        (if (= expected old)
          (do (write-slot! (:base-dir this) new)
              [true old new])
          [false old old])))))

(defn file-store
  "Create a file-based content-addressed store."
  [path]
  (let [dir (io/file path)]
    (when-not (.exists dir)
      (.mkdirs dir))
    (check-format! dir)
    (->FileStore dir)))
