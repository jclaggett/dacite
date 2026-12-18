(ns dacite.store.slot
  "The reserved root slot (docs/design/roots.md, \"The reserved slot\").

   A Root memory keeps its root in one reserved slot inside the content
   memory, under the key 'root'. The low layer gains one atomic operation
   for it: compare-and-set. This namespace is that operation, plus a read
   and in-process watches:

     (get-slot st)                  — the slot's value, or nil if unset
     (cas-slot! st expected new)    — atomic; true on success, false on mismatch
     (add-slot-watch st k f)        — f is (fn [k st old new])
     (remove-slot-watch st k)

   The slot's value is any EDN value. Signing (the signed root record) and
   authorization come later, above this layer.

   The key 'root' is not a digest, so it cannot collide with a content hash, and
   ordinary store access never reaches it: a store call names a hash.
   `s-reset` leaves the slot alone. Sweeps (GC, `retain-inner!`) and LRU
   eviction keep it, and it does not count toward the LRU capacity. No
   peer request can name it, because a peer `get` names a hash.

   Backends implement `ISlot`. Wrappers delegate to the store that holds
   the entries."
  (:require [dacite.store :as store]))

(def slot-key
  "The reserved slot's key: the string 'root'."
  store/slot-key)

;; =============================================================================
;; Watches (in one process)
;; =============================================================================

(defonce ^:private watch-tables
  ;; backend identity -> {k f}. An entry exists only while the backend has
  ;; at least one watch. Every change is one swap of this atom, so an add
  ;; and a remove of the last watch cannot interleave.
  (atom {}))

(defn notify!
  "Call each watch in `table` with old and new, when they differ."
  [table st old new]
  (when (not= old new)
    (doseq [[k f] table]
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
   when the value changed.
   `expected` is compared by value: host bytes (`byte[]`, `Buffer`,
   `Uint8Array`), also inside collections, match when their contents
   match, so a value read back from the slot can be used as `expected`."
  [st expected new]
  (require-slot! st)
  (let [[ok old now] (store/-slot-cas! st expected new)]
    (when ok
      (when-let [table (get @watch-tables (store/-slot-id st))]
        (notify! table st old now)))
    (boolean ok)))

(defn add-slot-watch
  "Register watch `f` of (fn [k st old new]) on the reserved slot. Returns st."
  [st k f]
  (require-slot! st)
  ;; One swap of `watch-tables`: the add cannot land in a table that a
  ;; concurrent remove of the last watch has just dropped.
  (swap! watch-tables update (store/-slot-id st) assoc k f)
  st)

(defn remove-slot-watch
  "Remove watch `k` from the reserved slot. Drops the store's entry once it
   holds no watches. Returns st."
  [st k]
  (require-slot! st)
  (let [id (store/-slot-id st)]
    (swap! watch-tables
           (fn [m]
             (if-let [table (get m id)]
               (let [table (dissoc table k)]
                 (if (empty? table) (dissoc m id) (assoc m id table)))
               m))))
  st)
