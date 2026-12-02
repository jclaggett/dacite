(ns dacite.examples.value-explorer
  "Value Browser explorer layout: the value as a tree of keys and
   positions, not storage entries. Pure over wrapped Dacite values (any
   store whose reads complete at once, such as a mem-store).

   - `label` nameifies one key or element: a string as its text, a scalar
     as itself, a collection as a short form (`{title …}`, `[3 items]`,
     `#{2 members}`), all cut at `max-label` code points.
   - A path is a vector of steps from the original root. A plain step goes
     into a value: `{:step :index :i n}` (a vector position) or
     `{:step :val :key k}` (a map's value under `k`). A key step,
     `{:step :key :key k}`, goes into a map's key `k` itself or a set's
     member `k`; it is shown as `(key k)`.
   - Explorer state is `{:root path :selected path-or-nil}`: `reroot`
     makes a path the explorer's root (and selects it), `select` picks a
     path under it, `nav-segments` are the nav bar's prefixes of the root.
   - `detail` is what the detail pane shows for the selection: one value
     pane, or a key pane above a value pane when the selected map entry's
     key is a collection."
  (:require [clojure.string :as str]
            [dacite.examples.value-view :as vv]
            [dacite.store :as store]
            [dacite.value :as v]))

(def max-label
  "Code points of a nameified label; a longer one is cut with `…`."
  24)

(def max-children
  "Children listed for one collection; past this, a count of the rest."
  200)

(def ^:private collection-types #{"map" "vector" "set"})

(defn collection?
  "A map, vector, or set: something the explorer opens."
  [x]
  (and (v/dacite-value? x) (contains? collection-types (v/type x))))

(defn- entry-of [x]
  (store/await (store/s-get (v/dacite-store x) (v/hash x))))

(defn- string-prefix
  "The first `n` code points of a Dacite string (and `…` when longer),
   reading only that prefix."
  [x n]
  (vv/cut (str/join (map str (take (inc n) (or (v/realize x) ())))) n))

(defn- plural [n one many]
  (str n " " (if (= 1 n) one many)))

(defn count-text
  "A collection's size in words: `3 items`, `2 entries`, `1 member`."
  [x]
  (let [n (v/native-count x)]
    (case (v/type x)
      "map" (plural n "entry" "entries")
      "vector" (plural n "item" "items")
      "set" (plural n "member" "members")
      "string" (plural n "character" "characters")
      "blob" (plural n "byte" "bytes")
      "")))

(declare label)

(defn- short-collection [x]
  (let [n (v/native-count x)]
    (case (v/type x)
      "map" (if (zero? n) "{}" (str "{" (label (ffirst (v/seq x))) " …}"))
      "vector" (if (zero? n) "[]" (str "[" (count-text x) "]"))
      "set" (if (zero? n) "#{}" (str "#{" (count-text x) "}"))
      (count-text x))))

(defn scalar-text
  "A scalar's text, as the storage view prints it (`42`, `true`, `nil`, a
   u64 unsigned)."
  [x]
  (let [[t data] (entry-of x)]
    (vv/scalar-text t data)))

(defn label
  "A short name for a key or an element: a string's text (no quotes), a
   scalar as itself, a collection as `{first-key …}`, `[n items]`, or
   `#{n members}`, a blob as `<n bytes>`. At most `max-label` code points."
  [x]
  (cond
    (not (v/dacite-value? x)) (vv/cut (str x) max-label)
    (= "string" (v/type x)) (string-prefix x max-label)
    (collection? x) (vv/cut (short-collection x) max-label)
    (= "blob" (v/type x)) (str "<" (count-text x) ">")
    :else (vv/cut (scalar-text x) max-label)))

(defn summary
  "A value's longer description: a collection's size, a string quoted (cut
   at `vv/max-text`), a scalar as itself."
  [x]
  (cond
    (collection? x) (count-text x)
    (= "blob" (v/type x)) (count-text x)
    (= "string" (v/type x)) (pr-str (string-prefix x vv/max-text))
    :else (scalar-text x)))

;; -----------------------------------------------------------------------------
;; Steps and paths

(defn step-label
  "How a step reads in the nav bar: a position, a key's label, or
   `(key k)` for a key step."
  [{:keys [step i key]}]
  (case step
    :index (str i)
    :val (label key)
    :key (str "(key " (label key) ")")))

(defn key-step?
  "True for a step into a key (a map's key or a set's member)."
  [step]
  (= :key (:step step)))

(defn- same-value? [a b]
  (if (and (v/dacite-value? a) (v/dacite-value? b))
    (= (store/hash->hex (v/hash a)) (store/hash->hex (v/hash b)))
    (= a b)))

(defn same-step?
  "Steps are equal when they are the same kind into the same position or
   the same key (compared by hash)."
  [a b]
  (and (= (:step a) (:step b))
       (case (:step a)
         :index (= (:i a) (:i b))
         (same-value? (:key a) (:key b)))))

(defn same-path?
  [p q]
  (and (= (count p) (count q)) (every? true? (map same-step? p q))))

(defn follow
  "The value one step below `x`, or nil when the step does not apply."
  [x {:keys [step i key]}]
  (when (collection? x)
    (case step
      :index (when (= "vector" (v/type x)) (v/nth x i nil))
      :val (when (= "map" (v/type x)) (v/get x key))
      :key (when (and (#{"map" "set"} (v/type x)) (v/contains? x key)) key)
      nil)))

(defn value-at
  "The value at `path` below `root`, or nil when a step does not apply."
  [root path]
  (reduce (fn [x s] (if (nil? x) (reduced nil) (follow x s))) root path))

(defn children
  "The explorer rows under `x`, in order: `{:label :step :value}`, plus
   `:key` and `:compound-key?` for a map entry. Map entries are named by
   their keys; vector items and set members by position (a set member's
   step is a key step). At most `max-children`; `:more` counts the rest."
  [x]
  (if-not (collection? x)
    {:rows [] :more 0}
    (let [t (v/type x)
          all (or (v/seq x) ())
          shown (take max-children all)
          rows (case t
                 "map" (mapv (fn [[k val]]
                               {:label (label k) :step {:step :val :key k} :value val
                                :key k :compound-key? (collection? k)})
                             shown)
                 "vector" (vec (map-indexed (fn [i el] {:label (str i) :step {:step :index :i i} :value el})
                                            shown))
                 "set" (vec (map-indexed (fn [i m] {:label (str i) :step {:step :key :key m} :value m})
                                         shown)))]
      {:rows rows :more (max 0 (- (v/native-count x) (count rows)))})))

(defn more-text
  "The overflow row under a capped collection (`\"… 5 more\"`), or nil
   when nothing is hidden."
  [n]
  (when (pos? n) (str "… " n " more")))

;; -----------------------------------------------------------------------------
;; Explorer state

(defn init
  "The explorer at the original root, nothing selected yet."
  []
  {:root [] :selected nil})

(defn next-gen
  "Bump `:explorer-gen` in a UI/session map. A new Fetch or a cleared
   explorer uses this so an in-flight copy can tell it is stale."
  [state]
  (update state :explorer-gen (fnil inc 0)))

(defn current-gen
  "The current explorer generation, or 0 when none has been bumped."
  [state]
  (:explorer-gen state 0))

(defn stale-gen?
  "True when `gen` is not the state's current explorer generation: a later
   Fetch or clear has started."
  [state gen]
  (not= gen (current-gen state)))

(defn commit-explorer
  "If `gen` is still current, assoc the wrapped `root` and a fresh explorer
   state; otherwise return `state` unchanged, so a stale copy is ignored."
  [state gen root]
  (if (stale-gen? state gen)
    state
    (assoc state :xroot root :xstate (init))))

(defn reroot
  "Make `path` the explorer's root; it is also the selection."
  [state path]
  (assoc state :root (vec path) :selected (vec path)))

(defn select
  "Select `path` (a path from the original root, at or under the explorer
   root)."
  [state path]
  (assoc state :selected (vec path)))

(defn nav-segments
  "The nav bar: one segment per prefix of the explorer root's path,
   `{:label :path :key? :current?}`. The first is the original root."
  [{:keys [root]}]
  (into [{:label "root" :path [] :key? false :current? (empty? root)}]
        (map-indexed (fn [i s]
                       {:label (step-label s)
                        :path (subvec root 0 (inc i))
                        :key? (key-step? s)
                        :current? (= (inc i) (count root))}))
        root))

(defn path-text
  "A path as text, its steps' labels joined by ` / ` (`root` when empty)."
  [path]
  (if (empty? path) "root" (str/join " / " (map step-label path))))

(defn pane
  "One detail pane: the value at `path`, its type, summary, and its rows
   with the path each leads to."
  [root path]
  (let [x (value-at root path)
        {:keys [rows more]} (children x)]
    {:path path
     :value x
     :type (when (v/dacite-value? x) (v/type x))
     :summary (when x (summary x))
     :rows (mapv (fn [r] (assoc r :path (conj (vec path) (:step r)) :summary (summary (:value r))))
                 rows)
     :more more}))

(defn detail
  "What the detail pane shows for the selection (the explorer root when
   nothing is selected): `{:split? false :value pane}`, or, when the
   selection is a map entry whose key is a collection, `{:split? true
   :key pane :value pane}` with the key pane at the key step."
  [root {:keys [selected] :as state}]
  (let [p (or selected (:root state))
        last-step (peek p)]
    (if (and last-step (= :val (:step last-step)) (collection? (:key last-step)))
      {:split? true
       :key (pane root (conj (pop p) {:step :key :key (:key last-step)}))
       :value (pane root p)}
      {:split? false :value (pane root p)})))
