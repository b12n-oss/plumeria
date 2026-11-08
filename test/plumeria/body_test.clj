(ns plumeria.body-test
  "P2.T2 gate: File, InputStream, byte[] and seq response bodies on the wire."
  (:require [clojure.test :refer [deftest is run-tests]]
            [plumeria.core :as http]
            [plumeria.write :as write]
            [plumeria.test-client :as client]
            [clojure.string :as str])
  (:import (java.net Socket)))

(def ^:const PORT 18160)

;; ---- pump! (write-file!'s read-and-send loop), driven directly -------------
(defn- collecting-send [sent] (fn [^bytes b] (swap! sent conj (vec b)) true))

(deftest pump-sends-exactly-n-bytes
  (let [sent (atom [])
        in   (java.io.ByteArrayInputStream. (byte-array (map unchecked-byte (range 200))))]
    (is (true? (#'write/pump! (collecting-send sent) in 200)))
    (is (= (vec (map unchecked-byte (range 200))) (vec (apply concat @sent))))))

(deftest pump-spans-slices-byte-exact
  ;; more than two WRITE-SLICEs of non-repeating bytes, so an offset slip in
  ;; any slice shows up
  (let [n    (+ (* 2 65536) 1000)
        src  (byte-array (map #(unchecked-byte (mod % 251)) (range n)))
        sent (atom [])]
    (is (true? (#'write/pump! (collecting-send sent) (java.io.ByteArrayInputStream. src) n)))
    (is (= 3 (count @sent)))
    (is (= (vec src) (vec (apply concat @sent))))))

(deftest pump-short-stream-is-false
  ;; the file held fewer bytes than the Content-Length already sent
  (is (false? (#'write/pump! (collecting-send (atom [])) (java.io.ByteArrayInputStream. (byte-array 10)) 20))))

(deftest pump-read-failure-is-false-not-a-throw
  ;; an IOException mid-file (EIO, a vanished NFS mount) must close the
  ;; connection through the false path, not escape the connection fiber
  (let [calls (atom 0)
        in    (proxy [java.io.InputStream] []
                (read ([] -1)
                      ([b] -1)
                      ([b off len] (if (= 1 (swap! calls inc))
                                     (do (aset ^bytes b off (byte 65)) 1)
                                     (throw (java.io.IOException. "EIO"))))))
        sent  (atom [])]
    (is (false? (#'write/pump! (collecting-send sent) in 10)))
    (is (= [[65]] @sent))))                                ; the byte before the failure went out

(deftest pump-stops-when-send-fails
  (is (false? (#'write/pump! (fn [_] false) (java.io.ByteArrayInputStream. (byte-array 10)) 10))))
(def ^:const FILE-LEN 200001)

(def ^:private tmp-file
  (let [f (java.io.File. (str "/tmp/plumeria-body-test-" (System/currentTimeMillis) ".bin"))
        bs (byte-array FILE-LEN (byte 120))]
    (aset bs (dec FILE-LEN) (byte 10))
    (let [out (java.io.FileOutputStream. f)]
      (.write out bs)
      (.close out))
    f))

(defn- tracking-stream
  "An InputStream over `bs` whose close sets `closed` to true."
  [^bytes bs closed]
  (let [in (java.io.ByteArrayInputStream. bs)]
    (proxy [java.io.InputStream] []
      (read ([] (.read in)) ([b] (.read in b)) ([b off len] (.read in b off len)))
      (close [] (reset! closed true)))))

(defn- source-bytes [n]
  (let [bs (byte-array n)]
    (dotimes [i n] (aset bs i (unchecked-byte (mod i 251))))
    bs))

(defn- recv-bytes
  "Read until the peer closes (or a read times out); answers a byte array."
  [^Socket s]
  (let [in  (.getInputStream s)
        out (java.io.ByteArrayOutputStream.)
        buf (byte-array 65536)]
    (loop []
      (let [n (try (.read in buf) (catch Exception _ -1))]
        (when (pos? n)
          (.write out buf 0 n)
          (recur))))
    (.toByteArray out)))

(defn- index-of [^bytes bs ^bytes pat]
  (let [n (alength bs) m (alength pat)]
    (loop [i 0]
      (cond (> (+ i m) n) -1
            (java.util.Arrays/equals (java.util.Arrays/copyOfRange bs i (+ i m)) pat) i
            :else (recur (inc i))))))

(defn- split-response
  "[head-string body-bytes] of the first response in `bs`."
  [^bytes bs]
  (let [i (index-of bs (.getBytes "\r\n\r\n" "UTF-8"))]
    [(String. (java.util.Arrays/copyOfRange bs 0 (+ i 4)) "UTF-8")
     (java.util.Arrays/copyOfRange bs (+ i 4) (alength bs))]))

(defn- dechunk [^bytes bs]
  (let [out (java.io.ByteArrayOutputStream.)
        crlf (.getBytes "\r\n" "UTF-8")]
    (loop [pos 0]
      (let [rest-bs (java.util.Arrays/copyOfRange bs pos (alength bs))
            e (index-of rest-bs crlf)
            n (Integer/parseInt (String. (java.util.Arrays/copyOfRange rest-bs 0 e) "UTF-8") 16)]
        (when (pos? n)
          (.write out rest-bs (+ e 2) n)
          (recur (+ pos e 2 n 2)))))
    (.toByteArray out)))

(defn- exchange
  "Send `req` to PORT, answer all response bytes."
  [port req]
  (let [fd (client/connect "127.0.0.1" port)]
    (client/set-recv-timeout! fd 3000)
    (client/send! fd req)
    (let [bs (recv-bytes fd)]
      (client/close fd)
      bs)))

(defn- serve! [port handler]
  (future (http/http-listen port handler {:idle-ms 5000}))
  (Thread/sleep 400))

(defn- count-of [s sub] (count (re-seq (re-pattern (java.util.regex.Pattern/quote sub)) s)))

(deftest bytes-body
  (serve! PORT (fn [_] {:body (byte-array [0 -1 10])}))
  (let [bs (exchange PORT "GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
        [head body] (split-response bs)]
    (is (str/includes? head "content-length: 3\r\n"))
    (is (java.util.Arrays/equals body (byte-array [0 -1 10])))))

(defn- file-server [port]
  (serve! port (fn [req] (if (= "/f" (:uri req))
                           {:status 200 :body tmp-file}
                           {:status 200 :body (str "served " (:uri req))}))))

(deftest file-body-http11
  (file-server (+ PORT 1))
  (let [bs (exchange (+ PORT 1) (str "GET /f HTTP/1.1\r\nHost: x\r\n\r\n"
                                     "GET /b HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"))
        [head rest-bs] (split-response bs)
        file-bytes (java.util.Arrays/copyOfRange rest-bs 0 FILE-LEN)
        tail (String. (java.util.Arrays/copyOfRange rest-bs FILE-LEN (alength rest-bs)) "UTF-8")]
    (is (str/includes? head "content-length: 200001\r\n"))
    (is (str/includes? head "connection: keep-alive\r\n"))
    (is (= 200000 (count (filter #(= 120 %) (seq file-bytes)))))
    (is (= 10 (aget file-bytes (dec FILE-LEN))))
    (is (str/includes? tail "served /b"))))

(deftest file-body-http10
  (file-server (+ PORT 2))
  (let [bs (exchange (+ PORT 2) (str "GET /f HTTP/1.0\r\nConnection: keep-alive\r\n\r\n"
                                     "GET /b HTTP/1.0\r\n\r\n"))
        [head rest-bs] (split-response bs)
        tail (String. (java.util.Arrays/copyOfRange rest-bs FILE-LEN (alength rest-bs)) "UTF-8")]
    (is (str/includes? head "content-length: 200001\r\n"))
    (is (str/includes? head "connection: keep-alive\r\n"))
    (is (str/includes? tail "served /b"))))

(deftest file-body-head
  (file-server (+ PORT 3))
  (let [bs (exchange (+ PORT 3) "HEAD /f HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
        [head body] (split-response bs)]
    (is (str/includes? head "content-length: 200001\r\n"))
    (is (zero? (alength body)))))

(deftest missing-file-is-500
  (serve! (+ PORT 4) (fn [_] {:status 200 :body (java.io.File. "/nonexistent/plumeria")}))
  (let [fd (client/connect "127.0.0.1" (+ PORT 4))]
    (client/set-recv-timeout! fd 3000)
    (client/send! fd "GET / HTTP/1.1\r\nHost: x\r\n\r\n")
    (let [resp (String. (recv-bytes fd) "UTF-8")]
      (client/close fd)
      (is (str/starts-with? resp "HTTP/1.1 500"))
      (is (str/includes? resp "connection: close\r\n")))))

(deftest input-stream-body
  (let [src (source-bytes 100000)
        c11 (atom false)
        c10 (atom false)]
    (serve! (+ PORT 5) (fn [req] {:status 200
                                  :body (if (= "/a" (:uri req))
                                          (tracking-stream src c11)
                                          (tracking-stream src c10))}))
    (let [[head body] (split-response
                       (exchange (+ PORT 5) "GET /a HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"))]
      (is (str/includes? head "transfer-encoding: chunked\r\n"))
      (is (java.util.Arrays/equals (dechunk body) src))
      (is @c11))
    (let [[head body] (split-response
                       (exchange (+ PORT 5) "GET /b HTTP/1.0\r\n\r\n"))]
      (is (not (str/includes? head "transfer-encoding")))
      (is (not (str/includes? head "content-length")))
      (is (str/includes? head "connection: close\r\n"))
      (is (java.util.Arrays/equals body src))
      (is @c10))))

(deftest stream-closed-when-write-fails
  ;; The peer goes away mid-body: the handler's InputStream must still be closed.
  (let [closed (atom false)
        endless (proxy [java.io.InputStream] []
                  (read ([] 120)
                        ([b] (java.util.Arrays/fill ^bytes b (byte 120)) (alength ^bytes b))
                        ([b off len] (java.util.Arrays/fill ^bytes b (int off) (int (+ off len)) (byte 120)) len))
                  (close [] (reset! closed true)))]
    (serve! (+ PORT 9) (fn [_] {:status 200 :body endless}))
    (let [fd (client/connect "127.0.0.1" (+ PORT 9))]
      (client/set-recv-timeout! fd 3000)
      (client/send! fd "GET / HTTP/1.1\r\nHost: x\r\n\r\n")
      (let [buf (byte-array 256)]
        (.read (.getInputStream fd) buf))
      (client/close fd))
    (loop [i 0]
      (when (and (not @closed) (< i 100))
        (Thread/sleep 50)
        (recur (inc i))))
    (is @closed)))

(deftest seq-body
  (serve! (+ PORT 6) (fn [_] {:status 200 :body ["a" "b" "c"]}))
  (let [resp (String. (exchange (+ PORT 6) "GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n") "UTF-8")]
    (is (str/ends-with? resp "\r\n\r\n1\r\na\r\n1\r\nb\r\n1\r\nc\r\n0\r\n\r\n"))))

(deftest input-stream-closed-unread
  (let [head-closed (atom false)
        no-content-closed (atom false)]
    (serve! (+ PORT 7) (fn [req] (if (= :head (:request-method req))
                                   {:status 200 :body (tracking-stream (source-bytes 10) head-closed)}
                                   {:status 204 :body (tracking-stream (source-bytes 10) no-content-closed)})))
    (let [[_ body] (split-response
                    (exchange (+ PORT 7) "HEAD / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"))]
      (is (zero? (alength body)))
      (is @head-closed))
    (let [[head body] (split-response
                       (exchange (+ PORT 7) "GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"))]
      (is (str/starts-with? head "HTTP/1.1 204"))
      (is (zero? (alength body)))
      (is @no-content-closed))))

(deftest set-cookie-seq-over-the-wire
  (serve! (+ PORT 8) (fn [_] {:status 200 :headers {"Set-Cookie" ["a=1" "b=2"]} :body "ok"}))
  (let [resp (String. (exchange (+ PORT 8) "GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n") "UTF-8")]
    (is (str/includes? resp "set-cookie: a=1\r\n"))
    (is (str/includes? resp "set-cookie: b=2\r\n"))
    (is (= 2 (count-of resp "set-cookie:")))))

;; ALWAYS exit (the server futures never return) - 0 on success, 1 on failure.
(let [{:keys [fail error]} (run-tests 'plumeria.body-test)]
  (.delete tmp-file)
  (System/exit (if (pos? (+ fail error)) 1 0)))
