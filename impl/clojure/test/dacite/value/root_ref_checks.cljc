(ns dacite.value.root-ref-checks
  "Root ref checks (a value-level handle over a rooted store) that run on
   the JVM and on nbb.

   These were the bodies of `dacite.value.root-ref-test`. The JVM runs them
   from that namespace, one deftest each under its old name. nbb runs them
   from `dacite.rooted-cljs-test` (`npm run rooted:test`).

   `root-ref-reset-swap-deref` also checks the JVM atom ops on a root ref:
   `@r`, `swap!`, and `reset!`. A root ref is not an atom on nbb, by design
   (see `dacite.value.root-ref`), so there those steps are `v/deref`,
   `v/swap!`, and `root-ref/ref-reset!`.

   `is` is `dacite.store.check`."
  (:require [dacite.host :as host]
            [dacite.rooted :as rooted]
            [dacite.store :as store]
            [dacite.store.check :refer [is]]
            [dacite.value :as v]
            #?(:cljs [dacite.value.root-ref :as root-ref])))

;; The JVM atom ops, or the function API on nbb.
(defn- deref* [r] #?(:clj @r :cljs (v/deref r)))
(defn- swap* [r f & args]
  #?(:clj (apply swap! r f args) :cljs (apply v/swap! r f args)))
(defn- reset* [r x] #?(:clj (reset! r x) :cljs (root-ref/ref-reset! r x)))

(defn via-uses-peer-store
  [_]
  (let [st (store/mem-store)
        peer (v/i64 st 1)
        vec (v/vector peer 10 20)
        nested (v/map vec "a" 1 "b" (v/i64 vec 2))]
    (is (= st (v/dacite-store vec)))
    (is (= st (v/dacite-store nested)))
    (is (= (host/word 2) (v/count vec)))
    (is (= (host/word 2) (v/count nested)))
    (is (= (v/hash (v/vector st 10 20))
           (v/hash vec)))))

(defn via-accepts-istore
  [_]
  (let [st (store/mem-store)
        v (v/vector st 1 2 3)]
    (is (= st (v/dacite-store v)))
    (is (= (host/word 3) (v/count v)))))

(defn root-ref-reset-swap-deref
  [_]
  (let [rs (store/rooted-store (store/mem-store))
        r  (v/root rs)]
    (is (nil? (v/deref r)))
    (is (nil? (deref* r)))
    (v/cas! r nil (v/vector r))
    (is (host/word-zero? (v/count (v/deref r))))
    (v/swap! r v/conj (v/i64 r 42))
    (is (= (host/word 1) (v/count (deref* r))))
    (is (= (host/->i64 42) (v/realize (v/nth (deref* r) 0))))
    ;; JVM atom ops (the function API on nbb)
    (swap* r v/conj 7)
    (is (= (host/word 2) (v/count (deref* r))))
    (reset* r (v/map r "k" "v"))
    (is (= "map" (v/type (deref* r))))
    (is (= "v" (apply str (v/realize (v/get (deref* r) "k")))))))

(defn root-ref-cas-and-watch
  [_]
  (let [rs (store/rooted-store (store/mem-store))
        r  (v/root rs)
        seen (atom [])]
    (v/add-watch r :w (fn [_k _ref old new]
                        (swap! seen conj [(some-> old v/type)
                                          (some-> new v/type)])))
    (let [empty (v/vector r)
          one   (v/conj empty 1)]
      (is (true? (v/cas! r nil empty)))
      (is (false? (v/cas! r nil one))) ; expected still nil, root moved
      (is (true? (v/cas! r empty one))))
    (is (= [[nil "vector"] ["vector" "vector"]] @seen))
    (v/remove-watch r :w)
    (v/cas! r (v/deref r) nil)
    (is (= 2 (count @seen))))) ; no third notification after remove

(defn root-ref-is-store-carrier
  [_]
  (let [rs (store/rooted-store (store/mem-store))
        r  (v/root rs)
        v  (v/vector r 1 2)]
    (is (v/root? r))
    (is (= (v/store-of r) rs))
    (is (= rs (v/dacite-store v)))))

(defn blocked-swap-does-not-fire-watches
  "A swap on a lens whose path runs into a leaf returns :path-blocked,
   changes nothing, and does not notify watches."
  [_]
  (let [rs (store/mem)
        r  (v/root rs)
        _  (v/cas! r nil (v/map r "a" 32))
        lb (v/root (store/lens rs ["a" "b"]))
        seen (atom [])
        before (store/root rs)]
    (v/add-watch lb :w (fn [& _] (swap! seen conj :fired)))
    (is (= :path-blocked (v/swap! lb (fn [_] (v/i64 rs 1)))))
    (is (= :path-blocked (:value (v/swap-info! lb (fn [_] (v/i64 rs 1))))))
    #?(:clj (do (is (= :path-blocked (swap! lb (fn [_] (v/i64 rs 1)))))
                (is (= [nil nil] (swap-vals! lb (fn [_] (v/i64 rs 1)))))))
    (is (empty? @seen))
    (is (= before (store/root rs)))
    ;; A real change still notifies.
    (is (true? (v/cas! r (v/deref r) (v/map r "a" (v/map r "b" 1)))))
    (is (true? (v/cas! lb (v/deref lb) (v/i64 rs 2))))
    (is (= 1 (count @seen)))))

(defn- truthy-cas-store
  "Wraps rooted store `rs`. Its -cas-root! does the CAS, but reports
   success as :ok, a truthy value that is not `true`. After `limit` calls
   it throws, so a swap loop that misses the truthy success fails the
   test instead of hanging it."
  [rs calls limit]
  (reify
    rooted/IRoot
    (-root [_] (rooted/root rs))
    (-cas-root! [_ expected new]
      (swap! calls inc)
      (cond
        (> @calls limit) (throw (ex-info "swap did not accept a truthy CAS result" {:calls @calls}))
        (rooted/cas-root! rs expected new) :ok
        :else false))
    (-set-root! [_ new] (rooted/set-root! rs new))

    store/IStore
    (s-get [_ h] (store/s-get rs h))
    (s-put [_ h value] (store/s-put rs h value))
    (s-has? [_ h] (store/s-has? rs h))
    (s-delete [_ h] (store/s-delete rs h))
    (s-reset [_] (store/s-reset rs))))

(defn swap-accepts-truthy-cas-result
  "A store whose -cas-root! returns a truthy value other than true still
   counts as success: swap finishes after one CAS."
  [_]
  (let [rs (store/mem)
        calls (atom 0)
        r (v/root (truthy-cas-store rs calls 5))
        seen (atom 0)]
    (v/add-watch r :w (fn [& _] (swap! seen inc)))
    (is (= (host/->i64 1) (v/realize (v/swap! r (fn [_] (v/i64 rs 1))))))
    (is (= 1 @calls))
    (is (= 1 @seen))
    (is (= (host/->i64 1) (v/realize (v/deref r))))
    #?(:clj (do (reset! calls 0)
                (is (= (host/->i64 2) (v/realize (swap! r (fn [_] (v/i64 rs 2))))))
                (is (= 1 @calls))
                (reset! calls 0)
                (let [[old new] (swap-vals! r (fn [_] (v/i64 rs 3)))]
                  (is (= (host/->i64 2) (v/realize old)))
                  (is (= (host/->i64 3) (v/realize new))))
                (is (= 1 @calls))))))

(def checks
  {"via-uses-peer-store" via-uses-peer-store
   "via-accepts-istore" via-accepts-istore
   "root-ref-reset-swap-deref" root-ref-reset-swap-deref
   "root-ref-cas-and-watch" root-ref-cas-and-watch
   "root-ref-is-store-carrier" root-ref-is-store-carrier
   "blocked-swap-does-not-fire-watches" blocked-swap-does-not-fire-watches
   "swap-accepts-truthy-cas-result" swap-accepts-truthy-cas-result})
