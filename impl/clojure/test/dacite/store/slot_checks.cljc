(ns dacite.store.slot-checks
  "Reserved root slot checks (docs/design/roots.md, \"The reserved slot\")
   that run on the JVM and on nbb.

   The JVM runs them from `dacite.store.slot-test`, one deftest each. nbb
   runs them from `dacite.store.store-units-cljs-test`
   (`npm run store-units:test`). Checks whose name contains \"lmdb\" are
   skipped on nbb when the LMDB addon does not load.

   `is` is `dacite.store.check`."
  (:require             [dacite.rooted.gc :as gc]
            [dacite.store :as store]
            [dacite.store.check :refer [is]]
            [dacite.store.chunk :as chunk]
            [dacite.store.lru :as lru]
            [dacite.store.slot :as slot]
            [dacite.store.slot-value :refer [slot-value=]]
            [dacite.value :as v]))

(defn- content
  "A small map value and its hash, stored in `st`."
  [st]
  (let [m (v/map st "a" 1 "b" 2)]
    [(v/hash m) m]))

(defn- exercise-slot
  "Read, compare-and-set and mismatch on one store."
  [st]
  (is (nil? (slot/get-slot st)))
  (is (true? (slot/cas-slot! st nil {"root" "one"})))
  (is (= {"root" "one"} (slot/get-slot st)))
  (is (false? (slot/cas-slot! st nil {"root" "two"})))
  (is (= {"root" "one"} (slot/get-slot st)))
  (is (true? (slot/cas-slot! st {"root" "one"} {"root" "two"})))
  (is (= {"root" "two"} (slot/get-slot st)))
  ;; nil clears the slot.
  (is (true? (slot/cas-slot! st {"root" "two"} nil)))
  (is (nil? (slot/get-slot st))))

(defn- exercise-hidden
  "s-reset leaves the slot alone. Content at the zero hash is ordinary."
  [st]
  (is (true? (slot/cas-slot! st nil {"root" "keep"})))
  (let [z (store/hex->hash (apply str (repeat 64 "0")))]
    ;; The zero hash is not the slot: it stores and reads as content.
    (store/await (store/s-put st z ["i64" 1]))
    (is (= ["i64" 1] (store/await (store/s-get st z))))
    (is (= {"root" "keep"} (slot/get-slot st))))
  (let [[h _] (content st)]
    (store/await (store/s-put st h ["map" {}]))
    (store/await (store/s-reset st))
    (is (= {"root" "keep"} (slot/get-slot st)))
    (is (nil? (store/await (store/s-get st h))))))

(defn- exercise-sweep
  "A sweep with an empty live set keeps the slot."
  [st]
  (is (true? (slot/cas-slot! st (slot/get-slot st) {"root" "swept"})))
  (let [[h _] (content st)]
    (store/await (store/s-put st h ["map" {}]))
    (store/await (store/sweep-unmarked st #{}))
    (is (nil? (store/await (store/s-get st h))))
    (is (= {"root" "swept"} (slot/get-slot st)))))

(defn mem-slot-cas
  [_]
  (exercise-slot (store/mem-store)))

(defn mem-slot-hidden-from-store-ops
  [_]
  (exercise-hidden (store/mem-store)))

(defn mem-slot-survives-sweep
  [_]
  (exercise-sweep (store/mem-store)))

(defn mem-slot-survives-gc
  [_]
  (let [st (store/mem-store)
        [h _] (content st)]
    (is (true? (slot/cas-slot! st nil {"root" "keep"})))
    (store/await (store/s-put st h ["map" {}]))
    ;; nil root: nothing is live.
    (gc/collect-garbage! st nil)
    (is (nil? (store/await (store/s-get st h))))
    (is (= {"root" "keep"} (slot/get-slot st)))))

(defn slot-watches-fire-on-change
  [_]
  (let [st (store/mem-store)
        seen (atom [])]
    (slot/add-slot-watch st :w (fn [_k _st old new] (swap! seen conj [old new])))
    (is (true? (slot/cas-slot! st nil 1)))
    (is (false? (slot/cas-slot! st nil 2)))
    (is (true? (slot/cas-slot! st 1 1)))
    (is (= [[nil 1]] @seen))
    (is (true? (slot/cas-slot! st 1 2)))
    (is (= [[nil 1] [1 2]] @seen))
    (slot/remove-slot-watch st :w)
    (is (true? (slot/cas-slot! st 2 3)))
    (is (= 2 (count @seen)))))

(defn lru-slot-never-evicted
  [_]
  (let [st (lru/lru-store 2)]
    (is (true? (slot/cas-slot! st nil {"root" "keep"})))
    (doseq [i (range 6)]
      (store/await (store/s-put st [i 0 0 0] ["i64" i])))
    (is (= {"root" "keep"} (slot/get-slot st)))
    (store/await (store/s-reset st))
    (is (= {"root" "keep"} (slot/get-slot st)))))

(defn file-slot-cas-and-reopen
  [env]
  (let [dir ((:tmp-dir env) "dacite-slot-file-")]
    (try
      (let [rs (store/file dir)]
        (exercise-slot rs)
        (exercise-hidden rs)
        (is (true? (slot/cas-slot! rs {"root" "keep"} {"root" "persisted"}))))
      (let [rs (store/file dir)]
        (is (= {"root" "persisted"} (slot/get-slot rs)))
        (exercise-sweep (:content rs)))
      (finally
        ((:rm-rf env) dir)))))

(defn file-slot-lives-in-root-edn
  [env]
  (let [dir ((:tmp-dir env) "dacite-slot-root-edn-")]
    (try
      (let [rs (store/file dir)
            slot-path ((:join env) dir "ROOT.edn")]
        (is (true? (slot/cas-slot! rs nil {"root" "here"})))
        (is ((:exists? env) slot-path))
        ;; The rooted store's own root cell is `{dir}/ROOT`, a different file.
        (is (not= slot-path ((:join env) dir "ROOT")))
        ;; Sweeps and resets leave ROOT.edn in place.
        (exercise-sweep (:content rs))
        (store/await (store/s-reset (:content rs)))
        (is ((:exists? env) slot-path))
        (is (= {"root" "swept"} (slot/get-slot rs))))
      (finally
        ((:rm-rf env) dir)))))

(defn- close-lmdb [env rs]
  ((:lmdb-close env) (chunk/inner (:content rs))))

(defn lmdb-slot-cas-and-reopen
  [env]
  (let [dir ((:tmp-dir env) "dacite-slot-lmdb-")]
    (try
      (let [rs (store/lmdb dir)]
        (try
          (exercise-slot rs)
          (exercise-hidden rs)
          (is (true? (slot/cas-slot! rs {"root" "keep"} {"root" "persisted"})))
          (finally (close-lmdb env rs))))
      (let [rs (store/lmdb dir)]
        (try
          (is (= {"root" "persisted"} (slot/get-slot rs)))
          (exercise-sweep (:content rs))
          (finally (close-lmdb env rs))))
      (finally
        ((:rm-rf env) dir)))))

(defn chunked-slot-survives-retain-inner
  [env]
  (let [dir ((:tmp-dir env) "dacite-slot-retain-")]
    (try
      (let [rs (store/file dir)
            content (:content rs)
            inner (chunk/inner content)]
        (is (true? (slot/cas-slot! rs nil {"root" "keep"})))
        (chunk/retain-inner! content [])
        (is (= {"root" "keep"} (slot/get-slot inner)))
        (is (= {"root" "keep"} (slot/get-slot rs))))
      (finally
        ((:rm-rf env) dir)))))

(defn- watch-table-count []
  (count @@#'slot/watch-tables))

(defn cas-slot-alone-does-not-keep-watch-tables
  [_]
  (let [before (watch-table-count)]
    (dotimes [_ 5]
      (let [st (store/mem-store)]
        (is (true? (slot/cas-slot! st nil 1)))
        (is (false? (slot/cas-slot! st nil 2)))
        (is (true? (slot/cas-slot! st 1 nil)))
        (slot/remove-slot-watch st :none)))
    (is (= before (watch-table-count)))))

(defn add-then-remove-watch-restores-watch-tables
  [_]
  (let [before (watch-table-count)
        st (store/mem-store)
        other (store/mem-store)
        seen (atom [])]
    (slot/add-slot-watch st :a (fn [_ _ o n] (swap! seen conj [o n])))
    (slot/add-slot-watch st :b (fn [_ _ _ _]))
    (slot/add-slot-watch other :a (fn [_ _ _ _]))
    (is (= (+ before 2) (watch-table-count)))
    (is (true? (slot/cas-slot! st nil 1)))
    (is (= [[nil 1]] @seen))
    ;; One watch left: the table stays.
    (slot/remove-slot-watch st :b)
    (is (= (+ before 2) (watch-table-count)))
    (slot/remove-slot-watch st :a)
    (is (= (inc before) (watch-table-count)))
    ;; Removed watch no longer fires; CAS does not recreate a table.
    (is (true? (slot/cas-slot! st 1 2)))
    (is (= [[nil 1]] @seen))
    (is (= (inc before) (watch-table-count)))
    (slot/remove-slot-watch other :a)
    (is (= before (watch-table-count)))))

(defn rooted-and-lens-share-the-slot
  [_]
  (let [rs (store/mem)]
    (is (true? (slot/cas-slot! rs nil 7)))
    (is (= 7 (slot/get-slot (store/lens rs ["a"]))))
    (is (= 7 (slot/get-slot (:content rs))))))

(defn- bytes-of [xs]
  #?(:clj (byte-array (map unchecked-byte xs))
     :cljs (js/Buffer.from (clj->js xs))))

(defn- exercise-bytes-cas
  "CAS a value that holds host bytes, using the value read back as
   `expected`. Slot CAS compares by value, so this succeeds."
  [st]
  (let [v1 {"k" (bytes-of [1 2 3]) :v [(bytes-of [4])]}
        v2 {"k" (bytes-of [1 2 3]) :v [(bytes-of [5])]}
        wrong {"k" (bytes-of [9 2 3]) :v [(bytes-of [4])]}]
    (is (true? (slot/cas-slot! st nil v1)))
    (is (false? (slot/cas-slot! st wrong :no)))
    (is (false? (slot/cas-slot! st (bytes-of [1 2 3]) :no)))
    (is (true? (slot/cas-slot! st (slot/get-slot st) v2)))
    (is (true? (slot/cas-slot! st {"k" (bytes-of [1 2 3]) :v [(bytes-of [5])]} :done)))
    (is (= :done (slot/get-slot st)))))

(defn mem-slot-bytes-cas-by-value
  [_]
  (exercise-bytes-cas (store/mem-store)))

(defn file-slot-bytes-cas-by-value
  [env]
  (let [dir ((:tmp-dir env) "dacite-slot-bytes-file-")]
    (try
      (exercise-bytes-cas (store/file dir))
      (finally
        ((:rm-rf env) dir)))))

(defn lmdb-slot-bytes-cas-by-value
  [env]
  (let [dir ((:tmp-dir env) "dacite-slot-bytes-lmdb-")
        rs (store/lmdb dir)]
    (try
      (exercise-bytes-cas rs)
      (finally
        (close-lmdb env rs)
        ((:rm-rf env) dir)))))

(defn- plain-bytes
  "Host bytes that are not a Buffer on nbb (a plain Uint8Array, as in a
   browser build)."
  [xs]
  #?(:clj (bytes-of xs)
     :cljs (js/Uint8Array.from (clj->js xs))))

(defn slot-value-sets-match-one-to-one
  [_]
  ;; Two equal elements of one set cannot both match one element of the other.
  (let [one-a (bytes-of [1]) one-b (bytes-of [1]) one-c (bytes-of [1])
        two-a (bytes-of [2]) two-b (bytes-of [2])]
    (is (false? (slot-value= (hash-set one-a one-b) (hash-set one-c two-a))))
    (is (false? (slot-value= (hash-set one-c two-a) (hash-set one-a one-b))))
    (is (true? (slot-value= (hash-set one-a one-b two-a)
                            (hash-set two-b one-c (bytes-of [1]))))))
  ;; A plain Uint8Array compares by content, like a Buffer.
  (is (true? (slot-value= {"k" (plain-bytes [7 8])} {"k" (bytes-of [7 8])})))
  (is (false? (slot-value= {"k" (plain-bytes [7 8])} {"k" (bytes-of [7 9])}))))

(def checks
  {"mem-slot-cas" mem-slot-cas
   "mem-slot-hidden-from-store-ops" mem-slot-hidden-from-store-ops
   "mem-slot-survives-sweep" mem-slot-survives-sweep
   "mem-slot-survives-gc" mem-slot-survives-gc
   "slot-watches-fire-on-change" slot-watches-fire-on-change
   "lru-slot-never-evicted" lru-slot-never-evicted
   "file-slot-cas-and-reopen" file-slot-cas-and-reopen
   "lmdb-slot-cas-and-reopen" lmdb-slot-cas-and-reopen
   "chunked-slot-survives-retain-inner" chunked-slot-survives-retain-inner
   "cas-slot-alone-does-not-keep-watch-tables" cas-slot-alone-does-not-keep-watch-tables
   "add-then-remove-watch-restores-watch-tables" add-then-remove-watch-restores-watch-tables
   "file-slot-lives-in-root-edn" file-slot-lives-in-root-edn
   "rooted-and-lens-share-the-slot" rooted-and-lens-share-the-slot
   "mem-slot-bytes-cas-by-value" mem-slot-bytes-cas-by-value
   "file-slot-bytes-cas-by-value" file-slot-bytes-cas-by-value
   "lmdb-slot-bytes-cas-by-value" lmdb-slot-bytes-cas-by-value
   "slot-value-sets-match-one-to-one" slot-value-sets-match-one-to-one})
