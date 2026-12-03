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

(defn- fmt-pct [x] (if (nil? x) "-" (str (/ (Math/round (* 10.0 x)) 10.0) "%")))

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

(defn- fmt-ovh
  "An overhead percentage: one decimal under 1000%, whole above."
  [x]
  (cond (nil? x) "-"
        (< (Math/abs (double x)) 1000) (str (/ (Math/round (* 10.0 x)) 10.0) "%")
        :else (str (fmt-int (Math/round (double x))) "%")))

(def legend
  "What the overhead columns and the flag mean."
  (str "ovh% = (stored or sent - raw) / raw, raw being the plain data as compact EDN"
       " (resync: only the data that changed). flag: ! over 100%, ok under 10%."
       " See docs/design/perf-baseline.md."))

(defn storage-table [rows]
  (str
   (table ["fixture" "backend" "entries" "raw-bytes" "bytes" "ovh%" "disk-bytes" "disk-ovh%" "flag"
           "build-ms" "write-ms" "read-ms"]
          (for [r rows]
            (if (:skipped r)
              [(:fixture r) (:backend r) "skipped" "-" "-" "-" "-" "-" "" "-" "-" "-"]
              [(:fixture r) (:backend r) (fmt-int (:entries r)) (fmt-int (:raw-bytes r))
               (fmt-int (:bytes r)) (fmt-ovh (:overhead-pct r))
               (fmt-int (:disk-bytes r)) (fmt-ovh (:disk-overhead-pct r))
               (perf/overhead-flag (:overhead-pct r) (:disk-overhead-pct r))
               (fmt-ms (:build-ms r)) (fmt-ms (:write-ms r)) (fmt-ms (:read-ms r))]))
          2)
   (apply str (for [[be reason] (distinct (keep (fn [r] (when (:skipped r) [(:backend r) (:skipped r)])) rows))]
                (str "\nskipped " be ": " reason)))
   "\n" legend))

(defn wire-table [rows]
  (str
   (table ["fixture" "phase" "entries" "stored-bytes" "msgs" "raw-bytes" "bytes" "ovh%" "flag"
           "resp-bytes" "ms" "saved vs cold-changed"]
          (for [r rows
                phase [:cold :resync :cold-changed]
                :let [x (get r phase)]]
            [(:fixture r) (name phase) (fmt-int (:entries x)) (fmt-int (:stored-bytes x)) (fmt-int (:msgs x))
             (fmt-int (:raw-bytes x)) (fmt-int (:bytes x)) (fmt-ovh (:overhead-pct x))
             (perf/overhead-flag (:overhead-pct x))
             (fmt-int (:resp-bytes x)) (fmt-ms (:ms x))
             (if (= phase :resync) (fmt-pct (:saved-pct r)) "")])
          2)
   "\n" legend))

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
          "--" (recur m more)
          ("storage" "wire" "all") (recur (assoc m :what (keyword a)) more)
          (throw (ex-info (str "unknown argument: " a) {:arg a})))))))

(defn run-bench!
  "Run what `opts` asks for. Returns `{kind result}`, one entry per kind run (with `:saved`, the file, when saved)."
  [{:keys [what scale only out save?]}]
  (let [info (host-info)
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
                      result {:kind kind :timestamp (iso-now) :git-sha sha :git-dirty? dirty?
                              :host info :scale scale :only (vec only) :sizes (get perf/sizes scale)
                              :took-ms (long (- (perf/now-ms) t0)) :rows rows}]]
            (do
              (println (str "\n== " (name kind) " baseline (" (name (:host info)) ", " (:runtime info)
                            ", " (name scale) ", " (some-> sha (subs 0 7)) (when dirty? "+dirty") ") =="))
              (println (if (= kind :storage) (storage-table rows) (wire-table rows)))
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
