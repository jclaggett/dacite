(ns dacite.examples.dsync
  "dsync slice 1: local import and export of a directory, with no peer and
   no network (docs/design/dsync.md; docs/design/roots.md, \"First user:
   dsync\", steps 2 and 7 plus the root write).

   **Value shape.** A directory is a Dacite map from entry name (a Dacite
   string) to the entry: a sub-map for a directory, a Dacite blob for a
   file. An empty directory is an empty map.

   **Memory.** `st` is a disk memory, a file or LMDB rooted store. Values
   are built in its content memory, `(:content st)`, and the published
   root is the signed root record in its reserved slot.

   Not in slice 1: the watcher, peers and remote fetch, and the
   authorizer. File mtimes, modes and ownership are not stored. Symbolic
   links and other non-regular entries are skipped on import."
  (:require [clojure.string :as str]
            [dacite.examples.dsync.fs :as fs]
            [dacite.roots.record :as rec]
            [dacite.store :as store]
            [dacite.value :as v]))

(defn- content [st] (:content st))

;; =============================================================================
;; Import
;; =============================================================================

(defn- import-entry [c p]
  (case (fs/kind p)
    :dir (apply v/map c
                (mapcat (fn [nm]
                          (when-let [e (import-entry c (fs/join p nm))]
                            [nm e]))
                        (fs/list-dir p)))
    :file (v/blob c (fs/read-bytes p))
    nil))

(defn import-dir
  "Import directory `dir` into the content memory of `st`. Returns the
   Dacite map for the directory. Does not publish it."
  [st dir]
  (when-not (= :dir (fs/kind dir))
    (throw (ex-info "dsync import: not a directory" {:dir dir})))
  (import-entry (content st) dir))

;; =============================================================================
;; Publish
;; =============================================================================

(defn- seq-inc [n]
  #?(:clj (inc (biginteger n))
     :cljs (+ (js/BigInt 1) (js/BigInt (str n)))))

(defn published-record
  "The signed root record in the slot of `st`, or nil if none."
  [st]
  (rec/get-record st))

(defn published-root
  "The Dacite value of the published root in `st`, or nil if none is
   published (or the published root is nil)."
  [st]
  (when-let [hex (get (rec/get-record st) "root")]
    (v/wrap-hash (content st) (store/hex->hash hex))))

(defn next-seq
  "The seq for the next published record: 1, or one more than the
   published seq."
  [st]
  (if-let [s (get (rec/get-record st) "seq")]
    (seq-inc s)
    1))

(defn publish!
  "Import directory `dir` and publish it as the root of `st`, signed with
   the owner key pair `kp` and the next seq.

   Returns the `cas-record!` result with `:value` (the imported map)
   added: {:ok true :record r :value m} or {:ok false :reason k}."
  [st dir kp]
  (let [m (import-dir st dir)
        ;; cas-record! writes the tree to disk before the slot names it.
        r (rec/sign-record kp (v/hash m) (next-seq st))]
    (assoc (rec/cas-record! st r) :value m)))

;; =============================================================================
;; Export
;; =============================================================================

(defn- dir-value? [x] (= "map" (v/type x)))
(defn- file-value? [x] (= "blob" (v/type x)))

(defn- entries
  "Host map of name -> Dacite value for directory value `m`."
  [m]
  (into {} (map (fn [[k val]] [(v/native k) val]))
        (map vector (or (v/keys m) []) (or (v/vals m) []))))

(defn- same?
  "True if `a` and `b` are the same value, by hash."
  [a b]
  (and a b (= (v/hash a) (v/hash b))))

(defn- rel [parts] (str/join "/" parts))

(defn- remove-at!
  "Remove whatever is at `p` (file, symlink or directory tree), and count it."
  [report p parts]
  (when (fs/kind p)
    (fs/delete-tree! p)
    (swap! report update :deleted conj (rel parts))))

(defn- write-file-at! [report p parts blob]
  (fs/write-file! p (v/as-bytes blob nil))
  (swap! report update :written conj (rel parts)))

(declare export-entry!)

(defn- bad-name?
  "True if entry name `nm` is not a single safe path segment: not a
   string, empty, `.` or `..`, or containing `/`, `\\` or NUL."
  [nm]
  (or (not (string? nm))
      (= nm "")
      (= nm ".")
      (= nm "..")
      (str/includes? nm "/")
      (str/includes? nm "\\")
      (str/includes? nm (str (char 0)))))

(defn- validate-names!
  "Throw if any entry name in directory value `v`, at any depth, is not a
   safe path segment. Does nothing for a value that is not a map."
  [v]
  (when (and v (dir-value? v))
    (doseq [[nm child] (entries v)]
      (when (bad-name? nm)
        (throw (ex-info (str "dsync export: invalid entry name " (pr-str nm))
                        {:name nm})))
      (validate-names! child))))

(def ^:private ^:dynamic *conflicts*
  "Paths (vectors of names) that the current export must leave untouched."
  #{})

(defn- export-dir! [report p parts new old]
  (when-not (= :dir (fs/kind p))
    (remove-at! report p parts)
    (fs/mkdirs! p))
  (let [new-es (entries new)
        old-es (if (and old (dir-value? old)) (entries old) {})]
    (doseq [[nm old-v] old-es]
      (when-not (or (contains? new-es nm)
                    (contains? *conflicts* (conj parts nm)))
        (remove-at! report (fs/join p nm) (conj parts nm))))
    (doseq [[nm new-v] new-es]
      (when-not (contains? *conflicts* (conj parts nm))
        (export-entry! report (fs/join p nm) (conj parts nm) new-v (get old-es nm))))))

(defn- export-entry!
  "Make `p` match `new`, given the old exported value `old` for it (or nil)."
  [report p parts new old]
  (cond
    (same? new old)
    (swap! report update :skipped conj (rel parts))

    (dir-value? new)
    (export-dir! report p parts new old)

    (file-value? new)
    (do (when (= :dir (fs/kind p))
          (remove-at! report p parts))
        (write-file-at! report p parts new))

    :else
    (throw (ex-info "dsync export: entry is neither a directory map nor a file blob"
                    {:path (rel parts) :type (v/type new)}))))

(defn export!
  "Export Dacite directory value `new` into directory `dir`.

   `old` is the directory value exported there before, or nil. A subtree
   whose hash equals the old subtree's hash is skipped. Otherwise only
   changed files are written, each as a temp file then a rename, and
   entries missing from `new` are deleted. Extra files already in `dir`
   that `old` does not name are left alone.

   Every entry name in `new` and `old`, at any depth, must be a single
   path segment: not empty, `.` or `..`, and without `/`, `\\` or NUL.
   Otherwise export! throws ex-info with {:name ...} before any write or
   delete.

   Returns {:written [rel-path ...] :deleted [rel-path ...]
            :skipped [rel-path ...]}, paths relative to `dir` with `/`."
  [dir new old]
  ;; Check every name in `new` and `old` before touching the filesystem,
  ;; so a bad value leaves `dir` untouched.
  (validate-names! new)
  (validate-names! old)
  (let [report (atom {:written [] :deleted [] :skipped []})]
    (export-dir! report dir [] new old)
    (-> @report
        (update :written sort)
        (update :deleted sort)
        (update :skipped sort)
        (update :written vec)
        (update :deleted vec)
        (update :skipped vec))))

(defn export-published!
  "Export the root published in memory `st` into directory `dir`, diffing
   against `old`, the directory value exported there before (or nil).
   Returns the `export!` report, plus `:root`, the exported value."
  [st dir old]
  (let [new (published-root st)]
    (when (nil? new)
      (throw (ex-info "dsync export: no root published" {})))
    (assoc (export! dir new old) :root new)))

;; =============================================================================
;; Mirror export: verify the destination first
;; =============================================================================

(defn- disk-matches?
  "True if the filesystem entry at `p` is exactly the exported value `x`.
   Reads the bytes and compares them with the stored ones; imports nothing
   into the store. Does not follow symbolic links."
  [p x]
  (let [k (fs/kind p)]
    (cond
      (nil? x) (nil? k)
      (= :saved-conflict x) false
      (dir-value? x)
      (and (= :dir k)
           (let [es (entries x)
                 names (fs/list-dir p)]
             (and (= (clojure.core/count names) (clojure.core/count es))
                  (every? (fn [nm]
                            (and (contains? es nm)
                                 (disk-matches? (fs/join p nm) (get es nm))))
                          names))))
      (file-value? x)
      (and (= :file k)
           (= (fs/file-size p) (v/native-count x))
           (fs/bytes= (fs/read-bytes p) (v/as-bytes x nil)))
      :else false)))

(defn- find-conflicts!
  "Collect into `out` the entries of destination directory `p` that must be
   kept: an entry that `new` removes, or replaces with the other kind of
   entry (file <-> directory), and whose content differs from what the last
   export `old` wrote. `saved` holds the paths of conflicts kept by earlier runs."
  [out p parts new old saved]
  (let [new-es (entries new)
        old-es (if (and old (dir-value? old)) (entries old) {})
        saved-names (keep (fn [path]
                            (when (and (= (clojure.core/count path) (inc (clojure.core/count parts)))
                                       (= parts (pop path)))
                              (peek path)))
                          saved)]
    (doseq [nm (set (concat (keys new-es) (keys old-es) saved-names))]
      (let [c (fs/join p nm)
            cp (conj parts nm)
            k (fs/kind c)
            has-new? (contains? new-es nm)
            n (get new-es nm)
            o (if (contains? saved cp) :saved-conflict (get old-es nm))]
        (when k
          (cond
            ;; A conflict kept by an earlier run stays a conflict, even if
            ;; src now has an entry at the same path, unless dst already
            ;; matches what src has.
            (contains? saved cp)
            (when-not (and has-new? (disk-matches? c n))
              (swap! out assoc cp true))

            (not has-new?)
            (when (and o (not (disk-matches? c o)))
              (swap! out assoc cp o))

            (and (dir-value? n) (= :dir k))
            (find-conflicts! out c cp n (when (and o (not= :saved-conflict o) (dir-value? o)) o) saved)

            (and (file-value? n) (= :file k))
            nil

            ;; A symbolic link where src has an entry is replaced by src's entry.
            (= :other k)
            nil

            ;; File <-> directory: keep dst's entry if it changed since the
            ;; last export.
            (and o (not (disk-matches? c o)))
            (swap! out assoc cp o)))))))

(defn- remove-extra-specials!
  "Remove symbolic links and other non-regular entries in `p` that `new`
   does not have. Import skips such entries, so the imported destination
   does not name them."
  [report p parts new conflicts]
  (when (= :dir (fs/kind p))
    (let [es (entries new)]
      (doseq [nm (fs/list-dir p)]
        (let [cp (conj parts nm)]
          (when-not (contains? conflicts cp)
            (let [c (fs/join p nm)
                  k (fs/kind c)
                  n (get es nm)]
              (cond
                (and (= :other k) (nil? n)) (remove-at! report c cp)
                (and (= :dir k) n (dir-value? n))
                (remove-extra-specials! report c cp n conflicts)))))))))

(defn- contains-special?
  "True if directory `p` holds a symbolic link or other non-regular entry."
  [p]
  (and (= :dir (fs/kind p))
       (boolean
        (some (fn [nm]
                (let [c (fs/join p nm)]
                  (case (fs/kind c)
                    :other true
                    :dir (contains-special? c)
                    false)))
              (fs/list-dir p)))))

(defn- mirror-actual!
  "Diff the published root against a fresh import of `dir`, keeping the
   conflicts against `old` and `saved` unless `force?`."
  [st dir old saved force?]
  (let [new (published-root st)]
    (when (nil? new)
      (throw (ex-info "dsync export: no root published" {})))
    (validate-names! new)
    (validate-names! old)
    (doseq [path saved]
      (doseq [nm path]
        (when (bad-name? nm)
          (throw (ex-info (str "dsync export: invalid entry name " (pr-str nm))
                          {:name nm})))))
    (let [existing-dir? (= :dir (fs/kind dir))
          out (atom {})
          _ (when (and existing-dir? (not force?))
              (find-conflicts! out dir [] new old saved))
          paths (set (keys @out))
          actual (when existing-dir? (import-dir st dir))
          special? (and existing-dir? (contains-special? dir))
          ;; Validate before any write, including cleanup below.
          _ (validate-names! actual)
          report (binding [*conflicts* paths]
                   (export! dir new actual))
          removed (atom {:deleted []})]
      (when special?
        (remove-extra-specials! removed dir [] new paths))
      (assoc report
             :deleted (vec (sort (concat (:deleted report) (:deleted @removed))))
             :root new
             :conflicts (vec (sort (map rel paths)))
             :conflict-paths paths))))

(defn export-mirror!
  "Export the root published in `st` into `dir`, as a one-way mirror.
   `old` is the value the last run exported there, or nil for a first copy.
   `saved` is a set of path vectors: conflicts kept by earlier runs.

   With no `old`, the same as `export-published!`. If `dir` still matches
   `old`, export against `old`. Otherwise diff against a fresh import of
   `dir`: restore edited and missing entries from the published root and
   remove entries the published root does not have. An entry that would be
   deleted, or replaced by the other kind of entry, is kept when its content
   differs from what dsync last wrote, and is reported as a conflict.

   Returns the `export-published!` report plus `:conflicts` (relative paths)
   and `:conflict-paths` (a set of path vectors)."
  ([st dir old] (export-mirror! st dir old {}))
  ([st dir old saved]
   (if (or (nil? old)
           (and (empty? saved) (disk-matches? dir old)))
     (assoc (export-published! st dir old) :conflicts [] :conflict-paths #{})
     (mirror-actual! st dir old saved false))))

(defn export-force!
  "Export the root published in `st` into `dir`, making `dir` match it
   exactly: overwrite entries that differ and remove everything the root
   does not have, keeping no conflicts. Returns the same report as
   `export-mirror!`."
  [st dir]
  (mirror-actual! st dir nil #{} true))
