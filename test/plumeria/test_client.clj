(ns plumeria.test-client
  "Shared TCP client for the wire tests, over jolt.socket (java.net.Socket).
  Sends raw request bytes and reads raw response bytes, so a test sees exactly
  what the server put on the wire."
  (:require [clojure.string :as str]
            [jolt.socket])
  (:import (java.net Socket SocketTimeoutException)))

(defn connect
  "Open a connected TCP socket to host:port."
  [host port]
  (Socket. ^String host (int port)))

(defn set-recv-timeout!
  "Bound each read to `ms` milliseconds; a read that times out ends recv-all."
  [^Socket s ms]
  (.setSoTimeout s (int ms)))

(defn send!
  "Write the string's bytes (UTF-8); answers the byte count."
  [^Socket s ^String str]
  (let [bs (.getBytes str "UTF-8") out (.getOutputStream s)]
    (.write out bs)
    (.flush out)
    (alength bs)))

(defn recv
  "One read (up to 4096 bytes) as a string, or \"\" at EOF or on a timeout."
  [^Socket s]
  (let [buf (byte-array 4096)]
    (try
      (let [n (.read (.getInputStream s) buf)]
        (if (pos? n) (String. buf 0 n "UTF-8") ""))
      (catch SocketTimeoutException _ "")
      (catch Exception _ ""))))

(defn recv-all
  "Read until the peer closes (or a read times out), accumulating the string."
  [s]
  (let [sb (StringBuilder.)]
    (loop []
      (let [c (recv s)]
        (when-not (= "" c)
          (.append sb ^String c)
          (recur))))
    (str sb)))

(defn close [^Socket s] (.close s))

;; ---- byte-level responses (the static and file tests; gzip_test keeps its own) ----

(defn read-line-bytes
  "One CRLF-terminated line from `in`, without the CRLF; nil at EOF."
  [^java.io.InputStream in]
  (let [out (java.io.ByteArrayOutputStream.)]
    (loop [prev -1]
      (let [c (.read in)]
        (cond
          (neg? c) (when (pos? (.size out)) (String. (.toByteArray out) "UTF-8"))
          (and (= c 10) (= prev 13))
          (let [b (.toByteArray out)] (String. b 0 (dec (alength b)) "UTF-8"))
          :else (do (.write out c) (recur c)))))))

(defn read-n
  "Up to `n` bytes from `in`: fewer when the stream ends first."
  ^bytes [^java.io.InputStream in n]
  (let [b (java.io.ByteArrayOutputStream.) buf (byte-array 65536)]
    (loop [left n]
      (if (pos? left)
        (let [r (try (.read in buf 0 (int (min left 65536))) (catch Exception _ -1))]
          (if (pos? r) (do (.write b buf 0 r) (recur (- left r))) (.toByteArray b)))
        (.toByteArray b)))))

(defn read-head
  "The status line and headers, lower-cased and \n-joined; \"\" at EOF."
  [in]
  (loop [lines []]
    (let [l (read-line-bytes in)]
      (if (or (nil? l) (= "" l)) (str/join "\n" lines) (recur (conj lines (str/lower-case l)))))))

(defn head-value
  "The value of header `name` (lower case) in a read-head string, or nil."
  [head name]
  (some (fn [l] (when (str/starts-with? l (str name ": ")) (subs l (+ 2 (count name)))))
        (str/split head #"\n")))

(defn read-response
  "One Content-Length-framed (or bodyless) response from `in`:
  {:head :status :body bytes}. `head?` true reads no body."
  ([in] (read-response in false))
  ([in head?]
   (let [head   (read-head in)
         status (when-let [l (first (str/split head #"\n"))]
                  (some-> (second (str/split l #" ")) parse-long))
         cl     (head-value head "content-length")
         body   (if (or head? (#{204 304} status) (nil? cl))
                  (byte-array 0)
                  (read-n in (parse-long cl)))]
     {:head head :status status :body body})))

(defn open
  "Connect to 127.0.0.1:port with a 3 s read timeout: [socket buffered-in]."
  [port]
  (let [s (connect "127.0.0.1" port)]
    (set-recv-timeout! s 3000)
    [s (java.io.BufferedInputStream. (.getInputStream ^Socket s))]))

;; ---- TLS ----------------------------------------------------------------------
;; plumeria.tls is reached through requiring-resolve, so a plaintext test that
;; uses this namespace never loads OpenSSL.

(defn tls-in
  "An InputStream over a TLS conn's socket/read! (3 s per read; EOF on :eof).
  jolt's proxy-super fails for an InputStream proxy, so every arity is here."
  [conn]
  (let [socket-read! (requiring-resolve 'plumeria.socket/read!)
        left (atom nil) off (atom 0)
        fill! (fn []
                (or (and @left (< @off (alength ^bytes @left)))
                    (let [b (socket-read! conn 3000)]
                      (when (bytes? b) (reset! left b) (reset! off 0) true))))]
    (proxy [java.io.InputStream] []
      (read
        ([] (if (fill!)
              (let [v (bit-and 0xff (aget ^bytes @left @off))] (swap! off inc) v)
              -1))
        ([b] (.read ^java.io.InputStream this ^bytes b 0 (alength ^bytes b)))
        ([b o n]
         (if (zero? n)
           0
           (if (fill!)
             (let [k (min n (- (alength ^bytes @left) @off))]
               (System/arraycopy @left @off b o k)
               (swap! off + k)
               k)
             -1)))))))

(defn tls-open
  "Connect to 127.0.0.1:port and handshake sending SNI `servername`:
  [tls-conn buffered-in]."
  [port servername]
  (let [s (connect "127.0.0.1" port)
        c ((requiring-resolve 'plumeria.tls/client) s {:servername servername})]
    [c (java.io.BufferedInputStream. (tls-in c))]))

(defn tls-send!
  "Write `s` (a String) over a TLS conn."
  [conn ^String s]
  ((requiring-resolve 'plumeria.socket/write!) conn (.getBytes s "UTF-8")))

(defn tls-close
  "Close and release a TLS conn."
  [conn]
  ((requiring-resolve 'plumeria.socket/close!) conn)
  ((requiring-resolve 'plumeria.socket/release!) conn))

;; ---- WebSocket ----------------------------------------------------------------
;; A client side of RFC 6455 for the tests: every frame masked, as a client's
;; must be. `write` is a fn of a byte array (a plain or a TLS socket's writer).

(def ws-key "dGhlIHNhbXBsZSBub25jZQ==")

(defn ws-request
  "The opening handshake for `path`, plus any extra header lines."
  [path & extra]
  (str "GET " path " HTTP/1.1\r\nHost: a.test\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
       "Sec-WebSocket-Key: " ws-key "\r\nSec-WebSocket-Version: 13\r\n"
       (apply str (map #(str % "\r\n") extra)) "\r\n"))

(defn socket-writer [^Socket s]
  (let [out (.getOutputStream s)] (fn [^bytes b] (.write out b) (.flush out))))

(defn ws-frame
  "A client frame: `op`, `payload` (bytes), masked unless :mask false, FIN
  unless :fin false; :len overrides the declared length (for bad frames)."
  ^bytes [op ^bytes payload & [{:keys [fin mask len] :or {fin true mask true}}]]
  (let [n    (alength payload)
        dl   (or len n)
        ext  (cond (< dl 126) [] (< dl 65536) [(bit-shift-right dl 8) (bit-and 0xff dl)]
                   :else (mapv #(bit-and 0xff (bit-shift-right dl (* 8 (- 7 %)))) (range 8)))
        len7 (cond (< dl 126) dl (< dl 65536) 126 :else 127)
        key  [0x12 0x34 0x56 0x78]
        head (concat [(bit-or (if fin 0x80 0) op) (bit-or (if mask 0x80 0) len7)] ext (when mask key))
        out  (byte-array (+ (count head) n))]
    (doseq [[i b] (map-indexed vector head)] (aset-byte out i (unchecked-byte b)))
    (dotimes [i n]
      (aset-byte out (+ (count head) i)
                 (unchecked-byte (if mask (bit-xor (aget payload i) (nth key (bit-and i 3))) (aget payload i)))))
    out))

(defn ws-read
  "The next server frame from `in`: {:op :fin :payload bytes}, or nil at EOF
  or on a read timeout."
  [^java.io.InputStream in]
  (let [h (read-n in 2)]
    (when (= 2 (alength h))
      (let [b0 (bit-and 0xff (aget h 0)) b1 (bit-and 0xff (aget h 1))
            len7 (bit-and b1 0x7f)
            n (case len7
                126 (let [e (read-n in 2)] (+ (* 256 (bit-and 0xff (aget e 0))) (bit-and 0xff (aget e 1))))
                127 (let [e (read-n in 8)] (reduce #(+ (* %1 256) (bit-and 0xff %2)) 0 e))
                len7)]
        {:op (bit-and b0 0x0f) :fin (bit-test b0 7) :masked (bit-test b1 7) :payload (read-n in n)}))))

(defn ws-close-code [{:keys [payload]}]
  (when (>= (alength ^bytes payload) 2)
    (+ (* 256 (bit-and 0xff (aget ^bytes payload 0))) (bit-and 0xff (aget ^bytes payload 1)))))

(defn ws-open
  "Connect to 127.0.0.1:port, send the handshake for `path` (extra header
  lines after), read the response head: [socket in write head]."
  [port path & extra]
  (let [[s in] (open port) w (socket-writer s)]
    (w (.getBytes ^String (apply ws-request path extra) "UTF-8"))
    [s in w (read-head in)]))
