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
  (loop [acc ""]
    (let [c (recv s)]
      (if (= "" c) acc (recur (str acc c))))))

(defn close [^Socket s] (.close s))

;; ---- byte-level responses (F.15's tests; gzip_test keeps its own copies) ----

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

;; ---- TLS (F.7) ----------------------------------------------------------------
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
