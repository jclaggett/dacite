(ns dacite.store.slot-checks
  "Reserved root slot checks (docs/design/roots.md, \"The reserved slot\")
   that run on the JVM and on nbb.

   The JVM runs them from `dacite.store.slot-test`, one deftest each. nbb
   runs them from `dacite.store.store-units-cljs-test`
   (`npm run store-units:test`). Checks whose name contains \"lmdb\" are
   skipped on nbb when the LMDB addon does not load.

   `is` is `dacite.store.check`."
  (:require [dacite.peer.frame :as frame]
            [dacite.peer.harness :as harness]
            [dacite.peer.msg :as msg]
            [dacite.peer.responder :as responder]
            [dacite.peer.verify :as verify]
            [dacite.reveal :as reveal]
            [dacite.rooted.gc :as gc]
            [dacite.store :as store]
            [dacite.store.check :refer [is]]
            [dacite.store.chunk :as chunk]
            [dacite.store.lru :as lru]
            [dacite.store.slot :as slot]
            [dacite.value :as v]))

(defn- thrown-reason [f]
  (try (f) nil (catch #?(:clj Throwable :cljs :default) e (:reason (ex-data e)))))

(defn- reveal-items
  "The wire-v1 items of a full reveal of `h` in `st`."
  [st h]
  (mapv (fn [x] {:enc :node :hash x :entry (store/await (store/s-get st x))})
        (reveal/page-order st h)))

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
  "Ordinary store access never sees or removes the slot."
  [st]
  (is (true? (slot/cas-slot! st nil {"root" "keep"})))
  (let [z slot/zero-key]
    (is (nil? (store/await (store/s-get st z))))
    (is (false? (store/await (store/s-has? st z))))
    (is (= :reserved-slot (thrown-reason #(store/await (store/s-put st z ["i64" 1])))))
    (store/await (store/s-delete st z))
    (is (= {"root" "keep"} (slot/get-slot st)))
    (let [[h _] (content st)]
      (store/await (store/s-put st h ["map" {}]))
      (store/await (store/s-reset st))
      (is (= {"root" "keep"} (slot/get-slot st)))
      (is (nil? (store/await (store/s-get st h)))))))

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
      (store/await (store/s-put st [i 0 0 1] ["i64" i])))
    (is (= {"root" "keep"} (slot/get-slot st)))
    (is (nil? (store/await (store/s-get st slot/zero-key))))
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

(defn- ask-responder
  "Frame kinds a fresh responder over `st` writes in answer to a `get` of `h`."
  [st h]
  (let [sent (atom [])
        clock (atom 0)
        r (harness/responder {:store st :now (fn [] @clock)
                              :hello responder/default-hello
                              :send! (fn [_p bs] (swap! sent conj bs))
                              :close! (fn [_p])
                              :buffered (fn [_ _] 0)})]
    (responder/open-session! r "p")
    (harness/responder-on-frame! r "p" (msg/encode-message {:type :hello :stream 0
                                                            :value responder/default-hello}))
    (reset! sent [])
    (harness/responder-on-frame!
     r "p" (msg/encode-message {:type :get :stream 1
                                :value {"hash" (msg/hash-ref (store/hash->hex h))
                                        "policy" "default" "recv-max" 65536}}))
    ;; Answers are paced by the peer's rate; let the clock run on.
    (swap! clock + 10000)
    (responder/tick! r)
    (mapv #(:type (frame/decode-frame %)) @sent)))

(defn peer-never-serves-the-slot
  [_]
  (let [st (store/mem-store)
        [h _] (content st)]
    (is (true? (slot/cas-slot! st nil {"root" "secret"})))
    ;; A stored value is served; the slot is answered as an unknown hash.
    (let [served (ask-responder st h)]
      (is (some #{:item-stream} served))
      (is (not (some #{:error} served))))
    (is (= [:error] (ask-responder st slot/zero-key)))))

(defn receiver-refuses-the-zero-key-item
  [_]
  (let [st (store/mem-store)
        [h _] (content st)
        item (first (reveal-items st h))
        why (fn [it] (try (verify/verify-item! st it) nil
                          (catch #?(:clj Throwable :cljs :default) e (:reason (ex-data e)))))]
    (is (nil? (why item)))
    (is (= :bad-hash (why (assoc item :hash slot/zero-key))))))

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
   "peer-never-serves-the-slot" peer-never-serves-the-slot
   "receiver-refuses-the-zero-key-item" receiver-refuses-the-zero-key-item
   "cas-slot-alone-does-not-keep-watch-tables" cas-slot-alone-does-not-keep-watch-tables
   "add-then-remove-watch-restores-watch-tables" add-then-remove-watch-restores-watch-tables
   "rooted-and-lens-share-the-slot" rooted-and-lens-share-the-slot})
