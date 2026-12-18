(ns dacite.roots.record-checks
  "Signed root record checks (docs/design/roots.md, \"Signed root record\")
   that run on the JVM and on nbb.

   The JVM runs them from `dacite.roots.record-test`, one deftest each. nbb
   runs them from `dacite.store.store-units-cljs-test`
   (`npm run store-units:test`). Checks whose name contains \"lmdb\" are
   skipped on nbb when the LMDB addon does not load.

   `is` is `dacite.store.check`."
  (:require [dacite.crypto.ed25519 :as ed]
            [dacite.roots.record :as rec]
            [dacite.store :as store]
            [dacite.store.check :refer [is]]
            [dacite.store.chunk :as chunk]
            [dacite.store.slot :as slot]
            [dacite.value :as v]))

(def ^:private root-a (apply str (repeat 64 "a")))
(def ^:private root-b (apply str (repeat 64 "b")))

(defn- flip-byte
  "A copy of bytes `bs` with byte `i` inverted."
  [bs i]
  #?(:clj (let [^bytes c (aclone ^bytes bs)]
            (aset-byte c i (unchecked-byte (bit-xor 0xff (bit-and 0xff (aget c i)))))
            c)
     :cljs (let [c (js/Buffer.from bs)]
             (aset c i (bit-xor 0xff (aget c i)))
             c)))

(defn- reason [result] (if (:ok result) :ok (:reason result)))

(defn- bin-len [bs] #?(:clj (alength ^bytes bs) :cljs (.-length bs)))

(defn ed25519-sign-and-verify
  [_]
  (let [{:keys [public seed] :as kp} (ed/generate-keypair)
        other (ed/generate-keypair)
        msg #?(:clj (.getBytes "roots" "UTF-8") :cljs (js/Buffer.from "roots"))
        sig (ed/sign seed msg)]
    (is (= 32 (bin-len public)))
    (is (= 64 (bin-len sig)))
    (is (true? (ed/verify public msg sig)))
    (is (false? (ed/verify (:public other) msg sig)))
    (is (false? (ed/verify public (flip-byte msg 0) sig)))
    (is (false? (ed/verify public msg (flip-byte sig 3))))
    ;; Malformed input is false, not an error.
    (is (false? (ed/verify (flip-byte public 0) msg (flip-byte sig 0))))
    (is (false? (ed/verify "short" msg sig)))
    (is (map? kp))))


(defn record-shape-and-signature
  [_]
  (let [kp (ed/generate-keypair)
        r (rec/sign-record kp root-a 7)
        n (rec/sign-record kp nil 8)]
    (is (= #{"root" "seq" "key" "sig"} (set (keys r))))
    (is (= root-a (get r "root")))
    (is (nil? (get n "root")))
    (is (true? (rec/verify-record r)))
    (is (true? (rec/verify-record n)))
    ;; A hash vector root is stored as hex.
    (is (= root-a (get (rec/sign-record kp (store/hex->hash root-a) 7) "root")))
    (is (= :bad-fields (rec/record-problem (dissoc r "sig"))))
    (is (= :bad-fields (rec/record-problem (assoc r "extra" 1))))
    (is (= :bad-root (rec/record-problem (assoc r "root" "ABC"))))
    (is (= :bad-seq (rec/record-problem (assoc r "seq" -1))))
    (is (= :bad-seq (rec/record-problem (assoc r "seq" 1.5))))
    (is (= :bad-key (rec/record-problem (assoc r "key" "k"))))
    (is (= :bad-sig (rec/record-problem (assoc r "sig" [1 2]))))
    (is (= :not-a-map (rec/record-problem "record")))))

(defn valid-record-accepted-on-nil-slot
  [_]
  (let [st (store/mem-store)
        kp (ed/generate-keypair)
        r (rec/sign-record kp root-a 1)]
    (is (nil? (rec/get-record st)))
    (is (= :ok (reason (rec/cas-record! st r))))
    (is (= root-a (get (rec/get-record st) "root")))
    ;; seq 0 is a valid first seq.
    (let [st2 (store/mem-store)]
      (is (= :ok (reason (rec/cas-record! st2 (rec/sign-record kp nil 0))))))))

(defn bad-signature-rejected
  [_]
  (let [st (store/mem-store)
        kp (ed/generate-keypair)
        other (ed/generate-keypair)
        r (rec/sign-record kp root-a 1)]
    (is (= :bad-signature (reason (rec/cas-record! st (update r "sig" flip-byte 0)))))
    ;; Signed by another key but claiming this key.
    (is (= :bad-signature (reason (rec/cas-record! st (assoc (rec/sign-record other root-a 1) "key" (:public kp))))))
    (is (= :bad-record (reason (rec/cas-record! st (dissoc r "sig")))))
    (is (= :bad-record (reason (rec/cas-record! st nil))))
    (is (nil? (rec/get-record st)))))

(defn tampered-fields-rejected
  [_]
  (let [st (store/mem-store)
        kp (ed/generate-keypair)
        other (ed/generate-keypair)
        r (rec/sign-record kp root-a 3)]
    (is (= :bad-signature (reason (rec/cas-record! st (assoc r "root" root-b)))))
    (is (= :bad-signature (reason (rec/cas-record! st (assoc r "root" nil)))))
    (is (= :bad-signature (reason (rec/cas-record! st (assoc r "seq" 4)))))
    (is (= :bad-signature (reason (rec/cas-record! st (assoc r "key" (:public other))))))
    (is (nil? (rec/get-record st)))
    ;; A nil root is covered too.
    (let [n (rec/sign-record kp nil 3)]
      (is (= :bad-signature (reason (rec/cas-record! st (assoc n "root" root-a))))))))

(defn seq-equal-or-lower-rejected
  [_]
  (let [st (store/mem-store)
        kp (ed/generate-keypair)
        other (ed/generate-keypair)]
    (is (= :ok (reason (rec/cas-record! st (rec/sign-record kp root-a 5)))))
    (is (= :stale-seq (reason (rec/cas-record! st (rec/sign-record kp root-b 5)))))
    (is (= :stale-seq (reason (rec/cas-record! st (rec/sign-record kp root-b 4)))))
    (is (= :stale-seq (reason (rec/cas-record! st (rec/sign-record kp root-b 0)))))
    ;; Another key cannot roll seq back either; who may write is the authorizer's job.
    (is (= :stale-seq (reason (rec/cas-record! st (rec/sign-record other root-b 5)))))
    (is (= root-a (get (rec/get-record st) "root")))
    (is (= :ok (reason (rec/cas-record! st (rec/sign-record kp root-b 6)))))
    (is (= root-b (get (rec/get-record st) "root")))
    ;; Skipping seq values is allowed: seq only has to go up.
    (is (= :ok (reason (rec/cas-record! st (rec/sign-record kp nil 100)))))))

(defn big-seq-compares-as-u64
  [_]
  (let [st (store/mem-store)
        kp (ed/generate-keypair)
        big #?(:clj 9007199254740993N :cljs (js/BigInt "9007199254740993"))
        bigger #?(:clj 9007199254740994N :cljs (js/BigInt "9007199254740994"))
        max-seq #?(:clj 18446744073709551615N :cljs (js/BigInt "18446744073709551615"))]
    (is (= :ok (reason (rec/cas-record! st (rec/sign-record kp root-a big)))))
    (is (= :stale-seq (reason (rec/cas-record! st (rec/sign-record kp root-b big)))))
    (is (= :ok (reason (rec/cas-record! st (rec/sign-record kp root-b bigger)))))
    (is (= :ok (reason (rec/cas-record! st (rec/sign-record kp root-a max-seq)))))
    (is (= :stale-seq (reason (rec/cas-record! st (rec/sign-record kp root-b bigger)))))
    (is (= :bad-seq (rec/record-problem (assoc (rec/sign-record kp root-a 1) "seq"
                                               #?(:clj 18446744073709551616N :cljs (js/BigInt "18446744073709551616"))))))))

(defn stored-non-record-counts-as-unset
  [_]
  (let [st (store/mem-store)
        kp (ed/generate-keypair)]
    (is (true? (slot/cas-slot! st nil {"root" "legacy"})))
    (is (= :ok (reason (rec/cas-record! st (rec/sign-record kp root-a 1)))))
    (is (= root-a (get (rec/get-record st) "root")))))

(defn- exercise-durable [st]
  (let [kp (ed/generate-keypair)
        r (rec/sign-record kp root-a 9)]
    (is (= :ok (reason (rec/cas-record! st r))))
    (is (= :stale-seq (reason (rec/cas-record! st (rec/sign-record kp root-b 9)))))
    ;; A second write with a higher seq, after the slot was read back.
    (is (= :ok (reason (rec/cas-record! st (rec/sign-record kp root-b 10)))))
    (is (= root-b (get (rec/get-record st) "root")))
    kp))

(defn- check-reopened [st kp]
  (let [g (rec/get-record st)]
    (is (rec/signed-record? g))
    (is (true? (rec/verify-record g)))
    (is (= root-b (get g "root")))
    (is (= 10 (get g "seq")))
    ;; A higher-seq write after the reopen.
    (is (= :stale-seq (reason (rec/cas-record! st (rec/sign-record kp root-a 10)))))
    (is (= :ok (reason (rec/cas-record! st (rec/sign-record kp root-a 11)))))
    (is (= root-a (get (rec/get-record st) "root")))))

(defn file-record-persists
  [env]
  (let [dir ((:tmp-dir env) "dacite-record-file-")]
    (try
      (let [kp (exercise-durable (store/file dir))]
        (check-reopened (store/file dir) kp))
      (finally
        ((:rm-rf env) dir)))))

(defn lmdb-record-persists
  [env]
  (let [dir ((:tmp-dir env) "dacite-record-lmdb-")
        close (fn [rs] ((:lmdb-close env) (chunk/inner (:content rs))))]
    (try
      (let [rs (store/lmdb dir)]
        (try (exercise-durable rs) (finally (close rs))))
      (let [rs (store/lmdb dir)]
        (try (check-reopened rs (ed/generate-keypair)) (finally (close rs))))
      (finally
        ((:rm-rf env) dir)))))

(defn- pattern-bytes [n]
  #?(:clj (byte-array (map #(unchecked-byte (mod (* % 31) 256)) (range n)))
     :cljs (js/Buffer.from (clj->js (map #(mod (* % 31) 256) (range n))))))

(defn- alength-or-count [bs] #?(:clj (alength ^bytes bs) :cljs (.-length bs)))

(defn- read-slot-root
  "The slot root of `st` as [type bytes-or-keys], or the error message."
  [st]
  (try
    (let [m (v/wrap-hash (:content st) (store/hex->hash (get (rec/get-record st) "root")))
          f (get (into {} (map vector (map v/native (v/keys m)) (v/vals m))) "f")]
      [(v/type m) (count (v/keys m)) (alength-or-count (v/as-bytes f))])
    (catch #?(:clj Throwable :cljs :default) e
      [:threw #?(:clj (.getMessage e) :cljs (.-message e))])))

(defn- slot-root-survives [env kind]
  (let [dir ((:tmp-dir env) (str "dacite-record-gc-" (name kind) "-"))
        open (fn [] (if (= kind :file) (store/file dir) (store/lmdb dir)))
        close (fn [rs] (when (= kind :lmdb) ((:lmdb-close env) (chunk/inner (:content rs)))))
        kp (ed/generate-keypair)
        data (pattern-bytes (* 16 1024))]
    (try
      (let [st (open)]
        (try
          (let [c (:content st)
                m (v/map c "f" (v/blob c data))
                h (v/hash m)]
            ;; No root commit: cas-record! itself must write the tree.
            (is (= :ok (reason (rec/cas-record! st (rec/sign-record kp h 1)))))
            ;; An ordinary root write sweeps inner; the slot root must stay.
            (store/set-root! st (v/hash (v/map c "other" 1)))
              (store/cas-root! st (store/root st) (v/hash (v/map c "other" 2))))
          (finally (close st))))
      (let [st (open)]
        (try
          (is (= ["map" 1 (* 16 1024)] (read-slot-root st))
              (str kind " slot root readable after root writes and reopen"))
          (finally (close st))))
      (finally
        ((:rm-rf env) dir)))))

(defn file-slot-root-survives-root-commit
  [env]
  (slot-root-survives env :file))

(defn lmdb-slot-root-survives-root-commit
  [env]
  (slot-root-survives env :lmdb))

(def checks
  {"ed25519-sign-and-verify" ed25519-sign-and-verify
   "record-shape-and-signature" record-shape-and-signature
   "valid-record-accepted-on-nil-slot" valid-record-accepted-on-nil-slot
   "bad-signature-rejected" bad-signature-rejected
   "tampered-fields-rejected" tampered-fields-rejected
   "seq-equal-or-lower-rejected" seq-equal-or-lower-rejected
   "big-seq-compares-as-u64" big-seq-compares-as-u64
   "stored-non-record-counts-as-unset" stored-non-record-counts-as-unset
   "file-record-persists" file-record-persists
   "lmdb-record-persists" lmdb-record-persists
   "file-slot-root-survives-root-commit" file-slot-root-survives-root-commit
   "lmdb-slot-root-survives-root-commit" lmdb-slot-root-survives-root-commit})
