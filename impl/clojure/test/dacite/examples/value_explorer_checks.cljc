(ns dacite.examples.value-explorer-checks
  "Value Browser explorer layout (`dacite.examples.value-explorer`): labels
   nameified from keys and positions, paths with plain and key steps (a set
   member is a key step), reroot and the nav bar, and the detail pane's
   key/value split for a compound key. On the JVM
   (`dacite.examples.value-explorer-test`) and on nbb (`npm run
   examples:test`). `is` is `dacite.store.check`."
  (:require [clojure.string :as str]
            [dacite.examples.value-explorer :as x]
            [dacite.host :as host]
            [dacite.store :as store]
            [dacite.store.check :refer [is testing]]
            [dacite.value :as v]))

(defn- fixture
  "A map with a string title, a nested map holding a set, a vector, a
   vector key, and a map key: `{:st :root :k-vec :k-map}`."
  []
  (let [st (store/mem-store)
        k-vec (v/vector st 1 2)
        k-map (v/map st "k" 1)
        root (v/map st
                    "title" "explorer"
                    "config" (v/map st "depth" 2 "tags" (v/set st "x" "y"))
                    "list" (v/vector st "zero" "one" "two")
                    k-vec "pair-key"
                    k-map (v/vector st "a" "b")
                    "max" (v/u64 st host/max-u64)
                    "long" (apply str (repeat 40 "ab")))]
    {:st st :root root :k-vec k-vec :k-map k-map}))

(defn- row [rows lbl] (first (filter #(= lbl (:label %)) rows)))

(defn labels-are-nameified
  [_]
  (let [{:keys [st root k-vec k-map]} (fixture)
        rows (:rows (x/children root))
        lbls (set (map :label rows))]
    (is (= #{"title" "config" "list" "[2 items]" "{k …}" "max" "long"} lbls)
        "map entries are named by their keys; a collection key gets a short form")
    (is (= "18446744073709551615" (x/summary (:value (row rows "max")))) "a u64 is unsigned")
    (is (= "explorer" (x/label (v/get root "title"))) "a string label has no quotes")
    (is (= (pr-str "explorer") (x/summary (v/get root "title"))) "a string summary is quoted")
    (is (= (str (apply str (repeat 12 "ab")) "…") (x/label (v/get root "long")))
        "a label is cut at max-label code points")
    (is (= "[2 items]" (x/label k-vec)))
    (is (= "{k …}" (x/label k-map)))
    (is (= "#{2 members}" (x/label (v/get (v/get root "config") "tags"))))
    (is (= "[]" (x/label (v/vector st))))
    (is (= "{}" (x/label (v/map st))))
    (is (= "#{}" (x/label (v/set st))) "an empty set")
    (let [bs #?(:clj (byte-array (map unchecked-byte [1 2 3]))
                :cljs (js/Uint8Array.from #js [1 2 3]))]
      (is (= "<3 bytes>" (x/label (v/blob st bs))) "a blob's label")
      (is (= "3 bytes" (x/summary (v/blob st bs)))))
    (is (= "nil" (x/label (v/null st))))
    (is (= "true" (x/label (v/bool st true))))
    (is (:compound-key? (row rows "[2 items]")))
    (is (:compound-key? (row rows "{k …}")))
    (is (not (:compound-key? (row rows "title"))))
    (testing "vectors and sets by position"
      (let [list-rows (:rows (x/children (v/get root "list")))
            tags (v/get (v/get root "config") "tags")
            set-rows (:rows (x/children tags))]
        (is (= ["0" "1" "2"] (map :label list-rows)))
        (is (= ["zero" "one" "two"] (map (comp x/label :value) list-rows)))
        (is (= ["0" "1"] (map :label set-rows)))
        (is (= #{"x" "y"} (set (map (comp x/label :value) set-rows))))
        (is (every? x/key-step? (map :step set-rows)) "a set member is a key step")))
    (is (= {:rows [] :more 0} (x/children (v/get root "title"))) "a scalar has no rows")))

(defn paths-step-into-values-and-keys
  [_]
  (let [{:keys [root k-vec k-map]} (fixture)
        cfg {:step :val :key (first (filter #(= "config" (x/label %)) (v/keys root)))}
        tags-step {:step :val :key (first (filter #(= "tags" (x/label %)) (v/keys (v/get root "config"))))}
        tags (x/value-at root [cfg tags-step])
        member (first (v/seq tags))
        kv-step {:step :val :key k-vec}
        kk-step {:step :key :key k-vec}]
    (is (= "#{2 members}" (x/label tags)) "plain steps go into values")
    (is (= "config / tags" (x/path-text [cfg tags-step])))
    (is (= "root" (x/path-text [])))
    (is (= "pair-key" (x/label (x/value-at root [kv-step]))))
    (is (= "[2 items]" (x/label (x/value-at root [kk-step]))) "a key step is the key itself")
    (is (= "2" (x/label (x/value-at root [kk-step {:step :index :i 1}]))) "and can be stepped into")
    (is (= "(key [2 items])" (x/step-label kk-step)))
    (is (= (x/label member) (x/label (x/value-at root [cfg tags-step {:step :key :key member}])))
        "a set member is reached by a key step")
    (is (str/starts-with? (x/step-label {:step :key :key member}) "(key "))
    (is (= "1" (x/step-label {:step :index :i 1})))
    (is (nil? (x/value-at root [{:step :index :i 0}])) "an index into a map does not apply")
    (is (nil? (x/value-at root [{:step :key :key k-map} {:step :val :key "nope"}])))
    (is (x/same-path? [kk-step] [{:step :key :key (v/vector (v/dacite-store root) 1 2)}])
        "steps compare keys by hash")
    (is (not (x/same-path? [kk-step] [kv-step])) "a key step is not a value step")))

(defn reroot-and-nav-bar
  [_]
  (let [{:keys [root k-vec]} (fixture)
        cfg {:step :val :key (first (filter #(= "config" (x/label %)) (v/keys root)))}
        tags {:step :val :key (first (filter #(= "tags" (x/label %)) (v/keys (v/get root "config"))))}
        s0 (x/init)
        s1 (x/select s0 [cfg])
        s2 (x/reroot s1 [cfg tags])
        segs (x/nav-segments s2)]
    (is (= [{:label "root" :path [] :key? false :current? true}] (x/nav-segments s0)))
    (is (= [cfg] (:selected s1)))
    (is (= [] (:root s1)) "select does not reroot")
    (is (= [cfg tags] (:root s2)))
    (is (= [cfg tags] (:selected s2)) "reroot selects the new root")
    (is (= ["root" "config" "tags"] (map :label segs)))
    (is (= [false false true] (map :current? segs)))
    (is (= [[] [cfg] [cfg tags]] (map :path segs)))
    (let [s3 (x/reroot s2 (:path (second segs)))]
      (is (= [cfg] (:root s3)) "a nav segment reroots there")
      (is (= ["root" "config"] (map :label (x/nav-segments s3)))))
    (let [segs (x/nav-segments (x/reroot s0 [{:step :key :key k-vec} {:step :index :i 0}]))]
      (is (= ["root" "(key [2 items])" "0"] (map :label segs)))
      (is (= [false true false] (map :key? segs)) "a key step is marked"))))

(defn detail-splits-a-compound-key
  [_]
  (let [{:keys [root k-vec k-map]} (fixture)
        plain (x/detail root (x/select (x/init) [{:step :val :key (first (filter #(= "list" (x/label %)) (v/keys root)))}]))
        split (x/detail root (x/select (x/init) [{:step :val :key k-map}]))
        top (x/detail root (x/init))]
    (is (not (:split? plain)))
    (is (= "3 items" (get-in plain [:value :summary])))
    (is (= ["0" "1" "2"] (map :label (get-in plain [:value :rows]))))
    (is (= [(pr-str "zero") (pr-str "one") (pr-str "two")] (map :summary (get-in plain [:value :rows]))))
    (is (not (:split? top)) "nothing selected: the explorer root")
    (is (= "7 entries" (get-in top [:value :summary])))
    (is (:split? split) "a map key that is a collection splits the pane")
    (is (= "map" (get-in split [:key :type])))
    (is (= "1 entry" (get-in split [:key :summary])))
    (is (= [:key] (map :step (get-in split [:key :path]))) "the key pane is at the key step")
    (is (= "vector" (get-in split [:value :type])))
    (is (= "2 items" (get-in split [:value :summary])))
    (let [sub (first (get-in split [:value :rows]))]
      (is (= 2 (count (:path sub))) "a detail row leads one step further")
      (is (= "a" (x/label (x/value-at root (:path sub)))))
      (is (= (:path sub) (:root (x/reroot (x/init) (:path sub)))) "choosing it reroots there"))
    (is (:split? (x/detail root (x/select (x/init) [{:step :val :key k-vec}]))))
    (is (= (pr-str "pair-key") (get-in (x/detail root (x/select (x/init) [{:step :val :key k-vec}])) [:value :summary])))))

(defn cap-and-overflow-row
  [_]
  (let [st (store/mem-store)
        n (+ x/max-children 5)
        xs (apply v/vector st (range n))
        {:keys [rows more]} (x/children xs)
        pane (x/pane xs [])]
    (is (= x/max-children (count rows)))
    (is (= 5 more))
    (is (= "0" (:label (first rows))))
    (is (= (str (dec x/max-children)) (:label (last rows))))
    (is (= 5 (:more pane)))
    (is (= "… 5 more" (x/more-text more)))
    (is (nil? (x/more-text 0)))
    (is (nil? (x/more-text (:more (x/children (apply v/vector st (range x/max-children))))))
        "exactly the cap hides nothing")
    (is (zero? (:more (x/children (v/vector st)))))))

(defn stale-explorer-copy-is-ignored
  [_]
  (let [st (store/mem-store)
        a (v/map st "first" 1)
        b (v/map st "second" 2)
        s0 (x/next-gen {})
        g0 (x/current-gen s0)
        s1 (x/next-gen s0)
        g1 (x/current-gen s1)
        stale (x/commit-explorer s1 g0 a)
        fresh (x/commit-explorer s1 g1 b)]
    (is (pos? g0))
    (is (= (inc g0) g1))
    (is (x/stale-gen? s1 g0) "a later fetch makes the earlier gen stale")
    (is (not (x/stale-gen? s1 g1)))
    (is (nil? (:xroot stale)) "a stale copy does not write the explorer")
    (is (nil? (:xstate stale)))
    (is (= (store/hash->hex (v/hash b)) (store/hash->hex (v/hash (:xroot fresh))))
        "the current gen's copy is kept")
    (is (= [] (get-in fresh [:xstate :root])))
    (let [after-b (x/commit-explorer fresh g0 a)]
      (is (= (store/hash->hex (v/hash b)) (store/hash->hex (v/hash (:xroot after-b))))
          "a late stale copy does not replace a newer root"))))

(def checks
  {"labels-are-nameified" labels-are-nameified
   "paths-step-into-values-and-keys" paths-step-into-values-and-keys
   "reroot-and-nav-bar" reroot-and-nav-bar
   "detail-splits-a-compound-key" detail-splits-a-compound-key
   "cap-and-overflow-row" cap-and-overflow-row
   "stale-explorer-copy-is-ignored" stale-explorer-copy-is-ignored})
