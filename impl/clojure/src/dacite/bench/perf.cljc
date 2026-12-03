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
   size on disk (nil for memory). `raw-bytes` is the size of the plain data
   (below) and `overhead-pct` and `disk-overhead-pct` are `(stored - raw) / raw`
   for `bytes` and `disk-bytes`.

   Wire (`wire-rows`): a client with an empty store reads the fixture from a
   responder over the in-memory transport (`dacite.peer.transport.mem`; not
   WebRTC) on a simulated clock. `cold` is that transfer. The fixture is then
   changed a little and `resync` asks the same peer for the new root with the old
   value already held; `cold-changed` is the same changed value into an empty
   client, so `resync` against it is what dedup saves. Each has `msgs` and
   `bytes` (both directions of the connection), `resp-msgs` and `resp-bytes` (the
   responder's share), `entries` (new entries the client stored) and `ms` (real
   time of the whole transfer). Each also has `raw-bytes` and `overhead-pct`
   (`(bytes - raw) / raw`): for `cold` and `cold-changed` the raw size of the
   whole value, for `resync` the raw size of only the data that changed.

   Raw payload (`raw-size`, `changed-size`): the size in UTF-8 bytes of the
   plain data as compact EDN (`compact-edn`: one space between elements, no
   commas, map entries in key order) with a blob counted as its own bytes (EDN
   has no bytes). The size is computed structurally, so it is the same on every
   host. docs/design/perf-baseline.md has the exact definition."
  (:require [clojure.string :as str]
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
  {:full {:map-keys 12 :depth 60 :vec-len 2000 :blob-len 65536 :items 600}
   :smoke {:map-keys 3 :depth 4 :vec-len 20 :blob-len 6000 :items 12}})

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
  (let [{:keys [map-keys depth vec-len blob-len items]} (get sizes scale)]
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

;; -----------------------------------------------------------------------------
;; Raw payload: the plain data with no Dacite structure

(defn utf8-len
  "Number of UTF-8 bytes of string `s`."
  [s]
  #?(:clj (alength (.getBytes ^String s "UTF-8"))
     :cljs (.byteLength js/Buffer s "utf8")))

(defn- bytes-len [bs]
  #?(:clj (alength ^bytes bs) :cljs (.-length bs)))

(defn- scalar-text [x] (if (string? x) (pr-str x) (str x)))

(defn compact-edn
  "Compact EDN text of plain data `x` without blobs: elements separated by one
   space (no commas), map entries ordered by the text of their key. For the
   size, see `raw-size` (which also counts blobs)."
  [x]
  (cond
    (map? x) (str "{" (str/join " " (map (fn [[k z]] (str (compact-edn k) " " (compact-edn z)))
                                          (sort-by (comp compact-edn key) x)))
                  "}")
    (vector? x) (str "[" (str/join " " (map compact-edn x)) "]")
    :else (scalar-text x)))

(defn raw-size
  "Bytes of the raw payload of plain data `x`: the UTF-8 length of its
   `compact-edn`, with a blob counted as its own length."
  [x]
  (cond
    (bytes-value? x) (bytes-len x)
    (map? x) (+ 2 (reduce + (map (fn [[k z]] (+ (raw-size k) 1 (raw-size z))) x))
                (max 0 (dec (count x))))
    (vector? x) (+ 2 (reduce + (map raw-size x)) (max 0 (dec (count x))))
    :else (utf8-len (scalar-text x))))

(defn- bytes-diff
  "Bytes of `b` that differ from `a` at the same index, plus any beyond `a`."
  [a b]
  (let [la (bytes-len a) lb (bytes-len b)]
    (+ (max 0 (- lb la))
       (count (remove true? (map = a b))))))

(defn changed-size
  "Raw bytes of only the data that changed from `a` to `b` (plain data):
   equal is 0; two maps, the sum over the keys of `b` of `changed-size` of the
   value for a key `a` has, or key, a space and value (`raw-size`s) for a new
   key; two vectors, the sum over the indexes of `b` of `changed-size` for an
   index `a` has, or `raw-size` of the element for an added one; two blobs, the
   bytes that differ (and any added); anything else `raw-size` of `b`. Removed
   keys and elements, and the brackets and separators of an unchanged collection,
   count nothing."
  [a b]
  (cond
    (and (bytes-value? a) (bytes-value? b)) (bytes-diff a b)
    (= a b) 0
    (and (map? a) (map? b))
    (reduce + (map (fn [[k z]] (if (contains? a k)
                                 (changed-size (get a k) z)
                                 (+ (raw-size k) 1 (raw-size z))))
                   b))
    (and (vector? a) (vector? b))
    (reduce + (map-indexed (fn [i z] (if (< i (count a)) (changed-size (nth a i) z) (raw-size z)))
                           b))
    :else (raw-size b)))

(defn overhead-pct
  "`(stored - raw) / raw` as a percentage; nil when either is missing or raw is 0."
  [stored raw]
  (when (and stored raw (pos? raw))
    (/ (* 100.0 (- stored raw)) raw)))

(def ^:const over-limit "Overhead above this percentage is flagged." 100.0)
(def ^:const target "Overhead below this percentage meets the target." 10.0)

(defn overhead-flag
  "`\"!\"` when any of the overheads (nil ones are ignored) is over 100%, `\"ok\"`
   when there is one and all are under 10%, else `\"\"`."
  [& pcts]
  (let [ps (remove nil? pcts)]
    (cond (some #(> % over-limit) ps) "!"
          (and (seq ps) (every? #(< % target) ps)) "ok"
          :else "")))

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
            raw (raw-size ((:plain fx)))]
        {:fixture (:name fx) :backend (:name be)
         :entries (count entries)
         :raw-bytes raw
         :bytes stored
         :overhead-pct (overhead-pct stored raw)
         :disk-bytes disk
         :disk-overhead-pct (overhead-pct disk raw)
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

(defn- wire-row
  [fx]
  (let [src (store/mem-store)
        plain ((:plain fx))
        plain' ((:plain-changed fx))
        x (v/hash (->value src plain))
        x' (v/hash (->value src plain'))
        raw (raw-size plain)
        raw' (raw-size plain')
        raw-change (changed-size plain plain')
        phase (fn [m raw-bytes] (assoc m :raw-bytes raw-bytes :overhead-pct (overhead-pct (:bytes m) raw-bytes)))
        entries (count (gc/mark-reachable src x))
        entries' (count (gc/mark-reachable src x'))
        net (peer-net src (store/mem-store))
        cold (phase (transfer! net x) raw)
        resync (phase (transfer! net x') raw-change)
        cold-changed (phase (transfer! (peer-net src (store/mem-store)) x') raw')]
    {:fixture (:name fx)
     :entries entries :entries-changed entries'
     :raw-bytes raw :raw-bytes-changed raw' :raw-bytes-change raw-change
     :cold cold :resync resync :cold-changed cold-changed
     :saved-pct (when (pos? (:bytes cold-changed))
                  (- 100.0 (* 100.0 (/ (:bytes resync) (:bytes cold-changed)))))}))

(defn wire-rows
  "Wire rows for the fixtures of `scale` (those matching `only`)."
  ([scale] (wire-rows scale nil))
  ([scale only] (mapv wire-row (select-fixtures scale only))))
