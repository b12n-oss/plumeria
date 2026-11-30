(ns plumeria.websocket
  "WebSocket (RFC 6455) for plumeria (F.6), shaped for Ring 1.11: a handler
  answers an upgrade request with {:ring.websocket/listener l}, and the socket
  it is given satisfies ring.websocket.protocols/Socket and AsyncSocket, so
  ring.websocket's send, ping, pong, close and open? work on it.

  plumeria.connection loads this namespace on the first upgrade only. The codec
  (frame encoding, the 64-bit length rule, the frame and message caps, UTF-8
  validation) is adapted in part from jolt-lang/ring-chez-adapter's
  websocket.clj (EPL-2.0), itself ported from Igropyr. Jolt has no
  java.security.MessageDigest, so the handshake's SHA-1 is written here: one
  short input per handshake, and plain HTTP never needs OpenSSL."
  (:require [clojure.string :as str]
            [jolt.fibers :as fib]
            [plumeria.conn :as conn]
            [plumeria.response :as response]
            [plumeria.socket :as socket]
            [ring.websocket.protocols :as p])
  (:import (java.io IOException)
           (java.nio ByteBuffer)))

;; ---- SHA-1 (FIPS 180-4), for Sec-WebSocket-Accept only ----------------------

(defn- rotl ^long [^long x ^long n]
  (bit-and 0xffffffff (bit-or (bit-shift-left x n) (unsigned-bit-shift-right x (- 32 n)))))

(defn- sha1-pad
  "`msg` followed by the 0x80 byte, zeros and the 64-bit bit length, a whole
  number of 64-byte blocks."
  ^bytes [^bytes msg]
  (let [ml    (alength msg)
        pad   (mod (- 56 (mod (inc ml) 64)) 64)
        total (+ ml 1 pad 8)
        buf   (byte-array total)
        bits  (* 8 ml)]
    (System/arraycopy msg 0 buf 0 ml)
    (aset-byte buf ml (unchecked-byte 0x80))
    (dotimes [i 8]
      (aset-byte buf (- total 1 i) (unchecked-byte (bit-and 0xff (unsigned-bit-shift-right bits (* 8 i))))))
    buf))

(defn- sha1-schedule!
  "Fill the 80-word message schedule `w` from the block at `chunk` of `buf`."
  [^bytes buf ^longs w chunk]
  (let [u8 (fn [i] (bit-and 0xff (aget buf i)))]
    (dotimes [i 16]
      (let [j (+ chunk (* 4 i))]
        (aset w i (bit-or (bit-shift-left (u8 j) 24) (bit-shift-left (u8 (+ j 1)) 16)
                          (bit-shift-left (u8 (+ j 2)) 8) (u8 (+ j 3))))))
    (loop [i 16]
      (when (< i 80)
        (aset w i (rotl (bit-xor (aget w (- i 3)) (aget w (- i 8)) (aget w (- i 14)) (aget w (- i 16))) 1))
        (recur (inc i))))))

(defn- sha1-fk
  "The round function and constant for round `i`."
  [i b c d]
  (cond
    (< i 20) [(bit-or (bit-and b c) (bit-and (bit-xor b 0xffffffff) d)) 0x5A827999]
    (< i 40) [(bit-xor b c d) 0x6ED9EBA1]
    (< i 60) [(bit-or (bit-and b c) (bit-and b d) (bit-and c d)) 0x8F1BBCDC]
    :else    [(bit-xor b c d) 0xCA62C1D6]))

(defn- sha1-block
  "The 80 rounds over a filled schedule `w`: answers [a b c d e]."
  [^longs w h0 h1 h2 h3 h4]
  (loop [i 0 a h0 b h1 c h2 d h3 e h4]
    (if (= i 80)
      [a b c d e]
      (let [[f k] (sha1-fk i b c d)
            t (bit-and 0xffffffff (+ (rotl a 5) f e k (aget w i)))]
        (recur (inc i) t a (rotl b 30) c d)))))

(defn- sha1-bytes
  "The five state words as 20 big-endian bytes."
  ^bytes [hs]
  (let [out (byte-array 20)]
    (doseq [[i h] (map-indexed vector hs)
            k (range 4)]
      (aset-byte out (+ (* 4 i) k) (unchecked-byte (bit-and 0xff (unsigned-bit-shift-right h (* 8 (- 3 k)))))))
    out))

(defn sha1
  "The 20-byte SHA-1 digest of `msg`."
  ^bytes [^bytes msg]
  (let [buf   (sha1-pad msg)
        total (alength buf)
        w     (long-array 80)]
    (loop [chunk 0 h0 0x67452301 h1 0xEFCDAB89 h2 0x98BADCFE h3 0x10325476 h4 0xC3D2E1F0]
      (if (< chunk total)
        (do
          (sha1-schedule! buf w chunk)
          (let [[a b c d e] (sha1-block w h0 h1 h2 h3 h4)]
            (recur (+ chunk 64)
                   (bit-and 0xffffffff (+ h0 a)) (bit-and 0xffffffff (+ h1 b))
                   (bit-and 0xffffffff (+ h2 c)) (bit-and 0xffffffff (+ h3 d))
                   (bit-and 0xffffffff (+ h4 e)))))
        (sha1-bytes [h0 h1 h2 h3 h4])))))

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

(defn- utf8-multi-len
  "The length of the valid multi-byte UTF-8 sequence whose lead byte `c` (at
  least 0x80) is at `i`, or nil when it is invalid, overlong, a surrogate,
  past U+10FFFF or truncated. `u` reads the unsigned byte at an index and
  `cont?` tests for a continuation byte there; valid-utf8? builds both once
  per call."
  [u cont? i c]
  (cond
    (< c 0xc2) nil                                       ; continuation or overlong
    (< c 0xe0) (when (cont? (inc i)) 2)
    (< c 0xf0) (when (and (cont? (+ i 1)) (cont? (+ i 2))
                          (let [c1 (u (inc i))]
                            (cond (= c 0xe0) (>= c1 0xa0)  ; overlong
                                  (= c 0xed) (< c1 0xa0)   ; surrogates
                                  :else true)))
                 3)
    (< c 0xf5) (when (and (cont? (+ i 1)) (cont? (+ i 2)) (cont? (+ i 3))
                          (let [c1 (u (inc i))]
                            (cond (= c 0xf0) (>= c1 0x90)  ; overlong
                                  (= c 0xf4) (< c1 0x90)   ; past U+10FFFF
                                  :else true)))
                 4)
    :else nil))

(defn valid-utf8?
  "Strict UTF-8 (RFC 3629): no overlong forms, no surrogates, nothing past
  U+10FFFF, nothing truncated."
  [^bytes b]
  (let [n     (alength b)
        u     (fn [i] (bit-and 0xff (aget b i)))
        cont? (fn [i] (and (< i n) (= 0x80 (bit-and 0xc0 (u i)))))]
    (loop [i 0]
      (if (>= i n)
        true
        (let [c (u i)]
          (if (< c 0x80)
            (recur (inc i))
            (if-let [k (utf8-multi-len u cont? i c)]
              (recur (+ i k))
              false)))))))

;; ---- the socket ---------------------------------------------------------------

(def ^:const MAX-FRAME 1048576)
(def ^:const MAX-MESSAGE 8388608)
(def ^:const PING-MS 30000)
(def ^:const CLOSE-MS 2000)

(defn- bb->bytes ^bytes [^ByteBuffer bb]
  (let [d (.duplicate bb) arr (byte-array (.remaining d))]
    (.get d arr)
    arr))

(defn- data-bytes
  "A ping/pong payload: nil, a ByteBuffer or a byte array, at most 125 bytes."
  ^bytes [d]
  (let [b (cond (nil? d) (byte-array 0)
                (instance? ByteBuffer d) (bb->bytes d)
                (bytes? d) d
                :else (throw (IllegalArgumentException. "ping/pong data must be a ByteBuffer")))]
    (when (> (alength b) 125)
      (throw (IllegalArgumentException. "ping/pong data is at most 125 bytes")))
    b))

(defn- close-payload
  "A close frame's payload: the code, then the reason cut to fit 125 bytes."
  ^bytes [code reason]
  (let [r   (.getBytes (str reason) "UTF-8")
        ;; cut to 123 bytes on a character boundary: back over continuation
        ;; bytes (10xxxxxx) to the lead byte, and drop that too
        r   (if (> (alength r) 123)
              (let [end (loop [e 123]
                          (if (and (pos? e) (= 0x80 (bit-and 0xc0 (aget r e)))) (recur (dec e)) e))]
                (java.util.Arrays/copyOf r end))
              r)
        out (byte-array (+ 2 (alength r)))]
    (aset-byte out 0 (unchecked-byte (bit-shift-right code 8)))
    (aset-byte out 1 (unchecked-byte (bit-and 0xff code)))
    (System/arraycopy r 0 out 2 (alength r))
    out))

(declare send-frame! close!)

;; :state is :open, then :closing once a close frame has gone out (nothing
;; else may follow it), then :closed. :lock serializes every frame, so two
;; senders never interleave on the wire; it is held across the write's park,
;; which Jolt keeps correct. :sent is the close [code reason] the server sent.
(declare send-async!)

(defrecord WsSocket [lock state send! client close-ms sent async-q]
  p/Socket
  (-open? [_] (= :open @state))
  (-send [this message]
    (cond
      (string? message) (send-frame! this OP-TEXT (.getBytes ^String message "UTF-8"))
      (instance? ByteBuffer message) (send-frame! this OP-BINARY (bb->bytes message))
      (bytes? message) (send-frame! this OP-BINARY message)
      :else (throw (IllegalArgumentException. "send takes a String or a ByteBuffer"))))
  (-ping [this data] (send-frame! this OP-PING (data-bytes data)))
  (-pong [this data] (send-frame! this OP-PONG (data-bytes data)))
  (-close [this code reason] (close! this (or code 1000) (or reason "")))
  p/AsyncSocket
  (-send-async [this message succeed fail] (send-async! this message succeed fail)))

(defn- next-async!
  "Take the next queued send off `async-q`, or mark the worker as stopped
  when the queue is empty. Answers [m ok ko] or nil."
  [async-q]
  (let [[old _] (swap-vals! async-q (fn [{:keys [items] :as q}]
                                      (if (seq items)
                                        (assoc q :items (pop items))
                                        (assoc q :running? false))))]
    (peek (:items old))))

(defn- deliver-async!
  "Send one queued message and report the outcome to its callbacks."
  [ws [m ok ko]]
  (let [r (try (p/-send ws m) nil (catch Throwable e e))]
    (try (if r (ko r) (ok)) (catch Throwable _ nil))))

(defn- send-async!
  "Queue a send; one worker fiber per socket drains the queue in order, so
  async sends arrive in the order they were made."
  [{:keys [async-q] :as ws} message succeed fail]
  (let [[old _] (swap-vals! async-q (fn [{:keys [items running?]}]
                                      {:items (conj items [message succeed fail]) :running? true}))]
    (when-not (:running? old)
      (fib/spawn
       (fn []
         (loop []
           (when-let [item (next-async! async-q)]
             (deliver-async! ws item)
             (recur))))))
    nil))

(defn- send-frame!
  "Write one frame while the socket is open; throws IOException otherwise or
  when the write fails."
  [{:keys [lock state send!]} op ^bytes payload]
  (locking lock
    (when-not (= :open @state)
      (throw (IOException. "websocket is closed")))
    (when-not (send! (encode-frame op payload))
      (reset! state :closed)
      (throw (IOException. "websocket write failed")))
    nil))

(defn- send-close!
  "Send a close frame once (whoever is first), moving to :closing. Answers
  true when this call sent it."
  [{:keys [lock state send! sent]} code reason]
  (locking lock
    (when (= :open @state)
      (reset! state :closing)
      (reset! sent [code reason])
      (send! (encode-frame OP-CLOSE (close-payload code reason)))
      true)))

(defn close!
  "Start the closing handshake: send the close frame, then give the peer
  :close-ms to answer with its own before the connection is cut. The reading
  fiber reports on-close."
  [{:keys [client close-ms] :as ws} code reason]
  (when (send-close! ws code reason)
    (fib/spawn (fn [] (Thread/sleep close-ms) (socket/close! client))))
  nil)

;; ---- the listener -----------------------------------------------------------
;; A Ring listener is anything satisfying ring.websocket.protocols/Listener.
;; ring.websocket extends it to maps, but only once ring-core is loaded, so a
;; plain map is also accepted here, called the same way ring.websocket would.

(defn- call! [l k ws & args]
  (if (satisfies? p/Listener l)
    (case k
      :on-open    (p/on-open l ws)
      :on-message (p/on-message l ws (first args))
      :on-pong    (p/on-pong l ws (first args))
      :on-error   (p/on-error l ws (first args))
      :on-close   (p/on-close l ws (first args) (second args)))
    (when-let [f (get l k)] (apply f ws args))))

(defn- on-ping! [l ws data]
  (cond
    (satisfies? p/PingListener l) (p/on-ping l ws data)
    (and (map? l) (contains? l :on-ping)) ((:on-ping l) ws data)
    :else (p/-pong ws data)))

;; ---- reading frames -----------------------------------------------------------

(defn- valid-close-code? [c]
  (or (<= 1000 c 1003) (<= 1007 c 1014) (<= 3000 c 4999)))

(defn- u16 [^bytes b i] (bit-or (bit-shift-left (bit-and 0xff (aget b i)) 8) (bit-and 0xff (aget b (inc i)))))

(defn- mid-frame
  "A timeout once a frame has begun is a stall."
  [r] (if (= r :timeout) :stalled r))

(defn- read-header
  "The two header bytes as a byte array, or :eof / :timeout / :stalled. The
  first byte is read alone so that a :timeout never loses a byte; once it is
  in, `after-first!` widens the window for the rest."
  [rdr after-first!]
  (let [h0 (conn/read-body! rdr 1 Long/MAX_VALUE)]
    (if (keyword? h0)
      h0
      (do (after-first!)
          (let [h1 (conn/read-body! rdr 1 Long/MAX_VALUE)]
            (cond (= h1 :timeout) :stalled
                  (keyword? h1) h1
                  :else (byte-array [(aget ^bytes h0 0) (aget ^bytes h1 0)])))))))

(defn- header-violation
  "{:fail 1002} when the header bits break the protocol (an extension bit, an
  unmasked frame, an unknown opcode, a fragmented or long control frame), else nil."
  [fin rsv op masked len7]
  (when (or (pos? rsv)                                  ; no extensions were agreed
            (not masked)                                ; clients must mask
            (not (#{OP-CONT OP-TEXT OP-BINARY OP-CLOSE OP-PING OP-PONG} op))
            (and (>= op 8) (or (not fin) (> len7 125))))
    {:fail 1002}))

(defn- extended-length
  "The payload length from the 2- or 8-byte extension, or -1 when the top bit
  of a 64-bit length is set (RFC 6455 5.2)."
  [^bytes ext]
  (cond (= 2 (alength ext)) (u16 ext 0)
        (bit-test (aget ext 0) 7) -1
        :else (reduce (fn [v i] (+ (* v 256) (bit-and 0xff (aget ext i)))) 0 (range 8))))

(defn- read-length
  "The payload length for a 7-bit length field, reading the extension when
  it has one; or :eof / :timeout / :stalled."
  [rdr len7]
  (let [ext (case len7 126 (conn/read-body! rdr 2 Long/MAX_VALUE)
                       127 (conn/read-body! rdr 8 Long/MAX_VALUE)
                       nil)]
    (cond (nil? ext) len7
          (keyword? ext) (mid-frame ext)
          :else (extended-length ext))))

(defn- read-payload!
  "The unmasked payload of `n` bytes, or :eof / :timeout / :stalled."
  [rdr n]
  (let [mask (conn/read-body! rdr 4 Long/MAX_VALUE)
        data (if (keyword? mask) mask (conn/read-body! rdr n Long/MAX_VALUE))]
    (cond
      (keyword? mask) (mid-frame mask)
      (keyword? data) (mid-frame data)
      :else (let [^bytes data data ^bytes mask mask]
              (dotimes [i n]
                (aset-byte data i (unchecked-byte (bit-xor (aget data i) (aget mask (bit-and i 3))))))
              data))))

(defn- read-frame-body!
  "The rest of a frame whose header passed: the length, then the payload."
  [rdr max-frame fin op len7]
  (let [n (read-length rdr len7)]
    (cond
      (keyword? n) n
      (or (neg? n) (> n max-frame)) {:fail 1009}
      :else (let [data (read-payload! rdr n)]
              (if (keyword? data) data {:fin fin :op op :payload data})))))

(defn- read-frame!
  "The next frame as {:fin :op :payload}, or {:fail code} for a protocol
  violation, or :eof / :timeout (nothing of a frame arrived in the window) /
  :stalled (the frame began, then the rest didn't come within
  `(after-first!)`'s longer window: read-body! drops what a timed-out read
  had taken, so the stream can't be resumed). The first byte is read alone so
  that a :timeout never loses a byte. A length over :max-frame is refused
  from the header alone, before anything is allocated."
  [rdr max-frame after-first!]
  (let [h (read-header rdr after-first!)]
    (if (keyword? h)
      h
      (let [b0 (bit-and 0xff (aget ^bytes h 0)) b1 (bit-and 0xff (aget ^bytes h 1))
            fin (bit-test b0 7) rsv (bit-and b0 0x70) op (bit-and b0 0x0f)
            masked (bit-test b1 7) len7 (bit-and b1 0x7f)]
        (or (header-violation fin rsv op masked len7)
            (read-frame-body! rdr max-frame fin op len7))))))

;; ---- serving frames -----------------------------------------------------------
;; Each step below answers either [code reason] (the socket is done, for
;; on-close) or {:msg m :pinged? p} (keep reading), which serve-frames! loops on.

(defn- finish!
  "Mark the socket closed and answer `result`."
  [{:keys [state]} result]
  (reset! state :closed)
  result)

(defn- fail!
  "Close with `code` and `why` (a close frame if ours isn't out yet)."
  [ws code why]
  (send-close! ws code why)
  (finish! ws [code why]))

(defn- on-timeout!
  "A quiet window: closed already, or a second one in a row closes with 1001,
  or the first one sends a ping and keeps reading."
  [{:keys [sent] :as ws} msg pinged?]
  (cond
    (not= :open @(:state ws)) (do (reset! (:state ws) :closed) (or @sent [1006 ""]))
    pinged? (do (send-close! ws 1001 "idle") (finish! ws [1006 ""]))
    :else (do (try (p/-ping ws nil) (catch Throwable _ nil))
              {:msg msg :pinged? true})))

(defn- on-stalled! [{:keys [sent] :as ws}]
  (let [ours @sent]
    (send-close! ws 1001 "stalled")
    (finish! ws (or ours [1006 ""]))))

(defn- close-payload-failure
  "[code reason] for the failure a close frame's payload of `n` bytes earns
  (`code` and `reason-b` are its parts, nil when absent), or nil when valid."
  [n code reason-b]
  (cond
    (= n 1) [1002 "protocol error"]
    (and code (not (valid-close-code? code))) [1002 "protocol error"]
    (and reason-b (not (valid-utf8? reason-b))) [1007 "invalid UTF-8"]))

(defn- on-close-frame!
  "The peer's close frame: validate it, echo it unless ours went out first
  (then this is its answer, and on-close reports ours)."
  [{:keys [sent] :as ws} ^bytes payload]
  (let [n (alength payload)
        code (when (>= n 2) (u16 payload 0))
        reason-b (when (> n 2) (java.util.Arrays/copyOfRange payload 2 n))]
    (if-let [[fcode freason] (close-payload-failure n code reason-b)]
      (fail! ws fcode freason)
      (let [code   (or code 1005)
            reason (if reason-b (String. ^bytes reason-b "UTF-8") "")
            ours   @sent]
        (send-close! ws (if (= code 1005) 1000 code) reason)
        (finish! ws (or ours [code reason]))))))

(defn- deliver-message!
  "Hand a whole message to the listener while the socket is open: text is
  UTF-8 validated first (1007 on failure). Answers {:msg nil :pinged? false}."
  [{:keys [state] :as ws} l type ^bytes whole]
  (if (= type OP-TEXT)
    (if (valid-utf8? whole)
      (do (when (= :open @state)
            (call! l :on-message ws (String. whole "UTF-8")))
          {:msg nil :pinged? false})
      (fail! ws 1007 "invalid UTF-8"))
    (do (when (= :open @state)
          (call! l :on-message ws (.asReadOnlyBuffer (ByteBuffer/wrap whole))))
        {:msg nil :pinged? false})))

(defn- on-data-frame!
  "A text, binary or continuation frame: add it to the message in progress
  `msg`, and deliver the message once the final fragment is in."
  [ws l msg {:keys [fin op ^bytes payload]} max-message]
  (cond
    (and (= op OP-CONT) (nil? msg)) (fail! ws 1002 "protocol error")
    (and (not= op OP-CONT) msg) (fail! ws 1002 "protocol error")
    :else
    (let [{:keys [type pieces total]} (or msg {:type op :pieces [] :total 0})
          total (+ total (alength payload))]
      (if (> total max-message)
        (fail! ws 1009 "message too big")
        (let [pieces (conj pieces payload)]
          (if-not fin
            {:msg {:type type :pieces pieces :total total} :pinged? false}
            (deliver-message! ws l type (conn/join-pieces pieces total))))))))

(defn- on-frame!
  "Dispatch one frame by opcode: ping and pong keep the message in progress,
  close ends the socket, anything else is a data frame."
  [{:keys [state] :as ws} l msg {:keys [op ^bytes payload] :as f} max-message]
  (condp = op
    ;; once our close is out, a ping is still allowed from the peer
    ;; but needs no answer (and a pong couldn't follow the close)
    OP-PING (do (when (= :open @state)
                  (on-ping! l ws (.asReadOnlyBuffer (ByteBuffer/wrap payload))))
                {:msg msg :pinged? false})
    OP-PONG (do (call! l :on-pong ws (.asReadOnlyBuffer (ByteBuffer/wrap payload)))
                {:msg msg :pinged? false})
    OP-CLOSE (on-close-frame! ws payload)
    (on-data-frame! ws l msg f max-message)))

(defn- on-read!
  "What to do with one read's result `f`."
  [ws l msg pinged? f max-message]
  (cond
    (= f :eof) (do (reset! (:state ws) :closed) (or @(:sent ws) [1006 ""]))
    (= f :stalled) (on-stalled! ws)
    (= f :timeout) (on-timeout! ws msg pinged?)
    (:fail f) (fail! ws (:fail f) (case (:fail f) 1009 "message too big" "protocol error"))
    :else (on-frame! ws l msg f max-message)))

(defn- serve-frames!
  "Read frames and call the listener until the socket closes. Answers the
  [code reason] for on-close."
  [{:keys [state] :as ws} l rdr window {:keys [max-frame max-message ping-ms]}]
  (loop [msg nil pinged? false]
    (let [wait (if (= :open @state) ping-ms (:close-ms ws))
          _    (reset! window {:read-ms wait :started-at (conn/now-ms)})
          ;; once a frame has begun, the rest gets two ping intervals
          f    (read-frame! rdr max-frame
                            #(reset! window {:read-ms (* 2 wait) :started-at (conn/now-ms)}))
          r    (on-read! ws l msg pinged? f max-message)]
      (if (map? r)
        (recur (:msg r) (:pinged? r))
        r))))

;; ---- the upgrade ------------------------------------------------------------

(defn- refuse!
  [send! status headers body]
  (send! (.getBytes ^String (response/render {:status status :headers headers :body body} "close")
                    "UTF-8"))
  nil)

(defn- subprotocol
  "The response's :ring.websocket/protocol when it is a token, else nil: a
  CR/LF in it would inject header lines (H.11)."
  [resp]
  (let [v (:ring.websocket/protocol resp)]
    (when (and (string? v) (re-matches #"[!#$%&'*+.^_`|~0-9A-Za-z-]+" v)) v)))

(defn- switching-head
  "The 101 response head, as bytes, accepting `req`'s key and naming `proto`."
  [req proto]
  (.getBytes ^String (str "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                          "Sec-WebSocket-Accept: " (accept-token (get-in req [:headers "sec-websocket-key"])) "\r\n"
                          (when proto (str "Sec-WebSocket-Protocol: " proto "\r\n"))
                          "\r\n")
             "UTF-8"))

(defn- run-listener!
  "Open `ws` on the listener `l` and serve frames until the socket closes,
  reporting on-close once (`close-cb`). A listener callback that throws is
  reported, then on-error and a 1011 close follow."
  [ws l rdr window o report close-cb]
  (try
    (call! l :on-open ws)
    (close-cb (serve-frames! ws l rdr window o))
    (catch Throwable e
      (report e)
      (try (call! l :on-error ws e) (catch Throwable e2 (report e2)))
      (send-close! ws 1011 "internal error")
      (reset! (:state ws) :closed)
      (close-cb [1011 "internal error"]))
    (finally
      (reset! (:state ws) :closed))))

(defn- serve-upgraded!
  "Send the 101 for a valid handshake and run the socket on this fiber until it
  closes. Answers nil."
  [req resp {:keys [rdr send! client window ws-atom opts report]}]
  (let [l     (:ring.websocket/listener resp)
        o     (merge {:max-frame MAX-FRAME :max-message MAX-MESSAGE :ping-ms PING-MS
                      :close-ms CLOSE-MS}
                     (:websocket opts))
        ws    (->WsSocket (Object.) (atom :open) send! client (:close-ms o) (atom nil)
                          (atom {:items clojure.lang.PersistentQueue/EMPTY :running? false}))
        once  (atom false)
        close-cb (fn [[code reason]]
                   (when (compare-and-set! once false true)
                     (try (call! l :on-close ws code reason)
                          (catch Throwable e (report e)))))]
    (when (send! (switching-head req (subprotocol resp)))
      (reset! ws-atom ws)
      (run-listener! ws l rdr window o report close-cb))
    nil))

(defn upgrade!
  "Answer a handler's {:ring.websocket/listener l} response to `req`, then run
  the socket on this fiber until it closes. A request that isn't a valid
  opening handshake gets 400 (426 for a version other than 13) and the
  listener is never called. `ctx`: {:rdr :send! :client :window :ws-atom
  :opts :report}. Answers nil; the caller closes the connection."
  [req resp {:keys [send! stopping] :as ctx}]
  (case (if (some-> stopping deref) :stopping (upgrade? req))
    :stopping (refuse! send! 503 {} "service unavailable")
    nil (refuse! send! 400 {} "bad request")
    :bad-version (refuse! send! 426 {"Sec-WebSocket-Version" "13"} "upgrade required")
    :ok (serve-upgraded! req resp ctx)))
