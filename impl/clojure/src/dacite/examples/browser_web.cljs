(ns dacite.examples.browser-web
  "Value Browser page (M6.4).

   Compile from the repo root:

     npm run browser:build

   The example server mounts `examples/web` at `/app/`, so the local page
   is http://127.0.0.1:8080/app/browser/ . The intended public path is
   https://dacite.io/browser . This page does not deploy that host.

   The field takes `dacite://<host>#urn:dacite:<hex>`, or `dacite://<host>`
   together with `urn:dacite:<hex>`. The host is the operator's name for
   the peer. The fragment is the content name. It is not requested as an
   HTTP path.

   Introduce is a separate step: the slice-3 room (`signal` and `room`)
   or a pasted answer. `npx dacite` prints this page with `signal`,
   `room`, and its `/signal` token in the URL fragment
   (docs/design/packaging.md §P1). The page keeps the token in
   `sessionStorage` (a reload still has it), strips it from the address
   bar, and sends it as the WebSocket subprotocol `dacite.token.<token>`,
   only to a relay on this page's own host (`dacite.examples.page-token`;
   `localhost`, `127.0.0.1`, and `[::1]` count as one host). `signal` and `room` in the
   query still work for the dev relay, which takes no token. Fetch then does one peer-v1 `get` of that hash.
   A later paste of another hash for the same name reuses the channel
   when it is still up. Entries are verified before they are stored.
   The page shows the hash, the entry count, and the verification status.

   Then the tree (M6.5, `dacite.examples.value-view`): one row per stored
   entry, starting at the fetched hash. ▸ opens a row's children one hash
   at a time; each is read with `client/request!`, a `get` to the same
   peer when the page does not hold it. Clicking a row's name shows that
   entry in the raw/hex pane: its EDN and its stored bytes.

   The explorer layout (the default; `dacite.examples.value-explorer`)
   shows the value itself: a tree named by keys and positions, a detail
   pane for the selection (split into key and value when the key is a
   collection), and a nav bar of the path from the original root. A
   subvalue chosen in the detail pane, or a nav bar segment, becomes the
   explorer's root. The storage tree above is the other layout, behind a
   toggle. After a verified Fetch every reachable entry is copied into an
   in-memory store so the explorer reads synchronously."
  (:require [clojure.string :as str]
            [dacite.examples.browser :as uri]
            [dacite.examples.page-token :as page]
            [dacite.examples.value-explorer :as vx]
            [dacite.examples.value-view :as vv]
            [dacite.peer.client :as client]
            [dacite.peer.link :as link]
            [dacite.peer.msg :as msg]
            [dacite.peer.transport :as t]
            [dacite.peer.transport.browser :as rtc]
            [dacite.peer.verify :as verify]
            [dacite.rooted.gc :as gc]
            [dacite.store :as store]
            [dacite.store.chain :as chain]
            [dacite.store.idb :as idb]
            [dacite.value :as v]
            [dacite.value.types :as types]
            [goog.object :as gobj]))

(def db-name
  "IndexedDB database for entries this page has verified."
  "dacite-value-browser")

(def ^:private error-text
  {:empty "paste a dacite:// URI"
   :not-dacite "the peer is dacite://<host>"
   :has-path "the value is the fragment, urn:dacite:<hex>"
   :has-port "the host is a name"
   :has-user "the host is a name"
   :has-query "the host is a name"
   :bad-host "the host is a name"
   :bad-urn "the value is urn:dacite:<hex>"
   :algorithm "the URN carries no algorithm name"
   :mismatch "the fragment and the URN differ"})

(defonce !ui
  (atom {:store nil
         :client nil
         :links nil
         :rtc nil
         :timer nil
         :errors nil
         :host nil
         :connects 0
         :gets 0
         :phase :idle
         :token nil
         :entries (atom {})
         :xroot nil
         :xstate nil
         :explorer-gen 0
         :selected nil
         :busy? false}))

(defn- by-id [id]
  (.getElementById js/document id))

(defn- set-text! [id s]
  (when-let [el (by-id id)]
    (set! (.-textContent el) (str s))))

(defn- set-attr! [id k v]
  (when-let [el (by-id id)]
    (.setAttribute el k (str v))))

(defn- field [id]
  (let [el (by-id id)]
    (if el (str/trim (or (.-value el) "")) "")))

(defn- err-text [e]
  (let [reason (:reason (ex-data e))
        msg (or (ex-message e) (.-message e) (str e))]
    (if reason (str msg " (" (name reason) ")") msg)))

(defn- reason-text [reason]
  (or (error-text reason) (name reason)))

(defn- render-counts! []
  (let [{:keys [connects gets]} @!ui]
    (set-attr! "status" "data-connects" connects)
    (set-attr! "status" "data-gets" gets)))

(defn- show-name! [{:keys [host fragment from] hex :hash}]
  (set-text! "peer" (or host "—"))
  (set-attr! "peer" "data-name" (or host ""))
  (set-text! "hash" (or hex "—"))
  (set-attr! "hash" "data-hash" (or hex ""))
  (set-attr! "hash" "data-from" (if from (name from) ""))
  (set-text! "fragment" (or fragment "—")))

(declare clear-tree!)

(declare clear-explorer!)

(defn- clear-result! []
  (clear-tree!)
  (clear-explorer!)
  (set-text! "entries" "—")
  (set-text! "verified" "—")
  (set-attr! "entries" "data-count" "")
  (set-attr! "verified" "data-count" ""))

(defn- token-for
  "The token to send to the relay at `signal`: only to one on this page's
   own host (`dacite.examples.page-token`), never to another relay."
  [signal]
  (page/token-for (:token @!ui) signal))

(defn- prefill! []
  (swap! !ui assoc :token (page/take-token!))
  (doseq [id ["signal" "room"]]
    (when-let [v (page/page-param id)]
      (when-let [el (by-id id)]
        (set! (.-value el) v)))))

(defn- poll! [pred ms limit]
  (js/Promise.
   (fn [resolve reject]
     (letfn [(step [i]
               (try
                 (cond
                   (pred) (resolve i)
                   (>= i limit)
                   (reject (ex-info "timed out" {:reason :timeout :steps i}))
                   :else (js/setTimeout #(step (inc i)) ms))
                 (catch :default e (reject e))))]
       (step 0)))))

(defn- tap-channel
  "Deliver each frame to `f`, then to the peer client."
  [ch f]
  (reify t/IChannel
    (channel-name [_] (t/channel-name ch))
    (send! [_ bs] (t/send! ch bs))
    (on-message! [_ g]
      (t/on-message! ch (fn [bs]
                          (f bs)
                          (g bs))))
    (on-close! [_ g] (t/on-close! ch g))
    (buffered-amount [_] (t/buffered-amount ch))
    (max-message-size [_] (t/max-message-size ch))
    (max-frame-limit [_] (t/max-frame-limit ch))
    (channel-open? [_] (t/channel-open? ch))
    (close! [_] (t/close! ch))))

(defn- note-incoming!
  "Record a non-fatal `error` code for the hash on that stream. The
   code is the one peer-v1 already sends (`unknown-hash` and the rest).
   Item frames are ignored."
  [c peer-id errors bs]
  (when (and bs (pos? (.-length bs)) (= 7 (aget bs 0)))
    (try
      (let [{:keys [type stream value]} (msg/decode-message bs)]
        (when (and (= type :error)
                   (number? stream)
                   (pos? stream)
                   (not (get value "fatal")))
          (when-let [h (get-in @(:state c) [:sessions peer-id :streams stream :hash])]
            (swap! errors assoc (gc/hash-key h) (get value "code")))))
      (catch :default _ nil))))

(defn- check-reachable!
  "How many nodes are reachable from `root`. Each one must already have
   passed verification. The walk is `s-get` and `child-hashes`, the same
   set the nbb peer counts with `gc/mark-reachable`."
  [st root]
  (letfn [(step [queue live n]
            (if (pos? (count queue))
              (let [h (nth queue 0)
                    queue (subvec queue 1)
                    hk (gc/hash-key h)]
                (if (or (nil? h) (contains? live hk))
                  (step queue live n)
                  (chain/then
                   (verify/checked? st h)
                   (fn [ok]
                     (when-not ok
                       (throw (ex-info "an entry was stored without passing verification"
                                       {:reason :bad-entry :hash hk})))
                     (chain/then
                      (store/s-get st h)
                      (fn [node]
                        (when (nil? node)
                          (throw (ex-info "a reachable entry is missing"
                                          {:reason :missing :hash hk})))
                        (step (into queue
                                    (remove nil?)
                                    (or (types/child-hashes node) []))
                              (conj live hk)
                              (inc n))))))))
              n))]
    (step [root] #{} 0)))

(defn- hello? [c host]
  (some? (get-in @(:state c) [:sessions host :hello])))

(defn- session-up? [host]
  (let [{:keys [client phase]} @!ui]
    (and (= phase :open)
         (= host (:host @!ui))
         (some? client)
         (= :open (client/session-status client host))
         (hello? client host))))

(defn- drop-channel! []
  (let [{:keys [timer rtc client host]} @!ui]
    (when timer (js/clearInterval timer))
    (when (and client host)
      (try (client/close-session! client host) (catch :default _ nil)))
    (when (and rtc (:conn rtc))
      (try
        (when (t/connection-open? (:conn rtc))
          (t/close-connection! (:conn rtc)))
        (catch :default _ nil))))
  (swap! !ui assoc :timer nil :rtc nil :client nil :links nil :errors nil
         :host nil :phase :idle)
  (render-counts!))

(defn- fail! [e]
  (when (= :connecting (:phase @!ui))
    (drop-channel!))
  (let [data (ex-data e)
        code (:code data)
        reason (:reason data)
        msg (ex-message e)
        shown (cond
                code code
                (and (string? msg) (pos? (count msg))) msg
                reason (name reason)
                :else (err-text e))]
    (set-attr! "status" "data-code" (or code (if reason (name reason) "failed")))
    (set-text! "status" (str "failed: " shown))
    (js/console.log "status" (str "failed: " shown))))

(defn- attach! [host]
  (let [{:keys [links client rtc errors]} @!ui
        opened (t/open-channel! (:conn rtc) t/peer-channel)]
    (-> (js/Promise.resolve opened)
        (.then (fn [ch]
                 (link/attach-client!
                  links client host
                  (tap-channel ch #(note-incoming! client host errors %))
                  :offerer)
                 (poll! #(hello? client host) 25 800)))
        (.then (fn [_]
                 (swap! !ui assoc :phase :open :host host)
                 (render-counts!)
                 :open)))))

(defn- open-room! [host signal room]
  (let [st (:store @!ui)
        links (link/links)
        errors (atom {})
        c (client/client (merge {:store st :now #(.now js/Date)}
                                (link/client-opts links)))
        timer (js/setInterval #(client/tick! c) 25)
        rtc-peer (rtc/create-peer :offerer {:ice-servers []
                                            :ws {:url signal :room room
                                                 :token (token-for signal)}})]
    (swap! !ui assoc
           :links links
           :client c
           :errors errors
           :timer timer
           :rtc rtc-peer
           :host host
           :phase :connecting
           :connects (inc (:connects @!ui)))
    (render-counts!)
    (set-text! "status" "connecting…")
    (-> (:signaling rtc-peer)
        (.catch (fn [e]
                  ;; Our own relay refuses an upgrade with no token (401);
                  ;; a browser only sees the socket fail.
                  (throw (if (and (page/own-host? signal)
                                  (nil? (token-for signal))
                                  (#{:signaling-error :closed} (:reason (ex-data e))))
                           (ex-info "no /signal token: open the URL npx dacite printed"
                                    {:reason :no-token :code "no-token"})
                           e))))
        (.then (fn [_] (attach! host))))))

(defn- read-signal [text]
  (let [v (js->clj (js/JSON.parse text) :keywordize-keys true)]
    (if (map? v)
      v
      (throw (ex-info "the pasted answer is not a signal map"
                      {:reason :bad-signaling})))))

(defn- open-pasted! [host answer-text]
  (let [rtc-peer (:rtc @!ui)
        remote (read-signal answer-text)
        st (:store @!ui)
        links (link/links)
        errors (atom {})
        c (client/client (merge {:store st :now #(.now js/Date)}
                                (link/client-opts links)))
        timer (js/setInterval #(client/tick! c) 25)]
    (swap! !ui assoc
           :links links
           :client c
           :errors errors
           :timer timer
           :host host
           :phase :connecting)
    (render-counts!)
    (set-text! "status" "connecting…")
    (-> ((:set-remote! rtc-peer) remote)
        (.then (fn [_] (attach! host))))))

(defn- room-filled? []
  (let [signal (field "signal")
        room (field "room")]
    (when (and (pos? (count signal)) (pos? (count room)))
      [signal room])))

(defn- ensure-channel! [host]
  (cond
    (session-up? host)
    (js/Promise.resolve :reused)

    (and (= :open (:phase @!ui))
         (:host @!ui)
         (not= host (:host @!ui)))
    (js/Promise.reject
     (ex-info "the open channel names a different peer" {:reason :other-peer}))

    (= :connecting (:phase @!ui))
    (js/Promise.reject (ex-info "the channel is still opening" {:reason :busy}))

    (= :offering (:phase @!ui))
    (js/Promise.reject (ex-info "the offer is not ready" {:reason :busy}))

    (= :have-offer (:phase @!ui))
    (let [answer (field "answer")]
      (if (pos? (count answer))
        (open-pasted! host answer)
        (js/Promise.reject
         (ex-info "paste the answer" {:reason :introduce}))))

    (room-filled?)
    (let [[signal room] (room-filled?)]
      (open-room! host signal room))

    :else
    (js/Promise.reject
     (ex-info "introduce the peer with a room token, or paste the answer"
              {:reason :introduce}))))

(defn- get-hash!
  "One peer-v1 `get` of `hex` from `host` over the open session, resolved
   when it is received, verified, and stored. A hash already had resolves
   at once (`client/request!` answers `:done`; no frame is sent)."
  [host hex]
  (let [c (:client @!ui)
        h (store/hex->hash hex)
        errors (:errors @!ui)]
    (when-not c
      (throw (ex-info "no open channel: Fetch again" {:reason :no-session})))
    (when errors (swap! errors dissoc hex))
    (-> (chain/native (client/request! c h))
        (.then (fn [outcome]
                 (when-not (#{:requested :done} outcome)
                   (throw (ex-info "the get was not sent" {:reason :unserved})))
                 (when (= :requested outcome)
                   (swap! !ui update :gets inc)
                   (render-counts!))
                 (poll! (fn []
                          (when (= :ended (client/session-status c host))
                            (throw (ex-info "the session ended"
                                            {:reason :session-ended})))
                          (when-let [code (when errors (get @errors hex))]
                            (throw (ex-info code {:reason :peer-error :code code})))
                          (client/done? c h))
                        25 800))))))

;; -----------------------------------------------------------------------------
;; The tree (M6.5): one row per entry, children opened one hash at a time.
;; What a row says is `dacite.examples.value-view`; this is reads and DOM.
;; -----------------------------------------------------------------------------

(defn- el [tag attrs & kids]
  (let [e (.createElement js/document tag)]
    (doseq [[k v] attrs]
      (if (= k :text)
        (set! (.-textContent e) (str v))
        (.setAttribute e (name k) (str v))))
    (doseq [k kids :when k]
      (.appendChild e k))
    e))

(defn- read-entry!
  "The verified entry stored under `hex`, read from the page's store after
   `get-hash!`: a Promise of `[type data]`."
  [hex]
  (if-let [e (get @(:entries @!ui) hex)]
    (js/Promise.resolve e)
    (-> (get-hash! (:host @!ui) hex)
        (.then (fn [_]
                 (let [st (:store @!ui)
                       h (store/hex->hash hex)]
                   (chain/native
                    (chain/then (verify/checked? st h)
                                (fn [ok]
                                  (when-not ok
                                    (throw (ex-info "an entry was stored without passing verification"
                                                    {:reason :bad-entry :hash hex})))
                                  (store/s-get st h)))))))
        (.then (fn [e]
                 (when (nil? e)
                   (throw (ex-info "the entry is missing" {:reason :missing :hash hex})))
                 (swap! (:entries @!ui) assoc hex e)
                 e)))))

(def ^:private max-text-rounds
  "Rounds of page reads for one string's text; past this, its count shows."
  32)

(defn- text-for!
  "A Promise of the text of the `string` entry `e` (its pages read one round
   at a time), or nil when `e` is not a string or the text stays unread."
  [e]
  (letfn [(step [n]
            (let [r (vv/text-of #(get @(:entries @!ui) %) e)]
              (cond
                (nil? r) (js/Promise.resolve nil)
                (:text r) (js/Promise.resolve (:text r))
                (>= n max-text-rounds) (js/Promise.resolve nil)
                :else (-> (js/Promise.all (clj->js (map read-entry! (:need r))))
                          (.then (fn [_] (step (inc n))))))))]
    (step 0)))

(defn- show-raw!
  "The raw/hex pane: the entry the tree is showing, as EDN and as bytes."
  [hex e]
  (let [{:keys [type edn size] dump :hex :as w} (vv/view hex e)]
    (swap! !ui assoc :selected (:hash w))
    (set-text! "raw-hash" (:hash w))
    (set-attr! "raw-hash" "data-hash" (:hash w))
    (set-text! "raw-type" type)
    (set-text! "raw-size" size)
    (set-attr! "raw-size" "data-size" size)
    (set-text! "raw-edn" edn)
    (set-text! "raw-hex" dump)
    (doseq [row (array-seq (.querySelectorAll js/document "#tree li.node"))]
      (if (= (.getAttribute row "data-hash") (:hash w))
        (.add (.-classList row) "selected")
        (.remove (.-classList row) "selected")))))

(declare node-row)

(defn- tree-fail!
  "Show a tree error in `#tree-status`, apart from the Fetch status: a
   verified Fetch stays verified when its tree cannot be drawn."
  [e]
  (let [msg (ex-message e)
        shown (if (and (string? msg) (pos? (count msg))) msg (err-text e))]
    (set-attr! "tree-status" "data-code" "failed")
    (set-text! "tree-status" (str "tree failed: " shown))
    (js/console.log "tree-status" (str "tree failed: " shown))))

(defn- tree-ok!
  "Clear `#tree-status` after a successful render or a successful open,
   including a retry after a failed one."
  []
  (set-attr! "tree-status" "data-code" "shown")
  (set-text! "tree-status" ""))

(defn- open-row!
  "Open `row` (the entry `e`): its children, each hash read before its row
   is built, in order. A click while the row is loading does nothing (its
   toggle is disabled), and a load after a failed one starts from an empty
   list, so the children are never added twice. A failed open hides the
   empty list. A successful open, including a retry, clears `#tree-status`."
  [row e]
  (let [kids (.querySelector row "ul.kids")
        toggle (.querySelector row "button.toggle")
        state (.getAttribute row "data-state")]
    (cond
      (= "loading" state) (js/Promise.resolve nil)
      (= "open" state)
      (do (.setAttribute row "data-state" "closed")
          (set! (.-hidden kids) true)
          (set! (.-textContent toggle) "▸")
          (.setAttribute toggle "aria-expanded" "false")
          (js/Promise.resolve nil))
      :else
      (do
        (set! (.-hidden kids) false)
        (set! (.-textContent toggle) "▾")
        (.setAttribute toggle "aria-expanded" "true")
        (if (= "true" (.getAttribute row "data-loaded"))
          (do (.setAttribute row "data-state" "open")
              (tree-ok!)
              (js/Promise.resolve nil))
          (do
            (.setAttribute row "data-state" "loading")
            (set! (.-disabled toggle) true)
            (set! (.-textContent kids) "")
            (-> (reduce (fn [p child]
                          (.then p (fn [_]
                                     (if (:literal child)
                                       (.appendChild kids (el "li" {:class "leaf" :data-label (:label child)}
                                                              (el "span" {:class "label" :text (:label child)})
                                                              (el "span" {:class "literal" :text (:literal child)})))
                                       (.then (node-row (:label child) (:hash child))
                                              #(.appendChild kids %))))))
                        (js/Promise.resolve nil)
                        (vv/children e))
                (.then (fn [_]
                         (.setAttribute row "data-loaded" "true")
                         (.setAttribute row "data-state" "open")
                         (set! (.-disabled toggle) false)
                         (tree-ok!)))
                (.catch (fn [err]
                          (set! (.-textContent kids) "")
                          (set! (.-hidden kids) true)
                          (.setAttribute row "data-state" "failed")
                          (set! (.-textContent toggle) "▸")
                          (.setAttribute toggle "aria-expanded" "false")
                          (set! (.-disabled toggle) false)
                          (throw err))))))))))

(defn- node-row
  "A Promise of the row for the entry `hex`, labelled `label`: a toggle
   that opens its children, its type and summary, and a button that shows
   it in the raw/hex pane."
  [label hex]
  (-> (read-entry! hex)
      (.then (fn [e] (.then (text-for! e) (fn [text] [e text]))))
      (.then (fn [[e text]]
               (let [{:keys [type summary children]} (vv/view hex e text)
                     toggle (el "button" {:type "button" :class "toggle"
                                          :aria-expanded "false" :text (if (seq children) "▸" "·")})
                     show (el "button" {:type "button" :class "show" :title hex}
                              (el "span" {:class "label" :text label})
                              (el "span" {:class "type" :text type}))
                     row (el "li" {:class "node" :data-hash hex :data-type type :data-label label
                                   :data-state "closed"}
                             toggle show
                             (el "span" {:class "summary" :text summary})
                             (el "span" {:class "short hex" :text (subs hex 0 12)})
                             (let [u (el "ul" {:class "kids"})] (set! (.-hidden u) true) u))]
                 (when-not (seq children) (set! (.-disabled toggle) true))
                 (.addEventListener toggle "click"
                                    (fn [ev]
                                      (.preventDefault ev)
                                      (-> (open-row! row e) (.catch tree-fail!))))
                 (.addEventListener show "click"
                                    (fn [ev]
                                      (.preventDefault ev)
                                      (show-raw! hex e)))
                 row)))))

(defn- clear-tree! []
  (when-let [t (by-id "tree")] (set! (.-textContent t) ""))
  (doseq [id ["raw-hash" "raw-type" "raw-size" "raw-edn" "raw-hex"]]
    (set-text! id ""))
  (set-attr! "raw-hash" "data-hash" "")
  (set-attr! "tree-status" "data-code" "")
  (set-text! "tree-status" "")
  (swap! !ui assoc :entries (atom {}) :selected nil))

(defn- render-tree!
  "The tree of the fetched value, its root row shown in the raw/hex pane.
   An error shows in `#tree-status`, never in the Fetch status."
  [hex]
  (clear-tree!)
  (set-attr! "tree-status" "data-code" "loading")
  (-> (js/Promise.resolve nil)
      (.then (fn [_] (node-row "value" hex)))
      (.then (fn [row]
               (.appendChild (by-id "tree") row)
               (show-raw! hex (get @(:entries @!ui) hex))
               (tree-ok!)))
      (.catch tree-fail!)))

;; -----------------------------------------------------------------------------
;; Explorer layout

(defn- copy-reachable!
  "A Promise of a mem-store holding every entry reachable from `root` in
   the page's store `st` (all verified by the Fetch), so the explorer can
   read the value synchronously. `stale?` is checked between steps; when
   it is true the copy stops and the promise resolves to nil."
  [st root stale?]
  (let [mem (store/mem-store)]
    (letfn [(step [queue seen]
              (cond
                (stale?) nil
                (pos? (count queue))
                (let [h (nth queue 0)
                      queue (subvec queue 1)
                      hk (gc/hash-key h)]
                  (if (or (nil? h) (contains? seen hk))
                    (step queue seen)
                    (chain/then
                     (store/s-get st h)
                     (fn [node]
                       (if (stale?)
                         nil
                         (do
                           (when (nil? node)
                             (throw (ex-info "a reachable entry is missing" {:reason :missing :hash hk})))
                           (store/await (store/s-put mem h node))
                           (step (into queue (remove nil?) (or (types/child-hashes node) []))
                                 (conj seen hk))))))))
                :else mem))]
      (chain/native (step [root] #{})))))

(declare reroot! select! xrow)

(defn- xrow-children!
  "Append the explorer rows under `x` (at `path`) to `kids`."
  [kids path x]
  (let [{:keys [rows more]} (vx/children x)]
    (doseq [r rows]
      (.appendChild kids (xrow (:label r) (conj path (:step r)) (:value r))))
    (when (pos? more)
      (.appendChild kids (el "li" {:class "more muted" :text (vx/more-text more)})))))

(defn- xrow
  "One explorer row: a toggle when the value is a collection, its short
   label (selects it), and its summary."
  [label path x]
  (let [coll? (vx/collection? x)
        toggle (el "button" {:type "button" :class "toggle" :aria-expanded "false"
                             :text (if coll? "▸" "·")})
        name-b (el "button" {:type "button" :class "name" :text label})
        kids (let [u (el "ul" {:class "kids"})] (set! (.-hidden u) true) u)
        row (el "li" {:class "xrow" :data-label label :data-path (vx/path-text path)
                      :data-state "closed"}
                toggle name-b (el "span" {:class "summary" :text (vx/summary x)}) kids)]
    (gobj/set row "dacitePath" path)
    (when-not coll? (set! (.-disabled toggle) true))
    (.addEventListener toggle "click"
                       (fn [ev]
                         (.preventDefault ev)
                         (if (= "open" (.getAttribute row "data-state"))
                           (do (.setAttribute row "data-state" "closed")
                               (set! (.-hidden kids) true)
                               (set! (.-textContent toggle) "▸")
                               (.setAttribute toggle "aria-expanded" "false"))
                           (do (when-not (= "true" (.getAttribute row "data-loaded"))
                                 (xrow-children! kids path x)
                                 (.setAttribute row "data-loaded" "true"))
                               (.setAttribute row "data-state" "open")
                               (set! (.-hidden kids) false)
                               (set! (.-textContent toggle) "▾")
                               (.setAttribute toggle "aria-expanded" "true")))))
    (.addEventListener name-b "click"
                       (fn [ev]
                         (.preventDefault ev)
                         (select! path)))
    row))

(defn- render-pane!
  "One detail pane into the element `id`: its heading, path, type and
   summary, a button that makes it the root, and its rows, each of which
   reroots there."
  [id heading {:keys [path type summary rows more]}]
  (let [box (by-id id)
        make-root (el "button" {:type "button" :class "reroot" :text "Make root"})
        lst (el "ul" {:class "rows"})]
    (set! (.-textContent box) "")
    (.setAttribute box "data-path" (vx/path-text path))
    (.appendChild box (el "h3" {:text heading}))
    (.appendChild box (el "p" {:class "path muted" :text (vx/path-text path)}))
    (.appendChild box (el "p" {} (el "span" {:class "type" :text (or type "")})
                          (el "span" {:class "summary" :text (str " " summary)})))
    (.addEventListener make-root "click" (fn [ev] (.preventDefault ev) (reroot! path)))
    (.appendChild box make-root)
    (if (seq rows)
      (do (doseq [r rows]
            (let [b (el "button" {:type "button" :class "sub" :data-label (:label r) :text (:label r)})]
              (.addEventListener b "click" (fn [ev] (.preventDefault ev) (reroot! (:path r))))
              (.appendChild lst (el "li" {:data-label (:label r)} b
                                    (el "span" {:class "summary" :text (:summary r)})))))
          (when (pos? more)
            (.appendChild lst (el "li" {:class "more muted" :text (vx/more-text more)})))
          (.appendChild box lst))
      (when-not (#{"map" "vector" "set"} type)
        (.appendChild box (el "pre" {:class "text" :text summary}))))))

(defn- render-detail! []
  (let [{:keys [xroot xstate]} @!ui
        d (vx/detail xroot xstate)
        key-box (by-id "detail-key")]
    (if (:split? d)
      (do (set! (.-hidden key-box) false)
          (render-pane! "detail-key" "Key" (:key d))
          (render-pane! "detail-value" "Value" (:value d)))
      (do (set! (.-hidden key-box) true)
          (set! (.-textContent key-box) "")
          (render-pane! "detail-value" "Value" (:value d))))
    (.setAttribute (by-id "detail-pane") "data-split" (str (boolean (:split? d))))
    (doseq [row (array-seq (.querySelectorAll js/document "#explorer li.xrow"))]
      (if (vx/same-path? (gobj/get row "dacitePath") (or (:selected xstate) (:root xstate)))
        (.add (.-classList row) "selected")
        (.remove (.-classList row) "selected")))))

(defn- render-nav! []
  (let [nav (by-id "navbar")
        segs (vx/nav-segments (:xstate @!ui))]
    (set! (.-textContent nav) "")
    (doseq [[i seg] (map-indexed vector segs)]
      (when (pos? i) (.appendChild nav (el "span" {:class "sep" :text "›"})))
      (let [b (el "button" {:type "button" :class "seg" :data-index i
                            :data-key (str (:key? seg)) :text (:label seg)})]
        (when (:current? seg) (.setAttribute b "aria-current" "true"))
        (.addEventListener b "click" (fn [ev] (.preventDefault ev) (reroot! (:path seg))))
        (.appendChild nav b)))))

(defn- render-explorer!
  "The nav bar, the explorer tree from its root (opened one level), and
   the detail pane."
  []
  (let [{:keys [xroot xstate]} @!ui
        path (:root xstate)
        x (vx/value-at xroot path)
        tree (by-id "explorer")
        row (xrow (if (empty? path) "root" (vx/step-label (peek path))) path x)]
    (render-nav!)
    (set! (.-textContent tree) "")
    (.appendChild tree row)
    (when (vx/collection? x)
      (.click (.querySelector row "button.toggle")))
    (render-detail!)))

(defn- select! [path]
  (swap! !ui update :xstate vx/select path)
  (render-detail!))

(defn- reroot! [path]
  (swap! !ui update :xstate vx/reroot path)
  (render-explorer!))

(defn- clear-explorer! []
  (swap! !ui (fn [s] (-> s vx/next-gen (assoc :xroot nil :xstate nil))))
  (doseq [id ["explorer" "navbar" "detail-value" "detail-key"]]
    (when-let [e (by-id id)] (set! (.-textContent e) "")))
  (when-let [k (by-id "detail-key")] (set! (.-hidden k) true))
  (set-attr! "explorer-status" "data-code" "")
  (set-text! "explorer-status" ""))

(defn- explorer-fail! [e]
  (let [msg (ex-message e)
        shown (if (and (string? msg) (pos? (count msg))) msg (err-text e))]
    (set-attr! "explorer-status" "data-code" "failed")
    (set-text! "explorer-status" (str "explorer failed: " shown))
    (js/console.log "explorer-status" (str "explorer failed: " shown))))

(defn- render-explorer-for!
  "Copy the fetched value into memory and show it in the explorer layout.
   An error shows in `#explorer-status`, never in the Fetch status. A
   later Fetch bumps `:explorer-gen` (in `clear-explorer!`); a stale
   copy or error is ignored and does not write the store or the DOM."
  [hex]
  (clear-explorer!)
  (let [gen (vx/current-gen @!ui)]
    (set-attr! "explorer-status" "data-code" "loading")
    (-> (copy-reachable! (:store @!ui) (store/hex->hash hex)
                         #(vx/stale-gen? @!ui gen))
        (.then (fn [mem]
                 (when mem
                   (let [s (swap! !ui vx/commit-explorer gen
                                  (v/wrap-hash mem (store/hex->hash hex)))]
                     (when-not (vx/stale-gen? s gen)
                       (render-explorer!)
                       (set-attr! "explorer-status" "data-code" "shown"))))))
        (.catch (fn [e]
                  (when-not (vx/stale-gen? @!ui gen)
                    (explorer-fail! e)))))))

(defn- show-layout!
  "Show the explorer layout (`\"explorer\"`) or the storage tree
   (`\"storage\"`)."
  [layout]
  (let [explorer? (= layout "explorer")
        b (by-id "layout-toggle")]
    (set! (.-hidden (by-id "explorer-view")) (not explorer?))
    (set! (.-hidden (by-id "storage-view")) explorer?)
    (.setAttribute b "data-layout" layout)
    (set! (.-textContent b) (if explorer? "Show storage layout" "Show explorer layout"))))

(defn- fetch-hash!
  "Read and verify `hex`, then draw its tree. The Fetch is verified once
   its entries check out; the tree renders afterwards on its own."
  [host hex]
  (let [h (store/hex->hash hex)]
    (-> (get-hash! host hex)
        (.then (fn [_]
                 (chain/native (check-reachable! (:store @!ui) h))))
        (.then (fn [n]
                 (set-text! "entries" n)
                 (set-text! "verified" n)
                 (set-attr! "entries" "data-count" n)
                 (set-attr! "verified" "data-count" n)
                 (set-attr! "status" "data-code" "verified")
                 (set-text! "status" "verified")
                 (render-tree! hex)
                 (render-explorer-for! hex)
                 nil)))))

(defn- parse-field! []
  (let [parsed (uri/parse-value-uri (field "uri") (field "urn"))]
    (if-let [err (:error parsed)]
      (throw (ex-info (reason-text err) {:reason err}))
      parsed)))

(defn- go-open! []
  (let [parsed (parse-field!)]
    (when (str/blank? (:host parsed))
      (throw (ex-info "the peer is dacite://<host>" {:reason :bad-host})))
    (show-name! (if (:hash parsed) parsed (assoc parsed :hash nil)))
    (-> (ensure-channel! (:host parsed))
        (.then (fn [_]
                 (set-attr! "status" "data-code" "open")
                 (set-text! "status" "channel open"))))))

(defn- go-fetch! []
  (let [parsed (parse-field!)]
    (when-not (:hash parsed)
      (throw (ex-info "the URI needs a value URN" {:reason :missing-urn})))
    (show-name! parsed)
    (clear-result!)
    (set-attr! "status" "data-code" "")
    (set-text! "status" "reading…")
    (-> (ensure-channel! (:host parsed))
        (.then (fn [_] (fetch-hash! (:host parsed) (:hash parsed)))))))

(defn- run-ui! [f]
  (when-not (:busy? @!ui)
    (swap! !ui assoc :busy? true)
    (-> (js/Promise.resolve)
        (.then f)
        (.catch fail!)
        (.then (fn [] (swap! !ui assoc :busy? false))))))

(defn- signal-json [peer]
  (js/JSON.stringify (clj->js @(:signal peer)) nil 2))

(defn- prepare-offer! []
  (cond
    (:rtc @!ui)
    (fail! (ex-info "a channel is already started" {:reason :busy}))

    :else
    (let [rtc-peer (rtc/create-peer :offerer {:ice-servers []})]
      (swap! !ui assoc :rtc rtc-peer :phase :offering
             :connects (inc (:connects @!ui)))
      (render-counts!)
      (set-text! "status" "gathering the offer…")
      (-> (poll! (fn []
                   (let [s @(:signal rtc-peer)]
                     (and (:description s) (:complete? s))))
                 25 800)
          (.then (fn [_]
                   (when-let [el (by-id "offer")]
                     (set! (.-value el) (signal-json rtc-peer)))
                   (swap! !ui assoc :phase :have-offer)
                   (set-attr! "status" "data-code" "offer")
                   (set-text! "status" "paste the answer")))
          (.catch (fn [e]
                    (drop-channel!)
                    (fail! e)))))))

(defn start! []
  (set-text! "status" "loading…")
  (render-counts!)
  (prefill!)
  (let [st (idb/idb-store db-name)]
    (swap! !ui assoc :store st)
    (-> (store/s-reset st)
        (.then (fn [_]
                 (set-attr! "status" "data-code" "")
                 (set-text! "status" "paste a peer")))
        (.catch fail!))))

(defonce started? (atom false))

(defn init
  "Page entry. shadow-cljs calls this when the script loads."
  []
  (when (compare-and-set! started? false true)
    (when-let [form (by-id "ask")]
      (.addEventListener form "submit"
                         (fn [e]
                           (.preventDefault e)
                           (run-ui! go-fetch!))))
    (when-let [open (by-id "open")]
      (.addEventListener open "click" (fn [e]
                                        (.preventDefault e)
                                        (run-ui! go-open!))))
    (when-let [toggle (by-id "layout-toggle")]
      (.addEventListener toggle "click"
                         (fn [e]
                           (.preventDefault e)
                           (show-layout! (if (= "explorer" (.getAttribute toggle "data-layout"))
                                           "storage"
                                           "explorer")))))
    (when-let [prepare (by-id "prepare")]
      (.addEventListener prepare "click" (fn [e]
                                           (.preventDefault e)
                                           (prepare-offer!))))
    (start!)))
