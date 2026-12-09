(ns dacite.bench.perf
  "Performance baselines for storage and wire transfer. Not tests: they run on
   demand (`dacite.bench.perf-run`: `npm run bench:storage`, `npm run
   bench:wire`, `cd impl/clojure && clojure -M:bench -- all`) and the saved
   numbers are compared between runs. Portable (.cljc): the same fixtures and
   the same measures on the JVM and on nbb. docs/design/perf-baseline.md says
   how to read them.

   Fixtures are deterministic (a seeded generator, no clock, no random) and
   come in two scales: `:full` (a few seconds on the JVM) and `:smoke` (trivial
   sizes, for the check in the normal suite). A fixture is `{:name :plain
   :plain-changed}`: functions of no arguments that return the plain Clojure
   data (maps with string keys, vectors, strings, integers, host bytes) and the
   same data with a small change. `(build fx st)` and `(build-changed fx st)`
   make the Dacite values in store `st`, so what the two share is shared by
   hash.

   Storage (`storage-rows`): per fixture and backend, the value is built once in
   memory (`build-ms`: construction and hashing), its reachable entries are
   written to the backend (`write-ms`), then read back one by one (`read-ms`).
   `entries` and `bytes` count what is reachable from the root (`bytes` is the
   wire-v1 size of each entry, the same on every backend); `disk-bytes` is the
   size on disk (nil for memory). `raw-bytes` is the raw size of the plain data
   (below: the leaf-only encoding), `excess` is `bytes - raw`, and `ovh-bp` and
   `disk-ovh-bp` are
   `(stored - raw) / raw` in basis points (100 = 1%) for `bytes` and
   `disk-bytes`.

   Wire (`wire-rows`): a client with an empty store reads the fixture from a
   responder over the in-memory transport (`dacite.peer.transport.mem`; not
   WebRTC) on a simulated clock. `cold` is that transfer. The fixture is then
   changed a little and `resync` asks the same peer for the new root with the old
   value already held; `cold-changed` is the same changed value into an empty
   client, so `resync` against it is what dedup saves. Each has `msgs` and
   `bytes` (both directions of the connection), `resp-msgs` and `resp-bytes` (the
   responder's share), `entries` (new entries the client stored) and `ms` (real
   time of the whole transfer). Each also has `raw-bytes`, `excess` and `ovh-bp`:
   for `cold` and `cold-changed` raw is the whole value, for `resync` only what
   is novel to the client. A row also has `h` (the handshake floor: the bytes of
   the smallest cold read, `h-bytes`) and `p0-bytes` (asking again for a root the
   client holds; 0).

   Raw payload: `dacite.bench.raw` (Dacite's own encoding of just the leaves, no
   dedup; `raw/raw-size`, `raw/novel-size`). Integers only, the same on every
   host. docs/design/perf-baseline.md has the exact definition.

   Edge fixtures (`edge-fixtures`): `zero-blob` and `repeated-subvalues` repeat
   their data on purpose, which Dacite dedups and raw does not. They are sanity
   checks, excluded from targets; a negative overhead there is \"dedup won\"."
  (:require [clojure.string :as str]
            [dacite.bench.raw :as raw]
            [dacite.peer.client :as client]
            [dacite.peer.link :as link]
            [dacite.peer.responder :as responder]
            [dacite.peer.transport.mem :as mem]
            [dacite.rooted.gc :as gc]
            [dacite.store :as store]
            [dacite.store.bytes :as bytes]
            [dacite.value :as v]
            #?@(:clj [[clojure.java.io :as io]
                      [dacite.store.jvm :as jvm]]
                :cljs [[dacite.store.nbb :as nbb]
                       [dacite.store.nbb.lmdb :as nbb-lmdb]])))

;; -----------------------------------------------------------------------------
;; Clock, seeded numbers

(defn now-ms
  "A monotonic clock in milliseconds."
  []
  #?(:clj (/ (System/nanoTime) 1e6) :cljs (js/performance.now)))

(defn timed
  "`[result ms]` of calling `f`."
  [f]
  (let [t0 (now-ms)
        r (f)]
    [r (- (now-ms) t0)]))

(defn rng
  "A seeded generator: a function of no arguments returning the next number in
   1..2^31-2 (Park-Miller; every product is exact in a double on nbb)."
  [seed]
  (let [s (atom (inc (mod seed 2147483646)))]
    (fn [] (swap! s (fn [x] (mod (* x 16807) 2147483647))))))

(defn seeded-bytes
  "`n` bytes from seed `seed`, as host bytes."
  [n seed]
  (let [r (rng seed)]
    #?(:clj (let [b (byte-array n)]
              (dotimes [i n] (aset b i (unchecked-byte (r))))
              b)
       :cljs (let [b (js/Uint8Array. n)]
               (dotimes [i n] (aset b i (mod (r) 256)))
               b))))

(defn zero-bytes
  "`n` zero bytes, as host bytes."
  [n]
  #?(:clj (byte-array n) :cljs (js/Uint8Array. n)))

(defn bump-byte
  "A copy of host bytes `bs` with the byte at `i` changed."
  [bs i]
  #?(:clj (let [b (aclone ^bytes bs)]
            (aset b (int i) (unchecked-byte (inc (aget b (int i)))))
            b)
     :cljs (let [b (js/Uint8Array.from bs)]
             (aset b i (mod (inc (aget b i)) 256))
             b)))

;; -----------------------------------------------------------------------------
;; Fixtures

(def sizes
  "Fixture sizes per scale."
  {:full {:map-keys 12 :depth 60 :vec-len 2000 :blob-len 65536 :items 600 :str-vec-len 500 :blob-vec-len 500}
   :smoke {:map-keys 3 :depth 4 :vec-len 20 :blob-len 6000 :items 12 :str-vec-len 20 :blob-vec-len 20}})

;; Plain data

(defn- small-map [n]
  (let [r (rng 1)]
    (into {} (map (fn [i] [(str "key-" i) (if (even? i) (str "w" (r)) (mod (r) 100000))]))
          (range n))))

(defn- deep-map
  "Maps nested `depth` levels deep; each level holds a number, a name and the
   next level down. `leaf` is the innermost value."
  [depth leaf]
  (reduce (fn [inner i] {"level" i "name" (str "node-" i) "child" inner})
          {"leaf" leaf}
          (range depth)))

(defn- big-vector [n]
  (let [r (rng 3)]
    (vec (repeatedly n r))))

(defn- string-vector
  "`n` distinct 3-character strings: a vector Dacite stores as a run of
   strings."
  [n]
  (mapv (fn [i] (str (char (+ 97 (mod i 26)))
                     (char (+ 97 (mod (quot i 26) 26)))
                     (char (+ 97 (mod (quot i 676) 26)))))
        (range n)))

(defn- blob-vector
  "`n` distinct 3-byte blobs: a vector Dacite stores as a run of blobs."
  [n]
  (mapv (fn [i] (seeded-bytes 3 (+ 1000 i))) (range n)))

(defn- repeated-vector
  "`n` items drawn (by seed) from five distinct small maps, so the same few
   subvalues appear again and again."
  [n]
  (let [r (rng 5)
        pool (mapv (fn [i] {"kind" (str "kind-" i) "size" (* i 10) "tags" ["a" "b" "c"]})
                   (range 5))]
    (vec (repeatedly n #(nth pool (mod (r) 5))))))

(defn fixtures
  "The fixtures for `scale` (`:full` or `:smoke`), in a fixed order."
  [scale]
  (let [{:keys [map-keys depth vec-len blob-len items str-vec-len blob-vec-len]} (get sizes scale)]
    [{:name "small-map"
      :plain (fn [] (small-map map-keys))
      :plain-changed (fn [] (assoc (small-map map-keys) "key-1" "changed"))}
     {:name "deep-nested-map"
      :plain (fn [] (deep-map depth "bottom"))
      :plain-changed (fn [] (deep-map depth "bottom, changed"))}
     {:name "large-vector"
      :plain (fn [] (big-vector vec-len))
      :plain-changed (fn [] (assoc (big-vector vec-len) (quot vec-len 2) -1))}
     {:name "large-blob"
      :plain (fn [] (seeded-bytes blob-len 4))
      :plain-changed (fn [] (bump-byte (seeded-bytes blob-len 4) (quot blob-len 2)))}
     {:name "zero-blob"
      :plain (fn [] (zero-bytes blob-len))
      :plain-changed (fn [] (bump-byte (zero-bytes blob-len) (quot blob-len 2)))}
     {:name "string-vector"
      :plain (fn [] (string-vector str-vec-len))
      :plain-changed (fn [] (assoc (string-vector str-vec-len) (quot str-vec-len 2) "changed"))}
     {:name "blob-vector"
      :plain (fn [] (blob-vector blob-vec-len))
      :plain-changed (fn [] (assoc (blob-vector blob-vec-len) (quot blob-vec-len 2) (seeded-bytes 3 999999)))}
     {:name "repeated-subvalues"
      :plain (fn [] (repeated-vector items))
      :plain-changed (fn [] (conj (repeated-vector items) {"kind" "new"}))}]))

(defn- bytes-value? [x]
  #?(:clj (bytes? x) :cljs (instance? js/Uint8Array x)))

(defn ->value
  "The Dacite value in store `st` of plain data `x`: maps, vectors, host bytes
   (a blob); strings and integers as themselves. Equal subvalues are built once."
  [st x]
  (let [cache (atom {})
        conv (fn conv [y]
               (cond
                 (bytes-value? y) (v/blob st y)
                 (or (map? y) (vector? y))
                 (if-let [hit (get @cache y)]
                   hit
                   (let [r (if (map? y)
                             (apply v/map st (mapcat (fn [[k z]] [k (conv z)]) y))
                             (apply v/vector st (map conv y)))]
                     (swap! cache assoc y r)
                     r))
                 :else y))]
    (conv x)))

(defn build
  "The fixture's value in store `st`."
  [fx st]
  (->value st ((:plain fx))))

(defn build-changed
  "The fixture's changed value in store `st`."
  [fx st]
  (->value st ((:plain-changed fx))))

(def ^:const over-limit "Overhead above this (basis points, 100%) is flagged." 10000)
(def ^:const target "Overhead below this (basis points, 10%) meets the target." 1000)

(defn overhead-flag
  "`\"!\"` when any of the overheads in basis points (nil ones are ignored) is
   over 100%, `\"ok\"` when there is one and all are under 10%, else `\"\"`.
   Rough marks until the model-based targets (benchmark spec, section 9)."
  [& bps]
  (let [ps (remove nil? bps)]
    (cond (some #(> % over-limit) ps) "!"
          (and (seq ps) (every? #(< % target) ps)) "ok"
          :else "")))

(def edge-fixtures
  "Fixtures that repeat their data on purpose, which Dacite dedups and raw (no
   dedup) does not: sanity checks, excluded from targets. Their overhead may be
   negative (\"dedup won\")."
  #{"zero-blob" "repeated-subvalues"})

(defn edge?
  "Whether the fixture named `fixture` is an edge fixture."
  [fixture]
  (contains? edge-fixtures fixture))

(defn select-fixtures
  "The fixtures of `scale` whose name contains one of the strings in `only`
   (all of them when `only` is empty)."
  [scale only]
  (filterv (fn [fx] (or (empty? only) (some #(str/includes? (:name fx) %) only)))
           (fixtures scale)))

;; -----------------------------------------------------------------------------
;; Host files

(defn tmp-dir
  "A fresh empty directory, path as a string."
  [prefix]
  #?(:clj (str (java.nio.file.Files/createTempDirectory
                prefix (make-array java.nio.file.attribute.FileAttribute 0)))
     :cljs (let [fs (js/require "fs") os (js/require "os") path (js/require "path")]
             (.mkdtempSync fs (.join path (.tmpdir os) prefix)))))

(defn read-text
  "The text of file `p`."
  [p]
  #?(:clj (slurp p) :cljs (.readFileSync (js/require "fs") p "utf8")))

(defn rm-rf
  "Delete a file or directory tree."
  [p]
  #?(:clj (doseq [^java.io.File f (reverse (file-seq (io/file p)))] (.delete f))
     :cljs (.rmSync (js/require "fs") p #js {:recursive true :force true})))

(defn dir-bytes
  "Total size of the files under `p`, counting only names that pass `keep?`."
  [p keep?]
  #?(:clj (reduce + 0 (map (fn [^java.io.File f] (.length f))
                           (filter (fn [^java.io.File f] (and (.isFile f) (keep? (.getName f))))
                                   (file-seq (io/file p)))))
     :cljs (let [fs (js/require "fs") path (js/require "path")]
             (letfn [(walk [d]
                       (reduce + 0
                               (map (fn [n]
                                      (let [q (.join path d n) st (.statSync fs q)]
                                        (cond (.isDirectory st) (walk q)
                                              (keep? n) (.-size st)
                                              :else 0)))
                                    (vec (.readdirSync fs d)))))]
               (walk p)))))

;; -----------------------------------------------------------------------------
;; Storage

(defn backends
  "The store backends this host can run: `{:name :open :close :disk-bytes}`.
   `(open dir)` makes a store in directory `dir` (ignored by memory), `(close st)`
   releases it, `(disk-bytes dir)` is its size on disk."
  []
  (let [edn? (fn [n] (str/ends-with? n ".edn"))
        mdb? (fn [n] (= n "data.mdb"))]
    #?(:clj [{:name "mem" :open (fn [_] (store/mem-store)) :close (fn [_]) :disk-bytes (fn [_] nil)}
             {:name "file" :open (fn [d] (store/file-store d)) :close (fn [_])
              :disk-bytes (fn [d] (dir-bytes d edn?))}
             {:name "lmdb" :open (fn [d] (jvm/lmdb-store d {:max-size (* 256 1024 1024)}))
              :close (fn [st] (jvm/lmdb-close st))
              :disk-bytes (fn [d] (dir-bytes d mdb?))}]
       :cljs [{:name "mem" :open (fn [_] (store/mem-store)) :close (fn [_]) :disk-bytes (fn [_] nil)}
              {:name "file" :open (fn [d] (nbb/file-store d)) :close (fn [_])
               :disk-bytes (fn [d] (dir-bytes d edn?))}
              {:name "lmdb" :open (fn [d] (nbb-lmdb/lmdb-store d))
               :close (fn [st] (nbb-lmdb/lmdb-close st))
               :disk-bytes (fn [d] (dir-bytes d mdb?))}])))

(defn- storage-row
  "One storage measure: fixture `fx` on backend `be`, scratch dir `dir`."
  [fx be dir]
  (let [src (store/mem-store)
        [root build-ms] (timed #(v/hash (build fx src)))
        entries (mapv (fn [hex] [hex (store/await (store/s-get src (store/hex->hash hex)))])
                      (gc/mark-reachable src root))
        st ((:open be) dir)]
    (try
      (let [[_ write-ms] (timed #(doseq [[hex e] entries]
                                   (store/await (store/s-put st (store/hex->hash hex) e))))
            [n read-ms] (timed #(reduce (fn [n [hex _]]
                                          (if (store/await (store/s-get st (store/hex->hash hex)))
                                            (inc n)
                                            n))
                                        0 entries))
            stored (reduce + 0 (map (fn [[_ e]] (bytes/wire-bytes e)) entries))
            disk ((:disk-bytes be) dir)
            raw (raw/raw-size ((:plain fx)))]
        {:fixture (:name fx) :backend (:name be)
         :entries (count entries)
         :raw-bytes raw
         :bytes stored
         :excess (raw/excess stored raw)
         :ovh-bp (raw/ovh-bp stored raw)
         :disk-bytes disk
         :disk-ovh-bp (raw/ovh-bp disk raw)
         :build-ms build-ms :write-ms write-ms :read-ms read-ms
         :read-ok? (= n (count entries))})
      (finally ((:close be) st)))))

(defn storage-rows
  "Storage rows for the fixtures of `scale` (those matching `only`, see
   `select-fixtures`) on every backend this host can run. A backend that fails
   to open gives `{:skipped reason}` rows."
  ([scale] (storage-rows scale nil))
  ([scale only]
   (let [base (tmp-dir "dacite-bench-")
         bes (backends)]
     (try
       (vec (for [be bes
                  fx (select-fixtures scale only)
                  :let [dir (str base "/" (:name be) "-" (:name fx))]
                  :let [row (try (storage-row fx be dir)
                                 (catch #?(:clj Throwable :cljs :default) e
                                   {:fixture (:name fx) :backend (:name be)
                                    :skipped (str (or (ex-message e) e))}))]]
              row))
       (finally (rm-rf base))))))

;; -----------------------------------------------------------------------------
;; Wire

(defn- peer-net
  "A responder over `src` and a client over `dst`, one connection on the
   in-memory transport, `dacite-peer` channel attached. `:resp` counts what the
   responder sends."
  [src dst]
  (let [clock (atom 0)
        resp (atom {:msgs 0 :bytes 0})
        [ca cb] (mem/connect {})
        rl (link/links)
        cl (link/links)
        ropts (link/responder-opts rl)
        r (responder/responder
           (merge {:store src :now (fn [] @clock)}
                  ropts
                  {:send! (fn [peer bs]
                            (swap! resp (fn [m] (-> m (update :msgs inc) (update :bytes + #?(:clj (alength ^bytes bs) :cljs (.-length bs))))))
                            ((:send! ropts) peer bs))}))
        c (client/client (merge {:store dst :now (fn [] @clock)} (link/client-opts cl)))]
    (link/serve! rl r "client" ca)
    (link/open-client-channel! cl c "server" cb)
    {:clock clock :ca ca :r r :c c :resp resp :dst dst}))

(defn- store-wire-bytes
  "Wire-v1 bytes of every entry in memory store `st`."
  [st]
  (reduce + 0 (map bytes/wire-bytes (vals @(:data st)))))

(defn- transfer!
  "Ask for `root` on the client of `net` and run, in 50 ms simulated steps, until
   it is done (at most `limit` steps). Returns the changes in the counters:
   `{:msgs :bytes :resp-msgs :resp-bytes :entries :stored-bytes :ms :sim-ms
   :done?}`; `:stored-bytes` is what the client's store grew by (wire-v1 size)."
  [{:keys [clock ca r c resp dst]} root]
  (let [before-wire (mem/stats ca)
        before-resp @resp
        before-n (:entries (store/await (store/local-stats dst)))
        before-stored (store-wire-bytes dst)
        t0 (now-ms)
        sim0 @clock
        _ (do (client/request! c root) (mem/pump! ca))
        _ (loop [i 0]
            (when (and (< i 4000) (not (client/done? c root)))
              (swap! clock + 50)
              (responder/tick! r)
              (client/tick! c)
              (mem/pump! ca)
              (recur (inc i))))
        ms (- (now-ms) t0)
        wire (mem/stats ca)]
    {:msgs (- (:messages wire) (:messages before-wire))
     :bytes (- (:bytes wire) (:bytes before-wire))
     :resp-msgs (- (:msgs @resp) (:msgs before-resp))
     :resp-bytes (- (:bytes @resp) (:bytes before-resp))
     :entries (- (:entries (store/await (store/local-stats dst))) before-n)
     :stored-bytes (- (store-wire-bytes dst) before-stored)
     :ms ms
     :sim-ms (- @clock sim0)
     :done? (client/done? c root)}))

(defn cold-read
  "One cold read of plain data `x` into an empty client: the transfer's
   counters (`transfer!`)."
  [x]
  (let [src (store/mem-store)
        root (v/hash (->value src x))]
    (transfer! (peer-net src (store/mem-store)) root)))

(defn h-bytes
  "The handshake floor `H`: the bytes, both directions, of the smallest cold
   read, the one-element vector `[0]` into an empty client (connection hellos
   excluded, as in every transfer)."
  []
  (:bytes (cold-read [0])))

(defn wire-row
  "The wire measures of fixture `fx` (`h`: the run's handshake floor)."
  [fx h]
  (let [src (store/mem-store)
        plain ((:plain fx))
        plain' ((:plain-changed fx))
        x (v/hash (->value src plain))
        x' (v/hash (->value src plain'))
        raw (raw/raw-size plain)
        raw' (raw/raw-size plain')
        raw-novel (raw/novel-size plain plain')
        phase (fn [m raw-bytes] (assoc m :raw-bytes raw-bytes
                                       :excess (raw/excess (:bytes m) raw-bytes)
                                       :ovh-bp (raw/ovh-bp (:bytes m) raw-bytes)))
        entries (count (gc/mark-reachable src x))
        entries' (count (gc/mark-reachable src x'))
        net (peer-net src (store/mem-store))
        cold (phase (transfer! net x) raw)
        resync (phase (transfer! net x') raw-novel)
        p0 (transfer! net x')
        cold-changed (phase (transfer! (peer-net src (store/mem-store)) x') raw')]
    {:fixture (:name fx)
     :entries entries :entries-changed entries'
     :raw-bytes raw :raw-bytes-changed raw' :raw-bytes-novel raw-novel
     :h h :p0-bytes (:bytes p0)
     :cold cold :resync resync :cold-changed cold-changed
     :saved-bp (when (pos? (:bytes cold-changed))
                 (- 10000 (quot (+ (* 20000 (:bytes resync)) (:bytes cold-changed))
                                (* 2 (:bytes cold-changed)))))}))

(defn wire-rows
  "Wire rows for the fixtures of `scale` (those matching `only`). Every row
   carries the run's `h` (`h-bytes`)."
  ([scale] (wire-rows scale nil))
  ([scale only]
   (let [h (h-bytes)]
     (mapv #(wire-row % h) (select-fixtures scale only)))))

(defn comparable
  "Rows with what may differ between hosts or runs removed: the times
   (`:ms`, `:build-ms`, `:write-ms`, `:read-ms`), the size on disk (the file
   store writes different EDN text on the JVM and nbb) and LMDB rows (nbb may
   lack the addon). The rest must be identical on the JVM and nbb."
  [rows]
  (mapv (fn [r]
          (let [drop-t #(dissoc % :ms :build-ms :write-ms :read-ms :disk-bytes :disk-ovh-bp)]
            (reduce (fn [m k] (if (map? (get m k)) (update m k drop-t) m))
                    (drop-t r) [:cold :resync :cold-changed])))
        (remove #(= "lmdb" (:backend %)) rows)))

(defn parity-rows
  "The smoke rows the parity check pins (`dacite.bench.perf-golden`):
   storage on every backend but LMDB, and the wire rows of the small map and
   the blob. To refresh after a deliberate change: print this on the JVM, paste
   it into perf_golden.cljc, and run the check on nbb too."
  []
  {:storage (comparable (storage-rows :smoke))
   :wire (comparable (wire-rows :smoke ["small-map" "large-blob"]))})
