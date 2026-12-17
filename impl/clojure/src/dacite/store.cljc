(ns dacite.store
  "Public store API for Dacite (pair with `dacite.value` for values).

   Application code opens a **rooted** store and wraps it with `v/root`:

     (require '[dacite.store :as s]
              '[dacite.value :as v])
     (def r (v/root (s/mem)))          ; or (s/file path)

   IStore (s-get, s-put, s-has?, s-delete, s-reset) is the
   content-dictionary protocol used by backends and the value layer.
   A store is a hash-addressed bank: it does not list its entries,
   and a bulk merge is not an operation.
   Apps should not call IStore.

   Application constructors: mem, file, lmdb.
   A lens `(s/lens rs path)` is local convenience at a nested path
   (`path` is a Dacite vector, or a host seq).
   Internals: mem-store, rooted-store, hash→hex, mkey, sync-reachable!."
  (:refer-clojure :exclude [await])
  (:require [dacite.hash :as hash]
            [dacite.host :as host]))

;; =============================================================================
;; Hash utilities (re-exported from dacite.hash)
;; =============================================================================

(def hash->hex hash/hash->hex)
(def hex->hash hash/hex->hash)

;; =============================================================================
;; Persisted-store format tag
;; =============================================================================

(def store-format
  "The format of a persisted store (file, LMDB, IndexedDB): one integer, written
   when a store is created and checked when it opens. Bump it when what a store
   holds changes shape, e.g. the `hamt/bitmap` node layout of issue #12.

   Format 1 was the first tagged format: telescoping HAMT nodes with a `split`.
   Format 2 is the SL(2, F_p) fuse (issue #14): every hash is a 32-byte digest
   of a 128-byte state, and every node measure holds that state (144 bytes), so
   all hashes and node bytes differ from format 1 (`dacite.hash/hash-version`).
   A store written before tags exist has no tag, and is reported as such.
   How each backend keeps the tag: docs/spec/wire-v1.md (Persisted stores)."
  2)

(defn store-format-mismatch
  "The error for a store whose tag is `found` (nil when it has none) where it
   lives at `where`. `ex-data` has `:reason :store-format-mismatch`, `:expected`,
   `:found` and `:where`."
  [where found]
  (ex-info (str "store format mismatch: this build reads store format " store-format
                ", the store at " where " is "
                (if (nil? found)
                  "untagged (written before store format tags, or not a Dacite store)"
                  (str "format " (pr-str found)))
                ". Rebuild it from its source data.")
           {:reason :store-format-mismatch
            :expected store-format
            :found found
            :where (str where)}))

(defn check-store-format!
  "Throw `store-format-mismatch` unless `found` (the tag read from the store at
   `where`, nil when it has none) is `store-format`."
  [where found]
  (when-not (= found store-format)
    (throw (store-format-mismatch where found)))
  nil)

;; =============================================================================
;; Store protocol
;; =============================================================================

(def ^:dynamic *cache-only*
  "When true, s-put may cache locally without a durable/network write.
   Used when intern-ing scalars out of a packed page body."
  false)

(defprotocol IStore
  "Protocol for content-addressed storage.

   A store is a hash-addressed bank. The operations are get, put, has, and
   delete, plus reset. A bulk merge of {hash value} pairs is not part of
   this protocol. Listing the entries is not part of this protocol. A
   caller reads a hash it already has and writes one hash at a time.

   Every method returns a promise: a settled map from `completed` or
   `rejected`, or (on the JVM) a future whose body is the blocking call.
   Callers unwrap it with `await`. They do not branch on which store they
   hold. `s-get` fulfills with nil when this dictionary has no such hash."
  (s-get [this h] "Promise of the value at hash, or nil if this store has none.")
  (s-put [this h value] "Promise of the store after storing value at hash.")
  (s-has? [this h] "Promise of true when hash exists in this store.")
  (s-delete [this h] "Promise of the store after removing hash.")
  (s-reset [this] "Promise of the store after clearing all entries."))

(defprotocol ISweep
  "Internal. Not an IStore operation and not a way to list a store.

   The backend that holds the entries deletes every one whose hash is not
   in `live`. Wrappers that do not hold entries delegate. The method does
   not return the hashes and does not load values into a read cache."
  (sweep-unmarked [this live]
    "Promise of {:removed n}. `live` is a set of hex hashes to keep.
     An empty set deletes every entry this backend holds."))

(defprotocol ILocalStats
  "Internal. Not an IStore operation.

   A backend reports how much it holds. The result is counts, not hashes."
  (local-stats [this]
    "Promise of {:entries n :edn-bytes n}, and :wire-bytes when this
     backend computes it."))

;; =============================================================================
;; The reserved root slot: the zero key
;; =============================================================================
;; docs/design/roots.md, "The reserved slot". The slot operations are in
;; dacite.store.slot, which requires this namespace.

(def slot-zero-hex
  "Hex of the zero key, the reserved root slot."
  (apply str (repeat 64 "0")))

(defn slot-zero-key?
  "True if `h` is the zero key (a hash, or its hex)."
  [h]
  (cond
    (nil? h) false
    (string? h) (= slot-zero-hex h)
    ;; Compare the words, not the hex: this runs on every store read.
    :else (and (host/word-zero? (nth h 0))
               (host/word-zero? (nth h 1))
               (host/word-zero? (nth h 2))
               (host/word-zero? (nth h 3)))))

(defn reject-slot-put!
  "Throw when a content put names the zero key."
  [h]
  (when (slot-zero-key? h)
    (throw (ex-info "the zero key is the reserved root slot; content cannot be put there"
                    {:reason :reserved-slot :hash h}))))

;; =============================================================================
;; Promises
;; =============================================================================

(defn completed
  "A settled promise of `v`, which may be nil."
  [v]
  {:dacite/result v})

(defn rejected
  "A settled promise that fails with exception `e`."
  [e]
  {:dacite/error e})

(defn unavailable
  "A rejected promise: this store could not answer for hash `h`."
  [h cause]
  (rejected (ex-info "store unavailable"
                     {:reason :unavailable :hash h :cause cause})))

#?(:clj
   (defn- deref-future
     "Deref a future. Unwrap ExecutionException so callers see the cause."
     [p]
     (try
       (deref p)
       (catch java.util.concurrent.ExecutionException e
         (throw (or (.getCause e) e))))))

(defn await
  "Unwrap one store promise.

   A settled promise is a map with `:dacite/result` (the value, nil allowed)
   or `:dacite/error` (thrown here). A JVM future's body returns the value
   or throws; `ExecutionException` is unwrapped. An unsettled JavaScript
   promise is not a store promise."
  [p]
  (cond
    #?@(:clj [(future? p) (deref-future p)])
    (and (map? p) (contains? p :dacite/error))
    (throw (:dacite/error p))
    (and (map? p) (contains? p :dacite/result))
    (get p :dacite/result)
    :else
    (do
      ;; A promise that has not settled is abandoned here (the caller retries, see
      ;; `dacite.store.chain/with-reads`). If it fails later nobody is waiting for
      ;; it: mark it handled, so the host does not report an unhandled rejection.
      #?(:cljs (when (and (some? p) (fn? (.-catch p))) (.catch p (fn [_] nil))))
      (throw (ex-info "not a store promise" {:reason :not-settled :value p})))))

(defn require-node
  "Await `s-get`. Return the node, or throw `{:reason :missing}` when absent.

   Required reads use this. Optional reads and cache fallthrough use
   `await` and keep nil."
  [st h]
  (let [node (await (s-get st h))]
    (if (some? node)
      node
      (throw (ex-info "missing store node" {:reason :missing :hash h})))))

;; =============================================================================
;; In-memory store
;; =============================================================================

(defn mkey
  "Internal map key for a hash. On the JVM a hash vector is the key. On
   ClojureScript the same vector holds BigInts: a small array map can hold
   one, and a hash map cannot (SCI will not hash a BigInt). `s-get` looks
   the hash up by this key, so every write uses it too. `MemStore` and
   `LruStore` both call this. The JVM key is the vector. The ClojureScript
   key is the canonical hex."
  [h]
  #?(:clj h :cljs (hash/hash->hex h)))

(defn- key-hex
  "Hex identity of a map key, which is a hash vector or already hex."
  [k]
  (if (string? k) k (hash/hash->hex k)))

(defn- keyed
  "Hash/value pairs under `mkey`. `entries` is a map or a sequence of pairs.
   A sequence is what a host passes when a hash vector cannot be a map key."
  [entries]
  (reduce (fn [m [h v]] (assoc m (mkey h) v)) {} entries))

(defrecord MemStore [data]
  IStore
  (s-get [_ h] (completed (when-not (slot-zero-key? h) (get @data (mkey h)))))
  (s-put [this h value]
    (reject-slot-put! h)
    (swap! data assoc (mkey h) value)
    (completed this))
  (s-has? [_ h] (completed (and (not (slot-zero-key? h)) (contains? @data (mkey h)))))
  (s-delete [this h]
    (when-not (slot-zero-key? h)
      (swap! data dissoc (mkey h)))
    (completed this))
  (s-reset [this]
    ;; The reserved slot stays.
    (swap! data #(select-keys % [(mkey (hex->hash slot-zero-hex))]))
    (completed this))
  ISweep
  (sweep-unmarked [_ live]
    (let [before (count @data)]
      (swap! data (fn [m]
                    (reduce-kv (fn [acc k v]
                                 (if (or (contains? live (key-hex k))
                                         (= (key-hex k) slot-zero-hex))
                                   (assoc acc k v)
                                   acc))
                               {}
                               m)))
      (completed {:removed (- before (count @data))})))
  ILocalStats
  (local-stats [_]
    (let [m @data]
      (completed {:entries (count m)
                  :edn-bytes (reduce (fn [n v] (+ n (count (pr-str v)))) 0 (vals m))}))))

(defprotocol ISlot
  "Internal. The backend that holds the reserved slot."
  (-slot-id [this] "Identity of the backend that holds the slot.")
  (-slot-get [this] "The slot's value, or nil.")
  (-slot-cas! [this expected new]
    "Atomic compare-and-set of the slot. Returns [ok? old new-or-old]."))


(extend-type MemStore
  ISlot
  (-slot-id [this] (:data this))
  (-slot-get [this] (get @(:data this) (mkey (hex->hash slot-zero-hex))))
  (-slot-cas! [this expected new]
    (let [k (mkey (hex->hash slot-zero-hex))
          ;; One swap: the decision and the write happen on the same map.
          [before _] (swap-vals! (:data this)
                                     (fn [m]
                                       (if (= expected (get m k))
                                         (if (nil? new) (dissoc m k) (assoc m k new))
                                         m)))
          old (get before k)]
      (if (= expected old)
        [true old new]
        [false old old]))))

(defn mem-store
  "Create an in-memory content-addressed store.
   `init` is a map or a sequence of hash/value pairs, stored under the
   same key `s-get` uses."
  ([] (->MemStore (atom {})))
  ([init] (->MemStore (atom (keyed init)))))

;; =============================================================================
;; Layered store
;; =============================================================================

(defrecord LayeredStore [layers]
  ;; layers is a vector of stores, first = fastest (e.g. mem), last = most durable
  IStore
  (s-get [_ h]
    (completed
     (loop [seen []
            [layer & more] layers]
       (when layer
         (if-let [v (await (s-get layer h))]
           (do (doseq [faster seen]
                 (await (s-put faster h v)))
               v)
           (recur (conj seen layer) more))))))

  (s-put [this h value]
    (doseq [layer layers]
      (await (s-put layer h value)))
    (completed this))

  (s-has? [_ h]
    (completed (boolean (some #(await (s-has? % h)) layers))))

  (s-delete [this h]
    (doseq [layer layers]
      (await (s-delete layer h)))
    (completed this))

  (s-reset [this]
    (doseq [layer layers]
      (await (s-reset layer)))
    (completed this))

  ISweep
  (sweep-unmarked [this live]
    (completed
     {:removed (reduce (fn [n layer]
                         (+ n (:removed (await (sweep-unmarked layer live)) 0)))
                       0
                       layers)})))

(defn- slot-layer
  "The layer that holds a layered store's reserved slot: the last
   (most durable) layer that can hold one."
  [this]
  (or (last (filter #(satisfies? ISlot %) (:layers this)))
      (throw (ex-info "this store cannot hold the reserved root slot"
                      {:reason :no-slot}))))

(extend-type LayeredStore
  ISlot
  (-slot-id [this] (-slot-id (slot-layer this)))
  (-slot-get [this] (-slot-get (slot-layer this)))
  (-slot-cas! [this expected new] (-slot-cas! (slot-layer this) expected new)))

(defn layered-store
  "Create a layered store. Reads fall through from first to last.
   Writes go to all layers.

   Example: (layered-store (mem-store) (file-store \"/tmp/dacite\"))"
  [& layers]
  (->LayeredStore (vec layers)))

;; =============================================================================
;; Current store management
;; =============================================================================

(def ^:dynamic *store*
  "Dynamic var holding the current IStore. Initialized with an in-memory
   store so constructors work without an explicit with-store."
  (mem-store))

(defn reset-store!
  "Reset the current store to empty."
  []
  (await (s-reset *store*)))

(defn set-store!
  "Replace the current store with a new IStore implementation."
  [new-store]
  #?(:clj (alter-var-root #'*store* (constantly new-store))
     :cljs (set! *store* new-store)))

(defn get-store
  "Get a value by hash from the current store. Returns nil if absent."
  [h]
  (await (s-get *store* h)))

(defn put-store!
  "Store a value at hash in the current store."
  [h value]
  (await (s-put *store* h value)))

(defmacro bind-store
  "Bind *store* to the given store for the duration of body."
  [store & body]
  `(binding [*store* ~store]
     ~@body))

(defmacro with-store
  "Execute body with an isolated store. init can be an IStore or a map
   (which will be wrapped in a mem-store). Returns [store last-value]."
  [[sym init] & body]
  `(let [store# (let [i# ~init]
                  (if (satisfies? IStore i#)
                    i#
                    (mem-store i#)))
         ~sym store#]
     (bind-store store#
                 (let [result# (do ~@body)]
                   [store# result#]))))

;; =============================================================================
;; Rooted store (hash-level) — deferred re-export from dacite.rooted
;; =============================================================================
;; dacite.rooted requires dacite.store, so we cannot :require it in the ns form.
;; Resolve vars on first use (JVM/CLJ). nbb resolves at call time (SCI), and
;; `dacite.value` loads the namespaces up front (a `require` inside a function
;; is async on nbb). The
;; JVM ClojureScript compiler forbids non-top-level `require`, so the browser
;; branch stubs these; use dacite.store.browser instead.

#?(:clj
   (do
     (defn- rooted-var
       "The var `dacite.rooted/<sym>`, loading `dacite.rooted` on first use.
        Throws ex-info naming the namespace when it does not resolve."
       [sym]
       (let [q (symbol "dacite.rooted" (name sym))]
         (or (requiring-resolve q)
             (throw (ex-info (str q " did not resolve: require dacite.rooted,"
                                  " which defines the rooted store")
                             {:ns 'dacite.rooted :var q})))))

     (defn mem-root-cell
       "Ephemeral root cell (atom only)."
       [& args]
       (apply (rooted-var 'mem-root-cell) args))

     (defn file-root-cell
       "Durable root cell: hex hash in `{base}/ROOT`."
       [& args]
       (apply (rooted-var 'file-root-cell) args))

     (defn rooted-store
       "Wrap a content store with a mutable root hash.
        One-arg form uses an ephemeral mem-root-cell; two-arg accepts a root cell."
       [& args]
       (apply (rooted-var 'rooted-store) args))

     (defn root
       "Current root hash, or nil if unset."
       [rs]
       ((rooted-var 'root) rs))

     (defn cas-root!
       "Compare-and-set the root hash. Returns true on success, false on
       conflict. On a lens whose path runs into a leaf it returns
       :path-blocked, and nothing changes."
       [rs expected new]
       ((rooted-var 'cas-root!) rs expected new))

     (defn set-root!
       "Unconditionally set the root hash (local convenience)."
       [rs new]
       ((rooted-var 'set-root!) rs new))

     (defn update-root!
       "Apply f to the current root hash, CAS-retrying until success."
       [rs f & args]
       (apply (rooted-var 'update-root!) rs f args))

     (defn add-root-watch
       "Register hash-level watch (fn [k rs old-hash new-hash])."
       [rs k f]
       ((rooted-var 'add-root-watch) rs k f))

     (defn remove-root-watch
       [rs k]
       ((rooted-var 'remove-root-watch) rs k))

     (defn set-root-validator!
       [rs f]
       ((rooted-var 'set-root-validator!) rs f))

     (defn push-ref
       [source target]
       ((rooted-var 'push-ref) source target))

     (defn collect-garbage!
       "Remove content not reachable from the current root."
       ([rs] ((rooted-var 'collect-garbage!) rs))
       ([rs root-hash] ((rooted-var 'collect-garbage!) rs root-hash)))

     (defn rc-get
       "Persisted root hash from an IRootCell, or nil."
       [cell]
       ((rooted-var 'rc-get) cell))

     (defn rc-put!
       "Persist root hash into an IRootCell."
       [cell h]
       ((rooted-var 'rc-put!) cell h))

     (defn lens
       "Lens over a rooted store at `path`. Same IRoot + IStore API at
        a nested path (client convenience). `path` is a Dacite vector
        of keys, or a host seq. Empty path returns rs. Nested lenses
        concatenate. Not an HTTP path."
       [rs path]
       ((requiring-resolve 'dacite.store.lens/lens) rs path)))

   :org.babashka/nbb
   (do
     (defn- rooted-var [sym]
       (resolve (symbol "dacite.rooted" (name sym))))

     (defn mem-root-cell [& args]
       (apply (rooted-var 'mem-root-cell) args))

     (defn file-root-cell [& args]
       (apply (rooted-var 'file-root-cell) args))

     (defn rooted-store [& args]
       (apply (rooted-var 'rooted-store) args))

     (defn root [rs]
       ((rooted-var 'root) rs))

     (defn cas-root! [rs expected new]
       ((rooted-var 'cas-root!) rs expected new))

     (defn set-root! [rs new]
       ((rooted-var 'set-root!) rs new))

     (defn update-root! [rs f & args]
       (apply (rooted-var 'update-root!) rs f args))

     (defn add-root-watch [rs k f]
       ((rooted-var 'add-root-watch) rs k f))

     (defn remove-root-watch [rs k]
       ((rooted-var 'remove-root-watch) rs k))

     (defn set-root-validator! [rs f]
       ((rooted-var 'set-root-validator!) rs f))

     (defn push-ref [source target]
       ((rooted-var 'push-ref) source target))

     (defn collect-garbage!
       ([rs] ((rooted-var 'collect-garbage!) rs))
       ([rs root-hash] ((rooted-var 'collect-garbage!) rs root-hash)))

     (defn rc-get [cell]
       ((rooted-var 'rc-get) cell))

     (defn rc-put! [cell h]
       ((rooted-var 'rc-put!) cell h))

     (defn sync-reachable!
       "Copy nodes reachable from root-h in src into dest."
       [src dest root-h]
       ((resolve 'dacite.store.sync/sync-reachable!) src dest root-h))

     (defn lens
       "Lens over a rooted store at `path`."
       [rs path]
       ((resolve 'dacite.store.lens/lens) rs path)))

   :cljs
   (do
     (defn- rooted-browser-stub [fname]
       (throw (js/Error. (str "dacite.store/" fname
                              " is JVM/nbb; the browser uses dacite.store.browser"))))

     (defn mem-root-cell [& _] (rooted-browser-stub "mem-root-cell"))
     (defn file-root-cell [& _] (rooted-browser-stub "file-root-cell"))
     (defn rooted-store [& _] (rooted-browser-stub "rooted-store"))
     (defn root [_] (rooted-browser-stub "root"))
     (defn cas-root! [_ _ _] (rooted-browser-stub "cas-root!"))
     (defn set-root! [_ _] (rooted-browser-stub "set-root!"))
     (defn update-root! [_ _ & _] (rooted-browser-stub "update-root!"))
     (defn add-root-watch [_ _ _] (rooted-browser-stub "add-root-watch"))
     (defn remove-root-watch [_ _] (rooted-browser-stub "remove-root-watch"))
     (defn set-root-validator! [_ _] (rooted-browser-stub "set-root-validator!"))
     (defn push-ref [_ _] (rooted-browser-stub "push-ref"))
     (defn collect-garbage!
       ([_] (rooted-browser-stub "collect-garbage!"))
       ([_ _] (rooted-browser-stub "collect-garbage!")))
     (defn rc-get [_] (rooted-browser-stub "rc-get"))
     (defn rc-put! [_ _] (rooted-browser-stub "rc-put!"))
     (defn sync-reachable! [_ _ _] (rooted-browser-stub "sync-reachable!"))
     (defn lens [_ _] (rooted-browser-stub "lens"))))

;; =============================================================================
;; Host backends (when available on this host)
;; =============================================================================
;; File/LMDB implementations live in sub-namespaces that :require this ns, so
;; we re-export via requiring-resolve on the JVM. On nbb, require
;; dacite.store.nbb directly (SCI has no requiring-resolve and circular ns
;; load is awkward). Browser remotes use dacite.store.browser.

#?(:clj
   (do
     (defn file-store
       "Filesystem content store (JVM + babashka; sharded EDN).
        On nbb use dacite.store.nbb/file-store."
       [& args]
       (apply (requiring-resolve 'dacite.store.file/file-store) args))

     (defn- jvm-var [sym]
       (requiring-resolve (symbol "dacite.store.jvm" (name sym))))

     (defn lmdb-store
       "LMDB content store (JVM). Values are wire-v1 node payloads or
        pack Layer-1 items. Not available on babashka (native LMDB)."
       [& args]
       (apply (jvm-var 'lmdb-store) args))

     (defn lmdb-root-cell
       "Durable root cell in an LMDB meta database."
       [& args]
       (apply (jvm-var 'lmdb-root-cell) args))

     (defn lmdb-close
       "Close an LMDB environment."
       [st]
       ((jvm-var 'lmdb-close) st))

     (defn sync-reachable!
       "Copy nodes reachable from root-h in src into dest.
        Packed flush when dest is a remote; otherwise per-node copy."
       [src dest root-h]
       ((requiring-resolve 'dacite.store.sync/sync-reachable!) src dest root-h))))

;; =============================================================================
;; Application stores — always rooted
;; =============================================================================

#?(:org.babashka/nbb
   (defn- nbb-rooted [sym]
     (resolve (symbol "dacite.rooted" (name sym)))))

#?(:org.babashka/nbb
   (defn mem
     "In-memory rooted store."
     []
     ((nbb-rooted 'rooted-store) (mem-store)))
   :cljs
   (defn mem
     "In-memory rooted store. Not available in compiled browser CLJS
      (rooted-store is a stub; use dacite.store.browser)."
     []
     (throw (js/Error. "store/mem is JVM/nbb; the browser uses dacite.store.browser")))
   :default
   (defn mem
     "In-memory rooted store."
     []
     (rooted-store (mem-store))))

#?(:org.babashka/nbb
   (defn file
     "File-backed rooted store. Pack-literal inner; flush on root commit.
      opts: {:reset true} wipes content and root."
     [path & [{:keys [reset]}]]
     (let [inner ((resolve 'dacite.store.nbb/file-store) path)
           content ((resolve 'dacite.store.chunk/chunked) inner)
           cell ((nbb-rooted 'file-root-cell) path)]
       (when reset
         (await (s-reset content))
         ((nbb-rooted 'rc-put!) cell nil))
       ((nbb-rooted 'rooted-store) content cell)))
   :cljs
   (defn file
     [_path & _]
     (throw (js/Error. "store/file is not available in the browser")))
   :default
   (defn file
     "File-backed rooted store. Pack-literal inner; flush on root commit.
      opts: {:reset true} wipes content and root."
     [path & [{:keys [reset]}]]
     (let [inner (file-store path)
           content ((requiring-resolve 'dacite.store.chunk/chunked) inner)
           cell (file-root-cell path)]
       (when reset
         (await (s-reset content))
         (rc-put! cell nil))
       (rooted-store content cell))))

#?(:org.babashka/nbb
   (defn lmdb
     "LMDB rooted store. Pack-literal inner; flush on root commit.
      opts: {:reset true} wipes content and root."
     [path & [{:keys [reset]}]]
     (let [inner ((resolve 'dacite.store.nbb.lmdb/lmdb-store) path)
           content ((resolve 'dacite.store.chunk/chunked) inner)
           cell ((resolve 'dacite.store.nbb.lmdb/lmdb-root-cell) inner)]
       (when reset
         (await (s-reset content))
         ((nbb-rooted 'rc-put!) cell nil))
       ((nbb-rooted 'rooted-store) content cell)))
   :clj
   (defn lmdb
     "LMDB rooted store. Pack-literal inner; flush on root commit.
      opts: {:reset true} wipes content and root."
     [path & [{:keys [reset]}]]
     (let [inner (lmdb-store path)
           content ((requiring-resolve 'dacite.store.chunk/chunked) inner)
           cell (lmdb-root-cell inner)]
       (when reset
         (await (s-reset content))
         (rc-put! cell nil))
       (rooted-store content cell)))
   :cljs
   (defn lmdb
     [_path & _]
     (throw (js/Error. "store/lmdb is not available in the browser"))))
