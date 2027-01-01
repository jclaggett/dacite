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
  (str "Usage: dsync copy <src> <dst> [--store <path>] [--force]\n"
       "\n"
       "Copies directory <src> to <dst> through a local Dacite file store.\n"
       "A rerun restores <dst> to match <src>, rewriting only files that differ.\n"
       "\n"
       "  --store <path>  file store directory (default ~/.dacite/dsync-store)\n"
       "  --force         make <dst> match <src> exactly, overwriting and removing\n"
       "                  whatever is in <dst>, including kept conflicts\n"
       "  -h, --help      show this help"))

;; =============================================================================
;; Host helpers
;; =============================================================================

(defn- absolute
  "Absolute, normalized form of path `p`."
  [p]
  #?(:clj (.toString (.normalize (.toAbsolutePath (.toPath (File. ^String p)))))
     :cljs (.resolve node-path p)))

(defn- try-realpath
  "Real path of `p`, following symbolic links, or nil if it does not exist."
  [p]
  #?(:clj (try (str (.toRealPath (.toPath (File. ^String p))
                                 (make-array java.nio.file.LinkOption 0)))
               (catch java.nio.file.NoSuchFileException _ nil)
               (catch java.nio.file.NotDirectoryException _ nil))
     :cljs (try (.realpathSync node-fs p)
                (catch :default e
                  (if (or (= "ENOENT" (.-code e)) (= "ENOTDIR" (.-code e)))
                    nil
                    (throw e))))))

(defn- absolute-path? [p]
  #?(:clj (.isAbsolute (File. ^String p))
     :cljs (.isAbsolute node-path p)))

(defn- dangling-target
  "Target of the symbolic link at `p`, or nil if `p` is not a link."
  [p]
  #?(:clj (let [np (.toPath (File. ^String p))]
            (when (Files/isSymbolicLink np)
              (str (Files/readSymbolicLink np))))
     :cljs (let [s (try (.lstatSync node-fs p) (catch :default _ nil))]
             (when (and s (.isSymbolicLink s))
               (str (.readlinkSync node-fs p))))))

(defn- parent-path [p]
  #?(:clj (or (some-> ^File (.getParentFile (File. ^String p)) (.getPath)) p)
     :cljs (.dirname node-path p)))

(defn- canonical
  "Path `p` with symbolic links resolved. Existing components are resolved
   with realpath; components that do not exist yet are appended to the real
   path of their nearest existing ancestor. Components are resolved in
   order, so `..` after a link means the parent of the link's target, as
   the filesystem does. A dangling link is resolved to its target."
  ([p] (canonical p 0))
  ([p depth]
   (when (> depth 40)
     (throw (ex-info (str "too many symbolic links resolving " p) {:path p})))
   (let [abs #?(:clj (str (.toAbsolutePath (.toPath (File. ^String p))))
                :cljs (if (.isAbsolute node-path p)
                        p
                        (str (.cwd js/process) "/" p)))
         root #?(:clj (str (.getRoot (.toPath (File. ^String abs))))
                 :cljs "/")
         parts (str/split (subs abs (count root))
                          #?(:clj (re-pattern (java.util.regex.Pattern/quote File/separator))
                                           :cljs #"/+"))]
     (reduce
      (fn [cur part]
        (cond
          (or (= part "") (= part ".")) cur
          (= part "..") (parent-path cur)
          :else
          (let [candidate (fs/join cur part)]
            (or (try-realpath candidate)
                (if-let [target (dangling-target candidate)]
                  (canonical (if (absolute-path? target)
                               target
                               (str cur #?(:clj File/separator :cljs "/") target))
                             (inc depth))
                  candidate)))))
      (or (try-realpath root) root)
      parts))))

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

#?(:clj
   (defn- create-private-file!
     "Create the new file `p` with mode 0600 from the moment it exists
      (POSIX), then write `s` to it. On other filesystems create it with
      the default permissions."
     [p s]
     (let [np (.toPath (File. ^String p))]
       (try
         (Files/createFile np
                           (into-array java.nio.file.attribute.FileAttribute
                                       [(java.nio.file.attribute.PosixFilePermissions/asFileAttribute
                                         (java.nio.file.attribute.PosixFilePermissions/fromString "rw-------"))]))
         (catch UnsupportedOperationException _
           (Files/createFile np (make-array java.nio.file.attribute.FileAttribute 0))))
       (spit p s)
       (restrict! p)
       nil)))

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
          (throw (ex-info (str "bad owner key file " p) {:path p})))
        (restrict! p)
        {:seed (unhex (:seed m)) :public (unhex (:public m))})
      (let [kp (ed/generate-keypair)]
        (#?(:clj create-private-file! :cljs write-text!)
           p (pr-str {:seed (hex (:seed kp)) :public (hex (:public kp))}))
        kp))))

(defn- read-exports [store-dir]
  (let [p (exports-file store-dir)]
    (if (= :file (fs/kind p))
      (let [m (edn/read-string (read-text p))]
        (if (map? m) m {}))
      {})))

(defn- stored-value [st h]
  (when (and (string? h) (re-matches #"[0-9a-f]{64}" h))
    (v/get-value (:content st) (store/hex->hash h))))

(defn- last-export
  "The directory value the last run exported to absolute dst `dst-abs`,
   or nil if none (or it is no longer in the store). A record is a root
   hash, or {:root hash :conflicts [path ...]} when conflicts were kept."
  [st store-dir dst-abs]
  (let [m (get (read-exports store-dir) dst-abs)]
    (stored-value st (if (map? m) (:root m) m))))

(defn- last-conflicts
  "Paths of conflicts kept by the last run for `dst-abs`."
  [store-dir dst-abs]
  (let [m (get (read-exports store-dir) dst-abs)]
    (if (map? m)
      (set (filter (fn [path]
                     (and (vector? path) (seq path) (every? string? path)))
                   (:conflicts m)))
      #{})))

(defn- remember-export!
  [store-dir dst-abs root conflicts]
  (let [h (store/hash->hex (v/hash root))
        record (if (seq conflicts)
                 {:root h
                  :conflicts (vec (sort-by (fn [p] (str/join "/" p)) conflicts))}
                 h)
        m (assoc (read-exports store-dir) dst-abs record)]
    (write-text! (exports-file store-dir) (pr-str m))))

;; =============================================================================
;; Commands
;; =============================================================================

(defn- parse-copy
  "Parse the args after `copy`. Returns {:src :dst :store :force} or {:error msg}."
  [args]
  (loop [args (seq args) pos [] store nil force false]
    (if-let [a (first args)]
      (cond
        (= "--store" a)
        (if-let [p (second args)]
          (if store
            {:error "--store given twice"}
            (recur (nnext args) pos p force))
          {:error "--store needs a path"})

        (str/starts-with? a "--store=")
        (let [p (subs a 8)]
          (cond store {:error "--store given twice"}
                (= "" p) {:error "--store needs a path"}
                :else (recur (next args) pos p force)))

        (= "--force" a)
        (recur (next args) pos store true)

        (str/starts-with? a "-")
        {:error (str "unknown option " a)}

        :else (recur (next args) (conj pos a) store force))
      (cond
        (< (count pos) 2) {:error "copy needs <src> and <dst>"}
        (> (count pos) 2) {:error (str "unexpected argument " (nth pos 2))}
        :else {:src (nth pos 0) :dst (nth pos 1) :store store :force force}))))

(defn- within?
  "True if absolute path `p` is `dir` or inside it."
  [p dir]
  (or (= p dir)
      (str/starts-with? p (if (str/ends-with? dir "/") dir (str dir "/")))))

(defn- export-copy!
  "Open the store, check that this store knows the destination, publish src
   and export it."
  [src dst store-dir dst-abs record-keys occupied? force refusal]
  ;; Open the store before writing any .edn state file beside it: a
  ;; directory holding .edn files but no FORMAT tag is refused as an
  ;; untagged store.
  (let [st (store/file store-dir)
        record-key (some (fn [k] (when (last-export st store-dir k) k)) record-keys)
        previous (when record-key (last-export st store-dir record-key))
        saved (if record-key (last-conflicts store-dir record-key) #{})]
    (if (and occupied? (not force) (nil? previous))
      refusal
      (let [kp (owner-keypair store-dir)
            r (d/publish! st src kp)]
        (if-not (:ok r)
          {:exit 1 :err (str "dsync: publish failed: " (name (:reason r)))}
          (let [out (if force
                      (d/export-force! st dst)
                      (d/export-mirror! st dst previous saved))
                conflicts (:conflicts out)]
            (remember-export! store-dir dst-abs (:root out) (:conflict-paths out))
            (cond-> {:exit 0
                     :out (str "written " (count (:written out))
                               ", skipped " (count (:skipped out))
                               ", deleted " (count (:deleted out)))}
              (seq conflicts)
              (assoc :out (str "written " (count (:written out))
                               ", skipped " (count (:skipped out))
                               ", deleted " (count (:deleted out))
                               ", conflicts " (count conflicts))
                     :err (str/join
                           "\n"
                           (map (fn [p]
                                  (str "dsync: warning: kept " (fs/join dst p)
                                       ": it changed in dst since the last copy and would have been removed or replaced"))
                                conflicts))))))))))

(defn- copy!
  [{:keys [src dst store force]}]
  (let [store-dir (absolute (or store (default-store)))
        src-abs (absolute src)
        dst-abs (absolute dst)]
    (cond
      (not= :dir (fs/kind src))
      {:exit 1 :err (str "dsync: src is not a directory: " src)}

      (= :file (fs/kind dst))
      {:exit 1 :err (str "dsync: dst is a file: " dst)}

      :else
      ;; Compare real paths. Also refuse overlaps of the lexical paths, and
      ;; check both the given and the normalized form, so that `link/..`
      ;; cannot hide an overlap whichever form the host uses.
      (let [srcs (distinct [(canonical src) (canonical src-abs)])
            dsts (distinct [(canonical dst) (canonical dst-abs)])
            stores (distinct [(canonical (or store (default-store))) (canonical store-dir)])
            overlap? (fn [as bs]
                       (some (fn [[a b]] (within? a b))
                             (for [a as b bs] [a b])))]
        (cond
          (or (within? dst-abs src-abs) (overlap? dsts srcs))
          {:exit 1 :err "dsync: dst must not be src or inside src"}

          (or (within? src-abs dst-abs) (overlap? srcs dsts))
          {:exit 1 :err "dsync: src must not be inside dst"}

          (or (within? store-dir src-abs) (overlap? stores srcs))
          {:exit 1 :err "dsync: the store must not be src or inside src"}

          (or (within? store-dir dst-abs) (overlap? stores dsts))
          {:exit 1 :err "dsync: the store must not be dst or inside dst"}

          :else
          (let [dst-real (canonical dst)
                records (read-exports store-dir)
                ;; A dst that is itself a link is a different entry from
                ;; the directory it points to; do not borrow that record.
                record-keys (if (= :other (fs/kind dst))
                              [dst-abs]
                              (distinct
                               (concat
                                [dst-abs dst-real]
                                (for [k (keys records)
                                      :when (and (string? k)
                                                 (try (= dst-real (canonical k))
                                                      (catch #?(:clj Exception :cljs :default) _ false)))]
                                  k))))
                occupied? (case (fs/kind dst)
                            :dir (boolean (seq (fs/list-dir dst)))
                            :other true
                            false)
                refusal {:exit 1
                         :err (str "dsync: dst " dst
                                   (if (= :other (fs/kind dst))
                                     " is a symbolic link or special file"
                                     " is not empty")
                                   " and this store has no record of copying to it; "
                                   "use --force to make it match src exactly, replacing or removing its contents")}]
            (if (and occupied? (not force) (not-any? #(contains? records %) record-keys))
              refusal
              (export-copy! src dst store-dir dst-abs record-keys occupied? force refusal))))))))

(defn- error-message
  "Message for an exception. On the JVM a filesystem exception often names
   only the file, so add the kind of error."
  [e]
  (let [msg (or (ex-message e) (str e))
        msg #?(:clj
               (if (and (instance? java.nio.file.FileSystemException e)
                        (nil? (.getReason ^java.nio.file.FileSystemException e)))
                 (str msg ": "
                      (cond
                        (instance? java.nio.file.AccessDeniedException e) "permission denied"
                        (instance? java.nio.file.NoSuchFileException e) "no such file or directory"
                        (instance? java.nio.file.FileAlreadyExistsException e) "file already exists"
                        (instance? java.nio.file.NotDirectoryException e) "not a directory"
                        :else (.getSimpleName (class e))))
                 msg)
               :cljs msg)]
    (loop [m msg]
      (cond
         (str/starts-with? m "dsync: ")
         (recur (subs m (count "dsync: ")))

         (or (str/starts-with? m "dsync export: ")
             (str/starts-with? m "dsync import: "))
         (subs m (count "dsync "))

         :else m))))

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
              {:exit 1 :err (str "dsync: " (error-message e))})))))))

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
