(ns dacite.examples.dsync.cli
  "dsync MVP command line: copy a directory from src to dst on the same
   filesystem, through a local file store.

     dsync copy <src> <dst> [--store <path>]

   One run: open (or create) the file store, load the owner key pair
   (made on first use and kept in the store directory), publish src as
   the signed root, export the published root to dst, and print one line
   of written, skipped and deleted counts.

   A rerun diffs against what the last run exported to the same dst. The
   store directory keeps that root hash per absolute dst path in
   `dsync-exports.edn`, so only changed files are rewritten.

   Uses only Dacite's public namespaces and dsync's own. No peers,
   watcher or network."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [dacite.crypto.ed25519 :as ed]
            [dacite.examples.dsync :as d]
            [dacite.examples.dsync.fs :as fs]
            [dacite.store :as store]
            [dacite.value :as v])
  #?(:clj (:import [java.io File]
                   [java.nio.file Files]
                   [java.nio.file.attribute PosixFilePermission])))

#?(:cljs (def ^:private node-fs (js/require "fs")))
#?(:cljs (def ^:private node-path (js/require "path")))
#?(:cljs (def ^:private node-os (js/require "os")))

(def usage
  (str "Usage: dsync copy <src> <dst> [--store <path>]\n"
       "\n"
       "Copies directory <src> to <dst> through a local Dacite file store.\n"
       "A rerun rewrites only files that changed since the last copy to <dst>.\n"
       "\n"
       "  --store <path>  file store directory (default ~/.dacite/dsync-store)\n"
       "  -h, --help      show this help"))

;; =============================================================================
;; Host helpers
;; =============================================================================

(defn- absolute
  "Absolute, normalized form of path `p`."
  [p]
  #?(:clj (.toString (.normalize (.toAbsolutePath (.toPath (File. ^String p)))))
     :cljs (.resolve node-path p)))

(defn- home-dir []
  #?(:clj (System/getProperty "user.home")
     :cljs (.homedir node-os)))

(defn default-store
  "The default store directory, ~/.dacite/dsync-store."
  []
  (fs/join (fs/join (home-dir) ".dacite") "dsync-store"))

(defn- read-text [p]
  #?(:clj (String. (fs/read-bytes p) "UTF-8")
     :cljs (.toString (fs/read-bytes p) "utf8")))

(defn- restrict!
  "Make file `p` readable and writable by its owner only (POSIX)."
  [p]
  #?(:clj (try
            (Files/setPosixFilePermissions
             (.toPath (File. ^String p))
             #{PosixFilePermission/OWNER_READ PosixFilePermission/OWNER_WRITE})
            (catch UnsupportedOperationException _ nil))
     :cljs (.chmodSync node-fs p 384))
  nil)

(defn- write-text!
  "Write string `s` to `p`, then restrict it to the owner (0600). A
   plain overwrite is fine here: these are small state files."
  [p s]
  #?(:clj (spit p s)
     :cljs (.writeFileSync node-fs p s #js {:mode 384}))
  (restrict! p)
  nil)

(defn- hex [bs]
  (apply str (map #(let [n #?(:clj (bit-and 0xff %) :cljs %)]
                     (str (when (< n 16) "0")
                          #?(:clj (Integer/toHexString n) :cljs (.toString n 16))))
                  bs)))

(defn- unhex [s]
  (let [bs (map (fn [i] #?(:clj (unchecked-byte (Integer/parseInt (subs s i (+ i 2)) 16))
                          :cljs (js/parseInt (subs s i (+ i 2)) 16)))
                (range 0 (count s) 2))]
    #?(:clj (byte-array bs)
       :cljs (js/Uint8Array.from (clj->js (vec bs))))))

;; =============================================================================
;; Store state: owner key pair and last export per dst
;; =============================================================================

(defn- key-file [store-dir] (fs/join store-dir "dsync-owner-key.edn"))
(defn- exports-file [store-dir] (fs/join store-dir "dsync-exports.edn"))

(defn- valid-key? [kp]
  (and (map? kp)
       (= 64 (count (str (:seed kp))))
       (= 64 (count (str (:public kp))))
       (re-matches #"[0-9a-f]+" (str (:seed kp)))
       (re-matches #"[0-9a-f]+" (str (:public kp)))))

(defn owner-keypair
  "The owner key pair kept in `store-dir`. Made and saved (mode 0600) on
   first use, reused after that."
  [store-dir]
  (let [p (key-file store-dir)]
    (if (= :file (fs/kind p))
      (let [m (edn/read-string (read-text p))]
        (when-not (valid-key? m)
          (throw (ex-info (str "dsync: bad owner key file " p) {:path p})))
        (restrict! p)
        {:seed (unhex (:seed m)) :public (unhex (:public m))})
      (let [kp (ed/generate-keypair)]
        (write-text! p (pr-str {:seed (hex (:seed kp)) :public (hex (:public kp))}))
        kp))))

(defn- read-exports [store-dir]
  (let [p (exports-file store-dir)]
    (if (= :file (fs/kind p))
      (let [m (edn/read-string (read-text p))]
        (if (map? m) m {}))
      {})))

(defn- last-export
  "The directory value the last run exported to absolute dst `dst-abs`,
   or nil if none (or it is no longer in the store)."
  [st store-dir dst-abs]
  (when-let [h (get (read-exports store-dir) dst-abs)]
    (when (and (string? h) (re-matches #"[0-9a-f]{64}" h))
      (v/get-value (:content st) (store/hex->hash h)))))

(defn- remember-export! [store-dir dst-abs root]
  (let [m (assoc (read-exports store-dir) dst-abs (store/hash->hex (v/hash root)))]
    (write-text! (exports-file store-dir) (pr-str m))))

;; =============================================================================
;; Commands
;; =============================================================================

(defn- parse-copy
  "Parse the args after `copy`. Returns {:src :dst :store} or {:error msg}."
  [args]
  (loop [args (seq args) pos [] store nil]
    (if-let [a (first args)]
      (cond
        (= "--store" a)
        (if-let [p (second args)]
          (if store
            {:error "--store given twice"}
            (recur (nnext args) pos p))
          {:error "--store needs a path"})

        (str/starts-with? a "--store=")
        (let [p (subs a 8)]
          (cond store {:error "--store given twice"}
                (= "" p) {:error "--store needs a path"}
                :else (recur (next args) pos p)))

        (str/starts-with? a "-")
        {:error (str "unknown option " a)}

        :else (recur (next args) (conj pos a) store))
      (cond
        (< (count pos) 2) {:error "copy needs <src> and <dst>"}
        (> (count pos) 2) {:error (str "unexpected argument " (nth pos 2))}
        :else {:src (nth pos 0) :dst (nth pos 1) :store store}))))

(defn- within?
  "True if absolute path `p` is `dir` or inside it."
  [p dir]
  (or (= p dir)
      (str/starts-with? p (if (str/ends-with? dir "/") dir (str dir "/")))))

(defn- copy!
  [{:keys [src dst store]}]
  (let [store-dir (absolute (or store (default-store)))
        src-abs (absolute src)
        dst-abs (absolute dst)]
    (cond
      (not= :dir (fs/kind src))
      {:exit 1 :err (str "dsync: src is not a directory: " src)}

      (= :file (fs/kind dst))
      {:exit 1 :err (str "dsync: dst is a file: " dst)}

      (within? dst-abs src-abs)
      {:exit 1 :err "dsync: dst must not be src or inside src"}

      (within? src-abs dst-abs)
      {:exit 1 :err "dsync: src must not be inside dst"}

      (within? store-dir src-abs)
      {:exit 1 :err "dsync: the store must not be src or inside src"}

      :else
      ;; Open the store before writing any .edn state file beside it: a
      ;; directory holding .edn files but no FORMAT tag is refused as an
      ;; untagged store.
      (let [st (store/file store-dir)
              kp (owner-keypair store-dir)
              r (d/publish! st src kp)]
          (if-not (:ok r)
            {:exit 1 :err (str "dsync: publish failed: " (name (:reason r)))}
            (let [old (last-export st store-dir dst-abs)
                  out (d/export-published! st dst old)]
              (remember-export! store-dir dst-abs (:root out))
              {:exit 0
               :out (str "written " (count (:written out))
                         ", skipped " (count (:skipped out))
                         ", deleted " (count (:deleted out)))}))))))

(defn run
  "Run dsync with command-line `args`. Returns {:exit code :out string
   :err string}; prints nothing and does not exit."
  [args]
  (let [args (vec args)
        cmd (first args)]
    (cond
      (or (= "-h" cmd) (= "--help" cmd) (= "help" cmd))
      {:exit 0 :out usage}

      (nil? cmd)
      {:exit 1 :err (str "dsync: no command\n" usage)}

      (not= "copy" cmd)
      {:exit 1 :err (str "dsync: unknown command " cmd "\n" usage)}

      (some #{"-h" "--help"} (rest args))
      {:exit 0 :out usage}

      :else
      (let [p (parse-copy (rest args))]
        (if (:error p)
          {:exit 1 :err (str "dsync: " (:error p) "\n" usage)}
          (try
            (copy! p)
            (catch #?(:clj Exception :cljs :default) e
              {:exit 1 :err (str "dsync: " (or (ex-message e) (str e)))})))))))

(defn -main
  "Entry point for nbb (`nbb -m dacite.examples.dsync.cli`) and the JVM
   (`clojure -M:dsync`)."
  [& args]
  (let [{:keys [exit out err]} (run args)]
    (when out (println out))
    (when err
      #?(:clj (binding [*out* *err*] (println err))
         :cljs (.error js/console err)))
    #?(:clj (do (flush) (System/exit exit))
       :cljs (js/process.exit exit))))
