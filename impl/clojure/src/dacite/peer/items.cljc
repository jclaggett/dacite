(ns dacite.peer.items
  "Peer protocol v1: the items of an item stream, written and checked.
   Portable (.cljc): the same code runs on the JVM and on nbb.

   Spec: docs/spec/peer-v1.md §3.2 (serialization) and §3.3 (verification).

   Three layers, each one the wire-v1 code that already exists:

     1. entries   hash -> data, as the store holds them (`dacite.store`)
     2. wire-v1   an Item is a node entry, or a literal (`dacite.store.pack`
                  chooses the literal form, `dacite.wire.binary` writes
                  both). Runs and repeats inside a literal are wire-v1's.
     3. frames    whole Items packed into frames (`dacite.peer.frame`)

   This namespace adds only what the peer profile needs on top of layer 2:

   - the literal rule: for each value, the shorter of its literal and the
     node entries it would otherwise need wins, and a literal item is at
     most one frame payload (`frame/max-literal-item`). A larger value
     falls back to node entries, so a literal never spans frames.
   - header first: items go in `reveal/page-order`, a collection header
     before its pages. A header cannot be checked when it arrives (its hash,
     count and size follow from its root), so it is accepted and stored at
     once and checked when its root arrives: see `receiver`.
   - checking and receiving (`verify-item!`, `accept-item!`, `finish!`, ...)
     live in the portable `dacite.peer.verify` and are re-exported here."
  (:require [dacite.peer.frame :as frame]
            [dacite.rooted.gc :as gc]
            [dacite.reveal :as reveal]
            [dacite.peer.verify :as verify]
            [dacite.store :as store]
            [dacite.store.pack :as pack]
            [dacite.value.lit :as lit]
            [dacite.wire.binary :as bin]))

(def ^:private has-ref?
  "True when a literal body names a child by hash (type `ref`, or a `run` or
   `repeat` of `ref`). A peer literal is self-contained: it holds none."
  lit/names-child-hash?)

;; =============================================================================
;; Writing
;; =============================================================================

(defn- node-bytes
  "Wire bytes of the node item for `h`. Reuses a measurement made while
   `bin/*node-wire-cache*` is bound, so a page measured for the literal
   comparison is not encoded again (N11)."
  [st h]
  (let [hk (store/hash->hex h)]
    (if-let [hit (when bin/*node-wire-cache* (get @bin/*node-wire-cache* hk))]
      hit
      (let [bs (reveal/encode-page st {:hash h})]
        (when bin/*node-wire-cache* (swap! bin/*node-wire-cache* assoc hk bs))
        bs))))

(defn literal-bytes
  "Wire-v1 bytes of the literal item for `h`, or nil when it has none, holds
   a ref, or does not fit `cap` bytes (the whole item, header included).
   `pack/encode-item` makes the choice."
  ([st h cap] (literal-bytes st h cap nil))
  ([st h cap cache]
   (when-let [entry (store/await (store/s-get st h))]
     (let [item (pack/encode-item st h entry (cond-> {:max-literal cap}
                                               cache (assoc :cache cache)))]
       (when (and (= :literal (:encoding item)) (not (has-ref? (:body item))))
         (bin/encode-item {:enc :literal :hash h
                           :literal {:type (:type item) :body (:body item)}}))))))

(def default-max-literal-bytes
  "The largest literal Item (header included) `encode-value` sends by default:
   4096 wire bytes, the leaf page budget (`value.lit/page-budget`), so a literal
   is never larger than the biggest node item and carries about one page of
   data. A value whose literal would be over it is sent as node items and its
   children are considered in turn, so a large blob, vector or map streams,
   resumes and dedups page by page and only its small missing subtrees are
   literals. Well under a frame payload (16,378 bytes at the default frame, 8,186
   at the smallest). Configurable per call (`:max-literal-bytes`) and per
   responder (`:max-literal-bytes`)."
  4096)

(defn encode-value
  "Items (wire-v1 bytes, in sending order) that reveal `root` in full.

   For each value, in default reveal order: its literal when that is
   shorter than the node entries it needs and the whole item is at most the
   literal cap (`:max-literal-bytes`, default `default-max-literal-bytes`, and
   never more than one frame payload: `:max-frame-bytes`, default 16384, minus
   the 6-byte envelope); otherwise its node entry, and then its children are
   considered the same way. Above the cap a value is always node items (the
   size comparison applies only at or under it). A literal covers everything under it. Equal sizes keep the node
   entries.

   A node item over one frame payload breaks the
   sender SHOULD of spec 3.2. The default is to report it: `:oversized`
   lists each such item as {:hash :bytes-len}, and the item is still sent
   (receivers take up to `max-item`). With `:strict-node-cap? true` it
   throws ex-info {:reason :node-too-large} instead.

   `:max-literal-bytes` is the cap in wire bytes of one literal item, header
   included; nil means only the frame payload limit.

   `:literals? false` sends node items only (default true).

   `:held` is a set of hex keys the receiver is believed to hold (the
   responder's sent-hash record, C19). They are not sent again, except the
   root, which is always sent (C20), and a literal is chosen against only the
   node items the receiver does not hold: a value the receiver holds part of
   keeps its node items when those are fewer bytes than the literal, so dedup
   still wins, and is sent as a literal when that is shorter. A literal
   carries the whole value, held parts included: the receiver rebuilds,
   re-fuses and verifies it (3.3), and storing a node it has is a no-op.

   Returns {:items [bytes] :encs [:node|:literal] :hashes [hash]
            :covers [#{hex-key}] :oversized [{:hash :len}]}. `:covers` is, per
   item, the hex keys the receiver holds once the item is stored: the node
   itself, or every node the receiver's rebuild of a literal stores (which can
   be fewer than the sender's reachable set: the shapes can differ). Code that sends the items (the M1.2
   session) MUST look at `:oversized`: with the default it is the only
   sign that a node item will not fit a peer's smallest frame."
  ([st root] (encode-value st root {}))
  ([st root {:keys [max-frame-bytes strict-node-cap? held literals?]
             :or {max-frame-bytes frame/max-frame literals? true}
             :as opts}]
   (binding [bin/*node-wire-cache* (atom {})]
   (let [frame-cap (frame/max-literal-item max-frame-bytes)
         ;; a node item is checked against the frame payload; a literal is also
         ;; held to the configured size cap
         cap (if-let [m (get opts :max-literal-bytes default-max-literal-bytes)]
               (min frame-cap (long m))
               frame-cap)
         cache (atom {})
         order (reveal/page-order st root)
         root-hk (gc/hash-key root)
         ;; decide in reveal order (header first); that is also the sending order.
         ;; `covered` starts as what the receiver holds: it costs nothing in the
         ;; literal comparison and is not sent, but the root always is (C20).
         {:keys [picks]}
         (reduce
          (fn [{:keys [covered picks] :as acc} h]
            (if (and (contains? covered (gc/hash-key h)) (not= root-hk (gc/hash-key h)))
              acc
              (let [entry (store/await (store/s-get st h))
                    item (when literals?
                           (pack/encode-item st h entry
                                             {:max-literal cap :shorter-wins? true
                                              :covered covered :cache cache}))
                    lit (when (and (= :literal (:encoding item))
                                   (not (has-ref? (:body item))))
                          (bin/encode-item {:enc :literal :hash h
                                            :literal {:type (:type item) :body (:body item)}}))]
                (if lit
                  ;; what the receiver holds after the literal is what its own
                  ;; rebuild stores (`:realized`), not the sender's reachable
                  ;; set: the two can differ in shape
                  (let [reach (or (:realized item) #{(gc/hash-key h)})]
                    {:covered (into covered reach)
                     :picks (conj picks {:hash h :enc :literal :bytes lit :covers reach})})
                  {:covered (conj covered (gc/hash-key h))
                   :picks (conj picks {:hash h :enc :node :bytes (node-bytes st h)
                                       :covers #{(gc/hash-key h)}})}))))
          {:covered (set held) :picks []}
          order)
         oversized (into []
                         (comp (filter #(and (= :node (:enc %))
                                             (> (bin/byte-len (:bytes %)) frame-cap)))
                               (map #(hash-map :hash (:hash %)
                                               :len (bin/byte-len (:bytes %)))))
                         picks)]
     (when (and strict-node-cap? (seq oversized))
       (throw (ex-info "a node item is over one frame payload"
                       {:reason :node-too-large :cap frame-cap :oversized oversized})))
     {:items (mapv :bytes picks)
      :encs (mapv :enc picks)
      :hashes (mapv :hash picks)
      :covers (mapv :covers picks)
      :oversized oversized}))))

;; =============================================================================
;; Checking and receiving
;; =============================================================================

;; Moved to the portable `dacite.peer.verify` (M1.2 slice 1, so nbb runs the
;; same check as the JVM). These names stay so callers and the spec keep working.

(def verify-item! verify/verify-item!)
(def receiver verify/receiver)
(def unchecked verify/unchecked)
(def discard-unchecked! verify/discard-unchecked!)
(def accept-item! verify/accept-item!)
(def accept-items! verify/accept-items!)
(def finish! verify/finish!)
