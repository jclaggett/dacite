(ns dacite.examples.dsync.checks
  "dsync slice 1 checks (examples/dsync/README.md) that run on the JVM and nbb.

   The JVM runs them from `dacite.examples.dsync.local-test`, one deftest each. nbb
   runs them from `dacite.examples.dsync.cljs-test`
   (`npm run dsync:test`). Checks whose name contains \"lmdb\" are
   skipped on nbb when the LMDB addon does not load.

   `is` is `dacite.store.check`."
  (:require [dacite.crypto.ed25519 :as ed]
            [dacite.examples.dsync :as d]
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

(def checks
  (merge
   (into {}
        (for [[nm f] [["round-trip" dsync-round-trip]
                      ["second-sync-touches-only-changes" dsync-second-sync-touches-only-changes]
                      ["file-dir-swaps-and-stale-seq" dsync-file-dir-swaps-and-stale-seq]]
              kind [:file :lmdb]]
          [(str "dsync-" (clojure.core/name kind) "-" nm) (fn [env] (f env kind))]))
   {"dsync-export-rejects-unsafe-names" dsync-export-rejects-unsafe-names
    "dsync-zero-filled-file-round-trip" dsync-zero-filled-file-round-trip}
   (into {}
         (for [kind [:file :lmdb]]
           [(str "dsync-" (clojure.core/name kind) "-published-tree-survives-root-write")
            (fn [env] (dsync-published-tree-survives-root-write env kind))]))))
