(ns dacite.peer.literal-checks
  "The responder sends literals, and the client acks only what it asked for.
   Spec: docs/spec/peer-v1.md 3.2 (the literal rule), 3.3 and C28 (a literal is
   rebuilt, re-fused and its hash checked), 6.4 and C23 (`ack` is a hint),
   C19 and C20 (the sent-hash record; the root is always sent).

   Two peers over the in-memory transport (`dacite.peer.transport.mem`) with
   what each side sent kept, so a check can read the items on the wire. On the
   JVM (`dacite.peer.literal-test`) and on nbb (`npm run peer:test`). `is` is
   `dacite.store.check`."
  (:require [clojure.set :as set]
            [dacite.peer.client :as client]
            [dacite.peer.client-checks :as cc]
            [dacite.peer.frame :as frame]
            [dacite.peer.items :as items]
            [dacite.peer.link :as link]
            [dacite.peer.msg :as msg]
            [dacite.peer.responder :as responder]
            [dacite.peer.transport.mem :as mem]
            [dacite.rooted.gc :as gc]
            [dacite.store :as store]
            [dacite.store.check :refer [is testing]]
            [dacite.value :as v]
            [dacite.value.types :as types]
            [dacite.wire.binary :as bin]))

;; -----------------------------------------------------------------------------
;; Two peers, and what crossed

(defn- net
  "A responder over `src` and a client with an empty store, one connection.
   `opts`: `:max-message-size` (the channel), and `:literals?` and
   `:max-literal-bytes` for the responder. `:frames` holds what the responder
   wrote, `:msgs` what the client sent."
  [src opts]
  (let [clock (atom 0)
        [ca cb] (mem/connect (select-keys opts [:max-message-size]))
        rl (link/links) cl (link/links)
        frames (atom []) msgs (atom [])
        ropts (link/responder-opts rl)
        copts (link/client-opts cl)
        dst (store/mem-store)
        r (responder/responder
           (merge {:store src :now (fn [] @clock) :literals? (get opts :literals? true)}
                  (select-keys opts [:max-literal-bytes])
                  ropts
                  {:send! (fn [p bs] (swap! frames conj bs) ((:send! ropts) p bs))}))
        c (client/client
           (merge {:store dst :now (fn [] @clock)}
                  copts
                  {:send! (fn [p m] (swap! msgs conj m) ((:send! copts) p m))}))]
    (link/serve! rl r "client" ca)
    (link/open-client-channel! cl c "server" cb)
    {:clock clock :ca ca :r r :c c :src src :dst dst :frames frames :msgs msgs}))

(defn- transfer!
  "Ask for `root` on the client of `net`, run until it is done (at most 400 steps
   of 50 ms), and return `net`."
  [{:keys [clock ca r c] :as n} root]
  (client/request! c root)
  (mem/pump! ca)
  (loop [i 0]
    (when (and (< i 400) (not (client/done? c root)))
      (swap! clock + 50)
      (responder/tick! r)
      (client/tick! c)
      (mem/pump! ca)
      (recur (inc i))))
  n)

(defn- items-sent
  "The items the responder wrote, decoded, in order, one vector per stream, from
   the frames written since the `from`th."
  [frames from]
  (let [readers (atom {})
        out (atom [])]
    (doseq [bs (drop from frames)
            :let [fr (frame/decode-frame bs)]
            :when (= :item-stream (:type fr))]
      (let [rd (get @readers (:stream fr) (frame/reader (:stream fr)))
            [rd' item-bytes] (frame/feed rd fr)]
        (swap! readers assoc (:stream fr) rd')
        (doseq [ib item-bytes] (swap! out conj (first (bin/decode-item-stream ib))))))
    @out))

(defn- hex [h] (store/hash->hex h))

(defn- acks [n]
  (filterv #(= :ack (:type %)) @(:msgs n)))

(defn- ack-hashes [m] (mapv msg/hash-ref-hex (get-in m [:value "hashes"])))

(defn- entry-count [st] (:entries (store/await (store/local-stats st))))

;; -----------------------------------------------------------------------------
;; The checks

(defn cold-fetch-sends-a-literal
  "A client with nothing asks for a small map: the responder sends one literal
   item, not a node item for each of its entries. The client rebuilds it, so it
   ends with the very entries the responder holds (no more: no step of the
   rebuild is kept), and the literal is smaller on the wire than the nodes."
  [_]
  (let [src (store/mem-store)
        root (v/hash (cc/map-of src 12))
        n (transfer! (net src {}) root)
        sent (items-sent @(:frames n) 0)
        nodes (items/encode-value src root {:literals? false})
        reach (gc/mark-reachable src root)]
    (is (client/done? (:c n) root) "the client has the value")
    (is (= [:literal] (mapv :enc sent)) "one item, and it is a literal")
    (is (= (hex root) (hex (:hash (first sent)))) "of the requested root")
    (is (> (count (:items nodes)) 1) "(the value has many node items)")
    (is (< (bin/byte-len (first (:items (items/encode-value src root))))
           (reduce + (map bin/byte-len (:items nodes))))
        "the literal is shorter than the node items")
    (is (= reach (gc/mark-reachable (:dst n) root)) "the client holds every entry of the value")
    (is (= (count reach) (entry-count (:dst n))) "and nothing else")))

(defn a-literal-with-the-wrong-hash-is-rejected
  "A literal that rebuilds to a different value than the hash it claims is a
   verification failure (C28): the client sends a fatal `bad-entry`, ends the
   session, and stores nothing for it."
  [_]
  (let [src (store/mem-store)
        wanted (v/hash (cc/map-of src 4))
        other (v/hash (cc/map-of src 5))
        real (items/literal-bytes src other (frame/max-literal-item))
        forged (bin/encode-item (assoc (first (bin/decode-item-stream real)) :hash wanted))
        out (atom []) closed (atom [])
        dst (store/mem-store)
        c (client/client {:store dst :now (fn [] 0)
                          :send! (fn [_ m] (swap! out conj m))
                          :close! (fn [p] (swap! closed conj p))})
        _ (client/open-session! c "peer")
        _ (client/on-frame! c "peer" (msg/encode-message {:type :hello :stream 0
                                                           :value responder/default-hello}))
        _ (client/request! c wanted)
        sid (:stream (first (filter #(= :get (:type %)) @out)))
        _ (client/on-frame! c "peer" (frame/encode-frame {:type :item-stream :stream sid
                                                           :flags frame/flag-fin :payload forged}))
        err (first (filter #(= :error (:type %)) @out))]
    (is (some? real) "(a literal for the other value)")
    (is (= "bad-entry" (get-in err [:value "code"])) "the client answers bad-entry")
    (is (true? (get-in err [:value "fatal"])) "and it is fatal")
    (is (= 0 (:stream err)) "on stream 0")
    (is (= [:ended] [(client/session-status c "peer")]) "the session is over")
    (is (= ["peer"] @closed) "and closed")
    (is (not (client/done? c wanted)) "the requested value is not done")
    (is (= 0 (entry-count dst)) "and nothing was stored")
    (testing "the same literal under its own hash is accepted"
      (let [dst2 (store/mem-store)
            c2 (client/client {:store dst2 :now (fn [] 0) :send! (fn [_ _])})
            out2 (atom [])
            c2 (assoc c2 :send! (fn [_ m] (swap! out2 conj m)))
            _ (client/open-session! c2 "peer")
            _ (client/on-frame! c2 "peer" (msg/encode-message {:type :hello :stream 0
                                                                :value responder/default-hello}))
            _ (client/request! c2 other)
            sid2 (:stream (first (filter #(= :get (:type %)) @out2)))
            _ (client/on-frame! c2 "peer" (frame/encode-frame {:type :item-stream :stream sid2
                                                                :flags frame/flag-fin :payload real}))]
        (is (client/done? c2 other) "so the rejection was the wrong hash, nothing else")))))

(defn- big-string
  "A string of `len` characters that differs with `i`: it does not compress, and
   it is not one of the values of another key."
  [i len]
  (apply str (map #(char (+ 97 (mod (* % (+ 7 i)) 23))) (range len))))

(defn a-resync-keeps-node-items-where-the-peer-holds-children
  "After a first read, one value of an 8-entry map (1.7 KB, one literal) changes.
   The responder does not send the whole map as a literal again: it sends the
   path to the change as node items, and a literal only for the one new value
   (the peer holds none of its pages). It names no page the peer holds (only the
   root is always sent, C20). That is under half the bytes of the cold read, one
   literal, of a map the same size."
  [_]
  (let [src (store/mem-store)
        v1 (apply v/map src (mapcat (fn [i] [(str "k" i) (big-string i 200)]) (range 8)))
        v2 (v/assoc v1 "k1" (big-string 99 200))
        r1 (v/hash v1) r2 (v/hash v2)
        n (transfer! (net src {}) r1)
        cold-frames (count @(:frames n))
        cold-items (items-sent @(:frames n) 0)
        held (gc/mark-reachable src r1)
        _ (transfer! n r2)
        resync (items-sent @(:frames n) cold-frames)
        size (fn [its] (reduce + (map #(bin/byte-len (bin/encode-item %)) its)))]
    (is (client/done? (:c n) r2) "the client has the changed value")
    (is (empty? (set/difference (gc/mark-reachable (:dst n) r2) (gc/mark-reachable src r2)))
        "and no entry the responder does not hold")
    (is (= [:literal] (mapv :enc cold-items)) "a cold read is one literal")
    (is (>= (count (filter #(= :node (:enc %)) resync)) 2) "the re-sync has node items")
    (is (< (count resync) 4) "(a few)")
    (is (every? #(or (= (hex r2) (hex (:hash %))) (not (contains? held (hex (:hash %))))) resync)
        "no item names a page the peer holds, but the root")
    (is (< (* 2 (size resync)) (size cold-items))
        "under half the bytes of the cold read (the changed map has the same size)")))

(defn the-root-is-sent-even-when-the-peer-holds-all-of-it
  "`:held` never hides the root (C20): a `get` of a value the peer holds gets one
   item, the root, as a node item."
  [_]
  (let [src (store/mem-store)
        root (v/hash (cc/map-of src 8))
        again (items/encode-value src root {:held (gc/mark-reachable src root)})]
    (is (= [(hex root)] (mapv hex (:hashes again))) "one item, the root")
    (is (= [:node] (:encs again)) "a node item")))

(defn acks-name-only-the-requested-roots
  "The client acks the hash it asked for, once, and not every page it stored. A
   read of a value in many node items (a responder with `:literals? false`) and a
   read that is one literal both give one ack of one hash; a re-sync gives one more
   for its own root."
  [_]
  (let [src (store/mem-store)
        v1 (cc/map-of src 4)
        v2 (v/assoc v1 "key 1" "changed")
        r1 (v/hash v1) r2 (v/hash v2)
        pages (transfer! (net src {:literals? false}) r1)
        pages-items (items-sent @(:frames pages) 0)
        lit (transfer! (net src {}) r1)
        _ (transfer! lit r2)]
    (is (every? #(= :node (:enc %)) pages-items) "(that responder sent only node items)")
    (is (> (count pages-items) 3) "(several of them)")
    (is (> (entry-count (:dst pages)) 3) "(and the client stored as many pages)")
    (is (= [[(hex r1)]] (mapv ack-hashes (acks pages))) "one ack, of the root, for the many pages")
    (is (= [[(hex r1)] [(hex r2)]] (mapv ack-hashes (acks lit)))
        "with literals, an ack per requested root")
    (is (every? #(= 1 (count (ack-hashes %))) (acks lit)) "each of one hash")))

(defn a-literal-records-every-node-it-realizes
  "The responder's sent-hash record (C19) holds each node a literal gave the
   peer, not only the literal's root, so later `get`s skip them."
  [_]
  (let [src (store/mem-store)
        root (v/hash (cc/map-of src 12))
        n (transfer! (net src {}) root)
        record (get-in @(:state (:r n)) [:sessions "client" :record :set])]
    (is (= 1 (count (items-sent @(:frames n) 0))) "(one literal)")
    (is (= (gc/mark-reachable (:dst n) root) record)
        "the record is the nodes the client stored: every one, and no other")))

(defn- item-sizes [e] (mapv bin/byte-len (:items e)))

(defn a-value-over-the-cap-is-node-items-with-small-literals
  "A 30-entry map is one 1,492-byte literal. With the cap at 1,024 it is not:
   the root is a node item, and the parts of it that fit the cap are literals, none
   over the cap. The items still reveal all of the value."
  [_]
  (let [src (store/mem-store)
        root (v/hash (cc/map-of src 30))
        e (items/encode-value src root {:max-literal-bytes 1024})
        lits (keep-indexed (fn [i enc] (when (= :literal enc) i)) (:encs e))]
    (is (= :node (first (:encs e))) "the root is a node item")
    (is (= (hex root) (hex (first (:hashes e)))) "(the first item is the root)")
    (is (seq lits) "the small missing subtrees are literals")
    (is (every? #(<= % 1024) (map (vec (item-sizes e)) lits)) "none over the cap")
    (is (= (gc/mark-reachable src root) (reduce into #{} (:covers e))) "and the items cover the whole value")))

(defn a-value-under-the-cap-is-a-literal
  "A 12-entry map (a 610-byte literal) under the default cap (4,096) is one literal. The cap is a limit on
   the whole literal item: at its size it is a literal, a byte under it is not;
   a nil cap leaves only the frame payload."
  [_]
  (let [src (store/mem-store)
        root (v/hash (cc/map-of src 12))
        e (items/encode-value src root)
        size (first (item-sizes e))]
    (is (= 4096 items/default-max-literal-bytes) "the default is 4,096")
    (is (= [:literal] (:encs e)) "one literal")
    (is (<= size items/default-max-literal-bytes) "under the default cap")
    (is (= [:literal] (:encs (items/encode-value src root {:max-literal-bytes size})))
        "a cap of exactly its size still sends it")
    (is (not= [:literal] (:encs (items/encode-value src root {:max-literal-bytes (dec size)})))
        "a cap one byte under does not")
    (is (= [:literal] (:encs (items/encode-value src root {:max-literal-bytes nil}))) "nil: the frame limit only")))

(defn a-large-value-is-node-items-by-default
  "An 85-entry map would be a 4,187-byte literal, over the default cap of 4,096: the
   root is a node item and only its small subtrees are literals, so the value
   streams, resumes and dedups page by page."
  [_]
  (let [src (store/mem-store)
        root (v/hash (cc/map-of src 85))
        e (items/encode-value src root)
        lits (keep-indexed (fn [i enc] (when (= :literal enc) i)) (:encs e))]
    (is (= :node (first (:encs e))) "the root is a node item")
    (is (seq lits) "with literals for small subtrees")
    (is (every? #(<= % items/default-max-literal-bytes) (map (vec (item-sizes e)) lits)) "none over the cap")
    (is (= (gc/mark-reachable src root) (reduce into #{} (:covers e))) "and the items cover the whole value")))

(defn the-responder-cap-option-flips-the-behavior
  "`:max-literal-bytes` on the responder is honored on the wire: a 12-entry map
   (a 610-byte literal) is one literal by default and with a cap of 1,024, and
   node items and small literals with a cap of 512. The client verifies and
   stores the same value either way."
  [_]
  (let [src (store/mem-store)
        root (v/hash (cc/map-of src 12))
        run (fn [opts] (let [n (transfer! (net src opts) root)]
                         {:n n :encs (mapv :enc (items-sent @(:frames n) 0))}))
        dflt (run {})
        small (run {:max-literal-bytes 512})]
    (is (= [:literal] (:encs dflt)) "by default: one literal")
    (is (= :node (first (:encs small))) "with a cap of 512: the root is a node item")
    (is (some #{:literal} (:encs small)) "and small subtrees are literals")
    (is (every? #(client/done? (:c (:n %)) root) [dflt small]) "both clients have the value")
    (is (= (gc/mark-reachable (:dst (:n dflt)) root) (gc/mark-reachable (:dst (:n small)) root))
        "the same entries")))

;; -----------------------------------------------------------------------------
;; Mixed shapes: what a literal gives the receiver

#?(:clj
(do
(defn- line [i] (str "line " i ": the quick brown fox jumps"))

(defn- versions
  "[store values]: a vector of `n` lines built in one go, then `k` edits, each
   a `conj` run, an `assoc` or two, picked by `seed`; every version is built in
   the one store. A hash does not depend on the shape of its tree, and a store
   keeps the entry of the last build that wrote it, so a value built before a
   later edit can have another shape in the sender's store than the receiver's
   rebuild gives it."
  [seed n k]
  (let [rnd (java.util.Random. seed)
        src (store/mem-store)
        v1 (apply v/vector src (map line (range n)))]
    [src (loop [acc [v1] cur v1 j 0]
           (if (= j k)
             acc
             (let [nv (case (.nextInt rnd 3)
                        0 (v/assoc cur (.nextInt rnd (count cur)) (str "chg" j))
                        1 (reduce (fn [a i] (v/conj a (line (+ 1000 i)))) cur
                                  (range (inc (.nextInt rnd 40))))
                        2 (v/assoc (v/assoc cur 0 "first") (dec (count cur)) "last"))]
               (recur (conj acc nv) nv (inc j)))))]))

(defn- dangling
  "Hex keys reachable from `root` in `st` with no entry stored."
  [st root]
  (loop [q [root] seen #{} missing #{}]
    (if (empty? q)
      missing
      (let [x (peek q) q (pop q) k (gc/hash-key x)]
        (if (contains? seen k)
          (recur q seen missing)
          (if-let [e (store/await (store/s-get st x))]
            (recur (into q (types/child-hashes e)) (conj seen k) missing)
            (recur q (conj seen k) (conj missing k))))))))

(defn- session
  "One session of `get`s of `roots` over `src` as the responder plans them
   (`items/encode-value` with what the session has sent as `:held`, the cap off),
   received by a real receiver: for each root, the hex keys the responder
   credited the receiver with and the receiver does not store, and those under
   the root that are not stored."
  [src roots]
  (loop [rx (items/receiver) held #{} rs roots out []]
    (if (empty? rs)
      out
      (let [e (items/encode-value src (first rs) {:held held :max-literal-bytes nil})
            rx (items/accept-items! rx (mapv #(first (bin/decode-item-stream %)) (:items e)))
            credited (reduce into #{} (:covers e))
            stored (:store rx)]
        (recur rx (into held credited) (rest rs)
               (conj out {:over (remove #(some? (store/await (store/s-get stored (gc/->hash %)))) credited)
                          :dangling (dangling stored (first rs))}))))))

(def ^:private shape-trials
  "[seed n k]: values built in one store with edits after them (see `versions`).
   On a responder that credits the receiver with the sender's reachable set,
   these send a literal whose sender-side tree has nodes the receiver's rebuild
   does not store (a string inline there), and a later `get` in the session
   skips them."
  [[2 90 4] [5 90 4]])
)) ; JVM only: see `a-literal-is-credited-only-with-what-the-receiver-stores`

(defn a-literal-is-credited-only-with-what-the-receiver-stores
  "Seeded trials of a literal and then a follow-up `get` in one session, with
   values whose trees have different shapes in the sender's store than the
   receiver's rebuild (`versions`). The responder credits the receiver with what
   the literal realizes there, never more: nothing credited is missing from the
   receiver's store, and no value is left with an entry that is not stored under
   it. A responder that credits the sender's reachable set fails the trials
   that have a shape mismatch.

   JVM only: the trials are 90-element vectors, which nbb hashes at
   about 6 KB a second (a trial takes seconds). The cheap check that runs on both
   is `a-literal-records-every-node-it-realizes`."
  [_]
  #?(:clj
     (doseq [[seed n k] shape-trials
             :let [[src vs] (versions seed n k)
                   res (session src (mapv v/hash (drop 3 vs)))]]
       (testing (str "seed " seed ", " n " lines, " k " edits")
         (is (every? #(empty? (:over %)) res) "nothing credited is missing from the receiver")
         (is (every? #(empty? (:dangling %)) res) "no entry is left dangling")))
     :cljs nil))

(defn- bare-client
  "A client with an empty store and an open session named peer that nothing
   answers: its messages are in `:out`. Feed it frames with `client/on-frame!`."
  []
  (let [out (atom [])
        dst (store/mem-store)
        c (client/client {:store dst :now (fn [] 0) :send! (fn [_ m] (swap! out conj m))})]
    (client/open-session! c "peer")
    (client/on-frame! c "peer" (msg/encode-message {:type :hello :stream 0 :value responder/default-hello}))
    {:c c :out out :dst dst}))

(defn- serve!
  "`request!` `root` on `bare` and answer its `get` with the `items` (bytes) as
   one stream."
  [{:keys [c out]} root items]
  (client/request! c root)
  (let [sid (:stream (last (filter #(= :get (:type %)) @out)))]
    (doseq [fr (frame/chunk-items sid items {:max-frame-bytes frame/max-frame})]
      (client/on-frame! c "peer" fr))))

(defn done-needs-the-roots-tree
  "A root that is verified and stored is not done while the tree under it is not
   there. A peer that sends a map's header and its tree root and none of what is
   under it is not serving the map: the client is not done, and does not ask that
   peer again. The same stream with every item is done. And a value that loses an
   entry under its tree root is no longer done when it is asked for again."
  [_]
  (let [src (store/mem-store)
        root (v/hash (cc/map-of src 12))
        all (:items (items/encode-value src root {:literals? false}))
        whole (bare-client)
        partial (bare-client)]
    (is (> (count all) 10) "(the map has many items)")
    (serve! partial root (take 2 all))
    (is (not (client/done? (:c partial) root)) "the header and its tree root alone are not done")
    (is (= 1 (count (filter #(= :get (:type %)) @(:out partial)))) "and the peer is not asked again")
    (serve! whole root all)
    (is (client/done? (:c whole) root) "every item: done")
    (let [page (first (types/child-hashes (store/await (store/s-get (:dst whole) root))))
          child (first (types/child-hashes (store/await (store/s-get (:dst whole) page))))]
      (store/await (store/s-delete (:dst whole) child))
      (is (not= :done (client/request! (:c whole) root)) "a lost entry: not done on the next request"))))

(def checks
  {"cold-fetch-sends-a-literal" cold-fetch-sends-a-literal
   "a-literal-with-the-wrong-hash-is-rejected" a-literal-with-the-wrong-hash-is-rejected
   "a-resync-keeps-node-items-where-the-peer-holds-children"
   a-resync-keeps-node-items-where-the-peer-holds-children
   "acks-name-only-the-requested-roots" acks-name-only-the-requested-roots
   "a-literal-records-every-node-it-realizes" a-literal-records-every-node-it-realizes
   "the-root-is-sent-even-when-the-peer-holds-all-of-it"
   the-root-is-sent-even-when-the-peer-holds-all-of-it
   "a-literal-is-credited-only-with-what-the-receiver-stores"
   a-literal-is-credited-only-with-what-the-receiver-stores
   "done-needs-the-roots-tree" done-needs-the-roots-tree
   "a-value-over-the-cap-is-node-items-with-small-literals"
   a-value-over-the-cap-is-node-items-with-small-literals
   "a-value-under-the-cap-is-a-literal" a-value-under-the-cap-is-a-literal
   "a-large-value-is-node-items-by-default" a-large-value-is-node-items-by-default
   "the-responder-cap-option-flips-the-behavior"
   the-responder-cap-option-flips-the-behavior})
