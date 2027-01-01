(ns dacite.examples.dsync.fs
  "Host filesystem access for dsync: nbb (Node `fs`) and the JVM.

   Paths are strings. Byte contents are host bytes (`byte[]` on the JVM,
   `Buffer` on nbb). Directory listings are sorted vectors of names and do
   not include `.` and `..`.

   Only regular files and directories are imported. A symbolic link is
   reported as `:other` and skipped, so a link is never followed."
  #?(:clj (:import [java.io File]
                   [java.nio.file Files LinkOption Path]
                   [java.nio.file.attribute BasicFileAttributes])))

#?(:cljs (def ^:private fs (js/require "fs")))
#?(:cljs (def ^:private path (js/require "path")))

(defn join
  "Path `dir` with child `name`."
  [dir name]
  #?(:clj (str (File. ^String dir ^String name))
     :cljs (.join path dir name)))

(defn kind
  "`:dir`, `:file`, `:other`, or nil if `p` does not exist. Does not
   follow symbolic links."
  [p]
  #?(:clj
     (let [^Path np (.toPath (File. ^String p))]
       (when (Files/exists np (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
         (let [a (Files/readAttributes np BasicFileAttributes
                                       (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))]
           (cond (.isDirectory a) :dir
                 (.isRegularFile a) :file
                 :else :other))))
     :cljs
     (let [s (try (.lstatSync fs p) (catch :default _ nil))]
       (when s
         (cond (.isDirectory s) :dir
               (.isFile s) :file
               :else :other)))))

(defn file-size
  "Size in bytes of file `p`."
  [p]
  #?(:clj (Files/size (.toPath (File. ^String p)))
     :cljs (.-size (.lstatSync fs p))))

(defn bytes=
  "True if host byte arrays `a` and `b` hold the same bytes."
  [a b]
  #?(:clj (java.util.Arrays/equals ^bytes a ^bytes b)
     :cljs
     (and (= (.-length a) (.-length b))
          (let [Buf (.-Buffer (js/require "buffer"))
                wrap (fn [x] (.from Buf (.-buffer x) (.-byteOffset x) (.-length x)))]
            (.equals (wrap a) (wrap b))))))

(defn list-dir
  "Sorted names in directory `p`."
  [p]
  #?(:clj (vec (sort (map #(.getName ^File %) (.listFiles (File. ^String p)))))
     :cljs (vec (sort (js->clj (.readdirSync fs p))))))

(defn read-bytes
  "Contents of file `p` as host bytes."
  [p]
  #?(:clj (Files/readAllBytes (.toPath (File. ^String p)))
     :cljs (.readFileSync fs p)))

(defn mkdirs!
  "Create directory `p` and any missing parents."
  [p]
  #?(:clj (.mkdirs (File. ^String p))
     :cljs (.mkdirSync fs p #js {:recursive true}))
  nil)

(def ^:private tmp-counter (atom 0))

(defn write-file!
  "Write host bytes `bs` to `p` as a temp file in the same directory,
   then rename it over `p`."
  [p bs]
  (let [n (swap! tmp-counter inc)
        tmp (str p ".dsync-tmp-" n)]
    #?(:clj
       (do (Files/write (.toPath (File. ^String tmp)) ^bytes bs
                        (make-array java.nio.file.OpenOption 0))
           (Files/move (.toPath (File. ^String tmp)) (.toPath (File. ^String p))
                       (into-array java.nio.file.CopyOption
                                   [java.nio.file.StandardCopyOption/REPLACE_EXISTING
                                    java.nio.file.StandardCopyOption/ATOMIC_MOVE])))
       :cljs
       (do (.writeFileSync fs tmp bs)
           (.renameSync fs tmp p))))
  nil)

(defn delete-file!
  "Delete file `p` if it exists."
  [p]
  #?(:clj (Files/deleteIfExists (.toPath (File. ^String p)))
     :cljs (when (kind p) (.unlinkSync fs p)))
  nil)

(defn delete-tree!
  "Delete `p` and, if it is a directory, everything under it."
  [p]
  #?(:clj
     (let [f (File. ^String p)]
       (when (Files/exists (.toPath f) (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
         (when (and (.isDirectory f) (not (Files/isSymbolicLink (.toPath f))))
           (doseq [^File c (.listFiles f)] (delete-tree! (.getPath c))))
         (.delete f)))
     :cljs
     (.rmSync fs p #js {:recursive true :force true}))
  nil)

(defn remove-empty-dir!
  "Remove directory `p` if it is empty. Returns true if removed."
  [p]
  #?(:clj (.delete (File. ^String p))
     :cljs (try (.rmdirSync fs p) true (catch :default _ false))))
