(ns dacite.store.nbb
  "Node.js file-backed content store for nbb (SCI on Node).

   Same on-disk layout as dacite.store.jvm/FileStore:
     {base}/{hex[0:2]}/{hex[2:4]}/{hex}.edn

   Store format tag: the file {base}/FORMAT holds `store/store-format` in
   decimal, as in dacite.store.file. Written when the directory is new or has
   no nodes, checked on open (`:store-format-mismatch`).

   Pair with dacite.rooted/file-root-cell at the same base path for a
   durable rooted store under nbb. Not part of the pure portable core —
   host durability glue, analogous to store.jvm on the JVM.

   Store entries nest 64-bit hash words. On nbb those words are BigInt;
   pr-str would emit unreadable #object[BigInt …], so we encode them as
   #dacite/u64 \"…\" tagged literals for EDN round-trip."
  (:require [clojure.edn :as edn]
            [dacite.store :as store]
            [dacite.store.bytes :as bytes]))

(def ^:private fs (js/require "fs"))
(def ^:private path (js/require "path"))

(defn- bigint? [x]
  (= (type x) js/BigInt))

(defn- u8-array? [x]
  (instance? js/Uint8Array x))

(defn- encode-value
  "Walk a store value, wrapping BigInts as #dacite/u64 and byte buffers
   as #dacite/bytes."
  [x]
  (cond
    (bigint? x) (tagged-literal 'dacite/u64 (str x))
    (u8-array? x)
    (tagged-literal 'dacite/bytes (mapv #(aget x %) (range (.-length x))))
    (vector? x) (mapv encode-value x)
    (map? x) (into {} (map (fn [[k v]] [(encode-value k) (encode-value v)]) x))
    (set? x) (into #{} (map encode-value) x)
    (seq? x) (doall (map encode-value x))
    :else x))

(defn- decode-value
  "Walk a store value after EDN read (tagged literals already expanded)."
  [x]
  (cond
    (u8-array? x) x
    (vector? x) (mapv decode-value x)
    (map? x) (into {} (map (fn [[k v]] [(decode-value k) (decode-value v)]) x))
    (set? x) (into #{} (map decode-value) x)
    (seq? x) (doall (map decode-value x))
    :else x))

(def ^:private edn-readers
  {'dacite/u64 (fn [s] (js/BigInt s))
   'dacite/bytes (fn [xs]
                   (let [out (js/Uint8Array. (count xs))]
                     (dotimes [i (count xs)]
                       (aset out i (bit-and 0xff (nth xs i))))
                     out))})

(defn- write-edn [file-path value]
  (.writeFileSync fs file-path (pr-str (encode-value value)) "utf8"))

(defn- read-edn [file-path]
  (decode-value
   (edn/read-string {:readers edn-readers}
                    (.readFileSync fs file-path "utf8"))))

(defn- hash->path
  "Sharded file path for a hash under base."
  [base h]
  (let [hex (store/hash->hex h)
        dir1 (.substring hex 0 2)
        dir2 (.substring hex 2 4)
        filename (str hex ".edn")]
    (.join path (str base) dir1 dir2 filename)))

(defn- ensure-parent-dirs! [file-path]
  (let [parent (.dirname path file-path)]
    (when-not (.existsSync fs parent)
      (.mkdirSync fs parent #js {:recursive true}))))

(defn- walk-edn-files
  "Return a seq of absolute paths to .edn files under dir."
  [dir]
  (if-not (.existsSync fs dir)
    []
    (letfn [(walk [d]
              (mapcat
               (fn [name]
                 (let [p (.join path d name)
                       st (.statSync fs p)]
                   (cond
                     (.isDirectory st) (walk p)
                     (and (.isFile st) (.endsWith name ".edn")) [p]
                     :else [])))
               (vec (.readdirSync fs d))))]
      (walk dir))))

(defn- slot-file? [p]
  (= (.basename path p) (str store/slot-zero-hex ".edn")))

(defrecord FileStore [base]
  store/IStore
  (s-get [_ h]
    (store/completed
     (when-not (store/slot-zero-key? h)
       (let [p (hash->path base h)]
         (when (.existsSync fs p)
           (read-edn p))))))

  (s-put [this h value]
    (store/reject-slot-put! h)
    (let [p (hash->path base h)]
      (ensure-parent-dirs! p)
      (write-edn p value)
      (store/completed this)))

  (s-has? [_ h]
    (store/completed (and (not (store/slot-zero-key? h))
                          (.existsSync fs (hash->path base h)))))

  (s-delete [this h]
    (when-not (store/slot-zero-key? h)
      (let [p (hash->path base h)]
        (when (.existsSync fs p)
          (.unlinkSync fs p))))
    (store/completed this))

  (s-reset [this]
    ;; The reserved slot stays.
    (doseq [p (walk-edn-files (str base))
            :when (not (slot-file? p))]
      (.unlinkSync fs p))
    (store/completed this))

  store/ISweep
  (sweep-unmarked [_ live]
    ;; Filenames are the hashes. Node files that are kept are not read.
    (let [removed (volatile! 0)]
      (doseq [p (walk-edn-files (str base))
              :let [hex (.substring (.basename path p) 0 64)]
              :when (and (not (contains? live hex))
                         (not= hex store/slot-zero-hex))]
        (.unlinkSync fs p)
        (vswap! removed inc))
      (store/completed {:removed @removed})))

  store/ILocalStats
  (local-stats [this]
    (store/completed
     (reduce (fn [acc p]
               (let [hex (.substring (.basename path p) 0 64)
                     v (store/await (store/s-get this (store/hex->hash hex)))]
                 (-> acc
                     (update :entries inc)
                     (update :edn-bytes + (bytes/edn-bytes v))
                     (update :wire-bytes + (bytes/wire-bytes v)))))
             {:entries 0 :edn-bytes 0 :wire-bytes 0}
             (walk-edn-files (str base))))))


;; =============================================================================
;; Reserved root slot (the zero key)
;; =============================================================================

(defn- slot-path [base]
  (hash->path base (store/hex->hash store/slot-zero-hex)))

(defn- sleep-ms [ms]
  ;; nbb is one thread: block it with Atomics.wait on a private buffer.
  (.wait js/Atomics (js/Int32Array. (js/SharedArrayBuffer. 4)) 0 0 ms))

(defn- lock-error? [e]
  (= "EEXIST" (.-code e)))

(defn- with-slot-lock
  "Run f holding an exclusive lock directory `{base}/SLOT.lock`, so a slot
   compare-and-set is atomic across processes. nbb is one thread, so one
   process never contends with itself. A lock older than 10 s is treated
   as left by a crashed process and removed."
  [base f]
  (let [lock (.join path (str base) "SLOT.lock")]
    (loop [tries 0]
      (let [got (try (.mkdirSync fs lock) true
                     (catch :default e
                       (if (lock-error? e) false (throw e))))]
        (when-not got
          (when (> tries 2000)
            (throw (ex-info "timed out waiting for the root slot lock" {:lock lock})))
          (try
            (when (> (- (.now js/Date) (.-mtimeMs (.statSync fs lock))) 10000)
              (.rmdirSync fs lock))
            (catch :default _ nil))
          (sleep-ms 5)
          (recur (inc tries)))))
    (try
      (f)
      (finally
        (try (.rmdirSync fs lock) (catch :default _ nil))))))

(defn- read-slot [base]
  (let [p (slot-path base)]
    (when (.existsSync fs p)
      (:slot (read-edn p)))))

(defn- write-slot! [base v]
  (let [p (slot-path base)]
    (if (nil? v)
      (when (.existsSync fs p) (.unlinkSync fs p))
      (let [tmp (str p ".tmp")]
        (ensure-parent-dirs! p)
        (write-edn tmp {:slot v})
        (.renameSync fs tmp p)))))

(defn- canonical [base]
  (.resolve path (str base)))

(extend-type FileStore
  store/ISlot
  (-slot-id [this] [:file (canonical (:base this))])
  (-slot-get [this]
    (with-slot-lock (:base this) #(read-slot (:base this))))
  (-slot-cas! [this expected new]
    (with-slot-lock (:base this)
      (fn []
        (let [old (read-slot (:base this))]
          (if (= expected old)
            (do (write-slot! (:base this) new)
                [true old new])
            [false old old]))))))

(defn- check-format!
  "Tag a new (no nodes) store directory; check an existing one."
  [base]
  (let [tag-path (.join path base "FORMAT")]
    (if (.existsSync fs tag-path)
      (let [s (.trim (.readFileSync fs tag-path "utf8"))
            n (js/parseInt s 10)]
        (store/check-store-format! base (if (and (not (js/isNaN n)) (= s (str n))) n s)))
      (if (seq (walk-edn-files base))
        (throw (store/store-format-mismatch base nil))
        (.writeFileSync fs tag-path (str store/store-format "\n") "utf8")))))

(defn file-store
  "Create a Node file-backed content-addressed store at path."
  [dir]
  (let [base (str dir)]
    (when-not (.existsSync fs base)
      (.mkdirSync fs base #js {:recursive true}))
    (check-format! base)
    (->FileStore base)))
