(ns dacite.crypto.ed25519
  "Ed25519 signatures (RFC 8032), for signed root records
   (docs/design/roots.md, \"Signed root record\").

   Portable .cljc with no new dependency: the JVM uses java.security
   (Ed25519 since Java 15) and nbb uses Node's `crypto`.

   Keys and signatures are host bytes (`byte[]` on the JVM, `Buffer` on
   nbb):

     (generate-keypair)            => {:public <32 bytes> :seed <32 bytes>}
     (sign seed message)           => <64 bytes>
     (verify public message sig)   => true or false

   The seed is the 32-byte private key. `verify` returns false, and does
   not throw, for a malformed key or signature."
  #?(:cljs (:require [goog.object :as gobj])))

#?(:cljs (def ^:private node-crypto (js/require "crypto")))

(defn- byte-array? [x]
  #?(:clj (clojure.core/bytes? x)
     :cljs (or (js/Buffer.isBuffer x) (instance? js/Uint8Array x))))

(defn- byte-count [x]
  #?(:clj (alength ^bytes x) :cljs (.-length x)))

#?(:clj
   (defn- concat-bytes ^bytes [^bytes a ^bytes b]
     (let [out (byte-array (+ (alength a) (alength b)))]
       (System/arraycopy a 0 out 0 (alength a))
       (System/arraycopy b 0 out (alength a) (alength b))
       out)))

;; DER prefixes of a raw key inside its encoding.
#?(:clj (def ^:private spki-prefix
          (byte-array (map unchecked-byte [0x30 0x2a 0x30 0x05 0x06 0x03 0x2b 0x65 0x70 0x03 0x21 0x00]))))
#?(:clj (def ^:private pkcs8-prefix
          (byte-array (map unchecked-byte [0x30 0x2e 0x02 0x01 0x00 0x30 0x05 0x06 0x03 0x2b 0x65 0x70 0x04 0x22 0x04 0x20]))))

#?(:clj
   (defn- jvm-public ^java.security.PublicKey [raw]
     (.generatePublic (java.security.KeyFactory/getInstance "Ed25519")
                      (java.security.spec.X509EncodedKeySpec. (concat-bytes spki-prefix raw)))))

#?(:clj
   (defn- jvm-private ^java.security.PrivateKey [seed]
     (.generatePrivate (java.security.KeyFactory/getInstance "Ed25519")
                       (java.security.spec.PKCS8EncodedKeySpec. (concat-bytes pkcs8-prefix seed)))))

#?(:cljs
   (defn- to-buf [x]
     (if (js/Buffer.isBuffer x) x (js/Buffer.from (.-buffer x) (.-byteOffset x) (.-byteLength x)))))

#?(:cljs
   (defn- node-public [raw]
     (.createPublicKey node-crypto
                       #js {:key (js/Buffer.concat #js [(js/Buffer.from "302a300506032b6570032100" "hex")
                                                        (to-buf raw)])
                            :format "der" :type "spki"})))

#?(:cljs
   (defn- node-private [seed]
     (.createPrivateKey node-crypto
                        #js {:key (js/Buffer.concat #js [(js/Buffer.from "302e020100300506032b657004220420" "hex")
                                                         (to-buf seed)])
                             :format "der" :type "pkcs8"})))

(defn- check-len! [x n what]
  (when-not (and (byte-array? x) (= n (byte-count x)))
    (throw (ex-info (str what " must be " n " bytes") {:reason :bad-key :what what}))))

(defn generate-keypair
  "A new Ed25519 key pair: {:public 32 bytes, :seed 32 bytes}."
  []
  #?(:clj
     (let [kp (.generateKeyPair (java.security.KeyPairGenerator/getInstance "Ed25519"))
           spki (.getEncoded (.getPublic kp))
           pkcs8 (.getEncoded (.getPrivate kp))]
       {:public (java.util.Arrays/copyOfRange spki (- (alength spki) 32) (alength spki))
        :seed (java.util.Arrays/copyOfRange pkcs8 (- (alength pkcs8) 32) (alength pkcs8))})
     :cljs
     (let [kp (.generateKeyPairSync node-crypto "ed25519")
           spki (.export (gobj/get kp "publicKey") #js {:format "der" :type "spki"})
           pkcs8 (.export (gobj/get kp "privateKey") #js {:format "der" :type "pkcs8"})]
       {:public (.subarray spki (- (.-length spki) 32))
        :seed (.subarray pkcs8 (- (.-length pkcs8) 32))})))

(defn sign
  "The 64-byte Ed25519 signature of `message` (bytes) with `seed`."
  [seed message]
  (check-len! seed 32 "an Ed25519 seed")
  #?(:clj
     (let [s (java.security.Signature/getInstance "Ed25519")]
       (.initSign s (jvm-private seed))
       (.update s ^bytes message)
       (.sign s))
     :cljs
     (.sign node-crypto nil (to-buf message) (node-private seed))))

(defn verify
  "True if `sig` is the Ed25519 signature of `message` (bytes) by `public`."
  [public message sig]
  (boolean
   (and (byte-array? public) (= 32 (byte-count public))
        (byte-array? sig) (= 64 (byte-count sig))
        (try
          #?(:clj
             (let [v (java.security.Signature/getInstance "Ed25519")]
               (.initVerify v (jvm-public public))
               (.update v ^bytes message)
               (.verify v ^bytes sig))
             :cljs
             (.verify node-crypto nil (to-buf message) (node-public public) (to-buf sig)))
          (catch #?(:clj Exception :cljs :default) _ false)))))
