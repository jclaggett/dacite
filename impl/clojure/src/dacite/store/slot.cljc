(ns dacite.store.slot
  "The reserved root slot (docs/design/roots.md, \"The reserved slot\").

   A Root memory keeps its root in one reserved slot inside the content
   memory, under the zero key. The low layer gains one atomic operation
   for it: compare-and-set. This namespace is that operation, plus a read
   and in-process watches:

     (get-slot st)                  — the slot's value, or nil if unset
     (cas-slot! st expected new)    — atomic; true on success, false on mismatch
     (add-slot-watch st k f)        — f is (fn [k st old new])
     (remove-slot-watch st k)

   The slot's value is any EDN value. Signing (the signed root record) and
   authorization come later, above this layer.

   The zero key breaks \"key = hash of value\", so ordinary store access
   never sees the slot: `s-get` and `s-has?` treat the zero key as absent,
   `s-put` rejects it, and `s-delete` and `s-reset` leave it alone. Sweeps
   (GC, `retain-inner!`) and LRU eviction keep it. A peer never serves it.

   Backends implement `ISlot`. Wrappers delegate to the store that holds
   the entries."
  (:require [dacite.store :as store]))

(def zero-hex
  "Hex of the zero key."
  store/slot-zero-hex)

(def zero-key
  "The reserved slot's key: the zero hash, in host words."
  (store/hex->hash zero-hex))

(def zero-key?
  "True if `h` is the zero key."
  store/slot-zero-key?)

;; =============================================================================
;; Watches (in one process)
;; =============================================================================

(defonce ^:private watch-tables
  ;; backend identity -> atom of {k f}. An entry exists only while the
  ;; backend has at least one watch.
  (atom {}))

(defn- watch-table
  "The existing watch atom for backend identity `id`, or nil. Never creates
   one, so a compare-and-set on a store with no watches keeps no reference
   to it."
  [id]
  (get @watch-tables id))

(defn- ensure-watch-table!
  "The watch atom for backend identity `id`, created if missing. Only
   `add-slot-watch` creates a table."
  [id]
  (or (get @watch-tables id)
      (get (swap! watch-tables (fn [m] (if (contains? m id) m (assoc m id (atom {}))))) id)))

(defn- drop-empty-watch-table!
  "Remove the table of backend identity `id` once it holds no watches and
   is still that empty table."
  [id]
  (swap! watch-tables
         (fn [m]
           (let [t (get m id)]
             (if (and t (empty? @t)) (dissoc m id) m))))
  nil)

(defn notify!
  "Call each watch in `table` with old and new, when they differ."
  [table st old new]
  (when (not= old new)
    (doseq [[k f] @table]
      (f k st old new)))
  nil)

;; =============================================================================
;; Protocol
;; =============================================================================

(defn slot-store?
  "True if `st` can hold the reserved slot."
  [st]
  (satisfies? store/ISlot st))

(defn- require-slot! [st]
  (when-not (slot-store? st)
    (throw (ex-info "this store cannot hold the reserved root slot"
                    {:reason :no-slot :store (type st)}))))

(defn get-slot
  "The reserved slot's value, or nil if unset."
  [st]
  (require-slot! st)
  (store/-slot-get st))

(defn cas-slot!
  "Compare-and-set the reserved slot. Succeeds only when the slot's value
   equals `expected` (nil when unset). `new` nil clears the slot.
   Returns true on success, false on mismatch. Watches fire on success
   when the value changed."
  [st expected new]
  (require-slot! st)
  (let [[ok old now] (store/-slot-cas! st expected new)]
    (when ok
      (when-let [table (watch-table (store/-slot-id st))]
        (notify! table st old now)))
    (boolean ok)))

(defn add-slot-watch
  "Register watch `f` of (fn [k st old new]) on the reserved slot. Returns st."
  [st k f]
  (require-slot! st)
  (swap! (ensure-watch-table! (store/-slot-id st)) assoc k f)
  st)

(defn remove-slot-watch
  "Remove watch `k` from the reserved slot. Returns st."
  [st k]
  (require-slot! st)
  (let [id (store/-slot-id st)]
    (when-let [table (watch-table id)]
      (swap! table dissoc k)
      (drop-empty-watch-table! id)))
  st)
