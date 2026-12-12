(ns dacite.bench.perf-run
  "Run the storage and wire baselines (`dacite.bench.perf`), print aligned
   tables and save the numbers.

     npm run bench:storage                      (nbb)
     npm run bench:wire
     cd impl/clojure && clojure -M:bench -- all (JVM; file, LMDB and memory)

   Arguments: `storage`, `wire` or `all` (default `all`); `--scale full|smoke`
   (default full); `--only A,B` (the fixtures whose name contains A or B); `--out DIR` (default
   `bench-results/` at the repository root); `--no-save`. Each run writes one EDN file, `<kind>-<host>-<time>-<sha>.edn`,
   holding the time, git SHA, host and every number, so two runs can be
   compared. The directory is git-ignored."
  (:require [clojure.pprint :as pp]
            [clojure.string :as str]
            [dacite.bench.perf :as perf])
  #?(:clj (:gen-class)))

;; -----------------------------------------------------------------------------
;; Tables

(defn- fmt-ms [x]
  (when (some? x)
    (let [r (/ (Math/round (* 100.0 x)) 100.0)]
      (str r))))

(defn- fmt-int
  "`n` with thousands separators."
  [n]
  (if (nil? n)
    "-"
    (let [s (str (long n))]
      (str/replace s #"\B(?=(\d{3})+(?!\d))" ","))))


(defn table
  "Aligned text for `rows` (vectors of strings) under `header`. The first
   `left` columns are left-aligned, the rest right-aligned."
  [header rows left]
  (let [all (cons header rows)
        widths (apply map (fn [& cells] (apply max (map count cells))) all)
        line (fn [cells]
               (str/join "  "
                         (map-indexed (fn [i [c w]]
                                        (let [pad (apply str (repeat (- w (count c)) " "))]
                                          (if (< i left) (str c pad) (str pad c))))
                                      (map vector cells widths))))]
    (str/join "\n" (concat [(line header)
                            (str/join "  " (map (fn [w] (apply str (repeat w "-"))) widths))]
                           (map line rows)))))

(defn fmt-bp
  "Basis points (100 = 1%) as a percentage, integer arithmetic only: one
   decimal under 1000%, whole above (half away from zero)."
  [bp]
  (if (nil? bp)
    "-"
    (let [a (if (neg? bp) (- bp) bp)
          sign (if (neg? bp) "-" "")]
      (if (< a 100000)
        (let [t (quot (+ a 5) 10)]
          (str sign (quot t 10) "." (mod t 10) "%"))
        (str sign (fmt-int (quot (+ a 50) 100)) "%")))))

(def legend
  "What the overhead columns and the flag mean."
  (str "raw = Dacite's encoding of just the leaves, no dedup (resync: only what is novel to the client)."
       " excess = bytes - raw; ovh% = excess / raw. flag: ! over 100%, ok under 10%;"
       " edge = a sanity fixture that repeats its data, not a target (dedup won = below raw)."
       " See docs/design/perf-baseline.md."))

(defn flag
  "The flag of a row: `perf/overhead-flag` of the overheads `bps`, or for an
   edge fixture `edge`, or `edge: dedup won` when one is negative."
  [fixture & bps]
  (if (perf/edge? fixture)
    (if (some neg? (remove nil? bps)) "edge: dedup won" "edge")
    (apply perf/overhead-flag bps)))

(defn- phase-name
  "A measure's phase as printed: a stream with its count of operations."
  [phase m]
  (if (:ops m) (str phase " x" (:ops m)) phase))

(defn storage-table [rows]
  (str
   (table ["fixture" "backend" "phase" "entries" "raw-bytes" "bytes" "excess" "ovh%" "disk-bytes" "disk-ovh%" "flag"
           "build-ms" "write-ms" "read-ms"]
          (for [r rows
                [phase x] (cons ["cold" r] (keep (fn [k] (when-let [m (get r k)] [(name k) m])) [:edit :stream]))]
            (cond
              (:skipped r) [(:fixture r) (:backend r) phase "skipped" "-" "-" "-" "-" "-" "-" "" "-" "-" "-"]
              (= phase "cold")
              [(:fixture r) (:backend r) phase (fmt-int (:entries r)) (fmt-int (:raw-bytes r))
               (fmt-int (:bytes r)) (fmt-int (:excess r)) (fmt-bp (:ovh-bp r))
               (fmt-int (:disk-bytes r)) (fmt-bp (:disk-ovh-bp r))
               (flag (:fixture r) (:ovh-bp r) (:disk-ovh-bp r))
               (fmt-ms (:build-ms r)) (fmt-ms (:write-ms r)) (fmt-ms (:read-ms r))]
              :else
              [(:fixture r) (:backend r) (phase-name phase x) (fmt-int (:entries x)) (fmt-int (:raw-bytes x))
               (fmt-int (:bytes x)) (fmt-int (:excess x)) (fmt-bp (:ovh-bp x)) "-" "-"
               (flag (:fixture r) (:ovh-bp x)) "-" "-" "-"]))
          3)
   (apply str (for [[be reason] (distinct (keep (fn [r] (when (:skipped r) [(:backend r) (:skipped r)])) rows))]
                (str "\nskipped " be ": " reason)))
   "\nedit: the changed value stored after the value (bytes added); stream xN: N single edits,"
   " each version stored in turn (sums). Memory only: wire-v1 bytes are the same on every backend."
   "\n" legend))

(defn wire-table [rows]
  (str
   (table ["fixture" "phase" "entries" "stored-bytes" "msgs" "raw-bytes" "bytes" "excess" "ovh%" "flag"
           "resp-bytes" "ms" "saved vs cold-changed"]
          (for [r rows
                phase [:cold :resync :cold-changed :stream]
                :let [x (get r phase)]
                :when x]
            [(:fixture r) (phase-name (name phase) x) (fmt-int (:entries x)) (fmt-int (:stored-bytes x)) (fmt-int (:msgs x))
             (fmt-int (:raw-bytes x)) (fmt-int (:bytes x)) (fmt-int (:excess x)) (fmt-bp (:ovh-bp x))
             (flag (:fixture r) (:ovh-bp x))
             (fmt-int (:resp-bytes x)) (fmt-ms (:ms x))
             (if (= phase :resync) (fmt-bp (:saved-bp r)) "")])
          2)
   (when-let [r (first rows)]
     (str "\nH = " (fmt-int (:h r)) " B (the smallest cold read, [0]; hellos excluded)."
          " Asking again for a held root (p = 0): "
          (str/join ", " (distinct (map #(fmt-int (:p0-bytes %)) rows))) " B."))
   "\nresync: the changed value (for a realistic fixture, one scattered edit); stream xN: N single"
   " scattered edits, a sync after each (sums)."
   "\n" legend))

(defn- fmt-pair [a b] (str (fmt-int a) " / " (fmt-int b)))

(defn- fmt-tenths
  "`x10`, an integer number of tenths, with one decimal: 37 -> \"3.7\"."
  [x10]
  (if (nil? x10) "-" (str (quot x10 10) "." (mod x10 10))))

(defn- fmt-mean-max
  "A mean in tenths (one decimal) and a whole maximum: \"3.7 / 5\"."
  [x10 mx]
  (str (fmt-tenths x10) " / " (fmt-int mx)))

(defn headline-table
  "The headline (`perf/headline-rows`): per target fixture, the cold ovh% and
   the bytes per edit (mean / max). Wire adds real packets per sync, counted
   per message (each message rounded up to whole packets of `payload` bytes,
   summed per sync): the total per sync and the data message's packets, for
   Dacite and for raw, mean / max."
  ([kind headline] (headline-table kind headline perf/default-payload))
  ([kind headline payload]
   (let [wire? (= kind :wire)
         header (cond-> ["fixture" "cold ovh%" "bytes/edit mean / max"]
                  wire? (into [(str "Dacite packets/sync mean / max (" (fmt-int payload) " B)")
                               "Dacite data-msg packets mean / max"
                               "raw packets/sync mean / max"
                               "raw data-msg packets mean / max"]))
         rows (for [h headline]
                (cond-> [(:fixture h) (fmt-bp (:cold-ovh-bp h))
                         (fmt-pair (:bytes-per-edit h) (:max-bytes-per-edit h))]
                  wire? (conj (fmt-mean-max (:packets-per-sync-x10 h) (:max-packets-per-sync h))
                              (fmt-mean-max (:data-packets-per-sync-x10 h) (:max-data-packets-per-sync h))
                              (fmt-mean-max (:raw-packets-per-sync-x10 h) (:raw-max-packets-per-sync h))
                              (fmt-mean-max (:raw-data-packets-per-sync-x10 h) (:raw-max-data-packets-per-sync h)))))]
     (str (table header rows 1)
          "\nPer fixture: the overhead of its cold send, and the bytes per edit (mean and max across its "
          (if wire? "re-sync" "edit") " and its stream)."
          (when wire?
            (str " Packets are counted per message: each wire message of an edit sync (re-sync or stream op)"
                 " is rounded up to whole packets of " (fmt-int payload) " B, and the packets are summed per"
                 " sync (packets/sync, request + data + ack: informational only); data-msg packets counts"
                 " only the data messages (those the responder sends)."
                 " Raw is one data message of the edit's novel bytes, so its two counts are equal."
                 " The one-packet target for a single-value edit belongs to the future remote-operations layer, not to the core and wire layers; data-msg packets is the column to read for it."))
          " Edge fixtures excluded."))))

;; -----------------------------------------------------------------------------
;; Host facts, files

(defn- sh-out
  "Trimmed stdout of a command, or nil."
  [& args]
  #?(:clj (try (let [r (apply (requiring-resolve 'clojure.java.shell/sh) args)]
                 (when (zero? (:exit r)) (str/trim (:out r))))
               (catch Throwable _ nil))
     :cljs (try (str/trim (.toString ((.-execFileSync (js/require "child_process"))
                                      (first args) (clj->js (rest args))
                                      #js {:stdio #js ["ignore" "pipe" "ignore"]})))
                (catch :default _ nil))))

(defn host-info []
  #?(:clj {:host :jvm
           :runtime (str "java " (System/getProperty "java.version"))
           :os (str (System/getProperty "os.name") " " (System/getProperty "os.arch"))
           :cpus (.availableProcessors (Runtime/getRuntime))
           :hostname (try (.getHostName (java.net.InetAddress/getLocalHost)) (catch Throwable _ nil))}
     :cljs (let [os (js/require "os")]
             {:host :nbb
              :runtime (str "node " js/process.version)
              :os (str (.platform os) " " (.arch os))
              :cpus (count (.cpus os))
              :hostname (.hostname os)})))

(defn- iso-now []
  #?(:clj (str (java.time.Instant/now)) :cljs (.toISOString (js/Date.))))

(defn- repo-root
  "The nearest directory at or above the working directory with a package.json
   next to an `impl` directory."
  []
  #?(:clj (loop [d (.getAbsoluteFile (java.io.File. "."))]
            (cond (nil? d) "."
                  (and (.exists (java.io.File. d "package.json")) (.exists (java.io.File. d "impl"))) (str d)
                  :else (recur (.getParentFile d))))
     :cljs (let [fs (js/require "fs") path (js/require "path")]
             (loop [d (.resolve path ".")]
               (cond (and (.existsSync fs (.join path d "package.json"))
                          (.existsSync fs (.join path d "impl"))) d
                     (= d (.dirname path d)) "."
                     :else (recur (.dirname path d)))))))

(defn save!
  "Write `result` as EDN under `dir`; returns the path."
  [dir kind result]
  (let [stamp (str/replace (subs (:timestamp result) 0 19) #"[:]" "")
        file (str kind "-" (name (get-in result [:host :host])) "-" (str/replace stamp "-" "") "-"
                  (subs (or (:git-sha result) "unknown") 0 (min 7 (count (or (:git-sha result) "unknown")))) ".edn")
        path (str dir "/" file)
        text (with-out-str (pp/pprint result))]
    #?(:clj (do (.mkdirs (java.io.File. ^String dir))
                (spit path text))
       :cljs (let [fs (js/require "fs")]
               (.mkdirSync fs dir #js {:recursive true})
               (.writeFileSync fs path text "utf8")))
    path))

;; -----------------------------------------------------------------------------
;; Entry point

(defn payload-arg
  "The packet payload of `--payload BYTES`: a positive integer. Throws a clear
   error for a missing, non-numeric, zero or negative value (the packet count
   divides by the payload)."
  [v]
  (let [n (when (and (string? v) (re-matches #"[+-]?\d+" v)) (parse-long v))]
    (if (and n (pos? n))
      n
      (throw (ex-info (str "--payload needs a positive integer number of bytes, got "
                           (if (nil? v) "nothing" (pr-str v)))
                      {:arg "--payload" :value v})))))

(defn parse-args
  "`{:what :all :scale :full :only [] :out nil :save? true}` from command-line args."
  [args]
  (loop [m {:what :all :scale :full :only [] :out nil :save? true}
         as (seq args)]
    (if-not as
      m
      (let [[a & more] as]
        (case a
          "--scale" (recur (assoc m :scale (keyword (first more))) (next more))
          "--only" (recur (assoc m :only (str/split (first more) #",")) (next more))
          "--out" (recur (assoc m :out (first more)) (next more))
          "--no-save" (recur (assoc m :save? false) more)
          "--payload" (recur (assoc m :payload (payload-arg (first more))) (next more))
          "--" (recur m more)
          ("storage" "wire" "all") (recur (assoc m :what (keyword a)) more)
          (throw (ex-info (str "unknown argument: " a) {:arg a})))))))

(defn run-bench!
  "Run what `opts` asks for. Returns `{kind result}`, one entry per kind run (with `:saved`, the file, when saved)."
  [{:keys [what scale only out save? payload]}]
  (let [payload (or payload perf/default-payload)
        info (host-info)
        sha (sh-out "git" "rev-parse" "HEAD")
        dirty? (some? (seq (sh-out "git" "status" "--porcelain")))
        dir (or out (str (repo-root) "/bench-results"))
        kinds (if (= what :all) [:storage :wire] [what])]
    (when (= scale :full)
      ;; Warm the host (JIT, caches) with trivial sizes, so the first rows are not slow.
      (perf/storage-rows :smoke)
      (perf/wire-rows :smoke))
    (into {}
          (for [kind kinds
                :let [t0 (perf/now-ms)
                      rows (if (= kind :storage) (perf/storage-rows scale only) (perf/wire-rows scale only))
                      headline (perf/headline-rows kind rows payload)
                      result {:kind kind :timestamp (iso-now) :git-sha sha :git-dirty? dirty?
                              :host info :scale scale :only (vec only) :sizes (get perf/sizes scale)
                              :took-ms (long (- (perf/now-ms) t0)) :rows rows :headline headline}]]
            (do
              (println (str "\n== " (name kind) " baseline (" (name (:host info)) ", " (:runtime info)
                            ", " (name scale) ", " (some-> sha (subs 0 7)) (when dirty? "+dirty") ") =="))
              (println (if (= kind :storage) (storage-table rows) (wire-table rows)))
              (println (str "\n== " (name kind) " headline ==\n" (headline-table kind headline payload)))
              (println (str "(" (:took-ms result) " ms)"))
              [kind (if save?
                      (let [path (save! dir (name kind) result)]
                        (println "saved" path)
                        (assoc result :saved path))
                      result)])))))

(defn -main [& args]
  (run-bench! (parse-args args))
  #?(:clj (shutdown-agents))
  nil)
