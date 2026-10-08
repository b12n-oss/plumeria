(ns plumeria.test-client
  "Shared TCP client for the wire tests, over jolt.socket (java.net.Socket).
  Sends raw request bytes and reads raw response bytes, so a test sees exactly
  what the server put on the wire."
  (:require [jolt.socket])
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
