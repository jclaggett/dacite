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

   Realistic fixtures (`realistic-fixtures`: records, a text document, a time
   series, a nested config) are the targets. Their change is one scattered
   edit (`dacite.bench.novelty`), and each has a `:stream` of single scattered
   edits: storage adds `:edit` (what the changed value adds to a store holding
   the value) to every memory row and `:stream` (each version stored in turn)
   to theirs; wire adds `:stream` (a sync after every operation). The headline
   of a run shows, per target fixture, its cold ovh% and its bytes per edit (`headline-rows`).

   Edge fixtures (`edge-fixtures`): `zero-blob` and `repeated-subvalues` repeat
   their data on purpose, which Dacite dedups and raw does not. They are sanity
   checks, excluded from targets; a negative overhead there is \"dedup won\"."
  (:require [clojure.string :as str]
            [dacite.bench.novelty :as nov]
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

(def rng
  "A seeded generator (`dacite.bench.novelty/rng`): a function of no arguments
   returning the next number in 1..2^31-2 (Park-Miller; exact on nbb)."
  nov/rng)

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
  {:full {:map-keys 12 :depth 60 :vec-len 2000 :blob-len 65536 :items 600 :str-vec-len 500 :blob-vec-len 500
          :records 100 :lines 300 :series-len 2000 :services 24 :flags 8 :stream-ops 64}
   :smoke {:map-keys 3 :depth 4 :vec-len 20 :blob-len 6000 :items 12 :str-vec-len 20 :blob-vec-len 20
           :records 2 :lines 4 :series-len 12 :services 1 :flags 2 :stream-ops 2}})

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

;; Realistic plain data: seeded, lowercase ASCII text only (fresh novel strings
;; use `~` and capitals), integers, and floats with a fraction (portable: no
;; whole-number floats). Every seeded number is drawn in a `let`, in order.

(def ^:private words
  ["the" "a" "data" "value" "tree" "page" "hash" "store" "sync" "peer" "node" "leaf"
   "map" "vector" "edit" "client" "server" "write" "read" "cold" "fast" "small"
   "large" "and" "of" "to" "in" "is" "with" "for" "every" "new" "old" "root"
   "chunk" "run" "key" "time" "change" "list"])

(defn- sentence
  "Seeded words joined by spaces, at least `lo` and under `hi` + a word of
   characters."
  [r lo hi]
  (let [target (+ lo (mod (r) (- hi lo)))]
    (loop [s (nth words (mod (r) (count words)))]
      (if (>= (count s) target)
        s
        (recur (str s " " (nth words (mod (r) (count words)))))))))

(defn- records
  "`n` log records: a map of eight fields each (two integers, a float with a
   fraction, a bool, a level and a service from small sets, a message, a
   status)."
  [n]
  (let [r (rng 11)
        levels ["info" "info" "info" "warn" "error" "debug"]
        services ["billing-api" "auth-service" "search-api" "frontend" "mailer" "scheduler"]
        statuses [200 200 200 201 204 304 400 404 500]]
    (mapv (fn [i]
            (let [ts (+ 1733700000000 (* i 1000) (mod (r) 1000))
                  level (nth levels (mod (r) 6))
                  service (nth services (mod (r) 6))
                  msg (sentence r 20 60)
                  latency (/ (+ 0.5 (mod (r) 40000)) 8)
                  status (nth statuses (mod (r) 9))
                  ok (odd? (r))]
              {"id" (+ 100000 i) "ts" ts "level" level "service" service "msg" msg
               "latency_ms" latency "status" status "ok" ok}))
          (range n))))

(defn- text-document
  "A text document as a vector of `n` lines of 30 to 80 characters; every
   eighth line is empty (a paragraph break)."
  [n]
  (let [r (rng 12)]
    (mapv (fn [i] (if (zero? (mod (inc i) 8)) "" (sentence r 30 80))) (range n))))

(defn- time-series
  "A metric's samples: names, a start and a step, and `n` floats (a seeded
   random walk, each with a fraction) in one vector."
  [n]
  (let [r (rng 13)
        values (loop [i 0 m 20000 out []]
                 (if (= i n)
                   out
                   (let [m (max 0 (min 64000 (+ m (- (mod (r) 801) 400))))]
                     (recur (inc i) m (conj out (/ (+ m 0.5) 256))))))]
    {"metric" "cpu.load.avg" "host" "web-07.example.net" "unit" "percent"
     "start" 1733700000 "step" 60 "values" values}))

(defn- service-config
  "The config of service `i`: nested maps, a vector of ports, a vector of tags."
  [r i]
  (let [nm (str (nth ["api" "worker" "cache" "queue" "web" "auth"] (mod i 6)) "-" i)
        replicas (inc (mod (r) 8))
        cpu (/ (+ (mod (r) 16) 0.5) 4)
        memory (* 128 (inc (mod (r) 32)))
        image (str "registry.example.com/" nm ":1." (mod (r) 20) "." (mod (r) 10))
        tags ["prod" "canary" "batch" "public" "internal" "gpu"]
        t1 (nth tags (mod (r) 6))
        t2 (nth tags (mod (r) 6))
        log-level (nth ["info" "debug" "warning"] (mod (r) 3))
        db (str "postgres://db-" (mod (r) 4) ".internal:5432/" nm)
        enabled (odd? (r))
        port (+ 8000 i)]
    [nm {"image" image "replicas" replicas "cpu" cpu "memory_mb" memory
         "ports" [port (+ port 1000)] "tags" [t1 t2] "enabled" enabled
         "env" {"log_level" log-level "region" "us-east-1" "database_url" db}
         "healthcheck" {"path" "/healthz" "interval_s" 10 "retries" 3}}]))

(defn- nested-config
  "An application config: server and logging sections, `flags` feature
   flags, and `n` services (`service-config`)."
  [n flags]
  (let [r (rng 14)
        features (into {} (map (fn [i] [(str "feature-" i) (odd? (r))])) (range flags))
        services (into {} (map (fn [i] (service-config r i))) (range n))]
    {"version" 3
     "server" {"host" "0.0.0.0" "port" 8443 "workers" 16 "timeout_s" 30.5
               "tls" {"enabled" true "cert" "/etc/ssl/certs/server.pem" "key" "/etc/ssl/private/server.key"}}
     "logging" {"level" "info" "format" "json" "sinks" ["stdout" "file:/var/log/app.log"]}
     "features" features
     "services" services}))

(defn- one-edit
  "The fixture's changed value: one scattered leaf replaced by a fresh one
   (`nov/derive-novel`, k = 1)."
  [plain seed]
  (:plain' (nov/derive-novel plain {:seed seed :k 1 :locality :scattered})))

(defn- realistic
  "A realistic fixture: plain data from `plain`, changed by one scattered
   edit, and a stream of `ops` single scattered edits (`nov/op-stream`)."
  [nm seed plain ops]
  {:name nm :seed seed :plain plain
   :plain-changed (fn [] (one-edit (plain) seed))
   :stream (fn [] (nov/op-stream (plain) {:seed (inc seed) :n-ops ops}))})

(defn fixtures
  "The fixtures for `scale` (`:full` or `:smoke`), in a fixed order."
  [scale]
  (let [{:keys [map-keys depth vec-len blob-len items str-vec-len blob-vec-len
                lines series-len flags stream-ops] n-records :records n-services :services} (get sizes scale)]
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
      :plain-changed (fn [] (conj (repeated-vector items) {"kind" "new"}))}
     (realistic "records" 21 (fn [] (records n-records)) stream-ops)
     (realistic "text-document" 22 (fn [] (text-document lines)) stream-ops)
     (realistic "time-series" 23 (fn [] (time-series series-len)) stream-ops)
     (realistic "nested-config" 24 (fn [] (nested-config n-services flags)) stream-ops)]))

(def realistic-fixtures
  "Fixtures of realistic data (records, a text document, a time series, a
   nested config): the targets. Their headline is their cold ovh% and
   their bytes per edit (`headline-rows`)."
  #{"records" "text-document" "time-series" "nested-config"})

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

(defn realistic?
  "Whether the fixture named `fixture` is a realistic one (`realistic-fixtures`)."
  [fixture]
  (contains? realistic-fixtures fixture))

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

;; Novelty: what a change adds

(defn measured
  "Measure `m` (with `:bytes`) against `raw` bytes: `:raw-bytes`, `:excess`
   and `:ovh-bp` added."
  [m raw]
  (assoc m :raw-bytes raw :excess (raw/excess (:bytes m) raw) :ovh-bp (raw/ovh-bp (:bytes m) raw)))

(defn- stream-totals
  "The sums of the per-operation measures `steps` (each with `:raw-bytes`),
   measured: `:ops`, every summed counter, `:bytes-per-op` (rounded half up)
   and `:max-op-bytes`."
  [steps sum-keys]
  (let [n (count steps)
        sums (into {} (map (fn [k] [k (reduce + 0 (keep k steps))])) (cons :raw-bytes sum-keys))]
    (-> (measured (dissoc sums :raw-bytes) (:raw-bytes sums))
        (assoc :ops n
               :bytes-per-op (when (pos? n) (quot (+ (* 2 (:bytes sums)) n) (* 2 n)))
               :max-op-bytes (reduce max 0 (map :bytes steps))
               :max-raw-op-bytes (reduce max 0 (map :raw-bytes steps))))))

(defn- next-version
  "The Dacite value after operation `op` (`nov/op-stream`) of value `x` in
   store `st`: the edit applied with `v/assoc-in`, as an application would
   make it (the same hash as building the plain version from scratch: Dacite
   values are canonical; a check asserts it)."
  [st x {:keys [plain slot]}]
  (if (empty? slot)
    (->value st plain)
    (v/assoc-in x slot (get-in plain slot))))

(defn- add-version
  "Value `x` in memory store `st`, where the entries `seen` are already held:
   `[{:bytes :entries} seen']`, the entries reachable from `x` that are new
   (and their wire-v1 bytes), and `seen` with them."
  [st seen x]
  (let [root (v/hash x)
        new (vec (remove seen (gc/mark-reachable st root)))]
    [{:entries (count new)
      :bytes (reduce + 0 (map (fn [hex] (bytes/wire-bytes (store/await (store/s-get st (store/hex->hash hex))))) new))}
     (into seen new)]))

(defn storage-novelty
  "What a change adds to a store that holds the fixture's value (wire-v1
   bytes; the same on every backend, so measured in memory): `:edit`, the
   changed value (`:plain-changed`) against what is novel in it, and for a
   realistic fixture `:stream`, every version of its operation stream stored
   in turn (sync every operation), summed."
  [fx]
  (let [st (store/mem-store)
        plain ((:plain fx))
        plain' ((:plain-changed fx))
        x (->value st plain)
        [_ seen] (add-version st #{} x)
        [edit _] (add-version st seen (->value st plain'))]
    (cond-> {:edit (measured edit (raw/novel-size plain plain'))}
      (:stream fx)
      (assoc :stream
             (stream-totals (loop [ops ((:stream fx)) x x seen seen out []]
                              (if-let [op (first ops)]
                                (let [x' (next-version st x op)
                                      [m seen'] (add-version st seen x')]
                                  (recur (next ops) x' seen' (conj out (assoc m :raw-bytes (:raw-novel op)))))
                                out))
                            [:bytes :entries])))))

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

(defn- with-novelty
  "Row `row` of fixture `fx`, with `storage-novelty` on the memory backend."
  [fx row]
  (if (and (= "mem" (:backend row)) (not (:skipped row)))
    (merge row (storage-novelty fx))
    row))

(defn storage-rows
  "Storage rows for the fixtures of `scale` (those matching `only`, see
   `select-fixtures`) on every backend this host can run, or only on the
   backends named in `backend-names`. Unless `novelty?` is false, the memory
   rows also carry the edit and stream measures (`storage-novelty`). A backend that fails to open gives
   `{:skipped reason}` rows."
  ([scale] (storage-rows scale nil))
  ([scale only] (storage-rows scale only nil))
  ([scale only backend-names] (storage-rows scale only backend-names true))
  ([scale only backend-names novelty?]
   (let [base (tmp-dir "dacite-bench-")
         bes (if backend-names
               (filterv #(contains? (set backend-names) (:name %)) (backends))
               (backends))]
     (try
       (vec (for [be bes
                  fx (select-fixtures scale only)
                  :let [dir (str base "/" (:name be) "-" (:name fx))]
                  :let [row (try (cond-> (storage-row fx be dir) novelty? (->> (with-novelty fx)))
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
        [ca cb] (mem/connect {:log-sent? true})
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

(defn- responder-side
  "The side of the in-memory connection that the responder of `net` sends from."
  [{:keys [ca]}]
  (:side ca))

(defn- message-log
  "The messages of one transfer, in order, as `{:from :responder | :client
   :bytes n}`, from the transport's `:sent` entries `[side bytes]` of that
   transfer (`responder`: the responder's side)."
  [sent responder]
  (mapv (fn [[side n]] {:from (if (= side responder) :responder :client) :bytes n}) sent))

(defn- transfer!
  "Ask for `root` on the client of `net` and run, in 50 ms simulated steps, until
   it is done (at most `limit` steps). Returns the changes in the counters:
   `{:msgs :bytes :resp-msgs :resp-bytes :entries :stored-bytes :ms :sim-ms
   :done?}`; `:stored-bytes` is what the client's store grew by (wire-v1 size)."
  [{:keys [clock ca r c resp dst] :as net} root]
  (let [before-wire (mem/stats ca)
        before-sent (count (:sent before-wire))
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
     :done? (client/done? c root)
     :messages (message-log (subvec (vec (:sent wire)) before-sent) (responder-side net))}))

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

(defn- wire-stream
  "Sync every operation of the fixture's stream: a client that holds value
   `x` (read cold first, not counted) asks for each version in turn. The sums
   (`stream-totals`), against the raw of what each operation made novel, and
   `:done?` when every transfer finished."
  [src fx x]
  (let [net (peer-net src (store/mem-store))]
    (transfer! net (v/hash x))
    (loop [ops ((:stream fx)) x x out []]
      (if-let [op (first ops)]
        (let [x' (next-version src x op)]
          (recur (next ops) x' (conj out (assoc (transfer! net (v/hash x')) :raw-bytes (:raw-novel op)))))
        (assoc (stream-totals out [:msgs :bytes :resp-msgs :resp-bytes :entries :stored-bytes :ms])
               :done? (every? :done? out)
               :op-messages (mapv #(select-keys % [:messages :raw-bytes]) out))))))

(defn wire-row
  "The wire measures of fixture `fx` (`h`: the run's handshake floor)."
  [fx h]
  (let [src (store/mem-store)
        plain ((:plain fx))
        plain' ((:plain-changed fx))
        xv (->value src plain)
        x (v/hash xv)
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
        cold-changed (phase (transfer! (peer-net src (store/mem-store)) x') raw')
        stream (when (:stream fx) (wire-stream src fx xv))]
    {:fixture (:name fx)
     :entries entries :entries-changed entries'
     :raw-bytes raw :raw-bytes-changed raw' :raw-bytes-novel raw-novel
     :h h :p0-bytes (:bytes p0)
     :cold cold :resync resync :cold-changed cold-changed
     :stream stream
     :saved-bp (when (pos? (:bytes cold-changed))
                 (- 10000 (quot (+ (* 20000 (:bytes resync)) (:bytes cold-changed))
                                (* 2 (:bytes cold-changed)))))}))

(defn- copy-entries!
  "Copy every entry reachable from `root` in memory store `src` into memory
   store `dst` (a client that holds the value without a transfer)."
  [src dst root]
  (doseq [hex (gc/mark-reachable src root)]
    (store/await (store/s-put dst (store/hex->hash hex) (store/await (store/s-get src (store/hex->hash hex)))))))

(defn wire-cold-row
  "The cold read of realistic fixture `nm` (smoke) over the wire, as
   `{:fixture :cold}`: the `:cold` of `wire-row`."
  [nm]
  (let [fx (first (filter #(= nm (:name %)) (fixtures :smoke)))
        src (store/mem-store)
        plain ((:plain fx))
        x (v/hash (->value src plain))
        net (peer-net src (store/mem-store))
        m (transfer! net x)
        raw (raw/raw-size plain)]
    {:fixture nm
     :entries (count (gc/mark-reachable src x))
     :raw-bytes raw
     :cold (assoc m :raw-bytes raw :excess (raw/excess (:bytes m) raw) :ovh-bp (raw/ovh-bp (:bytes m) raw))}))

(defn wire-resync-preload-row
  "The re-sync of realistic fixture `nm` (smoke), from a client whose store
   already holds the value (its entries are copied in, and asking for the held
   root costs nothing, as the p = 0 request of `wire-row` checks): `{:fixture
   :resync :p0-bytes}`. For the realistic fixtures this equals the `:resync` of
   `wire-row`, which reads the value cold first (not for the blob fixtures,
   where dedup across the two transfers differs)."
  [nm]
  (let [fx (first (filter #(= nm (:name %)) (fixtures :smoke)))
        src (store/mem-store)
        plain ((:plain fx))
        plain' ((:plain-changed fx))
        x (v/hash (->value src plain))
        x' (v/hash (->value src plain'))
        dst (store/mem-store)
        _ (copy-entries! src dst x)
        net (peer-net src dst)
        p0 (transfer! net x)
        m (transfer! net x')
        raw-novel (raw/novel-size plain plain')]
    {:fixture nm
     :entries-changed (count (gc/mark-reachable src x'))
     :raw-bytes-changed (raw/raw-size plain')
     :raw-bytes-novel raw-novel
     :p0-bytes (:bytes p0)
     :resync (assoc m :raw-bytes raw-novel :excess (raw/excess (:bytes m) raw-novel)
                    :ovh-bp (raw/ovh-bp (:bytes m) raw-novel))}))

(defn wire-cold-changed-row
  "A cold read of the changed value of realistic fixture `nm` (smoke) into an
   empty client, as `{:fixture :cold-changed}`: the `:cold-changed` of `wire-row`."
  [nm]
  (let [fx (first (filter #(= nm (:name %)) (fixtures :smoke)))
        src (store/mem-store)
        plain' ((:plain-changed fx))
        x' (v/hash (->value src plain'))
        m (transfer! (peer-net src (store/mem-store)) x')
        raw' (raw/raw-size plain')]
    {:fixture nm
     :cold-changed (assoc m :raw-bytes raw' :excess (raw/excess (:bytes m) raw')
                          :ovh-bp (raw/ovh-bp (:bytes m) raw'))}))

(defn wire-stream-op
  "Operation `i` (from 0) of the stream of realistic fixture `nm` (smoke) over
   the wire: a client whose store holds the version before the operation (its
   entries are copied in) syncs to the version after it. The stream of
   `wire-row` is the sum of these operations (`stream-totals`)."
  [nm i]
  (let [fx (first (filter #(= nm (:name %)) (fixtures :smoke)))
        src (store/mem-store)
        ops ((:stream fx))
        before (if (zero? i) (->value src ((:plain fx))) (->value src (:plain (nth ops (dec i)))))
        op (nth ops i)
        after (next-version src before op)
        dst (store/mem-store)
        _ (copy-entries! src dst (v/hash before))
        net (peer-net src dst)
        _ (transfer! net (v/hash before))]
    (assoc (transfer! net (v/hash after)) :raw-bytes (:raw-novel op))))

(defn stream-sum
  "The stream measure (`:stream` of `wire-row`) from its per-operation
   measures `steps` (`wire-stream-op`)."
  [steps]
  (assoc (stream-totals steps [:msgs :bytes :resp-msgs :resp-bytes :entries :stored-bytes :ms])
         :done? (every? :done? steps)
         :op-messages (mapv #(select-keys % [:messages :raw-bytes]) steps)))

(defn wire-headline-smoke-row
  "Smoke-scale wire row of realistic fixture `nm` for the headline check, as
   `{:fixture :cold :resync :stream}`: the cold read into an empty client and
   then the re-sync to the changed value (one scattered edit) on one
   connection; the stream (a sync after every operation) on a second
   connection whose client store already holds the value (its entries are
   copied in, as in `wire-stream-op`), so the value is not read cold again.
   `parts` selects the parts to measure (default all three). `stream-ops`, a
   set of operation indexes, keeps only those operations of the stream (nil:
   all); the client's store then already holds the version before the first
   of them, so the operations before it are not synced. The stream carries
   `:op-messages`, the messages of each kept operation. For the
   realistic fixtures the parts equal those of `wire-row`, so the headline of
   this row is the headline `wire-rows` prints for the fixture."
  ([nm] (wire-headline-smoke-row nm #{:cold :resync :stream}))
  ([nm parts] (wire-headline-smoke-row nm parts nil))
  ([nm parts stream-ops]
  (let [fx (first (filter #(= nm (:name %)) (fixtures :smoke)))
        src (store/mem-store)
        plain ((:plain fx))
        xv (->value src plain)
        x (v/hash xv)
        plain' ((:plain-changed fx))
        x' (v/hash (->value src plain'))
        phase (fn [m raw-bytes] (assoc m :raw-bytes raw-bytes
                                       :excess (raw/excess (:bytes m) raw-bytes)
                                       :ovh-bp (raw/ovh-bp (:bytes m) raw-bytes)))
        dst (store/mem-store)
        _ (when (and (not (:cold parts)) (:resync parts)) (copy-entries! src dst x))
        net (peer-net src dst)
        cold (when (:cold parts) (phase (transfer! net x) (raw/raw-size plain)))
        resync (when (:resync parts) (phase (transfer! net x') (raw/novel-size plain plain')))
        all-ops ((:stream fx))
        start (if (seq stream-ops) (apply min stream-ops) 0)
        held (if (zero? start) xv (->value src (:plain (nth all-ops (dec start)))))
        sdst (store/mem-store)
        _ (copy-entries! src sdst (v/hash held))
        snet (peer-net src sdst)
        steps (loop [i start cur held out []]
                (if (or (not (:stream parts)) (= i (count all-ops)))
                  out
                  (let [op (nth all-ops i)
                        nxt (next-version src cur op)
                        m (transfer! snet (v/hash nxt))]
                    (recur (inc i) nxt
                           (if (or (nil? stream-ops) (contains? stream-ops i))
                             (conj out (assoc m :raw-bytes (:raw-novel op)))
                             out)))))]
    (cond-> {:fixture nm}
      cold (assoc :cold cold)
      resync (assoc :resync resync)
      (:stream parts) (assoc :stream (stream-sum steps))))))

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
                    (drop-t r) [:cold :resync :cold-changed :edit :stream])))
        (remove #(= "lmdb" (:backend %)) rows)))

(def default-payload
  "Default packet payload in bytes (WebRTC data channels)."
  1200)

(defn packets
  "Packets needed for `bytes` at `payload` bytes per packet: ceil(bytes / payload).
   `payload` must be a positive integer."
  [bytes payload]
  (when-not (and (integer? payload) (pos? payload))
    (throw (ex-info (str "payload must be a positive integer number of bytes, got " (pr-str payload))
                    {:payload payload})))
  (quot (+ bytes (dec payload)) payload))

(defn- edit-measures
  "The per-edit measures of fixture `fixture` in `rows` (`kind`): for each of
   the edit (storage), re-sync (wire) and stream rows, `{:bytes :raw-bytes
   :ops}`, where a single edit or re-sync is one operation and a stream has
   its `:ops`."
  [kind rows fixture]
  (let [ks (if (= kind :storage) [:edit :stream] [:resync :stream])]
    (vec (for [row rows
               :when (and (= fixture (:fixture row))
                          (or (= kind :wire) (and (= "mem" (:backend row)) (not (:skipped row)))))
               k ks
               :let [m (get row k)]
               :when m]
           {:bytes (:bytes m) :raw-bytes (:raw-bytes m) :ops (or (:ops m) 1)
            :max-bytes (or (:max-op-bytes m) (:bytes m))
            :max-raw-bytes (or (:max-raw-op-bytes m) (:raw-bytes m))}))))

(defn- cold-measure
  "The cold measure of fixture `fixture`: storage, its memory row; wire, `:cold`."
  [kind rows fixture]
  (let [row (first (filter #(and (= fixture (:fixture %))
                                (or (= kind :wire) (and (= "mem" (:backend %)) (not (:skipped %)))))
                           rows))]
    (if (= kind :storage) row (:cold row))))

(defn message-packets
  "Real packets of one wire message of `bytes` at `payload` bytes per packet:
   the message rounded up to whole packets, ceil(bytes / payload)."
  [bytes payload]
  (packets bytes payload))

(defn sync-packets
  "Real packets of one sync (Jonathan's decision: per message), from its
   messages `msgs` (`{:from :responder | :client :bytes}`): each message
   rounded up to whole packets and summed. `{:packets :data-packets}`: every
   message of the sync, both directions, and the data messages (those the
   responder sends, which carry the items)."
  [msgs payload]
  {:packets (reduce + 0 (map #(message-packets (:bytes %) payload) msgs))
   :data-packets (reduce + 0 (map #(message-packets (:bytes %) payload)
                                  (filter #(= :responder (:from %)) msgs)))})

(defn- wire-edits
  "The edits of fixture `fixture` in wire `rows`, one entry per sync: its
   re-sync, then each operation of its stream. Each entry is `{:messages
   :raw-bytes}`: the messages of the sync and the raw bytes of what the edit
   made novel."
  [rows fixture]
  (vec (for [row rows
             :when (= fixture (:fixture row))
             k [:resync :stream]
             :let [m (get row k)]
             :when m
             e (if (= k :stream)
                 (:op-messages m)
                 [(select-keys m [:messages :raw-bytes])])]
         e)))

(defn- round-div [a b] (quot (+ (* 2 a) b) (* 2 b)))

(defn- packet-headline
  "The packet columns of a wire headline row, from the fixture's edits (one
   per sync, `wire-edits`) at `payload` bytes per packet: for Dacite,
   `:packets-per-sync-x10` / `:max-packets-per-sync` (every message of the
   sync, each rounded up to whole packets and summed) and
   `:data-packets-per-sync-x10` / `:max-data-packets-per-sync` (the data
   messages, those the responder sends); for raw, `:raw-packets-per-sync-x10`
   / `:raw-max-packets-per-sync` and the same pair for its data message.
   Raw is one data message of the edit's novel bytes, so its total per sync
   and its data message are the same count, ceil(novel raw bytes / payload).
   Means are over the edits, in tenths of a packet (an integer, so the JVM
   and nbb agree): `:packets-per-sync-x10` is 10 x sum / edits, rounded half
   up, printed with one decimal (review #96 P3-3). Maxima are whole packets."
  [edits payload]
  (let [n (count edits)
        d (mapv #(sync-packets (:messages %) payload) edits)
        r (mapv #(packets (:raw-bytes %) payload) edits)
        mean-x10 (fn [xs] (when (pos? n) (round-div (* 10 (reduce + 0 xs)) n)))
        mx (fn [xs] (when (seq xs) (apply max xs)))]
    {:packets-per-sync-x10 (mean-x10 (map :packets d))
     :max-packets-per-sync (mx (map :packets d))
     :data-packets-per-sync-x10 (mean-x10 (map :data-packets d))
     :max-data-packets-per-sync (mx (map :data-packets d))
     :raw-packets-per-sync-x10 (mean-x10 r)
     :raw-max-packets-per-sync (mx r)
     :raw-data-packets-per-sync-x10 (mean-x10 r)
     :raw-max-data-packets-per-sync (mx r)}))

(defn headline-rows
  "The headline (Jonathan's P2-1 decision): for each fixture of `rows`
   (storage or wire, `kind`) that is not an edge fixture, in order:
   `:cold-ovh-bp`, the overhead of its cold send; `:bytes-per-edit` and
   `:max-bytes-per-edit`, the mean (total bytes / total edits, rounded half up)
   and the largest bytes per edit across its edit (storage) or re-sync (wire)
   and its stream. Wire rows also carry `:raw-bytes-per-edit` and
   `:raw-max-bytes-per-edit`, and real packets per sync at `payload` bytes per
   packet, counted per message (`packet-headline`)."
  ([kind rows] (headline-rows kind rows default-payload))
  ([kind rows payload]
   (vec (for [fixture (distinct (map :fixture rows))
              :when (not (edge? fixture))
              :let [cold (cold-measure kind rows fixture)
                    edits (edit-measures kind rows fixture)
                    ops (reduce + 0 (map :ops edits))
                    mean (fn [k] (when (pos? ops) (round-div (reduce + 0 (map k edits)) ops)))
                    mx (fn [k] (when (seq edits) (apply max (map k edits))))]
              :when (or cold (seq edits))]
          (cond-> {:fixture fixture
                   :cold-ovh-bp (:ovh-bp cold)
                   :bytes-per-edit (mean :bytes)
                   :max-bytes-per-edit (mx :max-bytes)}
            (= kind :wire)
            (-> (assoc :payload payload
                       :raw-bytes-per-edit (mean :raw-bytes)
                       :raw-max-bytes-per-edit (mx :max-raw-bytes))
                (merge (packet-headline (wire-edits rows fixture) payload))))))))

(defn parity-rows
  "The smoke rows the parity check pins (`dacite.bench.perf-golden`):
   storage on every backend but LMDB, the wire rows of the small map and the
   blob, and the wire rows of the realistic fixtures. To refresh after a deliberate change: print this on the JVM, paste
   it into perf_golden.cljc, and run the check on nbb too."
  []
  {:storage (comparable (storage-rows :smoke))
   :wire (comparable (wire-rows :smoke ["small-map" "large-blob"]))
   :wire-realistic (comparable (wire-rows :smoke (vec realistic-fixtures)))})
