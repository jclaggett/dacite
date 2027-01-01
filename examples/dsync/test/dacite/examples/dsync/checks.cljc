(ns dacite.examples.dsync.checks
  "dsync slice 1 checks (examples/dsync/README.md) that run on the JVM and nbb.

   The JVM runs them from `dacite.examples.dsync.local-test`, one deftest each. nbb
   runs them from `dacite.examples.dsync.cljs-test`
   (`npm run dsync:test`). Checks whose name contains \"lmdb\" are
   skipped on nbb when the LMDB addon does not load.

   `is` is `dacite.store.check`."
  (:require [dacite.crypto.ed25519 :as ed]
            [dacite.examples.dsync :as d]
            [dacite.examples.dsync.cli :as cli]
            [clojure.string]
            [dacite.examples.dsync.fs :as fs]
            [dacite.roots.record :as rec]
            [dacite.value :as value]
            [dacite.store :as store]
            [dacite.store.check :refer [is]]
            #?@(:org.babashka/nbb [[dacite.store.nbb]
                                   [dacite.store.nbb.lmdb]])))

(defn- tmp-dir [prefix]
  #?(:clj (str (java.nio.file.Files/createTempDirectory prefix (make-array java.nio.file.attribute.FileAttribute 0)))
     :cljs (.mkdtempSync (js/require "fs") (.join (js/require "path") (.tmpdir (js/require "os")) prefix))))

(def env
  "Host helpers the checks use."
  {:tmp-dir tmp-dir
   :rm-rf fs/delete-tree!})

(defn- bytes-of [xs]
  #?(:clj (byte-array (map unchecked-byte xs))
     :cljs (js/Buffer.from (clj->js xs))))

(defn- text-bytes [s]
  #?(:clj (.getBytes ^String s "UTF-8")
     :cljs (js/Buffer.from s "utf8")))

(defn- byte-vec [bs]
  #?(:clj (mapv #(bit-and 0xff %) bs)
     :cljs (vec (js/Uint8Array.from bs))))

(defn- pattern-bytes [n]
  (bytes-of (map #(mod (* % 31) 256) (range n))))

(defn- put! [dir rel bs]
  (let [parts (clojure.string/split rel #"/")
        p (reduce fs/join dir parts)]
    (when (> (count parts) 1)
      (fs/mkdirs! (reduce fs/join dir (butlast parts))))
    (fs/write-file! p bs)))

(defn- slurp-vec [dir rel]
  (byte-vec (fs/read-bytes (reduce fs/join dir (clojure.string/split rel #"/")))))

(defn- mtime [dir rel]
  (let [p (reduce fs/join dir (clojure.string/split rel #"/"))]
    #?(:clj (.toMillis (java.nio.file.Files/getLastModifiedTime
                        (.toPath (java.io.File. ^String p))
                        (make-array java.nio.file.LinkOption 0)))
       :cljs (.-mtimeMs (.statSync (js/require "fs") p)))))

(defn- set-mtime! [dir rel ms]
  (let [p (reduce fs/join dir (clojure.string/split rel #"/"))]
    #?(:clj (.setLastModified (java.io.File. ^String p) ms)
       :cljs (.utimesSync (js/require "fs") p (/ ms 1000) (/ ms 1000)))))

(defn- listing
  "Sorted relative paths of every file and directory under `dir`."
  [dir]
  (letfn [(go [p prefix]
            (mapcat (fn [nm]
                      (let [c (fs/join p nm)
                            r (if prefix (str prefix "/" nm) nm)]
                        (if (= :dir (fs/kind c))
                          (cons (str r "/") (go c r))
                          [r])))
                    (fs/list-dir p)))]
    (vec (sort (go dir nil)))))

;; 64 KiB: many 4 KiB finger-tree pages, so the file crosses leaf
;; boundaries. A 1 MiB file was asked for, but importing 1 MiB takes about
;; 7 s on nbb and about 2 s on the JVM, over the per-check cap.
(def ^:private big (pattern-bytes (* 64 1024)))
(def ^:private binary (bytes-of (concat [0 255 254 1 0] (range 256) [0 0])))

(defn- seed! [dir]
  (put! dir "readme.txt" (text-bytes "hello\n"))
  (put! dir "empty" (bytes-of []))
  (put! dir "bin/data.bin" binary)
  (put! dir "big/large.bin" big)
  (put! dir "ünï/日本/файл.txt" (text-bytes "unicode"))
  (fs/mkdirs! (fs/join dir "emptydir")))

(def ^:private seeded-listing
  ["big/" "big/large.bin" "bin/" "bin/data.bin" "empty" "emptydir/"
   "readme.txt" "ünï/" "ünï/日本/" "ünï/日本/файл.txt"])

(defn- same-tree? [a b]
  (and (= (listing a) (listing b))
       (every? (fn [rel]
                 (or (clojure.string/ends-with? rel "/")
                     (= (slurp-vec a rel) (slurp-vec b rel))))
               (listing a))))

(defn- close-if-lmdb [env kind st]
  (when (= kind :lmdb)
    #?(:clj (store/lmdb-close (:inner (:content st)))
       :org.babashka/nbb (dacite.store.nbb.lmdb/lmdb-close (:inner (:content st)))
       :cljs nil)))

(defn- with-memory
  "Call (f kind src-dir dst-dir open) for one memory kind. `open` opens
   the memory again (a reopen)."
  [env kind f]
  (let [base ((:tmp-dir env) (str "dacite-dsync-" (name kind) "-"))
        src (fs/join base "src")
        dst (fs/join base "dst")
        mem (fs/join base "mem")
        open (fn [] (if (= kind :file) (store/file mem) (store/lmdb mem)))]
    (try
      (fs/mkdirs! src)
      (f kind src dst open)
      (finally
        ((:rm-rf env) base)))))

(defn dsync-round-trip
  [env kind]
  (with-memory env kind
    (fn [kind src dst open]
      (seed! src)
      (let [st (open)
            kp (ed/generate-keypair)]
        (try
          (let [r (d/publish! st src kp)]
            (is (true? (:ok r)) (str kind " publish"))
            (is (= "1" (str (get (:record r) "seq"))))
            (is (true? (rec/verify-record (d/published-record st)))))
          (finally (close-if-lmdb env kind st)))
        ;; Reopen the disk memory between import and export.
        (let [st (open)]
          (try
            (let [root (d/published-root st)
                  out (d/export-published! st dst nil)]
              (is (= "map" (dacite.value/type root)))
              (is (= [] (:deleted out)))
              (is (= seeded-listing (listing dst)) (str kind " listing"))
              (is (same-tree? src dst) (str kind " round trip")))
            (finally (close-if-lmdb env kind st))))))))

(defn dsync-second-sync-touches-only-changes
  [env kind]
  (with-memory env kind
    (fn [kind src dst open]
      (seed! src)
      (let [kp (ed/generate-keypair)
            st (open)
            old (try
                  (d/publish! st src kp)
                  (:root (d/export-published! st dst nil))
                  (finally (close-if-lmdb env kind st)))
            unchanged ["bin/data.bin" "big/large.bin"]
            past 1000000000000]
        (doseq [rel (conj unchanged "readme.txt" "empty")] (set-mtime! dst rel past))
        ;; edit, add, delete a file, remove a directory
        (put! src "readme.txt" (text-bytes "hello again\n"))
        (put! src "new/added.txt" (text-bytes "added"))
        (fs/delete-file! (fs/join src "empty"))
        (fs/delete-tree! (fs/join src "ünï"))
        (let [st (open)]
          (try
            (let [r (d/publish! st src kp)]
              (is (true? (:ok r)) (str kind " second publish"))
              (is (= "2" (str (get (:record r) "seq")))))
            (finally (close-if-lmdb env kind st))))
        (let [st (open)]
          (try
            (let [out (d/export-published! st dst old)]
              (is (= ["new/added.txt" "readme.txt"] (:written out)) (str kind " written"))
              (is (= ["empty" "ünï"] (:deleted out)) (str kind " deleted"))
              (is (= ["big" "bin" "emptydir"] (:skipped out)) (str kind " skipped"))
              (is (same-tree? src dst) (str kind " second sync")))
            (finally (close-if-lmdb env kind st))))
        (doseq [rel unchanged]
          (is (= past (mtime dst rel)) (str kind " " rel " was not rewritten")))
        (is (not= past (mtime dst "readme.txt")) (str kind " readme was rewritten"))))))

(defn dsync-file-dir-swaps-and-stale-seq
  [env kind]
  (with-memory env kind
    (fn [kind src dst open]
      (put! src "x" (text-bytes "file"))
      (put! src "y/inner" (text-bytes "inner"))
      (let [kp (ed/generate-keypair)
            step (fn [old]
                   (let [st (open)]
                     (try
                       (let [r (d/publish! st src kp)]
                         (is (true? (:ok r)))
                         (assoc (d/export-published! st dst old) :seq (get (:record r) "seq")))
                       (finally (close-if-lmdb env kind st)))))
            first-out (let [st (open)]
                        (try
                          (is (true? (:ok (d/publish! st src kp))))
                          (d/export-published! st dst nil)
                          (finally (close-if-lmdb env kind st))))]
            ;; x becomes a directory, y becomes a file
            (fs/delete-file! (fs/join src "x"))
            (put! src "x/child" (text-bytes "child"))
            (fs/delete-tree! (fs/join src "y"))
            (put! src "y" (text-bytes "now a file"))
            (let [out (step (:root first-out))]
              (is (= "2" (str (:seq out))))
              (is (same-tree? src dst) (str kind " swaps"))
              (is (= ["x/child" "y"] (:written out))))
            ;; a stale record is refused and the published root stays
            (let [st (open)]
              (try
                (let [root-before (get (d/published-record st) "root")
                      stale (rec/cas-record! st (rec/sign-record kp root-before 2))]
                  (is (= :stale-seq (:reason stale)))
                  (is (= root-before (get (d/published-record st) "root"))))
                (finally (close-if-lmdb env kind st))))))))

(defn dsync-export-rejects-unsafe-names
  "Export must reject entry names that could leave the target directory,
   before it writes or deletes anything."
  [env]
  (let [base ((:tmp-dir env) "dacite-dsync-names-")
        dst (fs/join base "dst")
        outside (fs/join base "evil")
        st (store/mem-store)
        blob (value/blob st (text-bytes "x"))
        thrown (fn [f]
                 (try (f) nil
                      (catch #?(:clj clojure.lang.ExceptionInfo :cljs :default) e
                        (ex-data e))))]
    (try
      (fs/mkdirs! dst)
      (put! dst "keep.txt" (text-bytes "keep"))
      (doseq [bad ["../evil" ".." "." "" "a/b" "a\\b" (str "a" (char 0) "b")]]
        (let [new (value/map st "ok.txt" blob bad blob)]
          (is (= {:name bad} (thrown #(d/export! dst new nil))) (str "new name " (pr-str bad)))))
      ;; nested bad name
      (let [new (value/map st "sub" (value/map st "../evil" blob))]
        (is (= {:name "../evil"} (thrown #(d/export! dst new nil))) "nested bad name"))
      ;; bad name only in `old`, which would drive a delete
      (let [new (value/map st "keep.txt" blob)
            old (value/map st "../evil" blob "keep.txt" blob)]
        (is (= {:name "../evil"} (thrown #(d/export! dst new old))) "bad name in old"))
      (is (nil? (fs/kind outside)) "nothing created outside the target")
      (is (= ["keep.txt"] (listing dst)) "target untouched")
      (is (= [107 101 101 112] (slurp-vec dst "keep.txt")))
      (finally
        ((:rm-rf env) base)))))

(defn dsync-published-tree-survives-root-write
  "A published tree stays readable after an ordinary root write on the
   same memory and a reopen."
  [env kind]
  (with-memory env kind
    (fn [kind src dst open]
      (seed! src)
      (let [kp (ed/generate-keypair)
            st (open)]
        (try
          (is (true? (:ok (d/publish! st src kp))) (str kind " publish"))
          (store/set-root! st (value/hash (value/map (:content st) "unrelated" 1)))
          (finally (close-if-lmdb env kind st))))
      (let [st (open)]
        (try
          (let [out (d/export-published! st dst nil)]
            (is (= [] (:deleted out)))
            (is (= seeded-listing (listing dst)) (str kind " listing"))
            (is (same-tree? src dst) (str kind " export after set-root! and reopen")))
          (catch #?(:clj Throwable :cljs :default) e
            (is false (str kind " export threw " #?(:clj (.getMessage e) :cljs (.-message e)))))
          (finally (close-if-lmdb env kind st)))))))

(defn dsync-zero-filled-file-round-trip
  "A 64 KiB zero-filled file stores repeated pages (a repeat of refs).
   Export must read it on the fast path and write host bytes: before the
   repeat-of-ref fix, nbb spent about 13 s in the boxed fallback and then
   writeFileSync threw on the PersistentVector it returned."
  [env]
  (with-memory env :file
    (fn [kind src dst open]
      (let [zeros (bytes-of (repeat (* 64 1024) 0))]
        (seed! src)
        (put! src "zeros/sparse.bin" zeros)
        (let [kp (ed/generate-keypair)
              st (open)]
          (try
            (let [r (d/publish! st src kp)]
              (is (true? (:ok r)) "publish"))
            (finally (close-if-lmdb env kind st))))
        (let [st (open)]
          (try
            (let [out (d/export-published! st dst nil)]
              (is (= (sort (conj seeded-listing "zeros/" "zeros/sparse.bin")) (listing dst))
                  "listing")
              (is (= (byte-vec zeros) (slurp-vec dst "zeros/sparse.bin"))
                  "zero-filled file bytes")
              (is (same-tree? src dst) "round trip")
              (is (empty? (:deleted out))))
            (catch #?(:clj Throwable :cljs :default) e
              (is false (str "export threw " #?(:clj (.getMessage e) :cljs (.-message e)))))
            (finally (close-if-lmdb env kind st))))))))

;; =============================================================================
;; CLI: dsync copy
;; =============================================================================

(defn dsync-cli-copy
  "`dsync copy` end to end, through the CLI entry function `cli/run`:
   first copy, rerun after one file changes, rerun after one file is
   removed, and bad arguments."
  [env]
  (let [base ((:tmp-dir env) "dacite-dsync-cli-")
        src (fs/join base "src")
        dst (fs/join base "dst")
        mem (fs/join base "store")
        copy (fn [] (cli/run ["copy" src dst "--store" mem]))]
    (try
      (fs/mkdirs! src)
      ;; Small files only: the CLI runs four copies, and the 64 KiB file of
      ;; `seed!` would push this check past the time cap on nbb.
      (put! src "readme.txt" (text-bytes "hello\n"))
      (put! src "empty" (bytes-of []))
      (put! src "bin/data.bin" binary)
      (put! src "notes/todo.txt" (text-bytes "todo\n"))
      (fs/mkdirs! (fs/join src "emptydir"))
      (let [r1 (copy)]
        (is (= 0 (:exit r1)) (str "first copy exit " (pr-str r1)))
        (is (= "written 4, skipped 0, deleted 0" (:out r1)) "first copy counts")
        (is (same-tree? src dst) "first copy: dst matches src"))
      (is (= :file (fs/kind (fs/join mem "dsync-owner-key.edn"))) "owner key kept in the store")
      (let [r2 (copy)]
        (is (= "written 0, skipped 5, deleted 0" (:out r2)) "unchanged rerun writes nothing"))
      ;; change one file
      (put! src "readme.txt" (text-bytes "hello again\n"))
      (let [r3 (copy)]
        (is (= 0 (:exit r3)) "rerun after change exit")
        (is (= "written 1, skipped 4, deleted 0" (:out r3)) "rerun rewrites only the changed file")
        (is (same-tree? src dst) "rerun after change: dst matches src"))
      ;; remove one file
      (fs/delete-file! (fs/join src "empty"))
      (let [r4 (copy)]
        (is (= "written 0, skipped 4, deleted 1" (:out r4)) "removed file is deleted in dst")
        (is (nil? (fs/kind (fs/join dst "empty"))) "removed file is gone from dst")
        (is (same-tree? src dst) "rerun after removal: dst matches src"))
      ;; bad arguments
      (doseq [args [[] ["copy"] ["copy" src] ["sync" src dst]
                    ["copy" src dst "--store"] ["copy" src dst "--bogus"]
                    ["copy" src dst "extra"] ["copy" (fs/join src "nope") dst "--store" mem]
                    ["copy" src (fs/join src "inside") "--store" mem]]]
        (let [r (cli/run args)]
          (is (and (pos? (:exit r)) (string? (:err r)))
              (str "bad args " (pr-str args) " -> " (pr-str r)))))
      (let [r (cli/run ["--help"])]
        (is (and (= 0 (:exit r)) (clojure.string/includes? (:out r) "Usage:")) "--help"))
      (finally
        ((:rm-rf env) base)))))

(defn- symlink! [target link]
  #?(:clj (java.nio.file.Files/createSymbolicLink
           (.toPath (java.io.File. ^String link))
           (.toPath (java.io.File. ^String target))
           (make-array java.nio.file.attribute.FileAttribute 0))
     :cljs (.symlinkSync (js/require "fs") target link)))

(defn dsync-cli-copy-repairs-dst-drift
  "A rerun repairs files edited, deleted and added by hand in dst."
  [env]
  (with-memory env :file
    (fn [_kind src dst _open]
      (let [mem (str src "-store")
            copy (fn [] (cli/run ["copy" src dst "--store" mem]))]
        (put! src "edit.txt" (text-bytes "hello"))
        (put! src "gone.txt" (text-bytes "restore me"))
        (put! src "dir/keep.txt" (text-bytes "keep"))
        (put! src "dir/gone-dir/x" (text-bytes "x"))
        (is (= 0 (:exit (copy))) "first copy")
        (let [past 1000000000000]
          (set-mtime! dst "dir/keep.txt" past)
          ;; same length, so the check must compare content, not only size
          (put! dst "edit.txt" (text-bytes "jello"))
          (fs/delete-file! (fs/join dst "gone.txt"))
          (fs/delete-tree! (reduce fs/join dst ["dir" "gone-dir"]))
          (put! dst "extra.txt" (text-bytes "extra"))
          (put! dst "dir/extra/y" (text-bytes "y"))
          (fs/mkdirs! (fs/join dst "extra-empty"))
          (symlink! (fs/join src "edit.txt") (fs/join dst "extra-link"))
          (let [r (copy)]
            (is (= 0 (:exit r)) (pr-str r))
            (is (same-tree? src dst) (str "dst repaired: " (pr-str (listing dst)) " " (pr-str r)))
            (is (= past (mtime dst "dir/keep.txt")) "untouched file was not rewritten"))
          (let [r (copy)]
            (is (= {:exit 0 :out "written 0, skipped 3, deleted 0"} r)
                "next unchanged rerun writes nothing")))))))

(defn dsync-cli-copy-keeps-replaced-file
  "If src removes a file that was replaced by hand in dst, the replacement
   is kept and reported, on this run and on later runs."
  [env]
  (with-memory env :file
    (fn [_kind src dst _open]
      (let [mem (str src "-store")
            copy (fn [] (cli/run ["copy" src dst "--store" mem]))
            x (reduce fs/join dst ["dir" "x"])]
        (put! src "dir/x" (text-bytes "original"))
        (put! src "dir/plain" (text-bytes "plain"))
        (put! src "swap/a" (text-bytes "a"))
        (put! src "keep" (text-bytes "keep"))
        (is (= 0 (:exit (copy))) "first copy")
        (put! dst "dir/x" (text-bytes "mine"))
        (put! dst "swap/a" (text-bytes "also mine"))
        (fs/delete-file! (reduce fs/join src ["dir" "x"]))
        (fs/delete-file! (reduce fs/join src ["dir" "plain"]))
        (fs/delete-tree! (fs/join src "swap"))
        (put! src "swap" (text-bytes "now a file"))
        (dotimes [i 2]
          (let [r (copy)]
            (is (= 0 (:exit r)) (pr-str r))
            (is (= (byte-vec (text-bytes "mine")) (slurp-vec dst "dir/x"))
                (str "replacement kept, run " i))
            (is (= (byte-vec (text-bytes "also mine")) (slurp-vec dst "swap/a"))
                (str "changed directory kept when src became a file, run " i))
            (is (nil? (fs/kind (reduce fs/join dst ["dir" "plain"])))
                "unchanged file removed from src is deleted")
            (is (clojure.string/includes? (str (:out r)) "conflicts 2") (pr-str r))
            (is (clojure.string/includes? (str (:err r)) "warning: kept") (pr-str r))))
        ;; resolving the conflicts by hand lets the next run finish the mirror
        (fs/delete-file! x)
        (fs/delete-tree! (fs/join dst "swap"))
        (let [r (copy)]
          (is (= 0 (:exit r)) (pr-str r))
          (is (nil? (:err r)) (pr-str r))
          (is (same-tree? src dst) "dst matches src after conflicts are resolved"))))))

(defn dsync-cli-copy-refuses-overlapping-paths
  "Overlap checks follow symbolic links, and the store must not be in dst."
  [env]
  (with-memory env :file
    (fn [_kind src dst _open]
      (let [base (clojure.string/replace src #"/src$" "")
            mem (fs/join base "store")
            alias (fs/join base "alias")
            parent-alias (fs/join base "parent-alias")
            dangling (fs/join base "dangling")]
        (put! src "sub/a.txt" (text-bytes "a"))
        (fs/mkdirs! dst)
        (symlink! src alias)
        (symlink! base parent-alias)
        (symlink! (fs/join src "not-yet") dangling)
        (doseq [[args expected]
                [[["copy" src (str alias "/sub/out") "--store" mem]
                  "dst must not be src or inside src"]
                 [["copy" src (str alias "/new/deeper/out") "--store" mem]
                  "dst must not be src or inside src"]
                 [["copy" src alias "--store" mem]
                  "dst must not be src or inside src"]
                 [["copy" (fs/join src "sub") (str parent-alias "/src") "--store" mem]
                  "src must not be inside dst"]
                 [["copy" src dst "--store" (str alias "/store")]
                  "the store must not be src or inside src"]
                 [["copy" src dst "--store" dangling]
                  "the store must not be src or inside src"]
                 [["copy" src (str alias "/sub/../out") "--store" mem]
                  "dst must not be src or inside src"]
                 [["copy" src dst "--store" (fs/join dst "store")]
                  "the store must not be dst or inside dst"]
                 [["copy" src dst "--store" dst]
                  "the store must not be dst or inside dst"]
                 [["copy" src dst "--store" (str parent-alias "/dst/store")]
                  "the store must not be dst or inside dst"]]]
          (let [r (cli/run args)]
            (is (= {:exit 1 :err (str "dsync: " expected)} r) (pr-str args))))
        (is (= ["sub/" "sub/a.txt"] (listing src)) "src untouched")
        (is (= [] (listing dst)) "dst untouched")
        (is (nil? (fs/kind mem)) "no store created")
        ;; a destination reached through a symlink to an unrelated directory is fine
        (let [r (cli/run ["copy" src (str parent-alias "/dst/new/out") "--store" mem])]
          (is (= 0 (:exit r)) (pr-str r))
          (is (same-tree? src (reduce fs/join dst ["new" "out"]))))
        (let [key (fs/join mem "dsync-owner-key.edn")]
          (is #?(:clj (= "rw-------"
                         (java.nio.file.attribute.PosixFilePermissions/toString
                          (java.nio.file.Files/getPosixFilePermissions
                           (.toPath (java.io.File. ^String key))
                           (make-array java.nio.file.LinkOption 0))))
                 :cljs (= 384 (bit-and 511 (.-mode (.statSync (js/require "fs") key)))))
              "owner key is 0600")
          (fs/write-file! key (text-bytes "garbage"))
          (is (= {:exit 1 :err (str "dsync: bad owner key file " key)}
                 (cli/run ["copy" src (str parent-alias "/dst/new/out") "--store" mem]))
              "error message has a single dsync: prefix"))))))

(defn dsync-cli-copy-refuses-unrecorded-dst
  "A non-empty dst that this store has no record of is refused before
   anything changes. --force makes it match src exactly."
  [env]
  (with-memory env :file
    (fn [_kind src dst _open]
      (let [base (clojure.string/replace src #"/src$" "")
            mem (fs/join base "store")
            other (fs/join base "other-store")
            empty (fs/join base "empty-dst")
            outside (fs/join base "outside")
            refused? (fn [r target]
                       (and (= 1 (:exit r))
                            (clojure.string/includes? (str (:err r)) target)
                            (clojure.string/includes? (str (:err r)) "--force")))]
        (put! src "a.txt" (text-bytes "src"))
        (put! src "x.txt" (text-bytes "original"))
        (fs/mkdirs! dst)
        (put! dst "a.txt" (text-bytes "preexisting"))
        (put! dst "extra/b.txt" (text-bytes "extra"))
        (fs/mkdirs! outside)
        (put! outside "o.txt" (text-bytes "outside"))
        (symlink! outside (fs/join dst "link"))
        (symlink! (fs/join base "missing") (fs/join dst "dangling"))
        (let [before (listing dst)
              r (cli/run ["copy" src dst "--store" mem])]
          (is (refused? r dst) (pr-str r))
          (is (= before (listing dst)) "refused copy leaves dst listing untouched")
          (is (= (byte-vec (text-bytes "preexisting")) (slurp-vec dst "a.txt")))
          (is (nil? (fs/kind mem)) "refused copy does not create the store"))
        (let [r (cli/run ["copy" src dst "--store" mem "--force"])]
          (is (= 0 (:exit r)) (pr-str r))
          (is (same-tree? src dst) (str "--force: " (pr-str r) " " (pr-str (listing dst))))
          (is (= (byte-vec (text-bytes "outside")) (slurp-vec outside "o.txt"))
              "link target untouched"))
        ;; empty existing dst is fine
        (fs/mkdirs! empty)
        (is (= 0 (:exit (cli/run ["copy" src empty "--store" mem]))) "empty dst")
        ;; keep a conflict, then switch stores
        (put! dst "x.txt" (text-bytes "mine"))
        (fs/delete-file! (fs/join src "x.txt"))
        (let [r (cli/run ["copy" src dst "--store" mem])]
          (is (clojure.string/includes? (str (:out r)) "conflicts 1") (pr-str r)))
        (is (= 0 (:exit (cli/run ["copy" src (fs/join base "other-dst") "--store" other]))))
        (dotimes [_ 2]
          (let [r (cli/run ["copy" src dst "--store" other])]
            (is (refused? r dst) (pr-str r))
            (is (= (byte-vec (text-bytes "mine")) (slurp-vec dst "x.txt"))
                "store switch keeps the conflict file")))
        ;; the first store still knows the conflict
        (let [r (cli/run ["copy" src dst "--store" mem])]
          (is (clojure.string/includes? (str (:out r)) "conflicts 1") (pr-str r))
          (is (= (byte-vec (text-bytes "mine")) (slurp-vec dst "x.txt"))))
        ;; a record whose root is missing from the store counts as no record
        (fs/write-file! (fs/join other "dsync-exports.edn")
                        (text-bytes (pr-str {dst (apply str (repeat 64 "0"))})))
        (let [r (cli/run ["copy" src dst "--store" other])]
          (is (refused? r dst) (pr-str r))
          (is (= (byte-vec (text-bytes "mine")) (slurp-vec dst "x.txt"))))
        (let [r (cli/run ["copy" "--force" src dst (str "--store=" other)])]
          (is (= 0 (:exit r)) (pr-str r))
          (is (same-tree? src dst) (pr-str r)))))))

(defn dsync-cli-copy-recreated-path-keeps-conflict
  "A kept conflict stays, and is still reported, when src recreates the
   same path as a file or as a directory."
  [env]
  (with-memory env :file
    (fn [_kind src dst _open]
      (let [mem (str src "-store")
            copy (fn [] (cli/run ["copy" src dst "--store" mem]))]
        (put! src "file" (text-bytes "original"))
        (put! src "dir/a" (text-bytes "original dir"))
        (put! src "keep" (text-bytes "keep"))
        (is (= 0 (:exit (copy))) "first copy")
        (put! dst "file" (text-bytes "mine"))
        (put! dst "dir/a" (text-bytes "my dir"))
        (fs/delete-file! (fs/join src "file"))
        (fs/delete-tree! (fs/join src "dir"))
        (let [r (copy)]
          (is (clojure.string/includes? (str (:out r)) "conflicts 2") (pr-str r)))
        (put! src "file" (text-bytes "recreated"))
        (put! src "dir/b" (text-bytes "recreated dir"))
        (dotimes [i 2]
          (let [r (copy)]
            (is (= 0 (:exit r)) (pr-str r))
            (is (= (byte-vec (text-bytes "mine")) (slurp-vec dst "file")) (str "file run " i))
            (is (= ["a"] (fs/list-dir (fs/join dst "dir"))) (str "dir run " i))
            (is (= (byte-vec (text-bytes "my dir")) (slurp-vec dst "dir/a")) (str "dir run " i))
            (is (clojure.string/includes? (str (:out r)) "conflicts 2") (pr-str r))
            (is (clojure.string/includes? (str (:err r)) "warning: kept") (pr-str r))))
        (let [r (cli/run ["copy" src dst "--store" mem "--force"])]
          (is (= 0 (:exit r)) (pr-str r))
          (is (nil? (:err r)) (pr-str r))
          (is (same-tree? src dst) "--force resolves conflicts"))))))

(defn dsync-cli-copy-removes-dangling-symlinks
  "Dangling symbolic links in dst are removed like other extra links."
  [env]
  (with-memory env :file
    (fn [_kind src dst _open]
      (let [mem (str src "-store")
            missing (str src "-missing")
            copy (fn [] (cli/run ["copy" src dst "--store" mem]))
            link-exists?
            (fn [p]
              #?(:clj (java.nio.file.Files/isSymbolicLink (.toPath (java.io.File. ^String p)))
                 :cljs (try (.isSymbolicLink (.lstatSync (js/require "fs") p))
                            (catch :default _ false))))]
        (put! src "a" (text-bytes "a"))
        (put! src "dir/b" (text-bytes "b"))
        (put! src "gone/c" (text-bytes "c"))
        (is (= 0 (:exit (copy))) "first copy")
        (symlink! missing (fs/join dst "extra"))
        (fs/delete-file! (fs/join dst "a"))
        (symlink! missing (fs/join dst "a"))
        (let [r (copy)]
          (is (= 0 (:exit r)) (pr-str r))
          (is (not (link-exists? (fs/join dst "extra"))) (pr-str r))
          (is (not (link-exists? (fs/join dst "a"))) (pr-str r))
          (is (same-tree? src dst) (pr-str (listing dst))))
        ;; removing a whole tree removes dangling links inside it
        (symlink! missing (reduce fs/join dst ["gone" "dangling"]))
        (fs/delete-tree! (fs/join dst "gone"))
        (is (empty? (filter #{"gone/"} (listing dst))) "delete-tree! removes dangling links")))))

(def checks
  (merge
   (into {}
        (for [[nm f] [["round-trip" dsync-round-trip]
                      ["second-sync-touches-only-changes" dsync-second-sync-touches-only-changes]
                      ["file-dir-swaps-and-stale-seq" dsync-file-dir-swaps-and-stale-seq]]
              kind [:file :lmdb]]
          [(str "dsync-" (clojure.core/name kind) "-" nm) (fn [env] (f env kind))]))
   {"dsync-export-rejects-unsafe-names" dsync-export-rejects-unsafe-names
    "dsync-zero-filled-file-round-trip" dsync-zero-filled-file-round-trip
    "dsync-cli-copy" dsync-cli-copy
     "dsync-cli-copy-repairs-dst-drift" dsync-cli-copy-repairs-dst-drift
     "dsync-cli-copy-keeps-replaced-file" dsync-cli-copy-keeps-replaced-file
     "dsync-cli-copy-refuses-overlapping-paths" dsync-cli-copy-refuses-overlapping-paths
     "dsync-cli-copy-refuses-unrecorded-dst" dsync-cli-copy-refuses-unrecorded-dst
     "dsync-cli-copy-recreated-path-keeps-conflict" dsync-cli-copy-recreated-path-keeps-conflict
     "dsync-cli-copy-removes-dangling-symlinks" dsync-cli-copy-removes-dangling-symlinks}
   (into {}
         (for [kind [:file :lmdb]]
           [(str "dsync-" (clojure.core/name kind) "-published-tree-survives-root-write")
            (fn [env] (dsync-published-tree-survives-root-write env kind))]))))
