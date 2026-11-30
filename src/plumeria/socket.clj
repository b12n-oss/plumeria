(ns plumeria.socket
  "The socket layer, over Jolt's own jolt.socket (java.net.Socket /
  ServerSocket on non-blocking fds). Called on a fiber, accept/read/write park
  the fiber on jolt.io-poller (kqueue/epoll) instead of blocking its carrier;
  called on an OS thread, they block that thread. No libuv, no callbacks, no
  manual buffer frees, no interrupt tokens: an idle bound is a read deadline
  (setSoTimeout), and a timed-out read answers :eof like a closed peer."
  (:require [jolt.socket])
  (:import (java.net ServerSocket Socket InetSocketAddress SocketTimeoutException)))

(def ^:const READ-CHUNK 65536)
;; the smallest read! asks for, so an idle connection's read still parks with
;; room for a typical request head
(def ^:const READ-MIN 4096)

(defprotocol Transport
  "A connection that isn't a plain java.net.Socket (a plumeria.tls TlsConn,
  F.7). read!, write!, close!, remote-addr and local-port dispatch to it and
  it answers by their contract: bytes | :eof, true | false, never a throw.
  `-release!` frees what the transport holds (only the owning fiber calls
  it); `-goodbye` answers the bytes to send before closing (a TLS
  close_notify), or nil."
  (-read! [t timeout-ms buf])
  (-write! [t bytes off len])
  (-close! [t])
  (-release! [t])
  (-goodbye [t])
  (-remote-addr [t])
  (-local-port [t]))

(defn listen!
  "A ServerSocket bound to host:port with `backlog`."
  ([host port] (listen! host port 128))
  ([host port backlog]
   (doto (ServerSocket.)
     (.bind (InetSocketAddress. ^String host (int port)) (int backlog)))))

(defn accept!
  "The next connection; nil once the server socket is closed; :failed when
  the accept failed with the listener still open (EMFILE, ECONNABORTED and
  the like, which jolt reports without the errno), so the caller can retry."
  [^ServerSocket ss]
  (try (.accept ss)
       (catch Exception _ (if (.isClosed ss) nil :failed))))

(defn- top-up
  "After a read of READ-MIN bytes into the larger `buf`, read what else has
  arrived already; the new count. available() costs 1.3 KB and 2 us in jolt,
  and a request head rarely needs it (P.5), so only a read that filled
  READ-MIN asks, and a large body still moves in big reads."
  [^java.io.InputStream in ^bytes buf n]
  (let [more (min (- (alength buf) n) (.available in))]
    (if (pos? more)
      ;; data is waiting, so this read doesn't wait; a failure here still
      ;; answers the bytes already read
      (let [m (try (.read in buf (int n) (int more)) (catch Exception _ -1))]
        (if (pos? m) (+ n m) n))
      n)))

(defn- read-socket
  "read! on a java.net.Socket."
  [^Socket s timeout-ms ^bytes buf]
  (try
    (.setSoTimeout s (int (max 0 timeout-ms)))
    ;; jolt keeps one native receive buffer per socket, grown to the largest
    ;; read asked for, so a read asks for READ-MIN, not the whole buffer (P.3)
    (let [in   (.getInputStream s)
          cap  (alength buf)
          n    (.read in buf 0 (int (min cap READ-MIN)))
          n    (if (and (= n READ-MIN) (< n cap)) (top-up in buf n) n)]
      ;; System/arraycopy, not Arrays/copyOf: on jolt 0.8.20, warmed up,
      ;; copyOf costs about 1.2 ms per 64 KB and byte-array + arraycopy
      ;; about 4 us (2026-10-09; cold, the first calls run far slower).
      ;; Still so on 0.8.23: 1.2 ms against 13 us (2026-11-04; jolt#1495,
      ;; fixed there by the same block copy arraycopy uses).
      (if (pos? n)
        (let [out (byte-array n)] (System/arraycopy buf 0 out 0 n) out)
        :eof))
    (catch SocketTimeoutException _ :eof)
    (catch Exception _ :eof)))

(defn read!
  "The next chunk of bytes (non-empty byte array), or :eof when the peer closed,
  the read failed, or `timeout-ms` (when given, > 0) elapsed with nothing read.
  With `buf` the read goes through that buffer (at most its length is read),
  and the answer is still a new array of exactly the bytes that arrived. A
  Transport (a TLS connection) answers by the same contract."
  ([s] (read! s 0))
  ([s timeout-ms] (read! s timeout-ms (byte-array READ-CHUNK)))
  ;; `buf` is the caller's scratch buffer, reused read after read (one per
  ;; connection: allocating 64 KB per read cost 4.6 us and fed the collector
  ;; ~1.5 GB/s under keep-alive load, P.3). The answer is always a fresh array.
  ([s timeout-ms ^bytes buf]
   (if (instance? Socket s)
     (read-socket s timeout-ms buf)
     (try (-read! s timeout-ms buf) (catch Exception _ :eof)))))

(defn write!
  "Write all of `bytes`, or the `len` bytes from `off`; true on success, false
  on any failure."
  ([s ^bytes bytes] (write! s bytes 0 (alength bytes)))
  ([s ^bytes bytes off len]
   (if-not (instance? Socket s)
     (try (boolean (-write! s bytes off len)) (catch Exception _ false))
     (try
       (let [out (.getOutputStream s)]
       (.write out bytes (int off) (int len))
       (.flush out)
       true)
     (catch Exception _ false)))))

(defn close!
  "Close a connection or a listener; safe from any fiber, more than once."
  [s]
  (try (if (satisfies? Transport s) (-close! s) (.close s))
       (catch Exception _ nil))
  nil)

(defn release!
  "Free what a Transport holds once it is closed (a TLS connection's SSL and
  buffers); nil, and a no-op for a Socket. Only the owning fiber calls it."
  [s]
  (try (when-not (instance? Socket s) (-release! s))
       (catch Exception _ nil))
  nil)

(defn goodbye
  "The bytes to send before closing (a TLS close_notify, once), or nil (always
  nil for a Socket)."
  [s]
  (try (when-not (instance? Socket s) (-goodbye s))
       (catch Exception _ nil)))

(defn remote-addr
  "The peer's address as a string (e.g. \"127.0.0.1\"), or nil on any failure."
  [s]
  (try (if (instance? Socket s)
         (.getHostAddress (.getInetAddress ^Socket s))
         (-remote-addr s))
       (catch Exception _ nil)))

(defn local-port
  "The local port the connection was accepted on, or -1 on any failure."
  [s]
  (try (if (instance? Socket s) (.getLocalPort ^Socket s) (-local-port s))
       (catch Exception _ -1)))

(defn bound-port
  "The port a listener is bound to, or -1 on any failure."
  [^ServerSocket ss]
  (try (.getLocalPort ss)
       (catch Exception _ -1)))
