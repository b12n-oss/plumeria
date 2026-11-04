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

(defn read!
  "The next chunk of bytes (non-empty byte array), or :eof when the peer closed,
  the read failed, or `timeout-ms` (when given, > 0) elapsed with nothing read."
  ([^Socket s] (read! s 0))
  ([^Socket s timeout-ms]
   (let [buf (byte-array READ-CHUNK)]
     (try
       (.setSoTimeout s (int (max 0 timeout-ms)))
       (let [n (.read (.getInputStream s) buf)]
         ;; System/arraycopy, not Arrays/copyOf: on jolt 0.8.20, warmed up,
         ;; copyOf costs about 1.2 ms per 64 KB and byte-array + arraycopy
         ;; about 4 us (2026-10-09; cold, the first calls run far slower).
         ;; Still so on 0.8.23: 1.2 ms against 13 us (2026-11-04; jolt#1495,
         ;; fixed there by the same block copy arraycopy uses).
         (if (pos? n)
           (let [out (byte-array n)] (System/arraycopy buf 0 out 0 n) out)
           :eof))
       (catch SocketTimeoutException _ :eof)
       (catch Exception _ :eof)))))

(defn write!
  "Write all of `bytes`, or the `len` bytes from `off`; true on success, false
  on any failure."
  ([^Socket s ^bytes bytes] (write! s bytes 0 (alength bytes)))
  ([^Socket s ^bytes bytes off len]
   (try
     (let [out (.getOutputStream s)]
       (.write out bytes (int off) (int len))
       (.flush out)
       true)
     (catch Exception _ false))))

(defn close! [s]
  (try (.close s) (catch Exception _ nil))
  nil)

(defn remote-addr
  "The peer's address as a string (e.g. \"127.0.0.1\"), or nil on any failure."
  [^Socket s]
  (try (.getHostAddress (.getInetAddress s))
       (catch Exception _ nil)))

(defn local-port
  "The local port the connection was accepted on, or -1 on any failure."
  [^Socket s]
  (try (.getLocalPort s)
       (catch Exception _ -1)))

(defn bound-port
  "The port a listener is bound to, or -1 on any failure."
  [^ServerSocket ss]
  (try (.getLocalPort ss)
       (catch Exception _ -1)))
