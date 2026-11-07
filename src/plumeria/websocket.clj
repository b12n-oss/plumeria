(ns plumeria.websocket
  "WebSocket (RFC 6455) for plumeria (F.6), shaped for Ring 1.11: a handler
  answers an upgrade request with {:ring.websocket/listener l}, and the socket
  it is given satisfies ring.websocket.protocols/Socket and AsyncSocket, so
  ring.websocket's send, ping, pong, close and open? work on it.

  plumeria.core loads this namespace on the first upgrade only. The codec
  (frame encoding, the 64-bit length rule, the frame and message caps, UTF-8
  validation) is adapted in part from jolt-lang/ring-chez-adapter's
  websocket.clj (EPL-2.0), itself ported from Igropyr. Jolt has no
  java.security.MessageDigest, so the handshake's SHA-1 is written here: one
  short input per handshake, and plain HTTP never needs OpenSSL."
  (:require [clojure.string :as str]))

;; ---- SHA-1 (FIPS 180-4), for Sec-WebSocket-Accept only ----------------------

(defn- rotl ^long [^long x ^long n]
  (bit-and 0xffffffff (bit-or (bit-shift-left x n) (unsigned-bit-shift-right x (- 32 n)))))

(defn sha1
  "The 20-byte SHA-1 digest of `msg`."
  ^bytes [^bytes msg]
  (let [ml    (alength msg)
        pad   (mod (- 56 (mod (inc ml) 64)) 64)
        total (+ ml 1 pad 8)
        buf   (byte-array total)
        bits  (* 8 ml)
        w     (long-array 80)
        u8    (fn [i] (bit-and 0xff (aget buf i)))]
    (System/arraycopy msg 0 buf 0 ml)
    (aset-byte buf ml (unchecked-byte 0x80))
    (dotimes [i 8]
      (aset-byte buf (- total 1 i) (unchecked-byte (bit-and 0xff (unsigned-bit-shift-right bits (* 8 i))))))
    (loop [chunk 0 h0 0x67452301 h1 0xEFCDAB89 h2 0x98BADCFE h3 0x10325476 h4 0xC3D2E1F0]
      (if (< chunk total)
        (do
          (dotimes [i 16]
            (let [j (+ chunk (* 4 i))]
              (aset w i (bit-or (bit-shift-left (u8 j) 24) (bit-shift-left (u8 (+ j 1)) 16)
                                (bit-shift-left (u8 (+ j 2)) 8) (u8 (+ j 3))))))
          (loop [i 16]
            (when (< i 80)
              (aset w i (rotl (bit-xor (aget w (- i 3)) (aget w (- i 8)) (aget w (- i 14)) (aget w (- i 16))) 1))
              (recur (inc i))))
          (let [[a b c d e]
                (loop [i 0 a h0 b h1 c h2 d h3 e h4]
                  (if (= i 80)
                    [a b c d e]
                    (let [[f k] (cond
                                  (< i 20) [(bit-or (bit-and b c) (bit-and (bit-xor b 0xffffffff) d)) 0x5A827999]
                                  (< i 40) [(bit-xor b c d) 0x6ED9EBA1]
                                  (< i 60) [(bit-or (bit-and b c) (bit-and b d) (bit-and c d)) 0x8F1BBCDC]
                                  :else    [(bit-xor b c d) 0xCA62C1D6])
                          t (bit-and 0xffffffff (+ (rotl a 5) f e k (aget w i)))]
                      (recur (inc i) t a (rotl b 30) c d))))]
            (recur (+ chunk 64)
                   (bit-and 0xffffffff (+ h0 a)) (bit-and 0xffffffff (+ h1 b))
                   (bit-and 0xffffffff (+ h2 c)) (bit-and 0xffffffff (+ h3 d))
                   (bit-and 0xffffffff (+ h4 e)))))
        (let [out (byte-array 20)]
          (doseq [[i h] (map-indexed vector [h0 h1 h2 h3 h4])
                  k (range 4)]
            (aset-byte out (+ (* 4 i) k) (unchecked-byte (bit-and 0xff (unsigned-bit-shift-right h (* 8 (- 3 k)))))))
          out)))))

;; ---- the opening handshake --------------------------------------------------

(def ^:private guid "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")

(defn accept-token
  "RFC 6455 4.2.2: base64(SHA-1(key + GUID))."
  [ws-key]
  (.encodeToString (java.util.Base64/getEncoder) (sha1 (.getBytes (str ws-key guid) "UTF-8"))))

(defn valid-key?
  "Sec-WebSocket-Key is a padded base64 16-byte nonce (RFC 6455 4.1)."
  [k]
  (boolean
   (and (string? k) (= 24 (count k)) (str/ends-with? k "==")
        (try (= 16 (alength ^bytes (.decode (java.util.Base64/getDecoder) ^String k)))
             (catch Throwable _ false)))))

(defn- tokens [v]
  (into #{} (comp (map str/trim) (remove str/blank?) (map str/lower-case))
        (str/split (str v) #",")))

(defn upgrade?
  "Whether a Ring request is a WebSocket opening handshake: :ok for a valid
  one, :bad-version when everything but Sec-WebSocket-Version (13) holds, nil
  otherwise (not an upgrade, or a malformed one). A request with a body is
  never one."
  [{:keys [request-method protocol headers]}]
  (when (and (= :get request-method) (= "HTTP/1.1" protocol)
             ((tokens (get headers "upgrade")) "websocket")
             ((tokens (get headers "connection")) "upgrade")
             (valid-key? (get headers "sec-websocket-key"))
             (not (contains? headers "transfer-encoding"))
             (contains? #{nil "0"} (get headers "content-length")))
    (if (= "13" (str/trim (str (get headers "sec-websocket-version")))) :ok :bad-version)))

;; ---- frames -------------------------------------------------------------------

(def ^:const OP-CONT 0)
(def ^:const OP-TEXT 1)
(def ^:const OP-BINARY 2)
(def ^:const OP-CLOSE 8)
(def ^:const OP-PING 9)
(def ^:const OP-PONG 10)

(defn encode-frame
  "A server frame (FIN set, unmasked: only clients mask), with whichever of
  the 7-, 16- and 64-bit length forms fits."
  ^bytes [op ^bytes payload]
  (let [n    (alength payload)
        hlen (cond (< n 126) 2 (< n 65536) 4 :else 10)
        out  (byte-array (+ hlen n))]
    (aset-byte out 0 (unchecked-byte (bit-or 0x80 op)))
    (cond
      (< n 126)   (aset-byte out 1 (unchecked-byte n))
      (< n 65536) (do (aset-byte out 1 (unchecked-byte 126))
                      (aset-byte out 2 (unchecked-byte (bit-shift-right n 8)))
                      (aset-byte out 3 (unchecked-byte (bit-and 0xff n))))
      :else       (do (aset-byte out 1 (unchecked-byte 127))
                      (dotimes [i 8]
                        (aset-byte out (+ 2 i)
                                   (unchecked-byte (bit-and 0xff (bit-shift-right n (* 8 (- 7 i)))))))))
    (System/arraycopy payload 0 out hlen n)
    out))

(defn valid-utf8?
  "Strict UTF-8 (RFC 3629): no overlong forms, no surrogates, nothing past
  U+10FFFF, nothing truncated."
  [^bytes b]
  (let [n (alength b)
        u (fn [i] (bit-and 0xff (aget b i)))
        cont? (fn [i] (and (< i n) (= 0x80 (bit-and 0xc0 (u i)))))]
    (loop [i 0]
      (if (>= i n)
        true
        (let [c (u i)]
          (cond
            (< c 0x80) (recur (inc i))
            (< c 0xc2) false                                   ; continuation or overlong
            (< c 0xe0) (if (cont? (inc i)) (recur (+ i 2)) false)
            (< c 0xf0) (if (and (cont? (+ i 1)) (cont? (+ i 2))
                                (let [c1 (u (inc i))]
                                  (cond (= c 0xe0) (>= c1 0xa0)  ; overlong
                                        (= c 0xed) (< c1 0xa0)   ; surrogates
                                        :else true)))
                         (recur (+ i 3)) false)
            (< c 0xf5) (if (and (cont? (+ i 1)) (cont? (+ i 2)) (cont? (+ i 3))
                                (let [c1 (u (inc i))]
                                  (cond (= c 0xf0) (>= c1 0x90)  ; overlong
                                        (= c 0xf4) (< c1 0x90)   ; past U+10FFFF
                                        :else true)))
                         (recur (+ i 4)) false)
            :else false))))))
