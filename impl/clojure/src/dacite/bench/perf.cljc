(ns dacite.bench.perf
  "Performance baselines for storage and wire transfer. Not tests: they run on
   demand (`dacite.bench.perf-run`: `npm run bench:storage`, `npm run
   bench:wire`, `cd impl/clojure && clojure -M:bench -- all`) and the saved
   numbers are compared between runs. Portable (.cljc): the same fixtures and
   the same measures on the JVM and on nbb. docs/design/perf-baseline.md says
   how to read them.

   Fixtures are deterministic (a seeded generator, no clock, no random) and
   come in two scales: `:full` (a few seconds on the JVM) and `:smoke` (trivial
   sizes, for the check in the normal suite). A fixture is `{:name :build
   :change}`: `(build st)` makes the value in store `st`; `(change st x)` makes
   a small change to `x` in the same store, so what the two share is shared by
   hash.

   Storage (`storage-rows`): per fixture and backend, the value is built once in
   memory (`build-ms`: construction and hashing), its reachable entries are
   written to the backend (`write-ms`), then read back one by one (`read-ms`).
   `entries` and `bytes` count what is reachable from the root (`bytes` is the
   wire-v1 size of each entry, the same on every backend); `disk-bytes` is the
   size on disk (nil for memory).

   Wire (`wire-rows`): a client with an empty store reads the fixture from a
   responder over the in-memory transport (`dacite.peer.transport.mem`; not
   WebRTC) on a simulated clock. `cold` is that transfer. The fixture is then
   changed a little and `resync` asks the same peer for the new root with the old
   value already held; `cold-changed` is the same changed value into an empty
   client, so `resync` against it is what dedup saves. Each has `msgs` and
   `bytes` (both directions of the connection), `resp-msgs` and `resp-bytes` (the
   responder's share), `entries` (new entries the client stored) and `ms` (real
   time of the whole transfer)."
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

(defn- bump-byte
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

(defn- small-map
  [st n]
  (let [r (rng 1)]
    (apply v/map st (mapcat (fn [i] [(str "key-" i) (if (even? i) (str "w" (r)) (mod (r) 100000))])
                            (range n)))))

(defn- deep-map
  "A map nested `depth` levels deep; each level holds a number, a name and the
   next level down. `leaf` is the innermost value."
  [st depth leaf]
  (reduce (fn [inner i] (v/map st "level" i "name" (str "node-" i) "child" inner))
          (v/map st "leaf" leaf)
          (range depth)))

(defn- big-vector
  [st n]
  (let [r (rng 3)]
    (apply v/vector st (repeatedly n r))))

(defn- repeated-vector
  "A vector of `n` items drawn (by seed) from five distinct small maps, so the
   same few subvalues appear again and again."
  [st n]
  (let [r (rng 5)
        pool (mapv (fn [i] (v/map st "kind" (str "kind-" i) "size" (* i 10)
                                  "tags" (v/vector st "a" "b" "c")))
                   (range 5))]
    (apply v/vector st (repeatedly n #(nth pool (mod (r) 5))))))

(defn fixtures
  "The fixtures for `scale` (`:full` or `:smoke`), in a fixed order."
  [scale]
  (let [{:keys [map-keys depth vec-len blob-len items]} (get sizes scale)]
    [{:name "small-map"
      :build (fn [st] (small-map st map-keys))
      :change (fn [_ x] (v/assoc x "key-1" "changed"))}
     {:name "deep-nested-map"
      :build (fn [st] (deep-map st depth "bottom"))
      :change (fn [st _] (deep-map st depth "bottom, changed"))}
     {:name "large-vector"
      :build (fn [st] (big-vector st vec-len))
      :change (fn [_ x] (v/assoc x (quot vec-len 2) -1))}
     {:name "large-blob"
      :build (fn [st] (v/blob st (seeded-bytes blob-len 4)))
      :change (fn [st _] (v/blob st (bump-byte (seeded-bytes blob-len 4) (quot blob-len 2))))}
     {:name "repeated-subvalues"
      :build (fn [st] (repeated-vector st items))
      :change (fn [st x] (v/conj x (v/map st "kind" "new")))}]))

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
        [root build-ms] (timed #(v/hash ((:build fx) src)))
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
                                        0 entries))]
        {:fixture (:name fx) :backend (:name be)
         :entries (count entries)
         :bytes (reduce + 0 (map (fn [[_ e]] (bytes/wire-bytes e)) entries))
         :disk-bytes ((:disk-bytes be) dir)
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

(defn- transfer!
  "Ask for `root` on the client of `net` and run, in 50 ms simulated steps, until
   it is done (at most `limit` steps). Returns the changes in the counters:
   `{:msgs :bytes :resp-msgs :resp-bytes :entries :ms :sim-ms :done?}`."
  [{:keys [clock ca r c resp dst]} root]
  (let [before-wire (mem/stats ca)
        before-resp @resp
        before-n (:entries (store/await (store/local-stats dst)))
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
     :ms ms
     :sim-ms (- @clock sim0)
     :done? (client/done? c root)}))

(defn- wire-row
  [fx]
  (let [src (store/mem-store)
        x (v/hash ((:build fx) src))
        x' (v/hash (let [y ((:build fx) src)] ((:change fx) src y)))
        entries (count (gc/mark-reachable src x))
        entries' (count (gc/mark-reachable src x'))
        net (peer-net src (store/mem-store))
        cold (transfer! net x)
        resync (transfer! net x')
        cold-changed (transfer! (peer-net src (store/mem-store)) x')]
    {:fixture (:name fx)
     :entries entries :entries-changed entries'
     :cold cold :resync resync :cold-changed cold-changed
     :saved-pct (when (pos? (:bytes cold-changed))
                  (- 100.0 (* 100.0 (/ (:bytes resync) (:bytes cold-changed)))))}))

(defn wire-rows
  "Wire rows for the fixtures of `scale` (those matching `only`)."
  ([scale] (wire-rows scale nil))
  ([scale only] (mapv wire-row (select-fixtures scale only))))
